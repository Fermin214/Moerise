package moerise

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"
)

func nativeTestSettings(t *testing.T) Settings {
	t.Helper()
	settings := DefaultSettings()
	settings.StateDir, settings.IndexDir = t.TempDir(), t.TempDir()
	settings.CursorSecret = strings.Repeat("c", 48)
	settings.Web = WebConfig{Enabled: true, PublicOrigin: "http://localhost:3000",
		StateEncryptionKey: "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="}
	return settings
}

func TestNativeSetupAndPasswordRevocation(t *testing.T) {
	t.Setenv("MOERISE_SETUP_TOKEN", "")
	settings := nativeTestSettings(t)
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	token, err := os.ReadFile(app.Store.setupTokenPath())
	if err != nil {
		t.Fatal(err)
	}
	mode, err := os.Stat(app.Store.setupTokenPath())
	if err != nil || (runtime.GOOS != "windows" && mode.Mode().Perm() != 0600) {
		t.Fatalf("setup token permissions: %v %v", mode, err)
	}
	handler := NewClientAPI(app)
	send := func(method, path, origin string, body any, cookie *http.Cookie, csrf string) *httptest.ResponseRecorder {
		var payload bytes.Buffer
		if body != nil {
			if err := json.NewEncoder(&payload).Encode(body); err != nil {
				panic(err)
			}
		}
		req := httptest.NewRequest(method, path, &payload)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Origin", origin)
		req.Header.Set("X-CSRF-Token", csrf)
		if cookie != nil {
			req.AddCookie(cookie)
		}
		result := httptest.NewRecorder()
		handler.ServeHTTP(result, req)
		return result
	}
	origin := settings.Web.PublicOrigin
	setup := accountSetup{Username: "Local Owner", DisplayName: "笔记作者", Password: "original-secret"}
	if result := send("POST", "/api/app/v1/setup", origin, setup, nil, ""); result.Code != 403 {
		t.Fatalf("setup without token returned %d", result.Code)
	}
	setup.SetupToken = strings.TrimSpace(string(token))
	if result := send("POST", "/api/app/v1/setup", "https://another.example", setup, nil, ""); result.Code != 403 {
		t.Fatalf("cross-origin setup returned %d", result.Code)
	}
	results := make(chan int, 2)
	var workers sync.WaitGroup
	for range 2 {
		workers.Go(func() { results <- send("POST", "/api/app/v1/setup", origin, setup, nil, "").Code })
	}
	workers.Wait()
	close(results)
	counts := map[int]int{}
	for code := range results {
		counts[code]++
	}
	if counts[204] != 1 || counts[404] != 1 {
		t.Fatalf("concurrent claims returned %v", counts)
	}
	if _, err := os.Stat(app.Store.setupTokenPath()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("setup token remains: %v", err)
	}
	login := send("POST", "/api/app/v1/session", origin, ClientLogin{Username: "local owner", Password: setup.Password}, nil, "")
	if login.Code != 200 {
		t.Fatalf("login status %d: %s", login.Code, login.Body)
	}
	var identity SessionIdentity
	if err := json.NewDecoder(login.Body).Decode(&identity); err != nil || identity.User.Name != app.Store.Settings.Memos.User {
		t.Fatalf("invalid local session identity: %+v %v", identity, err)
	}
	cookie := login.Result().Cookies()[0]
	result := send("POST", "/api/app/v1/account/password", origin,
		changePasswordRequest{Current: setup.Password, Next: "changed-secret"}, cookie, identity.CSRFToken)
	if result.Code != 204 {
		t.Fatalf("change password status %d: %s", result.Code, result.Body)
	}
	if result := send("GET", "/api/app/v1/session", origin, nil, cookie, ""); result.Code != 401 {
		t.Fatalf("old session after password change returned %d", result.Code)
	}
	if _, _, err := app.localSessions.Login(t.Context(), "local owner", "changed-secret"); err != nil {
		t.Fatal(err)
	}
	app.Close()
	if err := ConfigureLocalAccount(t.Context(), settings, "", "", "cli-secret", true); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if _, _, err := reopened.localSessions.Login(t.Context(), "local owner", "cli-secret"); err != nil {
		t.Fatal(err)
	}
}

func TestStoreCloseCheckpointsStateWAL(t *testing.T) {
	settings := testSettings(t)
	root := t.TempDir()
	settings.StateDir = filepath.Join(root, "笔记 state")
	settings.IndexDir = filepath.Join(root, "笔记 index")
	store := testStore(t, settings)
	statePath := filepath.Join(settings.StateDir, "state.sqlite3")
	reader, err := openDBWithOptions(statePath, "", true, false, 1)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	var count int
	if err := reader.QueryRow("SELECT count(*) FROM notes").Scan(&count); err != nil {
		t.Fatal(err)
	}
	first := writeTestNote(t, store, rawMemo("first", "第一条笔记"))
	second := writeTestNote(t, store, rawMemo("second", "第二条笔记"))
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	copiedPath := filepath.Join(t.TempDir(), "state.sqlite3")
	if err := copyFileAtomic(statePath, copiedPath); err != nil {
		t.Fatal(err)
	}
	copied, err := openDB(copiedPath, true)
	if err != nil {
		t.Fatal(err)
	}
	defer copied.Close()
	for _, note := range []storedNote{first, second} {
		var content string
		if err := copied.QueryRow("SELECT content FROM notes WHERE name = ?", note.Name).Scan(&content); err != nil || content != note.Content {
			t.Fatalf("copied note %s: got %q, want %q (%v)", note.Name, content, note.Content, err)
		}
	}
}

func TestStoreCloseWithCheckedOutConnection(t *testing.T) {
	store := testStore(t, testSettings(t))
	conn, err := store.index.Conn(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	stopped := make(chan struct{})
	var closeErr error
	t.Cleanup(func() {
		conn.Close()
		<-stopped
	})
	go func() {
		closeErr = store.Close()
		close(stopped)
	}()
	select {
	case <-stopped:
		if closeErr != nil {
			t.Fatal(closeErr)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("store close waited for a checked-out connection")
	}
}

func TestNativeAttachmentUsesSniffedRasterType(t *testing.T) {
	app, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	for _, test := range []struct {
		name, declared, data, kind, disposition string
	}{
		{"jpeg-name-png-content", "image/jpeg", "\x89PNG\r\n\x1a\n", "image/png", "inline"},
		{"jpeg-name-avif-content", "image/jpeg", "\x00\x00\x00\x18ftypavif", "image/avif", "inline"},
		{"jpeg-name-html-content", "image/jpeg", "<html>test</html>", "application/octet-stream", "attachment"},
		{"svg-name-png-content", "image/svg+xml", "\x89PNG\r\n\x1a\n", "application/octet-stream", "attachment"},
	} {
		t.Run(test.name, func(t *testing.T) {
			note, _, err := app.Records.Create(t.Context(), test.name, CreateNote{Content: "图片",
				Attachments: []CreateAttachment{{Filename: "photo.jpg", Type: test.declared, Content: []byte(test.data)}}})
			if err != nil {
				t.Fatal(err)
			}
			recorder := httptest.NewRecorder()
			request := httptest.NewRequest("GET", "/", nil)
			if err := app.Store.serveNativeAttachment(recorder, request, note.Name, note.Attachments[0]["name"].(string)); err != nil {
				t.Fatal(err)
			}
			if recorder.Code != 200 || recorder.Body.String() != test.data || recorder.Header().Get("Content-Type") != test.kind ||
				!strings.HasPrefix(recorder.Header().Get("Content-Disposition"), test.disposition+";") {
				t.Fatalf("attachment response: %d %v %q", recorder.Code, recorder.Header(), recorder.Body.String())
			}
		})
	}
}

func TestNativeNoteTrashAndBackup(t *testing.T) {
	settings := nativeTestSettings(t)
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	ctx := t.Context()
	file := CreateAttachment{Filename: "共享.svg", Type: "image/svg+xml", Content: []byte(`<svg onload="alert(1)"/>`)}
	input := CreateNote{Content: "原始正文 #中文", Attachments: []CreateAttachment{file}}
	first, status, err := app.Records.Create(ctx, "native-first", input)
	if err != nil || status != 201 {
		t.Fatalf("create status %d: %v", status, err)
	}
	replay, status, err := app.Records.Create(ctx, "native-first", input)
	if err != nil || status != 200 || replay.Name != first.Name || len(replay.AttachmentReceipts) != 1 {
		t.Fatalf("replay status %d: %+v %v", status, replay, err)
	}
	second, _, err := app.Records.Create(ctx, "native-second", input)
	if err != nil {
		t.Fatal(err)
	}
	first, err = app.Notes.Update(ctx, first.Name, "native-archive", UpdateNote{State: "ARCHIVED", SourceHash: first.SourceHash})
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := app.Notes.Delete(ctx, first.Name, first.SourceHash); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := app.Notes.GetLocal(ctx, first.Name); errorCode(err) != "SOURCE_NOT_FOUND" {
		t.Fatalf("deleted note is readable: %v", err)
	}
	if err := app.Store.changeDeletedState(ctx, first.Name, "", true); err != nil {
		t.Fatal(err)
	}
	first, err = app.Notes.GetLocal(ctx, first.Name)
	if err != nil || first.State != "ARCHIVED" {
		t.Fatalf("restore did not preserve archived state: %+v %v", first, err)
	}
	if err := app.Notes.Delete(ctx, first.Name, first.SourceHash); err != nil {
		t.Fatal(err)
	}
	if err := app.Store.purgeTrash(ctx, first.Name, ""); err != nil {
		t.Fatal(err)
	}
	key := hashBytes(file.Content)
	if _, err := os.Stat(filepath.Join(app.Store.attachmentDirectory(), key)); err != nil {
		t.Fatal("purging one note removed a shared file")
	}
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest("GET", "/", nil)
	if err := app.Store.serveNativeAttachment(recorder, request, second.Name, second.Attachments[0]["name"].(string)); err != nil {
		t.Fatal(err)
	}
	if recorder.Code != 200 || !strings.HasPrefix(recorder.Header().Get("Content-Disposition"), "attachment") ||
		recorder.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("download headers: %v", recorder.Header())
	}
	snapshot := filepath.Join(t.TempDir(), "snapshot")
	manifest, err := app.Store.Backup(snapshot)
	if err != nil || manifest.Format != 2 || manifest.Attachments[key] != key {
		t.Fatalf("snapshot: %+v %v", manifest, err)
	}
	generation, err := app.Store.SyncGeneration()
	if err != nil {
		t.Fatal(err)
	}
	app.Close()
	if err := os.Remove(filepath.Join(snapshot, "attachments", key)); err != nil {
		t.Fatal(err)
	}
	if err := Restore(settings, snapshot, filepath.Join(t.TempDir(), "safety")); err == nil {
		t.Fatal("restore accepted a backup missing an attachment")
	}
	if err := removeDatabase(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	nextGeneration, err := reopened.Store.SyncGeneration()
	if err != nil || nextGeneration == generation {
		t.Fatalf("index rebuild failed to rotate generation: %q %v", nextGeneration, err)
	}
	if saved, err := reopened.Notes.GetLocal(ctx, second.Name); err != nil || saved.Content != input.Content {
		t.Fatalf("note after missing-index recovery: %+v %v", saved, err)
	}
	if err := reopened.Notes.Delete(ctx, second.Name, second.SourceHash); err != nil {
		t.Fatal(err)
	}
	if err := reopened.Store.purgeTrash(ctx, "", ""); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(reopened.Store.attachmentDirectory(), key)); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("unreferenced blob was not removed: %v", err)
	}
}

func TestNativeRestoreRejectsForeignBinding(t *testing.T) {
	createBackup := func(content string) (Settings, string, Manifest) {
		t.Helper()
		settings := nativeTestSettings(t)
		app, err := OpenApp(settings)
		if err != nil {
			t.Fatal(err)
		}
		defer app.Close()
		if _, _, err := app.Records.Create(t.Context(), "restore-test-note", CreateNote{Content: content}); err != nil {
			t.Fatal(err)
		}
		snapshot := filepath.Join(t.TempDir(), "backup")
		manifest, err := app.Store.Backup(snapshot)
		if err != nil {
			t.Fatal(err)
		}
		return settings, snapshot, manifest
	}
	first, firstBackup, firstManifest := createBackup("第一实例")
	second, secondBackup, secondManifest := createBackup("第二实例")
	if first.InstanceID != "" || second.InstanceID != "" || firstManifest.InstanceID == secondManifest.InstanceID {
		t.Fatal("fixture must use different automatically assigned instance IDs")
	}
	for _, attempt := range []struct {
		settings    Settings
		otherBackup string
		manifest    Manifest
	}{
		{first, secondBackup, firstManifest}, {second, firstBackup, secondManifest},
	} {
		safety := filepath.Join(t.TempDir(), "safety")
		for _, confirm := range []bool{false, true} {
			options := RestoreOptions{ConfirmUnreadableState: confirm}
			err := Restore(attempt.settings, attempt.otherBackup, safety, options)
			if err == nil || !strings.Contains(err.Error(), "another instance or author") {
				t.Fatalf("restore accepted another instance with confirmation %t: %v", confirm, err)
			}
		}
		if _, err := os.Stat(safety); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("rejected restore wrote a safety backup: %v", err)
		}
		instance, _, author, err := readStateBinding(filepath.Join(attempt.settings.StateDir, "state.sqlite3"))
		if err != nil || instance != attempt.manifest.InstanceID || author != attempt.manifest.User {
			t.Fatalf("rejected restore changed the live binding: %q %q %v", instance, author, err)
		}
	}
}

func TestNativeRestoreSafetyPathOutsideState(t *testing.T) {
	root := t.TempDir()
	state := filepath.Join(root, "State")
	for _, target := range []struct {
		name string
		path string
		want bool
	}{
		{"same directory", state, false},
		{"child", filepath.Join(state, "before-restore"), false},
		{"sibling with common prefix", filepath.Join(root, "State-backup"), true},
		{"case variant", filepath.Join(root, "state", "before-restore"), runtime.GOOS != "windows"},
	} {
		t.Run(target.name, func(t *testing.T) {
			if err := checkSafetyPath(state, target.path); (err == nil) != target.want {
				t.Fatalf("safety path %q: %v", target.path, err)
			}
		})
	}
}

func TestNativeStreamImportAndExport(t *testing.T) {
	ctx := context.Background()
	app, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	data := bytes.Repeat([]byte("abcdef"), 1<<20)
	for _, key := range []string{"import-first", "import-second", "import-third"} {
		file := CreateAttachment{Filename: key + ".txt", Type: "text/plain", Content: data}
		if _, _, err := app.Records.Create(ctx, key, CreateNote{Content: "原文保留\n", Attachments: []CreateAttachment{file}}); err != nil {
			t.Fatal(err)
		}
	}
	archive, err := os.CreateTemp(t.TempDir(), "*.zip")
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(app.Store.exportZip(ctx, archive), archive.Close()); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(archive.Name())
	if err != nil || info.Size() <= 16<<20 {
		t.Fatalf("test did not export a large ZIP: %v %v", info, err)
	}
	pkg, finish, err := openImportPackage(archive.Name(), "auto", app.Store.Settings.MaxImportBytes)
	if err != nil {
		t.Fatal(err)
	}
	defer finish()
	preview, _, err := app.Store.scanImport(ctx, pkg, nil, false)
	if err != nil || preview.Notes != 3 || preview.Skipped != 3 || len(preview.Conflicts) != 3 {
		t.Fatalf("same-origin preview: %+v %v", preview, err)
	}
	other, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	report, err := other.Store.commitImport(ctx, pkg, false)
	if err != nil || report.Created != 3 || report.Attachments != 3 {
		t.Fatalf("cross-instance import: %+v %v", report, err)
	}
	report, err = other.Store.commitImport(ctx, pkg, false)
	if err != nil || report.Skipped != 3 {
		t.Fatalf("second import duplicated notes: %+v %v", report, err)
	}
	for _, path := range []string{"../escaped.md", "/absolute.md"} {
		var buffer bytes.Buffer
		writer := zip.NewWriter(&buffer)
		entry, err := writer.Create(path)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := entry.Write([]byte("unsafe path")); err != nil {
			t.Fatal(err)
		}
		if err := writer.Close(); err != nil {
			t.Fatal(err)
		}
		filename := filepath.Join(t.TempDir(), "unsafe.zip")
		if err := os.WriteFile(filename, buffer.Bytes(), 0600); err != nil {
			t.Fatal(err)
		}
		if _, closeArchive, err := openImportPackage(filename, "auto", 1<<20); err == nil {
			closeArchive()
			t.Fatal("import accepted an unsafe ZIP path")
		}
	}
}

func TestNativeImportFormats(t *testing.T) {
	app, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	archiveFile := func(name string, entries map[string]string) string {
		t.Helper()
		filename := filepath.Join(t.TempDir(), name)
		file, err := os.Create(filename)
		if err != nil {
			t.Fatal(err)
		}
		archive := zip.NewWriter(file)
		for name, content := range entries {
			entry, err := archive.Create(name)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := entry.Write([]byte(content)); err != nil {
				t.Fatal(err)
			}
		}
		if err := errors.Join(archive.Close(), file.Close()); err != nil {
			t.Fatal(err)
		}
		return filename
	}
	flomo := filepath.Join(t.TempDir(), "flomo.html")
	if err := os.WriteFile(flomo, []byte(`<div class="memo"><div class="time">2024-04-01 10:00:00</div>
		<div class="content"><p>flomo 原文 #随记</p><ul><li>第一条</li></ul></div></div>`), 0600); err != nil {
		t.Fatal(err)
	}
	pixel := imageFixture(t)
	flomoZIP := archiveFile("flomo.zip", map[string]string{
		"用户的笔记.html": `<div class="memo"><div class="time">2026-01-30 15:38:14</div>
		<div class="content"><p>本地 flomo 图片</p></div><div class="files">
		<img src="file/2026-01-30/101/%E4%B8%80%E5%BC%A0%E5%9B%BE.png"/>
		<img src="file/2026-01-30/101/另一张图.png"/>
		<a href="file/2026-01-30/101/note.txt">note.txt</a></div></div>
		<div class="memo"><div class="content"><p>重复便签 #读书/摘录 &amp; 想法</p></div></div>
		<div class="memo"><div class="time"></div><div class="content"><p>重复便签 #读书/摘录 &amp; 想法</p></div></div>`,
		"file/2026-01-30/101/一张图.png":  string(pixel),
		"file/2026-01-30/101/另一张图.png": string(append(bytes.Clone(pixel), 0)),
		"file/2026-01-30/101/note.txt": "not an image",
	})
	markdown := archiveFile("markdown.zip", map[string]string{
		"README.md":  "无 frontmatter #笔记\n\n![图][local]\n\n[local]: <资源/图 一.png>\n",
		"资源/图 一.png": string(pixel),
	})
	secondMarkdown := archiveFile("markdown.zip", map[string]string{"README.md": "独立 ZIP 里的同名文件\n"})
	encoded, err := os.ReadFile("testdata/memos-v031-golden.zip.b64")
	if err != nil {
		t.Fatal(err)
	}
	data, err := base64.StdEncoding.DecodeString(string(encoded))
	if err != nil {
		t.Fatal(err)
	}
	memos := filepath.Join(t.TempDir(), "memos.zip")
	if err := os.WriteFile(memos, data, 0600); err != nil {
		t.Fatal(err)
	}
	for _, fixture := range []struct {
		format, filename string
		notes, files     int
	}{
		{"flomo", flomo, 1, 0}, {"flomo", flomoZIP, 3, 2},
		{"markdown-zip", markdown, 1, 1}, {"markdown-zip", secondMarkdown, 1, 0},
		{"memos-zip", memos, 3, 1},
	} {
		t.Run(fixture.format, func(t *testing.T) {
			pkg, closeArchive, err := openImportPackage(fixture.filename, fixture.format, 1<<20)
			if err != nil {
				t.Fatal(err)
			}
			defer closeArchive()
			summary, err := app.Store.commitImport(t.Context(), pkg, false)
			if err != nil || summary.Created != fixture.notes || summary.Attachments != fixture.files || len(summary.Warnings) == 0 {
				t.Fatalf("format import: %+v %v", summary, err)
			}
			repeat, err := app.Store.commitImport(t.Context(), pkg, true)
			if err != nil || repeat.Skipped != fixture.notes || repeat.Created != 0 {
				t.Fatalf("format repeat: %+v %v", repeat, err)
			}
		})
	}
	notes, err := app.Store.readNativeNotes(t.Context(), `(content LIKE '%无 frontmatter%' OR content LIKE '%本地 flomo 图片%')`, nil)
	if err != nil || len(notes) != 2 {
		t.Fatalf("local media notes missing: %v %v", notes, err)
	}
	for _, note := range notes {
		want := 1
		if strings.Contains(note.Content, "本地 flomo 图片") {
			want = 2
		}
		if len(note.Files) != want {
			t.Fatalf("unexpected imported image count: %+v", note)
		}
		for _, file := range note.Files {
			if !strings.Contains(note.Content, importedAttachmentLink(note.Name, file.Name)) {
				t.Fatalf("portable image link was not installed: %+v", file)
			}
			data, err := os.ReadFile(filepath.Join(app.Store.attachmentDirectory(), file.Key))
			if err != nil || !bytes.HasPrefix(data, pixel) {
				t.Fatalf("incorrect image bytes: %v", err)
			}
		}
	}
	repeated, err := app.Store.readNativeNotes(t.Context(), `content LIKE '%重复便签%'`, nil)
	if err != nil || len(repeated) != 2 || repeated[0].Name == repeated[1].Name ||
		!strings.Contains(repeated[0].Content, "#读书/摘录 & 想法") {
		t.Fatalf("flomo duplicates or nested tags were lost: %v %v", repeated, err)
	}
}

func imageFixture(t *testing.T) []byte {
	t.Helper()
	image, err := base64.StdEncoding.DecodeString("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aVWQAAAAASUVORK5CYII=")
	if err != nil {
		t.Fatal(err)
	}
	return image
}

func TestNativeZipRewritesAttachmentAndNoteIDs(t *testing.T) {
	ctx := t.Context()
	source, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(source.Close)
	files := []CreateAttachment{
		{Filename: "图 一.png", Type: "image/png", Content: imageFixture(t)},
		{Filename: "第二件.txt", Type: "text/plain", Content: []byte("second payload")},
	}
	result, _, err := source.Records.Create(ctx, "zip-links-first", CreateNote{Content: "正文", Attachments: files})
	if err != nil {
		t.Fatal(err)
	}
	other, _, err := source.Records.Create(ctx, "zip-links-second", CreateNote{Content: "下面一条"})
	if err != nil {
		t.Fatal(err)
	}
	first, err := source.Store.readNativeNote(ctx, result.Name)
	if err != nil {
		t.Fatal(err)
	}
	photo := importedAttachmentLink(first.Name, result.AttachmentReceipts[0].Name)
	legacy := "https://old-memos.example"
	document := legacy + "/file/" + result.AttachmentReceipts[1].Name
	unknown := legacy + "/file/attachments/not-migrated/image.png"
	if _, err := source.Store.state.ExecContext(ctx, `UPDATE instance_state SET migrated_from_url=?`, legacy); err != nil {
		t.Fatal(err)
	}
	code := "`![保留](" + photo + ")`\n\n```md\n![也保留](" + photo + ")\n```"
	first.Content = "![照片](" + photo + ")\n\n[文档][file]\n\n[file]: " + document + "\n\n[下一条](/notes/" +
		strings.TrimPrefix(other.Name, "memos/") + ")\n\n[外站](https://other.example" + photo + ")\n\n[缺失](" + unknown + ")\n\n" + code
	first.Relations = []map[string]any{{"type": "REFERENCE", "relatedMemo": map[string]any{"name": other.Name}}}
	refreshNativeHash(first)
	if err := source.Store.writeNativeMutation(ctx, first, "", "", "", nil); err != nil {
		t.Fatal(err)
	}
	archive, err := os.CreateTemp(t.TempDir(), "*.zip")
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(source.Store.exportZip(ctx, archive), archive.Close()); err != nil {
		t.Fatal(err)
	}
	pkg, closeArchive, err := openImportPackage(archive.Name(), "auto", 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	defer closeArchive()
	member := zipNotePath(*first)
	raw, err := readZipEntry(pkg.entries[member])
	if err != nil {
		t.Fatal(err)
	}
	_, body, err := parseTransferMarkdown(raw)
	if err != nil || !strings.Contains(body, code) || !strings.Contains(body, "https://other.example"+photo) || !strings.Contains(body, unknown) {
		t.Fatalf("export changed ordinary Markdown: %q %v", body, err)
	}
	links := 0
	rewriteTransferLinks(body, func(raw string, _ bool) string {
		target := zipRelativeTarget(member, raw)
		if strings.HasPrefix(target, "attachments/") {
			data, err := readZipEntry(pkg.entries[target])
			if err != nil || !(bytes.Equal(data, files[0].Content) || bytes.Equal(data, files[1].Content)) {
				t.Errorf("broken offline attachment %q: %v", raw, err)
			}
			links++
		}
		return ""
	})
	if links != 2 {
		t.Fatalf("export left managed links behind: %q", body)
	}
	if summary, err := source.Store.commitImport(ctx, pkg, true); err != nil || summary.Skipped != 2 {
		t.Fatalf("same-origin multi-attachment repeat: %+v %v", summary, err)
	}
	destination, err := OpenApp(nativeTestSettings(t))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(destination.Close)
	collision := *first
	collision.Revision = 0
	collision.Content = "不同来源同 ID"
	collision.Files = []storedAttachment{}
	for _, file := range first.Files {
		copy, err := destination.Store.saveNativeAttachment(file.Name, file.CreatedAt, CreateAttachment{
			Filename: file.Filename, Type: file.MediaType, Content: []byte("existing destination blob"),
		})
		if err != nil {
			t.Fatal(err)
		}
		collision.Files = append(collision.Files, copy)
	}
	refreshNativeHash(&collision)
	if err := destination.Store.writeNativeMutation(ctx, &collision, "", "", "", nil); err != nil {
		t.Fatal(err)
	}
	second, err := source.Store.readNativeNote(ctx, other.Name)
	if err != nil {
		t.Fatal(err)
	}
	second.Revision = 0
	if err := destination.Store.writeNativeMutation(ctx, second, "", "", "", nil); err != nil {
		t.Fatal(err)
	}
	if summary, err := destination.Store.commitImport(ctx, pkg, false); err != nil || summary.Created != 2 {
		t.Fatalf("cross-origin colliding import: %+v %v", summary, err)
	}
	imported, err := destination.Store.readNativeNotes(ctx, `source_kind='import'`, nil)
	if err != nil || len(imported) != 2 {
		t.Fatalf("imported notes: %v %v", imported, err)
	}
	if len(imported[0].Files) == 0 {
		imported[0], imported[1] = imported[1], imported[0]
	}
	note, related := imported[0], imported[1]
	if len(note.Files) != 2 || note.Name == first.Name || related.Name == other.Name ||
		!strings.Contains(note.Content, "/notes/"+strings.TrimPrefix(related.Name, "memos/")) ||
		note.Relations[0]["relatedMemo"].(map[string]any)["name"] != related.Name {
		t.Fatalf("unmapped note IDs or relationships: %+v %+v", note, related)
	}
	for _, file := range note.Files {
		if !strings.Contains(note.Content, importedAttachmentLink(note.Name, file.Name)) ||
			file.Name == result.AttachmentReceipts[0].Name || file.Name == result.AttachmentReceipts[1].Name {
			t.Fatalf("unmapped attachment: %+v %q", file, note.Content)
		}
	}
	if summary, err := destination.Store.commitImport(ctx, pkg, true); err != nil || summary.Skipped != 2 {
		t.Fatalf("remapped multi-attachment repeat: %+v %v", summary, err)
	}
	first.Content += "\n\n更新的正文"
	second.Content += "\n\n更新的关联笔记"
	for _, revised := range []*storedNote{first, second} {
		refreshNativeHash(revised)
		if err := source.Store.writeNativeMutation(ctx, revised, "", "", "", nil); err != nil {
			t.Fatal(err)
		}
	}
	revisedArchive, err := os.CreateTemp(t.TempDir(), "*.zip")
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(source.Store.exportZip(ctx, revisedArchive), revisedArchive.Close()); err != nil {
		t.Fatal(err)
	}
	revised, closeRevised, err := openImportPackage(revisedArchive.Name(), "auto", 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	defer closeRevised()
	for round, expected := range []int{2, 0} {
		summary, err := destination.Store.commitImport(ctx, revised, true)
		if err != nil || summary.Created != expected || summary.Skipped != 2-expected {
			t.Fatalf("changed bundle keep_both round %d: %+v %v", round+1, summary, err)
		}
	}
}
