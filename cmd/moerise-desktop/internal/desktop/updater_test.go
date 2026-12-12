package desktop

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestCheckLatestRelease(t *testing.T) {
	for _, test := range []struct {
		name, tag, digest, address string
		prerelease, draft          bool
		available, failed          bool
	}{
		{name: "numeric comparison", tag: "v0.10.0", available: true},
		{name: "equal", tag: "v0.6.2"},
		{name: "older", tag: "v0.6.1"},
		{name: "build metadata", tag: "v0.6.3+1", failed: true},
		{name: "missing v", tag: "0.6.3", failed: true},
		{name: "prerelease", prerelease: true, failed: true},
		{name: "draft", draft: true, failed: true},
		{name: "missing digest", digest: "none", failed: true},
		{name: "uppercase digest", digest: "sha256:" + strings.Repeat("A", 64), failed: true},
		{name: "lookalike host", address: "https://release.githubusercontent.com.invalid/file", failed: true},
		{name: "insecure scheme", address: "http://github.com/file", failed: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			tag, digest, address := test.tag, test.digest, test.address
			if tag == "" {
				tag = "v0.6.3"
			}
			if digest == "" {
				digest = "sha256:" + strings.Repeat("a", 64)
			}
			if digest == "none" {
				digest = ""
			}
			if address == "" {
				address = "https://github.com/download"
			}
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Header.Get("Accept") != "application/vnd.github+json" || r.UserAgent() != "Moerise-Desktop/0.6.2" {
					t.Error("missing release request headers")
				}
				_ = json.NewEncoder(w).Encode(map[string]any{"tag_name": tag, "prerelease": test.prerelease, "draft": test.draft,
					"assets": []any{map[string]any{"name": "moerise_" + strings.TrimPrefix(tag, "v") + "_windows_amd64.zip",
						"digest": digest, "browser_download_url": address, "size": 100}},
				})
			}))
			defer server.Close()
			release, err := CheckLatestRelease(t.Context(), server.Client(), server.URL, "0.6.2")
			if (err != nil) != test.failed || (release != nil) != test.available {
				t.Fatalf("release = %+v, error = %v", release, err)
			}
			if release != nil && release.Version != "0.10.0" {
				t.Fatalf("version = %s", release.Version)
			}
		})
	}
}

func TestCheckLatestReleaseUsesPublicReleaseAndChecksum(t *testing.T) {
	const tag = "v0.7.0"
	const name = "moerise_0.7.0_windows_amd64.zip"
	const cdn = "https://release-assets.githubusercontent.com/checksum"
	digest := strings.Repeat("a", 64)
	for _, test := range []struct {
		name, current, target, body, errorText string
		checksumStatus, apiStatus              int
		wantPaths                              []string
	}{
		{name: "current skips API", current: "0.7.0", wantPaths: []string{"latest"}},
		{name: "checksum via GitHub CDN", wantPaths: []string{"latest", "checksum", "cdn"}},
		{name: "changed checksum filename", body: digest + "  other.zip\n", errorText: "摘要文件无效", wantPaths: []string{"latest", "checksum", "cdn"}},
		{name: "invalid digest", body: strings.ToUpper(digest) + "  " + name + "\n", errorText: "摘要文件无效", wantPaths: []string{"latest", "checksum", "cdn"}},
		{name: "legacy falls back to tag API", checksumStatus: 404, wantPaths: []string{"latest", "checksum", "api"}},
		{name: "legacy API is rate limited", checksumStatus: 404, apiStatus: 403, errorText: "HTTP 403", wantPaths: []string{"latest", "checksum", "api"}},
		{name: "checksum forbidden", checksumStatus: 403, errorText: "HTTP 403", wantPaths: []string{"latest", "checksum"}},
		{name: "untrusted tag redirect", target: "https://github.com/Fermin214/Other/releases/tag/v0.7.0", errorText: "不受信任", wantPaths: []string{"latest"}},
	} {
		t.Run(test.name, func(t *testing.T) {
			var paths []string
			redirect := func(location string) *http.Response {
				return &http.Response{StatusCode: 302, Header: http.Header{"Location": {location}}, Body: http.NoBody}
			}
			respond := func(status int, body string) *http.Response {
				return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body))}
			}
			archive := releaseBase + "/download/" + tag + "/" + name
			client := &http.Client{Transport: updateTransport(func(r *http.Request) (*http.Response, error) {
				switch r.URL.String() {
				case ReleasePage:
					paths = append(paths, "latest")
					if test.target != "" {
						return redirect(test.target), nil
					}
					return redirect(releaseBase + "/tag/" + tag), nil
				case archive + ".sha256":
					paths = append(paths, "checksum")
					if test.checksumStatus != 0 {
						return respond(test.checksumStatus, ""), nil
					}
					return redirect(cdn), nil
				case cdn:
					paths = append(paths, "cdn")
					if test.body != "" {
						return respond(200, test.body), nil
					}
					return respond(200, digest+"  "+name+"\n"), nil
				case releaseAPI + "/tags/" + tag:
					paths = append(paths, "api")
					if test.apiStatus != 0 {
						return respond(test.apiStatus, ""), nil
					}
					return respond(200, fmt.Sprintf(`{"tag_name":%q,"assets":[{"name":%q,"browser_download_url":%q,"digest":%q,"size":100}]}`, tag, name, archive, "sha256:"+digest)), nil
				}
				return nil, fmt.Errorf("unexpected request: %s", r.URL)
			})}
			current := test.current
			if current == "" {
				current = "0.6.2"
			}
			release, err := CheckLatestRelease(t.Context(), client, "", current)
			if !slices.Equal(paths, test.wantPaths) {
				t.Fatalf("requests = %v, want %v", paths, test.wantPaths)
			}
			if test.errorText != "" {
				if err == nil || !strings.Contains(err.Error(), test.errorText) || release != nil {
					t.Fatalf("release = %+v, error = %v", release, err)
				}
				return
			}
			if test.current != "" {
				if err != nil || release != nil {
					t.Fatalf("release = %+v, error = %v", release, err)
				}
				return
			}
			if err != nil || release == nil || release.archiveURL != archive || release.digest != digest ||
				(release.size > 0) != (test.checksumStatus == 404) {
				t.Fatalf("release = %+v, error = %v", release, err)
			}
		})
	}
}

type updateTransport func(*http.Request) (*http.Response, error)

func (f updateTransport) RoundTrip(request *http.Request) (*http.Response, error) { return f(request) }

func updateZip(t *testing.T, names []string, contents map[string]string) []byte {
	t.Helper()
	var body bytes.Buffer
	writer := zip.NewWriter(&body)
	for _, name := range names {
		entry, err := writer.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		content, supplied := contents[name]
		if !supplied {
			switch name {
			case "THIRD-PARTY-NOTICES.txt":
				content = "github.com/wailsapp/wails/v3 v3.1.0\ngithub.com/wailsapp/go-webview2\n@codemirror/view"
			case desktopExecutable, "moerise-cli.exe":
				content = "MZ" + name
			default:
				content = name
			}
		}
		if _, err := io.WriteString(entry, content); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	return body.Bytes()
}

func TestDownloadAndStage(t *testing.T) {
	for _, test := range []struct {
		name, redirect                      string
		changeName                          string
		contents                            map[string]string
		badDigest, canceled, failed         bool
		checksumOnly, sendLength, badLength bool
	}{
		{name: "official redirect with updated notices", redirect: "https://release-assets.githubusercontent.com/file",
			contents: map[string]string{"THIRD-PARTY-NOTICES.txt": "github.com/wailsapp/wails/v3 v3.2.0\ngithub.com/wailsapp/go-webview2\n@codemirror/view"}},
		{name: "redirect blocked", redirect: "https://github.com.invalid/file", failed: true},
		{name: "digest mismatch", badDigest: true, checksumOnly: true, failed: true},
		{name: "checksum with known length", checksumOnly: true, sendLength: true},
		{name: "checksum with unknown length", checksumOnly: true},
		{name: "checksum with wrong length", checksumOnly: true, sendLength: true, badLength: true, failed: true},
		{name: "path traversal", changeName: "../Moerise.exe", failed: true},
		{name: "case duplicate", changeName: "license", failed: true},
		{name: "empty entry", contents: map[string]string{"LICENSE": ""}, failed: true},
		{name: "wrong executable header", contents: map[string]string{desktopExecutable: "NOT-MZ"}, failed: true},
		{name: "identical binaries", contents: map[string]string{desktopExecutable: "MZmoerise-cli.exe"}, failed: true},
		{name: "canceled", canceled: true, failed: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			names := slices.Clone(updateFiles[:])
			if test.changeName != "" {
				names[len(names)-1] = test.changeName
			}
			body := updateZip(t, names, test.contents)
			release := &UpdateRelease{Version: "0.6.3", archiveURL: "https://github.com/file", size: int64(len(body)), digest: fmt.Sprintf("%x", sha256.Sum256(body))}
			if test.checksumOnly {
				release.size = 0
			}
			if test.badDigest {
				release.digest = strings.Repeat("0", 64)
			}
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			client := &http.Client{Transport: updateTransport(func(r *http.Request) (*http.Response, error) {
				if test.canceled {
					cancel()
					return nil, r.Context().Err()
				}
				if test.redirect != "" && r.URL.Host == "github.com" {
					return &http.Response{StatusCode: 302, Header: http.Header{"Location": {test.redirect}}, Body: http.NoBody}, nil
				}
				if !allowedUpdateURL(r.URL) {
					t.Fatal("followed an untrusted redirect")
				}
				length := int64(-1)
				if test.sendLength {
					length = int64(len(body))
					if test.badLength {
						length++
					}
				}
				return &http.Response{StatusCode: 200, ContentLength: length, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
			})}
			updates := t.TempDir()
			staging, err := DownloadAndStage(ctx, client, updates, release, nil)
			if (err != nil) != test.failed {
				t.Fatalf("stage = %q, error = %v", staging, err)
			}
			entries, err := os.ReadDir(updates)
			if err != nil {
				t.Fatal(err)
			}
			if test.failed {
				if len(entries) != 0 {
					t.Fatalf("failed download left artifacts: %v", entries)
				}
			} else if len(entries) != 1 || ValidateStagedUpdate(staging) != nil {
				t.Fatalf("successful download did not leave one valid staging directory: %v", entries)
			}
		})
	}
}

func TestApplyStagedUpdateAndRollback(t *testing.T) {
	target, staging := t.TempDir(), t.TempDir()
	write := func(dir, name, text string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
	}
	read := func(name string) string {
		t.Helper()
		body, err := os.ReadFile(filepath.Join(target, name))
		if err != nil {
			t.Fatal(err)
		}
		return string(body)
	}
	for _, name := range updateFiles {
		write(target, name, "MZold")
		write(staging, name, "MZnew")
	}
	write(target, "user.txt", "keep")
	if err := CheckInstallDirWritable(target); err != nil {
		t.Fatal(err)
	}
	if err := CheckInstallDirWritable(filepath.Join(target, "missing")); err == nil {
		t.Fatal("missing directory passed preflight")
	}
	if err := os.Remove(filepath.Join(target, "LICENSE")); err != nil {
		t.Fatal(err)
	}
	var installed []string
	fault := errors.New("cannot replace desktop executable")
	err := applyStagedUpdate(target, staging, func(source, destination string) error {
		if strings.HasSuffix(source, ".moerise-new") {
			installed = append(installed, filepath.Base(destination))
			if filepath.Base(destination) == desktopExecutable {
				return fault
			}
		}
		return os.Rename(source, destination)
	})
	if !errors.Is(err, fault) || !slices.Equal(installed, updateFiles[:]) {
		t.Fatalf("replacement order %v, error %v", installed, err)
	}
	for _, name := range updateFiles {
		if name == "LICENSE" {
			if _, err := os.Stat(filepath.Join(target, name)); !os.IsNotExist(err) {
				t.Fatalf("rollback left a new license: %v", err)
			}
		} else if read(name) != "MZold" {
			t.Fatalf("rollback failed for %s", name)
		}
	}
	if err := ApplyStagedUpdate(target, staging); err != nil {
		t.Fatal(err)
	}
	for _, name := range updateFiles {
		if read(name) != "MZnew" {
			t.Fatalf("replacement failed for %s", name)
		}
	}
	if read("user.txt") != "keep" {
		t.Fatal("modified a file outside the package")
	}
	entries, err := os.ReadDir(target)
	if err != nil || len(entries) != len(updateFiles)+1 {
		t.Fatalf("update left temporary files: %v %v", entries, err)
	}
}

func TestCleanupUpdateArtifactsRequiresReadableExecutable(t *testing.T) {
	install, updates := t.TempDir(), t.TempDir()
	staging := filepath.Join(updates, "staging-0.6.3")
	if err := os.Mkdir(staging, 0700); err != nil {
		t.Fatal(err)
	}
	old := filepath.Join(install, desktopExecutable+".moerise-old")
	part := filepath.Join(updates, "download-0.6.3.zip.part")
	kept := filepath.Join(install, "personal.moerise-new")
	for _, file := range []string{old, part, kept} {
		if err := os.WriteFile(file, []byte("MZ"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	CleanupUpdateArtifacts(install, updates)
	for _, file := range []string{staging, old, part} {
		if _, err := os.Stat(file); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(install, desktopExecutable), []byte("MZ"), 0600); err != nil {
		t.Fatal(err)
	}
	CleanupUpdateArtifacts(install, updates)
	for _, file := range []string{staging, old, part} {
		if _, err := os.Stat(file); !os.IsNotExist(err) {
			t.Fatalf("update residue: %s %v", file, err)
		}
	}
	if _, err := os.Stat(kept); err != nil {
		t.Fatal(err)
	}
}
