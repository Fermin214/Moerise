package moerise

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func attachmentTestSession(t *testing.T, api *ClientAPI, origin string) (*http.Cookie, string) {
	t.Helper()
	login := clientCall(api, "POST", "/api/app/v1/session", `{"username":"owner","password":"correct"}`, nil, origin, "")
	var session SessionIdentity
	if login.Code != 200 || json.Unmarshal(login.Body.Bytes(), &session) != nil || session.CSRFToken == "" {
		t.Fatal(login.Code, login.Body)
	}
	return login.Result().Cookies()[0], session.CSRFToken
}

func uploadTestRequest(t *testing.T, filename, content string) *http.Request {
	t.Helper()
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	part, err := writer.CreateFormFile("file", filename)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(part, content); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(http.MethodPost, "https://notes.example.com/api/app/v1/attachments", &body)
	request.Header.Set("Content-Type", writer.FormDataContentType())
	return request
}

func TestClientStreamingAttachmentLifecycle(t *testing.T) {
	api, settings := clientFixture(t)
	store := api.app.Store
	uploadSchema := clientSchema(t, "UploadedAttachment")
	errorSchema := clientSchema(t, "ErrorResponse")
	cookie, csrf := attachmentTestSession(t, api, settings.Web.PublicOrigin)
	for _, guard := range []string{"cookie", "origin", "csrf"} {
		req := uploadTestRequest(t, "private.txt", "private")
		if guard != "cookie" {
			req.AddCookie(cookie)
		}
		if guard != "origin" {
			req.Header.Set("Origin", settings.Web.PublicOrigin)
		}
		if guard != "csrf" {
			req.Header.Set("X-CSRF-Token", csrf)
		}
		response := httptest.NewRecorder()
		api.ServeHTTP(response, req)
		if response.Code != 401 && response.Code != 403 {
			t.Fatalf("missing %s: %d", guard, response.Code)
		}
		if _, err := os.Stat(store.uploadDirectory()); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("unauthorized upload touched disk: %v", err)
		}
	}
	upload := func(filename, content string) UploadedAttachment {
		t.Helper()
		req := uploadTestRequest(t, filename, content)
		req.AddCookie(cookie)
		req.Header.Set("Origin", settings.Web.PublicOrigin)
		req.Header.Set("X-CSRF-Token", csrf)
		response := httptest.NewRecorder()
		api.ServeHTTP(response, req)
		var result UploadedAttachment
		if response.Code != 201 || json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Token == "" {
			t.Fatalf("upload: %d %s", response.Code, response.Body.String())
		}
		validateAPISchema(t, uploadSchema, response.Body.Bytes())
		if result.Size != int64(len(content)) || result.SHA256 != hashBytes([]byte(content)) || result.Filename != filename {
			t.Fatal(result)
		}
		return result
	}
	write := func(method, path, key string, input any, status int) []byte {
		t.Helper()
		req := httptest.NewRequest(method, "https://notes.example.com/api/app/v1"+path, bytes.NewReader(canonicalJSON(input)))
		req.AddCookie(cookie)
		req.Header.Set("Origin", settings.Web.PublicOrigin)
		req.Header.Set("X-CSRF-Token", csrf)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Idempotency-Key", key)
		response := httptest.NewRecorder()
		api.ServeHTTP(response, req)
		if response.Code != status {
			t.Fatalf("%s %s: status=%d %s", method, path, response.Code, response.Body.String())
		}
		return response.Body.Bytes()
	}
	rejected := uploadTestRequest(t, "over.txt", "12345")
	rejected.AddCookie(cookie)
	rejected.Header.Set("Origin", settings.Web.PublicOrigin)
	rejected.Header.Set("X-CSRF-Token", csrf)
	store.Settings.AttachmentQuota = 4
	response := httptest.NewRecorder()
	api.ServeHTTP(response, rejected)
	if response.Code != 413 || !strings.Contains(response.Body.String(), "ATTACHMENT_QUOTA") {
		t.Fatal(response.Code, response.Body.String())
	}
	entries, err := os.ReadDir(store.uploadDirectory())
	if err != nil || len(entries) != 0 {
		t.Fatal(entries, err)
	}
	store.Settings.AttachmentQuota = 0
	refs := make([]UploadedAttachmentRef, 0, 11)
	large := strings.Repeat("ab", 6<<20)
	original := upload("原件.bin", large)
	refs = append(refs, original.UploadedAttachmentRef)
	for i := 1; i <= 10; i++ {
		refs = append(refs, upload(fmt.Sprintf("%d.txt", i), fmt.Sprint(i)).UploadedAttachmentRef)
	}
	input := CreateNote{UploadedAttachments: refs}
	var created Note
	if err := json.Unmarshal(write("POST", "/notes", "stream", input, 201), &created); err != nil {
		t.Fatal(err)
	}
	if len(created.Attachments) != 11 || len(created.AttachmentReceipts) != 11 || created.AttachmentReceipts[0].ContentSHA256 != original.SHA256 {
		t.Fatal("missing upload receipts")
	}
	var replay Note
	if err := json.Unmarshal(write("POST", "/notes", "stream", input, 200), &replay); err != nil || replay.Name != created.Name || len(replay.AttachmentReceipts) != len(created.AttachmentReceipts) || replay.AttachmentReceipts[0] != created.AttachmentReceipts[0] {
		t.Fatal("create replay changed receipt", err)
	}
	refs[0] = upload("different.bin", "different").UploadedAttachmentRef
	if out := write("POST", "/notes", "stream", input, 409); !bytes.Contains(out, []byte("IDEMPOTENCY_CONFLICT")) {
		t.Fatal(string(out))
	}
	again := upload("原件.bin", large)
	resource := "/notes/" + strings.TrimPrefix(created.Name, "memos/")
	write("DELETE", resource, "", map[string]string{"source_hash": created.SourceHash}, 204)
	write("DELETE", "/trash/"+strings.TrimPrefix(created.Name, "memos/"), "", nil, 204)
	copyInput := CreateNote{UploadedAttachments: []UploadedAttachmentRef{again.UploadedAttachmentRef}}
	var copied Note
	if err := json.Unmarshal(write("POST", "/notes", "after-delete", copyInput, 201), &copied); err != nil || len(copied.Attachments) != 1 {
		t.Fatal(err, copied.Name)
	}
	replacement := upload("replacement.txt", "replacement")
	update := UpdateNote{SourceHash: copied.SourceHash, RemoveAttachments: []string{copied.AttachmentReceipts[0].Name}, UploadedAttachments: []UploadedAttachmentRef{replacement.UploadedAttachmentRef}}
	resource = "/notes/" + strings.TrimPrefix(copied.Name, "memos/")
	patched := write("PATCH", resource, "replace-last", update, 200)
	if !bytes.Equal(patched, write("PATCH", resource, "replace-last", update, 200)) {
		t.Fatal("edit replay changed receipt")
	}
	var edited Note
	if err := json.Unmarshal(patched, &edited); err != nil || len(edited.Attachments) != 1 || edited.AttachmentReceipts[0].ContentSHA256 != replacement.SHA256 {
		t.Fatal("failed to replace last attachment", err)
	}
	sharedFirst := upload("first-copy.txt", "shared bytes")
	sharedSecond := upload("second-copy.txt", "shared bytes")
	write("POST", "/notes", "first-copy", CreateNote{UploadedAttachments: []UploadedAttachmentRef{sharedFirst.UploadedAttachmentRef}}, 201)
	if _, err := os.Stat(filepath.Join(store.uploadDirectory(), sharedFirst.SHA256)); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("the first commit did not remove shared staging", err)
	}
	var second Note
	if err := json.Unmarshal(write("POST", "/notes", "second-copy", CreateNote{UploadedAttachments: []UploadedAttachmentRef{sharedSecond.UploadedAttachmentRef}}, 201), &second); err != nil ||
		len(second.Attachments) != 1 || second.Attachments[0]["filename"] != sharedSecond.Filename {
		t.Fatal("the second commit did not reuse the blob with its own filename", err)
	}
	expiring := upload("expired.txt", "expires")
	expiredPath := filepath.Join(store.uploadDirectory(), expiring.SHA256)
	old := time.Now().Add(-25 * time.Hour)
	if err := os.Chtimes(expiredPath, old, old); err != nil {
		t.Fatal(err)
	}
	upload("expired.txt", "expires")
	if info, err := os.Stat(expiredPath); err != nil || !info.ModTime().After(old) {
		t.Fatal("upload did not refresh mtime", err)
	}
	if err := os.Chtimes(expiredPath, old, old); err != nil {
		t.Fatal(err)
	}
	if err := store.cleanupTrash(t.Context()); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(expiredPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("hourly cleanup left orphan", err)
	}
	in := CreateNote{UploadedAttachments: []UploadedAttachmentRef{sharedSecond.UploadedAttachmentRef, expiring.UploadedAttachmentRef}}
	expiredReply := write("POST", "/notes", "expired", in, 409)
	if !bytes.Contains(expiredReply, []byte(`"positions":[1]`)) || !bytes.Contains(expiredReply, []byte("ATTACHMENT_UPLOAD_EXPIRED")) {
		t.Fatal(string(expiredReply))
	}
	validateAPISchema(t, errorSchema, expiredReply)
	in.UploadedAttachments[1] = upload("expired.txt", "expires").UploadedAttachmentRef
	write("POST", "/notes", "expired", in, 201)
	write("POST", "/notes", "mutually-exclusive", map[string]any{"content": "text", "attachments": []any{}, "uploaded_attachments": in.UploadedAttachments}, 422)
	in.UploadedAttachments[0].Token += "broken"
	write("POST", "/notes", "tampered-token", in, 422)
	write("POST", "/notes", "too-long", CreateNote{Content: strings.Repeat("a", maxNoteWriteJSON)}, 413)
	content := strings.Repeat("中文正文", 46_000)
	var textNote Note
	if err := json.Unmarshal(write("POST", "/notes", "long", CreateNote{Content: content}, 201), &textNote); err != nil {
		t.Fatal(err)
	}
	textPath := "/notes/" + strings.TrimPrefix(textNote.Name, "memos/")
	write("PATCH", textPath, "long-edit", UpdateNote{SourceHash: textNote.SourceHash, Content: new(content + "编辑")}, 200)
	fetched := clientCall(api, "GET", "/api/app/v1"+textPath, "", cookie, "", "")
	if err := json.Unmarshal(fetched.Body.Bytes(), &textNote); err != nil || textNote.Content != content+"编辑" {
		t.Fatal("long content did not round-trip", err)
	}
}

func TestClientStreamingAttachmentFilename(t *testing.T) {
	api, settings := clientFixture(t)
	cookie, csrf := attachmentTestSession(t, api, settings.Web.PublicOrigin)
	for _, test := range []struct {
		name, encoded string
		status        int
	}{
		{`原图"+100%.txt`, "%E5%8E%9F%E5%9B%BE%22%2B100%25.txt", 201},
		{"原图%22+100%.txt", "%E5%8E%9F%E5%9B%BE%2522%2B100%25.txt", 201},
		{"malformed", "%2", 422},
		{"invalid-utf8", "%FF", 422},
		{"path", "..%2Ffile.txt", 422},
	} {
		t.Run(test.name, func(t *testing.T) {
			const multipartName = "原图%22+100%.txt"
			request := uploadTestRequest(t, multipartName, "attachment bytes")
			request.AddCookie(cookie)
			request.Header.Set("Origin", settings.Web.PublicOrigin)
			request.Header.Set("X-CSRF-Token", csrf)
			request.Header.Set(attachmentFilenameHeader, test.encoded)
			response := httptest.NewRecorder()
			api.ServeHTTP(response, request)
			if response.Code != test.status {
				t.Fatal(response.Code, response.Body.String())
			}
			if test.status != 201 {
				return
			}
			var uploaded UploadedAttachment
			if err := json.Unmarshal(response.Body.Bytes(), &uploaded); err != nil || uploaded.Filename != test.name {
				t.Fatalf("upload filename: %q, %v", uploaded.Filename, err)
			}
			note, _, err := api.app.Records.Create(t.Context(), "filename-"+hashBytes([]byte(test.name))[:16],
				CreateNote{UploadedAttachments: []UploadedAttachmentRef{uploaded.UploadedAttachmentRef}})
			if err != nil || len(note.Attachments) != 1 || note.Attachments[0]["filename"] != test.name {
				t.Fatalf("stored filename: %v, %v", note.Attachments, err)
			}
			path := "/api/app/v1/notes/" + strings.TrimPrefix(note.Name, "memos/") + "/" + note.Attachments[0]["name"].(string) + "/content"
			download := clientCall(api, "GET", path, "", cookie, "", "")
			_, params, err := mime.ParseMediaType(download.Header().Get("Content-Disposition"))
			if download.Code != 200 || err != nil || params["filename"] != test.name || download.Body.String() != "attachment bytes" {
				t.Fatalf("download: status=%d filename=%q err=%v", download.Code, params["filename"], err)
			}
		})
	}
}

func TestStreamingUploadClearsReadDeadline(t *testing.T) {
	api, settings := clientFixture(t)
	cookie, csrf := attachmentTestSession(t, api, settings.Web.PublicOrigin)
	entered := make(chan struct{})
	app := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(entered)
		api.ServeHTTP(w, r)
	}))
	app.Config.ReadTimeout = 300 * time.Millisecond
	app.StartTLS()
	t.Cleanup(app.Close)
	reader, writer := io.Pipe()
	t.Cleanup(func() { _ = writer.Close() })
	multi := multipart.NewWriter(writer)
	req, err := http.NewRequestWithContext(t.Context(), "POST", app.URL+"/api/app/v1/attachments", reader)
	if err != nil {
		t.Fatal(err)
	}
	req.Host = "notes.example.com"
	req.AddCookie(cookie)
	req.Header.Set("Origin", settings.Web.PublicOrigin)
	req.Header.Set("X-CSRF-Token", csrf)
	req.Header.Set("Content-Type", multi.FormDataContentType())
	reqCtx, cancel := context.WithTimeout(req.Context(), 5*time.Second)
	t.Cleanup(cancel)
	done := make(chan error, 1)
	go func() {
		response, err := app.Client().Do(req.WithContext(reqCtx))
		if err == nil {
			defer response.Body.Close()
			if response.StatusCode != 201 {
				data, _ := io.ReadAll(response.Body)
				err = fmt.Errorf("status %d: %s", response.StatusCode, data)
			}
		}
		done <- err
	}()
	select {
	case <-entered:
	case <-reqCtx.Done():
		t.Fatal(reqCtx.Err())
	}
	time.Sleep(450 * time.Millisecond)
	part, err := multi.CreateFormFile("file", "slow.txt")
	if err == nil {
		_, err = io.WriteString(part, "slow file")
	}
	if err := errors.Join(err, multi.Close(), writer.Close()); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestLargeZipAttachmentRoundTripAndConfiguredLimits(t *testing.T) {
	source := openTestApp(t, nativeTestSettings(t))
	ctx := t.Context()
	const size = 65 << 20
	payload := io.LimitReader(repeatedByte('x'), size)
	upload, err := source.Store.stageAttachment(ctx, "large.bin", "application/octet-stream", payload, nil)
	if err != nil {
		t.Fatal(err)
	}
	if upload.Size != size {
		t.Fatal(upload.Size)
	}
	if _, _, err := source.Records.Create(ctx, "large-zip", CreateNote{UploadedAttachments: []UploadedAttachmentRef{upload.UploadedAttachmentRef}}); err != nil {
		t.Fatal(err)
	}
	file, err := os.Create(filepath.Join(t.TempDir(), "large.zip"))
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(source.Store.exportZip(ctx, file), file.Close()); err != nil {
		t.Fatal(err)
	}
	if _, closeArchive, err := openImportPackage(file.Name(), "auto", 64<<20); err == nil {
		closeArchive()
		t.Fatal("configured expansion limit ignored")
	}
	pkg, closeArchive, err := openImportPackage(file.Name(), "auto", 0)
	if err != nil {
		t.Fatal(err)
	}
	defer closeArchive()
	destination := openTestApp(t, nativeTestSettings(t))
	if preview, _, err := destination.Store.scanImport(ctx, pkg, nil, false); err != nil || preview.Notes != 1 {
		t.Fatal(preview, err)
	}
	if result, err := destination.Store.commitImport(ctx, pkg, false); err != nil || result.Created != 1 {
		t.Fatal(result, err)
	}
	raw, err := os.Open(filepath.Join(destination.Store.attachmentDirectory(), upload.SHA256))
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	digest := sha256.New()
	if n, err := io.Copy(digest, raw); err != nil || n != size || hex.EncodeToString(digest.Sum(nil)) != upload.SHA256 {
		t.Fatal("incorrect imported bytes", n, err)
	}
	api, settings := clientFixture(t)
	api.app.Store.Settings.MaxImportBytes = 8
	cookie, csrf := attachmentTestSession(t, api, settings.Web.PublicOrigin)
	request := httptest.NewRequest("POST", settings.Web.PublicOrigin+"/api/app/v1/import/preview", strings.NewReader("too many bytes"))
	request.AddCookie(cookie)
	request.Header.Set("Origin", settings.Web.PublicOrigin)
	request.Header.Set("X-CSRF-Token", csrf)
	request.Header.Set("Content-Type", "application/octet-stream")
	result := httptest.NewRecorder()
	api.ServeHTTP(result, request)
	if result.Code != 413 || !strings.Contains(result.Body.String(), "IMPORT_TOO_LARGE") {
		t.Fatal(result.Code, result.Body.String())
	}
}

type repeatedByte byte

func (r repeatedByte) Read(p []byte) (int, error) {
	for i := range p {
		p[i] = byte(r)
	}
	return len(p), nil
}
