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
			if requestType == "zip" {
				staged, err := filepath.Glob(filepath.Join(app.Store.transferDirectory(), "export-*", "*.zip"))
				if err != nil || len(staged) != 0 {
					t.Fatalf("streaming export staged a ZIP: %v %v", staged, err)
				}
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
