package moerise

import (
	"archive/zip"
	"context"
	"database/sql"
	"database/sql/driver"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"modernc.org/sqlite"
)

func claimRevisionTestOwner(t *testing.T, app *App) accountSetup {
	t.Helper()
	account := accountSetup{Username: "revision-owner", Password: "revision-fixture-long-password"}
	if err := app.Store.claimLocalAccount(t.Context(), account); err != nil {
		t.Fatal(err)
	}
	return account
}

func revisionOwnerClient(t *testing.T, app *App, account accountSetup) func(string, string, string, string) *httptest.ResponseRecorder {
	t.Helper()
	api := NewClientAPI(app)
	raw, identity, err := app.localSessions.Login(t.Context(), account.Username, account.Password)
	if err != nil {
		t.Fatal(err)
	}
	return func(method, path, key, body string) *httptest.ResponseRecorder {
		request := httptest.NewRequest(method, app.startup.Web.PublicOrigin+"/api/app/v1"+path, strings.NewReader(body))
		request.AddCookie(&http.Cookie{Name: api.cookieName(), Value: raw})
		request.Header.Set("Content-Type", "application/json")
		request.Header.Set("Origin", app.startup.Web.PublicOrigin)
		request.Header.Set("X-CSRF-Token", identity.CSRFToken)
		request.Header.Set("Idempotency-Key", key)
		response := httptest.NewRecorder()
		api.ServeHTTP(response, request)
		return response
	}
}

func readRevisionResponse[T any](t *testing.T, response *httptest.ResponseRecorder, status int) T {
	t.Helper()
	var result T
	if response.Code != status || json.Unmarshal(response.Body.Bytes(), &result) != nil {
		t.Fatalf("expected %d, got %d %s", status, response.Code, response.Body)
	}
	return result
}

func TestNativeV050RevisionUpgradeAndDirectoryRollback(t *testing.T) {
	api, settings, _ := nativeMCPFixture(t)
	account := claimRevisionTestOwner(t, api.App)
	owner := revisionOwnerClient(t, api.App, account)
	create := `{"content":"升级保留 #中文","attachments":[{"filename":"原文.txt","type":"text/plain","content":"5Lit5paH"}]}`
	original := readRevisionResponse[Note](t, owner(http.MethodPost, "/notes", "old-create", create), 201)
	oldSync := readRevisionResponse[SyncNotesResponse](t, owner(http.MethodGet, "/sync/notes", "", ""), 200)
	if _, err := api.Store.state.Exec(`DROP TABLE mcp_batch_writes;
		DROP TABLE oauth_refresh_tokens;
		DROP TABLE oauth_tokens;
		DROP TABLE oauth_codes;
		DROP TABLE oauth_grants;
		ALTER TABLE notes DROP COLUMN revision;
		ALTER TABLE local_accounts DROP COLUMN password_configured;
		ALTER TABLE local_sessions DROP COLUMN client_kind;
		DELETE FROM schema_migrations WHERE version IN ('013','014','015','016','017')`); err != nil {
		t.Fatal(err)
	}
	if _, err := api.Store.index.Exec(`UPDATE memos SET payload_json=json_remove(payload_json,'$.revision');
		ALTER TABLE memos DROP COLUMN revision; DELETE FROM schema_migrations WHERE version='006'`); err != nil {
		t.Fatal(err)
	}
	api.App.Close()

	backup := filepath.Join(t.TempDir(), "pre-upgrade")
	if _, err := Backup(settings, backup); err != nil {
		t.Fatal(err)
	}

	upgraded, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(upgraded.Close)
	owner = revisionOwnerClient(t, upgraded, account)
	other := revisionOwnerClient(t, upgraded, account)
	path := "/notes/" + strings.TrimPrefix(original.Name, "memos/")
	attachment := original.AttachmentReceipts[0].Name
	syncPath := "/sync/notes?cursor=" + url.QueryEscape(oldSync.NextCursor)
	detail := readRevisionResponse[Note](t, owner(http.MethodGet, path, "", ""), 200)
	reset := readRevisionResponse[SyncNotesResponse](t, owner(http.MethodGet, syncPath, "", ""), 200)
	if detail.Revision != 1 || detail.SourceHash != original.SourceHash || len(detail.Attachments) != 1 ||
		reset.Mode != "reset" || len(reset.Items) != 1 || reset.Items[0].Revision != detail.Revision {
		t.Fatalf("projection backfill: detail=%+v sync=%+v", detail, reset)
	}
	payload := func(content, hash string) string {
		return string(canonicalJSON(map[string]string{"content": content, "source_hash": hash}))
	}
	edit := payload("结果未知的第一次编辑", detail.SourceHash)
	lost := readRevisionResponse[Note](t, owner(http.MethodPatch, path, "lost-response", edit), 200)
	confirmed := readRevisionResponse[Note](t, other(http.MethodPatch, path, "other-client", payload("另一端最新正文", lost.SourceHash)), 200)
	replayed := readRevisionResponse[Note](t, owner(http.MethodPatch, path, "lost-response", edit), 200)
	replayedCreate := readRevisionResponse[Note](t, owner(http.MethodPost, "/notes", "old-create", create), 200)
	delta := readRevisionResponse[SyncNotesResponse](t, owner(http.MethodGet, "/sync/notes?cursor="+url.QueryEscape(reset.NextCursor), "", ""), 200)
	if lost.Revision != 2 || confirmed.Revision != 3 || len(delta.Items) != 1 {
		t.Fatalf("edit revisions: %d %d, delta=%+v", lost.Revision, confirmed.Revision, delta)
	}
	for _, note := range []Note{replayed, replayedCreate, delta.Items[0]} {
		if note.Revision != confirmed.Revision || note.Content != confirmed.Content || note.SourceHash != confirmed.SourceHash {
			t.Fatalf("inconsistent latest note: %+v, expected %+v", note, confirmed)
		}
	}
	stored, err := upgraded.Store.readNativeNote(t.Context(), original.Name)
	var projectedRevision int64
	if err != nil || stored.Revision != 3 {
		t.Fatalf("state revision: %+v %v", stored, err)
	}
	if err := upgraded.Store.indexReader().QueryRow(`SELECT revision FROM memos WHERE name=?`, original.Name).
		Scan(&projectedRevision); err != nil || projectedRevision != stored.Revision {
		t.Fatalf("index revision: %d %v", projectedRevision, err)
	}
	expectedHash := stored.SourceHash
	stored.Revision++
	refreshNativeHash(stored)
	if stored.SourceHash != expectedHash {
		t.Fatal("changing only revision changed source_hash")
	}
	archived := readRevisionResponse[Note](t, owner(http.MethodPatch, path, "archive-after-upgrade",
		string(canonicalJSON(map[string]string{"state": "ARCHIVED", "source_hash": confirmed.SourceHash}))), 200)
	if archived.Revision != 4 || archived.State != "ARCHIVED" {
		t.Fatalf("archive receipt: %+v", archived)
	}
	if response := owner(http.MethodDelete, path, "", string(canonicalJSON(map[string]string{"source_hash": archived.SourceHash}))); response.Code != 204 {
		t.Fatalf("soft delete: %d %s", response.Code, response.Body)
	}
	trash := readRevisionResponse[trashPage](t, owner(http.MethodGet, "/trash", "", ""), 200)
	if len(trash.Notes) != 1 || trash.Notes[0].Revision != 5 {
		t.Fatalf("deleted revision: %+v", trash)
	}
	if response := owner(http.MethodPost, "/trash/"+strings.TrimPrefix(original.Name, "memos/")+"/restore", "", ""); response.Code != 204 {
		t.Fatalf("restoring trash: %d %s", response.Code, response.Body)
	}
	restoredNote := readRevisionResponse[Note](t, owner(http.MethodGet, path, "", ""), 200)
	if restoredNote.Revision != 6 || restoredNote.State != "ARCHIVED" {
		t.Fatalf("restored revision: %+v", restoredNote)
	}
	upgraded.Close()

	safety := filepath.Join(t.TempDir(), "replaced")
	result, err := Rollback(settings, backup, safety)
	if err != nil || result.MaxSnapshotMigration != "012" || result.CurrentKnownMigration != "017" ||
		!result.CrossVersion || result.DowngradeVersion != "0.5.0" {
		t.Fatalf("directory rollback: %+v %v", result, err)
	}
	if _, err := os.Stat(filepath.Join(settings.IndexDir, "index.sqlite3")); !os.IsNotExist(err) {
		t.Fatalf("newer index was retained: %v", err)
	}
	db, err := openDB(filepath.Join(settings.StateDir, "state.sqlite3"), true)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var restored, hash, storageKey string
	if err := db.QueryRow(`SELECT n.content,n.source_hash,a.storage_key FROM notes n JOIN note_attachments a
		ON n.instance_id=a.instance_id AND n.user_name=a.user_name AND n.name=a.memo_name
		WHERE n.name=? AND a.name=?`, original.Name, attachment).Scan(&restored, &hash, &storageKey); err != nil ||
		restored != original.Content || hash != original.SourceHash {
		t.Fatalf("rollback changed the original note or attachment: %q %q %v", restored, hash, err)
	}
	applied, err := appliedMigrations(db)
	if err != nil || maxMigrationKey(applied) != "012" {
		t.Fatalf("rollback changed the snapshot schema: %v %v", applied, err)
	}
	for _, dir := range []string{settings.StateDir, safety} {
		data, err := os.ReadFile(filepath.Join(dir, "attachments", storageKey))
		if err != nil || string(data) != "中文" {
			t.Fatalf("missing attachment in %s: %q %v", dir, data, err)
		}
	}
}

func TestNativeTagExtractionMatchesEditorCharacters(t *testing.T) {
	if tags := nativeTags("测试#标签 𠀀#生僻 C# F# abc#标签 issue#123 #a#b #未完成#相邻"); !slices.Equal(tags, []string{"标签", "生僻"}) {
		t.Fatalf("unexpected tag boundaries: %v", tags)
	}
	if tags := nativeTags("#abc$def"); len(tags) != 0 {
		t.Fatalf("invalid tag recognized: %v", tags)
	}
	if tags := nativeTags("#日记/🎨计划-2"); !slices.Equal(tags, []string{"日记", "日记/🎨计划-2"}) {
		t.Fatalf("Unicode tag parsed incorrectly: %v", tags)
	}
}

func TestNativeEditsPreserveImportedTagsUntilExplicitRemoval(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:organize", "notes:edit")
	importMCPFixture(t, api.Store, "---\nid: imported-tags\ntags: [独立标签, 旧正文]\n---\n原文 #旧正文")
	ctx := t.Context()
	name := "memos/imported-tags"
	before, err := api.Notes.GetLocal(ctx, name)
	if err != nil {
		t.Fatal(err)
	}
	body := "人工保留格式  \n\n#人工"
	edited, err := api.Notes.Update(ctx, name, "tag-preserve", UpdateNote{Content: &body, SourceHash: before.SourceHash})
	if err != nil || edited.Content != body || !slices.Equal(edited.Tags, []string{"独立标签", "人工"}) || edited.Revision != 2 {
		t.Fatalf("manual edit: %+v %v", edited, err)
	}
	mcpBody := "MCP 保留原文格式  \n\n#新标签"
	changed := mcpReadResult(t, api, token, "edit_note", map[string]any{"name": name, "content": mcpBody, "source_hash": edited.SourceHash})
	mcpEdited, err := api.Notes.GetLocal(ctx, name)
	if err != nil || mcpEdited.Content != mcpBody || !slices.Equal(mcpEdited.Tags, []string{"独立标签", "新标签"}) ||
		mcpEdited.Revision != 3 || changed["revision"] != float64(3) {
		t.Fatalf("MCP edit: %+v %v", mcpEdited, err)
	}
	mcpReadResult(t, api, token, "organize_note", map[string]any{"name": name, "source_hash": changed["source_hash"],
		"remove_tags": []string{"独立标签"}})
	organized, err := api.Notes.GetLocal(ctx, name)
	if err != nil || organized.Content != mcpBody || !slices.Equal(organized.Tags, []string{"新标签"}) || organized.Revision != 4 {
		t.Fatalf("explicit removal: %+v %v", organized, err)
	}
}

func TestNativeImportDuplicateComparisonAndSyncReset(t *testing.T) {
	api, _, _ := nativeMCPFixture(t)
	ctx := t.Context()
	openZip := func(t *testing.T, metadata string) *importPackage {
		t.Helper()
		file, err := os.CreateTemp(t.TempDir(), "*.zip")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = file.Close() })
		archive := zip.NewWriter(file)
		const name = "memos/matching-note"
		manifest := transferManifest{Format: 2, Kind: "moerise-zip", InstanceID: api.Store.Settings.Memos.InstanceID,
			AuthorID: api.Store.Settings.Memos.User}
		meta := []transferMetadata{{Name: name, Relations: json.RawMessage(`[]`), Extras: json.RawMessage(`{}`)}}
		if err := errors.Join(writeZipJSON(archive, "manifest.json", manifest), writeZipJSON(archive, "metadata/notes.json", meta)); err != nil {
			t.Fatal(err)
		}
		entry, err := archive.Create("notes/matching-note.md")
		if err != nil {
			t.Fatal(err)
		}
		if _, err := io.WriteString(entry, "---\nid: "+name+"\n"+metadata+"\n---\n相同正文"); err != nil {
			t.Fatal(err)
		}
		if err := errors.Join(archive.Close(), file.Close()); err != nil {
			t.Fatal(err)
		}
		pkg, closeArchive, err := openImportPackage(file.Name(), "auto", 1<<20)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(closeArchive)
		return pkg
	}
	if summary, err := api.Store.commitImport(ctx, openZip(t, "tags: [甲, 乙]"), false); err != nil || summary.Created != 1 {
		t.Fatalf("initial import: %+v %v", summary, err)
	}
	syncPage, err := api.Notes.SyncNotes(ctx, "", 20)
	if err != nil || len(syncPage.Items) != 1 {
		t.Fatalf("initial sync: %+v %v", syncPage, err)
	}
	for _, test := range []struct {
		name, metadata string
		keepBoth       bool
		conflict       string
		created        int
	}{
		{"same tag set", "tags: [乙, 甲, 乙]", true, "identical", 0},
		{"skip changed tags", "tags: [差异]", false, "changed", 0},
		{"keep changed tags", "tags: [差异]", true, "changed", 1},
		{"keep changed pinned", "tags: [甲, 乙]\npinned: true", true, "changed", 1},
	} {
		t.Run(test.name, func(t *testing.T) {
			pkg := openZip(t, test.metadata)
			before, err := api.Store.SyncGeneration()
			if err != nil {
				t.Fatal(err)
			}
			summary, err := api.Store.commitImport(ctx, pkg, test.keepBoth)
			if err != nil || summary.Created != test.created || len(summary.Conflicts) != 1 || summary.Conflicts[0].Reason != test.conflict {
				t.Fatalf("import disposition: %+v %v", summary, err)
			}
			after, err := api.Store.SyncGeneration()
			if err != nil || (before != after) != (test.created > 0) {
				t.Fatalf("unexpected sync generation change %q -> %q: %v", before, after, err)
			}
		})
	}
	reset, err := api.Notes.SyncNotes(ctx, syncPage.NextCursor, 20)
	if err != nil || reset.Mode != "reset" || len(reset.Items) != 3 {
		t.Fatalf("import did not reset the prior cursor: %+v %v", reset, err)
	}
	for _, note := range reset.Items {
		if note.Revision != 1 {
			t.Fatalf("imported note revision: %+v", note)
		}
	}
}

type reviewIndexConnector struct {
	dbDriver *sqlite.Driver
	dsn      string
}

func (c reviewIndexConnector) Connect(ctx context.Context) (driver.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return c.dbDriver.Open(c.dsn)
}

func (c reviewIndexConnector) Driver() driver.Driver {
	return c.dbDriver
}

func TestNativeReviewReadCannotPublishAnOlderNote(t *testing.T) {
	api, _, _ := nativeMCPFixture(t)
	ctx := t.Context()
	note, _, err := api.Records.Create(ctx, "review-fixture", CreateNote{Content: "回顾原文"})
	if err != nil {
		t.Fatal(err)
	}
	snapshot, err := api.Source.Get(ctx, note.Name)
	if err != nil || snapshot == nil {
		t.Fatal(err)
	}
	if _, err := api.Store.index.Exec(`CREATE TRIGGER reject_review_insert BEFORE INSERT ON memos
		WHEN NEW.revision <= (SELECT revision FROM memos WHERE instance_id=NEW.instance_id AND user_name=NEW.user_name AND name=NEW.name)
		BEGIN SELECT RAISE(ABORT,'review attempted to upsert memos'); END;
		CREATE TRIGGER reject_review_update BEFORE UPDATE ON memos WHEN NEW.revision <= OLD.revision
		BEGIN SELECT RAISE(ABORT,'review attempted to update memos'); END;
		CREATE TRIGGER reject_review_delete BEFORE DELETE ON memos
		BEGIN SELECT RAISE(ABORT,'review attempted to delete memos'); END`); err != nil {
		t.Fatal(err)
	}
	seq, err := api.Store.MaxChangeSeq()
	if err != nil {
		t.Fatal(err)
	}
	batch, err := api.Reviews.Daily(ctx, time.Now().AddDate(0, 0, 5))
	if err != nil || len(batch.Items) != 1 {
		t.Fatalf("daily review with write guard: %+v %v", batch, err)
	}
	readRevision := make(chan int64, 1)
	resume := make(chan struct{})
	unblock := sync.OnceFunc(func() { close(resume) })
	var pause sync.Once
	dbDriver := &sqlite.Driver{}
	if err := dbDriver.RegisterScalarFunction("pause_review_read", 2, func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
		pause.Do(func() {
			readRevision <- args[0].(int64)
			<-resume
		})
		return args[1], nil
	}); err != nil {
		t.Fatal(err)
	}
	indexPath, err := databaseFileURL(filepath.Join(api.Store.Settings.IndexDir, "index.sqlite3"))
	if err != nil {
		t.Fatal(err)
	}
	indexPath.RawQuery = "mode=ro"
	reviewIndex := sql.OpenDB(reviewIndexConnector{dbDriver, indexPath.String()})
	reviewIndex.SetMaxOpenConns(1)
	reviewIndex.SetMaxIdleConns(1)
	originalIndex := api.Store.indexRO
	t.Cleanup(func() {
		api.Store.indexRO = originalIndex
		reviewIndex.Close()
	})
	if _, err := reviewIndex.Exec(`CREATE TEMP VIEW memos AS
		SELECT instance_id, user_name, name, pause_review_read(revision, payload_json) AS payload_json FROM main.memos`); err != nil {
		t.Fatal(err)
	}
	api.Store.indexRO = reviewIndex
	var concurrent ReviewBatch
	var readErr error
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		concurrent, readErr = api.Reviews.Get(ctx, batch.ID)
	}()
	t.Cleanup(func() { unblock(); <-stopped })
	select {
	case revision := <-readRevision:
		if revision != note.Revision {
			t.Fatalf("review paused on revision %d, expected %d", revision, note.Revision)
		}
	case <-stopped:
		t.Fatalf("review stopped before reading the old revision: %v", readErr)
	case <-time.After(5 * time.Second):
		t.Fatal("review did not reach the old revision")
	}
	updatedBody := "人工编辑后回顾正文"
	edited, err := api.Notes.Update(ctx, note.Name, "review-edit", UpdateNote{Content: &updatedBody, SourceHash: note.SourceHash})
	if err != nil {
		t.Fatal(err)
	}
	unblock()
	<-stopped
	api.Store.indexRO = originalIndex
	if readErr != nil || len(concurrent.Items) != 1 || concurrent.Items[0].Note == nil ||
		concurrent.Items[0].Note.Revision != note.Revision || concurrent.Items[0].Note.Content != note.Content {
		t.Fatalf("in-flight review did not return its original read: %+v %v", concurrent, readErr)
	}
	current, err := api.Reviews.Get(ctx, batch.ID)
	if err != nil || len(current.Items) != 1 || current.Items[0].Note == nil ||
		current.Items[0].Note.Content != edited.Content || current.Items[0].Note.Revision != edited.Revision {
		t.Fatalf("review did not read the current projection: %+v %v", current, err)
	}
	if after, err := api.Store.MaxChangeSeq(); err != nil || after != seq+1 {
		t.Fatalf("only the edit should write a sync change: %d -> %d %v", seq, after, err)
	}
	if _, err := api.Store.index.Exec(`DROP TRIGGER reject_review_insert;
		DROP TRIGGER reject_review_update; DROP TRIGGER reject_review_delete`); err != nil {
		t.Fatal(err)
	}
	if err := api.Store.Refresh(snapshot.Name, snapshot); err != nil {
		t.Fatal(err)
	}
	if current, err := api.Notes.GetLocal(ctx, note.Name); err != nil || current.Revision != edited.Revision || current.Content != edited.Content {
		t.Fatalf("index accepted a stale revision: %+v %v", current, err)
	}
}
