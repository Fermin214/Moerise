package moerise

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

type firstChunkWriter struct {
	http.ResponseWriter
	release <-chan struct{}
	sent    bool
}

func (w *firstChunkWriter) Unwrap() http.ResponseWriter {
	return w.ResponseWriter
}

func (w *firstChunkWriter) Write(data []byte) (int, error) {
	size, err := w.ResponseWriter.Write(data)
	if !w.sent && err == nil {
		w.sent = true
		if err := http.NewResponseController(w.ResponseWriter).Flush(); err != nil {
			return size, err
		}
		<-w.release
	}
	return size, err
}

func TestNativeAttachmentDownloadAllowsNoteWritesAndPurge(t *testing.T) {
	settings := nativeTestSettings(t)
	app := openTestApp(t, settings)
	ctx := t.Context()
	setup := accountSetup{Username: "owner", Password: "download-test-password"}
	if err := app.Store.claimLocalAccount(ctx, setup); err != nil {
		t.Fatal(err)
	}
	rawID, identity, err := app.localSessions.Login(ctx, setup.Username, setup.Password)
	if err != nil {
		t.Fatal(err)
	}
	content := bytes.Repeat([]byte("attachment "), 32768)
	note, _, err := app.Records.Create(ctx, "download-note", CreateNote{Content: "download", Attachments: []CreateAttachment{
		{Filename: "download.txt", Type: "text/plain", Content: content},
	}})
	if err != nil {
		t.Fatal(err)
	}
	other, _, err := app.Records.Create(ctx, "other-note", CreateNote{Content: "other"})
	if err != nil {
		t.Fatal(err)
	}
	endpoint := importedAttachmentLink(note.Name, note.AttachmentReceipts[0].Name)
	api := NewClientAPI(app)
	release := make(chan struct{})
	unblock := sync.OnceFunc(func() { close(release) })
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == endpoint {
			w = &firstChunkWriter{ResponseWriter: w, release: release}
		}
		api.ServeHTTP(w, r)
	}))
	t.Cleanup(server.Close)
	t.Cleanup(unblock)
	client := server.Client()
	client.Timeout = 10 * time.Second
	request := func(method, path, key string, body []byte) *http.Response {
		t.Helper()
		req, err := http.NewRequestWithContext(ctx, method, server.URL+path, bytes.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		req.AddCookie(&http.Cookie{Name: api.cookieName(), Value: rawID})
		req.Header.Set("Origin", settings.Web.PublicOrigin)
		req.Header.Set("X-CSRF-Token", identity.CSRFToken)
		req.Header.Set("Content-Type", "application/json")
		if key != "" {
			req.Header.Set("Idempotency-Key", key)
		}
		response, err := client.Do(req)
		if err != nil {
			t.Fatalf("%s %s: %v", method, path, err)
		}
		return response
	}
	download := request(http.MethodGet, endpoint, "", nil)
	defer download.Body.Close()
	first := make([]byte, 64)
	if _, err := io.ReadFull(download.Body, first); download.StatusCode != http.StatusOK || err != nil {
		t.Fatalf("first download chunk: HTTP %d, %v", download.StatusCode, err)
	}
	assertResponse := func(response *http.Response, want int) {
		t.Helper()
		defer response.Body.Close()
		if response.StatusCode != want {
			body, _ := io.ReadAll(response.Body)
			t.Fatalf("%s %s: HTTP %d, want %d: %s", response.Request.Method, response.Request.URL.Path, response.StatusCode, want, body)
		}
	}
	files := []CreateAttachment{{Filename: "other.txt", Type: "text/plain", Content: []byte("other attachment")}}
	assertResponse(request(http.MethodPatch, "/api/app/v1/notes/"+strings.TrimPrefix(other.Name, "memos/"), "add-file",
		canonicalJSON(UpdateNote{SourceHash: other.SourceHash, Attachments: &files})), http.StatusOK)
	noteID := strings.TrimPrefix(note.Name, "memos/")
	assertResponse(request(http.MethodDelete, "/api/app/v1/notes/"+noteID, "",
		canonicalJSON(map[string]string{"source_hash": note.SourceHash})), http.StatusNoContent)
	assertResponse(request(http.MethodDelete, "/api/app/v1/trash/"+noteID, "", nil), http.StatusNoContent)
	if _, err := os.Lstat(filepath.Join(app.Store.attachmentDirectory(), hashBytes(content))); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("purging the note left its attachment path: %v", err)
	}
	unblock()
	rest, err := io.ReadAll(download.Body)
	if err != nil || !bytes.Equal(append(first, rest...), content) {
		t.Fatalf("open download was interrupted by purge: %d bytes, %v", len(first)+len(rest), err)
	}
}

func TestNativeRevocationInterruptsDownloads(t *testing.T) {
	for _, requestType := range []string{"attachment", "zip"} {
		t.Run(requestType, func(t *testing.T) {
			settings := nativeTestSettings(t)
			app, err := OpenApp(settings)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(app.Close)
			setup := accountSetup{Username: "owner", Password: "original-secret"}
			if err := app.Store.claimLocalAccount(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			rawID, identity, err := app.localSessions.Login(t.Context(), setup.Username, setup.Password)
			if err != nil {
				t.Fatal(err)
			}
			content := bytes.Repeat([]byte("private "), 32768)
			files := []CreateAttachment{{Filename: "private.txt", Type: "text/plain", Content: content}}
			note, _, err := app.Records.Create(t.Context(), "private-file", CreateNote{Content: "private", Attachments: files})
			if err != nil {
				t.Fatal(err)
			}
			endpoint := "/api/app/v1/export"
			if requestType == "attachment" {
				endpoint = importedAttachmentLink(note.Name, note.AttachmentReceipts[0].Name)
			}
			api := NewClientAPI(app)
			cookie := &http.Cookie{Name: api.cookieName(), Value: rawID}
			release := make(chan struct{})
			unblock := sync.OnceFunc(func() { close(release) })
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == endpoint {
					w = &firstChunkWriter{ResponseWriter: w, release: release}
				}
				api.ServeHTTP(w, r)
			}))
			t.Cleanup(server.Close)
			t.Cleanup(unblock)
			client := server.Client()
			client.Timeout = 5 * time.Second
			download, err := http.NewRequestWithContext(t.Context(), http.MethodGet, server.URL+endpoint, nil)
			if err != nil {
				t.Fatal(err)
			}
			download.AddCookie(cookie)
			response, err := client.Do(download)
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			first := make([]byte, 64)
			if _, err := io.ReadFull(response.Body, first); response.StatusCode != 200 || err != nil {
				t.Fatalf("failed to read the first chunk: %d %v", response.StatusCode, err)
			}
			payload := changePasswordRequest{Current: setup.Password, Next: "changed-secret"}
			data, err := json.Marshal(payload)
			if err != nil {
				t.Fatal(err)
			}
			changed := clientCall(api, http.MethodPost, "/api/app/v1/account/password", string(data), cookie, settings.Web.PublicOrigin, identity.CSRFToken)
			if changed.Code != 204 {
				t.Fatalf("password change failed: %d %s", changed.Code, changed.Body)
			}
			unblock()
			rest, err := io.ReadAll(response.Body)
			if !errors.Is(err, io.ErrUnexpectedEOF) || len(first)+len(rest) > 32<<10 {
				t.Fatalf("revoked download received %d more bytes: %v", len(rest), err)
			}
		})
	}
}

func TestNativeImportPreviewExpires(t *testing.T) {
	settings := nativeTestSettings(t)
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	root := app.Store.transferDirectory()
	now := time.Now()
	for name, expires := range map[string]time.Time{
		"import-expired": now.Add(-time.Second), "import-live": now.Add(time.Hour),
		"import-active-processing": now.Add(-time.Second), "import-uploading": {},
	} {
		dir := filepath.Join(root, name)
		if err := os.Mkdir(dir, 0700); err != nil {
			t.Fatal(err)
		}
		if expires.IsZero() {
			continue
		}
		record, err := json.Marshal(previewRecord{Session: "preview-owner", Format: "markdown-zip", Expires: expires})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "preview.json"), record, 0600); err != nil {
			t.Fatal(err)
		}
	}
	request := httptest.NewRequest(http.MethodPost, "/api/app/v1/import/commit", strings.NewReader(`{"preview_id":"import-expired"}`))
	request.Header.Set("Content-Type", "application/json")
	_, _, err = NewClientAPI(app).finishImport(httptest.NewRecorder(), request, &SessionIdentity{sessionHash: "preview-owner"})
	if errorCode(err) != "NOT_FOUND" {
		t.Fatalf("expired preview can be committed: %v", err)
	}
	if err := app.Store.cleanupImportPreviews(now); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(root, "import-expired")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expired package still exists: %v", err)
	}
	for _, name := range []string{"import-live", "import-active-processing", "import-uploading"} {
		if _, err := os.Stat(filepath.Join(root, name)); err != nil {
			t.Fatalf("cleanup deleted %s: %v", name, err)
		}
	}
}

func TestNativeTrashCleanupDuringSettingsUpdates(t *testing.T) {
	app, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	done := make(chan error, 1)
	var workers sync.WaitGroup
	workers.Go(func() {
		for range 20 {
			if err := app.Store.cleanupTrash(t.Context()); err != nil {
				done <- err
				return
			}
		}
		done <- nil
	})
	t.Cleanup(workers.Wait)
	version := app.Store.settingsView().Version
	for index := range 20 {
		update := SettingsUpdate{Version: version, Settings: map[string]json.RawMessage{
			"timezone": json.RawMessage(strconv.Quote([]string{"Asia/Shanghai", "UTC"}[index%2])),
		}}
		view, err := app.UpdateSettings(t.Context(), update)
		if err != nil {
			t.Fatal(err)
		}
		version = view.Version
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
