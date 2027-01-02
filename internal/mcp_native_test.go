package moerise

import (
	"archive/zip"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func nativeMCPFixture(t *testing.T, scopes ...string) (*API, Settings, string) {
	t.Helper()
	settings := nativeTestSettings(t)
	token := strings.Repeat("b", 40)
	if len(scopes) > 0 {
		settings.AccessTokens = []AccessToken{{"static", token, scopes}}
	}
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { app.Close() })
	api, err := NewAPI(app)
	if err != nil {
		t.Fatal(err)
	}
	return api, settings, token
}

func testAPIToken(t *testing.T, s *Store, name string, scopes ...string) createdAPIToken {
	t.Helper()
	item, err := s.createAPIToken(t.Context(), createAPITokenRequest{name, scopes})
	if err != nil {
		t.Fatal(err)
	}
	return item
}

func TestNativeMCPTokenScopesAndRestore(t *testing.T) {
	api, settings, static := nativeMCPFixture(t, "sync:read")
	ctx := t.Context()
	for _, check := range []struct {
		scope string
		want  map[string][2]bool // name -> {destructive, idempotent}
	}{
		{"notes:create", map[string][2]bool{"create_note": {false, true}}},
		{"notes:organize", map[string][2]bool{"organize_note": {true, false}, "batch_organize_notes": {true, true}}},
		{"notes:edit", map[string][2]bool{"edit_note": {true, false}}},
	} {
		credential := testAPIToken(t, api.Store, check.scope, check.scope)
		tools := callMCP(t, api, credential.Token, "tools/list", map[string]any{})["result"].(map[string]any)["tools"].([]any)
		if len(tools) != len(check.want) {
			t.Fatalf("unexpected tools for %s: %v", check.scope, tools)
		}
		for _, raw := range tools {
			tool := raw.(map[string]any)
			name := tool["name"].(string)
			expected, ok := check.want[name]
			hints := tool["annotations"].(map[string]any)
			if !ok || hints["readOnlyHint"] != false || hints["destructiveHint"] != expected[0] || hints["idempotentHint"] != expected[1] {
				t.Fatalf("wrong write tool for %s: %v", check.scope, tool)
			}
		}
		for _, denied := range []string{"get_memo", "delete_note", "purge_note", "clear_trash", "rollback_notes"} {
			mcpUnknownTool(t, api, credential.Token, denied)
		}
		if got := externalCall(api, "DELETE", "/api/ext/v1/trash", credential.Token, ""); got.Code != 403 {
			t.Fatalf("write bearer accepted by REST: %d", got.Code)
		}
	}
	writer := testAPIToken(t, api.Store, "writer", "notes:create", "notes:read")
	note := mcpReadResult(t, api, writer.Token, "create_note", map[string]any{"content": "private-body-中文", "idempotency_key": "test"})
	if note["content"] != nil {
		t.Fatal("write response returned a note body")
	}
	if got := externalCall(api, "GET", "/api/ext/v1/sync", static, ""); got.Code != 200 || strings.Contains(got.Body.String(), "private-body") {
		t.Fatalf("sync status: %d %s", got.Code, got.Body)
	}
	if got := externalCall(api, "GET", "/api/ext/v1/sync/notes", static, ""); got.Code != 403 {
		t.Fatalf("sync token can read note deltas: %d", got.Code)
	}
	if got := externalCall(api, "GET", "/api/ext/v1/sync/notes", writer.Token, ""); got.Code != 200 || !strings.Contains(got.Body.String(), "private-body-中文") {
		t.Fatalf("note sync: %d %s", got.Code, got.Body)
	}
	jobID := newID()
	if _, err := api.Store.state.Exec(`INSERT INTO jobs (id,instance_id,kind,mode,status,available_at,created_at,result_json)
		VALUES (?,?,'sync','full','succeeded',0,?,?)`, jobID, api.Store.Settings.Memos.InstanceID,
		nowText(), `{"items":["private-body"],"changed":1}`); err != nil {
		t.Fatal(err)
	}
	if got := externalCall(api, "GET", "/api/ext/v1/jobs/"+jobID, static, ""); got.Code != 200 || strings.Contains(got.Body.String(), "private-body") || !strings.Contains(got.Body.String(), `"changed":1`) {
		t.Fatalf("job status: %d %s", got.Code, got.Body)
	}
	listed, err := api.Store.listAPITokens(ctx)
	data, _ := json.Marshal(listed)
	if err != nil || len(listed.Tokens) != 4 || strings.Contains(string(data), writer.Token) || !strings.Contains(string(data), `"last_used_at":"`) {
		t.Fatalf("token list: %s %v", data, err)
	}
	snapshot := filepath.Join(t.TempDir(), "snapshot")
	if _, err := api.Store.Backup(snapshot); err != nil {
		t.Fatal(err)
	}
	if err := api.Store.revokeAPIToken(ctx, writer.Credential.ID); err != nil {
		t.Fatal(err)
	}
	if got := externalCall(api, "POST", "/mcp", writer.Token, ""); got.Code != 401 {
		t.Fatalf("revoked token accepted: %d", got.Code)
	}
	if active, err := api.Store.listAPITokens(ctx); err != nil || len(active.Tokens) != 3 ||
		slices.ContainsFunc(active.Tokens, func(token apiToken) bool { return token.ID == writer.Credential.ID }) {
		t.Fatalf("deleted token listed: %+v %v", active, err)
	}
	api.App.Close()
	if err := Restore(settings, snapshot, filepath.Join(t.TempDir(), "safety")); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	restored, err := NewAPI(reopened)
	if err != nil {
		t.Fatal(err)
	}
	if got := externalCall(restored, "POST", "/mcp", writer.Token, ""); got.Code != 401 {
		t.Fatalf("restored token accepted: %d", got.Code)
	}
	tokens, err := reopened.Store.listAPITokens(ctx)
	if err != nil || len(tokens.Tokens) != 0 {
		t.Fatalf("restore revived tokens: %v %v", tokens, err)
	}
}

func TestNativeMCPRollbackCreateClosesNewerRevisions(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:create", "notes:edit")
	ctx := t.Context()
	created := mcpReadResult(t, api, token, "create_note", map[string]any{
		"content": "original", "idempotency_key": "original", "batch_id": "creation"})
	name := created["name"].(string)
	edited := mcpReadResult(t, api, token, "edit_note", map[string]any{
		"name": name, "source_hash": created["source_hash"], "content": "AI change", "batch_id": "editing"})
	manual, err := api.Notes.Update(ctx, name, "human-edit", UpdateNote{Content: new("human change"), SourceHash: edited["source_hash"].(string)})
	if err != nil {
		t.Fatal(err)
	}
	history, err := api.Store.listNoteRevisions(ctx, 0)
	if err != nil || len(history.Revisions) != 2 {
		t.Fatalf("history: %+v %v", history, err)
	}
	edit, create := history.Revisions[0], history.Revisions[1]
	report, err := api.Store.rollbackNotes(ctx, rollbackNotesRequest{RevisionID: create.ID, ForceConflicts: true,
		ConfirmedConflicts: []rollbackConflict{{create.ID, manual.SourceHash}}})
	if err != nil || len(report.RolledBack) != 1 || report.RolledBack[0].ID != create.ID {
		t.Fatalf("forced create rollback: %+v %v", report, err)
	}
	note, err := api.Store.readNativeNote(ctx, name)
	if err != nil || note.State != "DELETED" {
		t.Fatalf("note state: %+v %v", note, err)
	}
	history, err = api.Store.listNoteRevisions(ctx, 0)
	if err != nil || len(history.Revisions) != 2 || history.Revisions[0].ID != edit.ID ||
		history.Revisions[0].RolledBackAt == "" || history.Revisions[1].RolledBackAt == "" {
		t.Fatalf("unclosed revision: %+v %v", history, err)
	}
	report, err = api.Store.rollbackNotes(ctx, rollbackNotesRequest{ActorID: edit.ActorID, BatchID: edit.BatchID})
	if err != nil || len(report.RolledBack)+len(report.SkippedModified)+len(report.SkippedDeleted) != 0 {
		t.Fatalf("closed batch remained actionable: %+v %v", report, err)
	}
}

func TestNativeMCPWritesAndRollback(t *testing.T) {
	api, _, token := nativeMCPFixture(t, accessScopes...)
	ctx := t.Context()
	store := api.Store
	other := testAPIToken(t, store, "other", "notes:create")
	input := map[string]any{"idempotency_key": "same", "batch_id": "work", "create_time": "2020-02-15T10:00:00+08:00",
		"content": "保留正文 #旧 #旧/子\n\n`#旧` https://x.example/#旧 [链接](https://x.example/#旧) abc#旧 \\#旧\n\n```md\n#旧\n```"}
	created := mcpReadResult(t, api, token, "create_note", input)
	if again := mcpReadResult(t, api, token, "create_note", input); again["name"] != created["name"] || created["create_time"] != "2020-02-15T02:00:00.000000+00:00" {
		t.Fatalf("invalid historical or idempotent creation: %v %v", created, again)
	}
	otherNote := mcpReadResult(t, api, other.Token, "create_note", input)
	name := created["name"].(string)
	args := map[string]any{"name": name, "source_hash": created["source_hash"], "batch_id": "work", "state": "ARCHIVED",
		"add_tags": []string{" #新 ", "新"}, "remove_tags": []string{"旧"}, "content": "forbidden"}
	mcpReadError(t, api, token, "organize_note", args, "")
	delete(args, "content")
	organized := mcpReadResult(t, api, token, "organize_note", args)
	expected := strings.Replace(input["content"].(string), "正文 #旧 ", "正文  ", 1) + "\n\n#新"
	note, err := api.Notes.GetLocal(ctx, name)
	if err != nil || note.Content != expected || note.State != "ARCHIVED" || !slices.Equal(note.Tags, []string{"旧", "旧/子", "新"}) {
		t.Fatalf("organize changed more than standalone tags: %+v %v", note, err)
	}
	mcpReadError(t, api, token, "organize_note", args, "SOURCE_CHANGED")
	if _, err := store.state.Exec(`CREATE TRIGGER reject_revision BEFORE INSERT ON note_revisions
		WHEN new.op_kind='edit' BEGIN SELECT RAISE(ABORT,'snapshot rejected'); END`); err != nil {
		t.Fatal(err)
	}
	edit := map[string]any{"name": name, "source_hash": organized["source_hash"], "content": "改后的正文", "batch_id": "work"}
	mcpReadError(t, api, token, "edit_note", edit, "INTERNAL")
	if current, err := store.readNativeNote(ctx, name); err != nil || current.Content != expected {
		t.Fatalf("failed revision committed a note change: %+v %v", current, err)
	}
	if _, err := store.state.Exec("DROP TRIGGER reject_revision"); err != nil {
		t.Fatal(err)
	}
	mcpReadResult(t, api, token, "edit_note", edit)
	conflicted := mcpReadResult(t, api, token, "create_note", map[string]any{"content": "AI original", "idempotency_key": "modified", "batch_id": "work"})
	conflictName := conflicted["name"].(string)
	newContent := "主人之后的修改"
	if _, err := api.Notes.Update(ctx, conflictName, "human-edit", UpdateNote{Content: &newContent, SourceHash: conflicted["source_hash"].(string)}); err != nil {
		t.Fatal(err)
	}
	purged := mcpReadResult(t, api, token, "create_note", map[string]any{"content": "purged", "idempotency_key": "purged", "batch_id": "work"})
	purgedName := purged["name"].(string)
	history, err := store.listNoteRevisions(ctx, 0)
	if err != nil || len(history.Revisions) != 6 {
		t.Fatalf("revision count (including one idempotent create per actor): %v %v", history, err)
	}
	if err := api.Notes.Delete(ctx, purgedName, purged["source_hash"].(string)); err != nil {
		t.Fatal(err)
	}
	if err := store.purgeTrash(ctx, purgedName, ""); err != nil {
		t.Fatal(err)
	}
	var count int
	if err := store.state.QueryRow(`SELECT count(*) FROM note_revisions WHERE memo_name=?`, purgedName).Scan(&count); err != nil || count != 0 {
		t.Fatalf("purge left note revisions: %d %v", count, err)
	}
	request := rollbackNotesRequest{ActorID: history.Revisions[0].ActorID, BatchID: "work", KnownIDs: []int64{history.Revisions[0].ID}}
	report, err := store.rollbackNotes(ctx, request)
	if err != nil || len(report.RolledBack) != 3 || len(report.SkippedDeleted) != 1 || len(report.SkippedModified) != 1 ||
		report.SkippedModified[0].Name != conflictName || report.RolledBack[0].ID <= report.RolledBack[1].ID {
		t.Fatalf("safe batch rollback: %+v %v", report, err)
	}
	if unchanged, err := api.Notes.GetLocal(ctx, conflictName); err != nil || unchanged.Content != newContent {
		t.Fatalf("rollback clobbered later edits: %+v %v", unchanged, err)
	}
	deleted, err := store.readNativeNote(ctx, name)
	if err != nil || deleted.State != "DELETED" || deleted.DeletedFrom.String != "NORMAL" || deleted.Content != input["content"] {
		t.Fatalf("create rollback did not preserve reversibility: %+v %v", deleted, err)
	}
	if err := store.changeDeletedState(ctx, name, "", true); err != nil {
		t.Fatal(err)
	}
	if _, err := api.Notes.GetLocal(ctx, otherNote["name"].(string)); err != nil {
		t.Fatalf("another actor's batch was rolled back: %v", err)
	}
	request.ForceConflicts = true
	if _, err := store.rollbackNotes(ctx, request); errorCode(err) != "INVALID_ARGUMENT" {
		t.Fatalf("force without a confirmation was accepted: %v", err)
	}
	request.ConfirmedConflicts = []rollbackConflict{{report.SkippedModified[0].ID, report.SkippedModified[0].SourceHash}}
	later := mcpReadResult(t, api, token, "create_note", map[string]any{"content": "appended after confirmation", "idempotency_key": "later", "batch_id": "work"})
	laterName := later["name"].(string)
	if _, err := api.Notes.Update(ctx, laterName, "human-later", UpdateNote{Content: &newContent, SourceHash: later["source_hash"].(string)}); err != nil {
		t.Fatal(err)
	}
	untouched := mcpReadResult(t, api, token, "create_note", map[string]any{"content": "later without conflict", "idempotency_key": "untouched", "batch_id": "work"})
	untouchedName := untouched["name"].(string)
	report, err = store.rollbackNotes(ctx, request)
	if err != nil || len(report.RolledBack) != 1 || report.RolledBack[0].Name != conflictName || len(report.SkippedModified) != 0 || len(report.SkippedDeleted) != 0 {
		t.Fatalf("explicit conflict rollback: %+v %v", report, err)
	}
	if note, err := api.Notes.GetLocal(ctx, untouchedName); err != nil || note.Content != "later without conflict" || note.SourceHash != untouched["source_hash"] {
		t.Fatalf("unconfirmed conflict-free revision was rolled back: %+v %v", note, err)
	}
	modified, err := api.Notes.GetLocal(ctx, laterName)
	if err != nil || modified.Content != newContent {
		t.Fatalf("unconfirmed conflicting revision was rolled back: %+v %v", modified, err)
	}
	var laterID int64
	if err := store.state.QueryRowContext(ctx, `SELECT id FROM note_revisions WHERE memo_name=? AND op_kind='create'`, laterName).Scan(&laterID); err != nil {
		t.Fatal(err)
	}
	selection := rollbackNotesRequest{RevisionID: laterID}
	report, err = store.rollbackNotes(ctx, selection)
	if err != nil || len(report.SkippedModified) != 1 {
		t.Fatalf("later conflict report: %+v %v", report, err)
	}
	confirmed := report.SkippedModified[0]
	if _, err := api.Notes.Update(ctx, laterName, "human-new-version", UpdateNote{Content: new("确认后又修改"), SourceHash: confirmed.SourceHash}); err != nil {
		t.Fatal(err)
	}
	selection.ForceConflicts = true
	selection.ConfirmedConflicts = []rollbackConflict{{confirmed.ID, confirmed.SourceHash}}
	report, err = store.rollbackNotes(ctx, selection)
	if err != nil || len(report.RolledBack) != 0 || len(report.SkippedModified) != 1 || report.SkippedModified[0].SourceHash == confirmed.SourceHash {
		t.Fatalf("changed conflict was not reported again: %+v %v", report, err)
	}
}

func TestNativeMCPForceRollbackFollowsConfirmedHistory(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:edit")
	owner := revisionOwnerClient(t, api.App, claimRevisionTestOwner(t, api.App))
	for _, scenario := range []struct {
		name          string
		want          string
		rollbackCount int
	}{{"entire chain", "A", 2}, {"only newest confirmed", "B", 1}} {
		t.Run(scenario.name, func(t *testing.T) {
			ctx := t.Context()
			key := strings.ReplaceAll(scenario.name, " ", "-")
			original, _, err := api.Records.Create(ctx, key, CreateNote{Content: "A"})
			if err != nil {
				t.Fatal(err)
			}
			edit := map[string]any{"name": original.Name, "source_hash": original.SourceHash, "content": "B", "batch_id": key}
			middle := mcpReadResult(t, api, token, "edit_note", edit)
			edit["source_hash"], edit["content"] = middle["source_hash"], "C"
			latest := mcpReadResult(t, api, token, "edit_note", edit)
			manual, err := api.Notes.Update(ctx, original.Name, key+"-human", UpdateNote{Content: new("D"), SourceHash: latest["source_hash"].(string)})
			if err != nil {
				t.Fatal(err)
			}
			history, err := api.Store.listNoteRevisions(ctx, 0)
			if err != nil || len(history.Revisions) < 2 {
				t.Fatalf("history: %+v %v", history, err)
			}
			request := rollbackNotesRequest{ActorID: history.Revisions[0].ActorID, BatchID: key}
			report, err := api.Store.rollbackNotes(ctx, request)
			if err != nil || len(report.RolledBack) != 0 || len(report.SkippedModified) != 2 {
				t.Fatalf("expected two conflicts: %+v %v", report, err)
			}
			request.ForceConflicts = true
			for _, item := range report.SkippedModified[:scenario.rollbackCount] {
				if item.SourceHash != manual.SourceHash {
					t.Fatalf("unexpected confirmation version: %+v", item)
				}
				request.ConfirmedConflicts = append(request.ConfirmedConflicts, rollbackConflict{item.ID, item.SourceHash})
			}
			response := owner(http.MethodPost, "/ai/revisions/rollback", "", string(canonicalJSON(request)))
			validateAPISchema(t, clientSchema(t, "RollbackNotesResult"), response.Body.Bytes())
			report = readRevisionResponse[rollbackNotesResult](t, response, 200)
			if len(report.RolledBack) != scenario.rollbackCount || len(report.SkippedModified) != 0 {
				t.Fatalf("forced chain: %+v", report)
			}
			note := readRevisionResponse[Note](t, owner(http.MethodGet, "/notes/"+strings.TrimPrefix(original.Name, "memos/"), "", ""), 200)
			for index, item := range report.RolledBack {
				if item.ID != request.ConfirmedConflicts[index].ID || item.Revision != note.Revision {
					t.Fatalf("rollback order or final revision does not match detail: %+v note=%+v", report, note)
				}
			}
			if note.Revision != manual.Revision+int64(scenario.rollbackCount) || note.Content != scenario.want ||
				note.SourceHash == original.SourceHash || note.SourceHash == middle["source_hash"] || note.SourceHash == manual.SourceHash {
				t.Fatalf("expected %s under a fresh version: %+v", scenario.want, note)
			}
		})
	}
}

func TestNativeMCPOrganizeLeadingTagsKeepsParagraph(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:organize")
	ctx := t.Context()
	const body = "开头\n\n  #旧    #另一个\t正文 #保留\n\n    #代码"
	original, _, err := api.Records.Create(ctx, "leading-tags", CreateNote{Content: body})
	if err != nil {
		t.Fatal(err)
	}
	mcpReadResult(t, api, token, "organize_note", map[string]any{"name": original.Name, "source_hash": original.SourceHash,
		"remove_tags": []string{"旧", "另一个", "代码"}})
	note, err := api.Notes.GetLocal(ctx, original.Name)
	if err != nil || note.Content != "开头\n\n  正文 #保留\n\n    #代码" || !slices.Equal(note.Tags, []string{"保留"}) {
		t.Fatalf("organize changed the paragraph or the preserved tags: %+v %v", note, err)
	}
	var html strings.Builder
	if err := tagMarkdown.Convert([]byte(note.Content), &html); err != nil || !strings.Contains(html.String(), "<p>正文 #保留</p>") ||
		!strings.Contains(html.String(), "<pre><code>#代码") {
		t.Fatalf("rendered paragraph or original code block changed: %q %v", html.String(), err)
	}
}

func TestNativeMCPRollbackPublishesRestoredContentHash(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:edit")
	original, _, err := api.Records.Create(t.Context(), "original", CreateNote{Content: "原始中文"})
	if err != nil {
		t.Fatal(err)
	}
	mcpReadResult(t, api, token, "edit_note", map[string]any{"name": original.Name, "source_hash": original.SourceHash, "content": "新版本"})
	history, err := api.Store.listNoteRevisions(t.Context(), 0)
	if err != nil || len(history.Revisions) != 1 {
		t.Fatalf("revisions: %+v %v", history, err)
	}
	result, err := api.Store.rollbackNotes(t.Context(), rollbackNotesRequest{RevisionID: history.Revisions[0].ID})
	if err != nil || len(result.RolledBack) != 1 {
		t.Fatalf("rollback: %+v %v", result, err)
	}
	memo, err := api.Store.GetMemoLocal(t.Context(), original.Name)
	if err != nil || memo == nil || memo.ContentHash != hashBytes([]byte(original.Content)) ||
		memo.SourceHash != original.SourceHash || memo.Revision != original.Revision+2 {
		t.Fatalf("restored projection: %+v %v", memo, err)
	}
	var indexed string
	if err := api.Store.indexReader().QueryRow(`SELECT content_hash FROM memos WHERE name=?`, original.Name).Scan(&indexed); err != nil || indexed != memo.ContentHash {
		t.Fatalf("stored index digest: %q %v", indexed, err)
	}
}

func importMCPFixture(t *testing.T, store *Store, body string) {
	t.Helper()
	file, err := os.CreateTemp(t.TempDir(), "*.zip")
	if err != nil {
		t.Fatal(err)
	}
	archive := zip.NewWriter(file)
	entry, err := archive.Create("note.md")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := entry.Write([]byte(body)); err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(archive.Close(), file.Close()); err != nil {
		t.Fatal(err)
	}
	pkg, closeArchive, err := openImportPackage(file.Name(), "markdown-zip", 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	defer closeArchive()
	if summary, err := store.commitImport(t.Context(), pkg, false); err != nil || summary.Created != 1 {
		t.Fatalf("imported Markdown: %+v %v", summary, err)
	}
}

func TestNativeMCPOrganizeImportedTagsAndLongNote(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:organize")
	content := strings.Repeat("原文 ", 12000) + "\n\n#正文/子 #去掉"
	importMCPFixture(t, api.Store, "---\nid: imported\ntags: [仅元数据, 删除元数据, 正文, 正文/子, 去掉]\n---\n"+content)
	before, err := api.Notes.GetLocal(t.Context(), "memos/imported")
	if err != nil || len(before.Content) <= 65536 || !slices.Contains(before.Tags, "仅元数据") {
		t.Fatalf("invalid long import fixture: tags=%v len=%d %v", before.Tags, len(before.Content), err)
	}
	archived := mcpReadResult(t, api, token, "organize_note", map[string]any{"name": before.Name, "source_hash": before.SourceHash, "state": "ARCHIVED"})
	if archived["state"] != "ARCHIVED" {
		t.Fatalf("archive long note: %v", archived)
	}
	metadataOnly := mcpReadResult(t, api, token, "organize_note", map[string]any{"name": before.Name, "source_hash": archived["source_hash"],
		"remove_tags": []string{"删除元数据"}})
	after, err := api.Notes.GetLocal(t.Context(), before.Name)
	if err != nil || after.Content != before.Content || slices.Contains(after.Tags, "删除元数据") || !slices.Contains(after.Tags, "仅元数据") {
		t.Fatalf("metadata-only removal: tags=%v body changed=%t %v", after.Tags, after.Content != before.Content, err)
	}
	mcpReadResult(t, api, token, "organize_note", map[string]any{"name": before.Name, "source_hash": metadataOnly["source_hash"],
		"add_tags": []string{"新增"}, "remove_tags": []string{"去掉"}})
	after, err = api.Notes.GetLocal(t.Context(), before.Name)
	if err != nil || !slices.Equal(after.Tags, []string{"仅元数据", "正文", "正文/子", "新增"}) || !strings.HasSuffix(after.Content, "#正文/子 #新增 ") {
		t.Fatalf("tag edit: tags=%v body=%q %v", after.Tags, after.Content[len(after.Content)-40:], err)
	}
}

func TestNativeMCPWriteBodyAndTransportLimits(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:create", "notes:edit", "notes:read")
	content := strings.Repeat("中文书摘", 46_000)
	created := mcpReadResult(t, api, token, "create_note", map[string]any{"idempotency_key": "long-body", "content": content})
	edit := map[string]any{"name": created["name"], "source_hash": created["source_hash"], "content": content + "改写"}
	mcpReadResult(t, api, token, "edit_note", edit)
	note := mcpReadResult(t, api, token, "get_memo", map[string]any{"name": created["name"]})
	if note["content"] != content+"改写" {
		t.Fatal("long MCP body changed")
	}
	tooLarge := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_note","arguments":{"content":"` + strings.Repeat("x", maxNoteWriteJSON) + `"}}}`
	request := httptest.NewRequest("POST", "/mcp", strings.NewReader(tooLarge))
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Accept", "application/json, text/event-stream")
	response := httptest.NewRecorder()
	api.ServeHTTP(response, request)
	if response.Code != http.StatusRequestEntityTooLarge {
		t.Fatal(response.Code, response.Body.String())
	}

}

func TestNativeMCPImportPreservesRevisionAttachmentID(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:edit")
	ctx := t.Context()
	content := []byte("旧附件")
	original, _, err := api.Records.Create(ctx, "attachment", CreateNote{Content: "原始笔记", Attachments: []CreateAttachment{
		{Filename: "旧附件.txt", Type: "text/plain", Content: content},
	}})
	if err != nil {
		t.Fatal(err)
	}
	attachment := original.AttachmentReceipts[0].Name
	archive, err := os.CreateTemp(t.TempDir(), "*.zip")
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(api.Store.exportZip(ctx, archive), archive.Close()); err != nil {
		t.Fatal(err)
	}
	edited := mcpReadResult(t, api, token, "edit_note", map[string]any{"name": original.Name, "source_hash": original.SourceHash, "content": "AI 编辑"})
	if _, err := api.Notes.Update(ctx, original.Name, "remove-attachment", UpdateNote{
		SourceHash: edited["source_hash"].(string), RemoveAttachments: []string{attachment},
	}); err != nil {
		t.Fatal(err)
	}
	pkg, closeArchive, err := openImportPackage(archive.Name(), "auto", 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	defer closeArchive()
	if summary, err := api.Store.commitImport(ctx, pkg, true); err != nil || summary.Created != 1 || !slices.Contains(summary.Warnings, "attachment_ids_changed") {
		t.Fatalf("import did not reassign the reserved ID: %+v %v", summary, err)
	}
	imported, err := api.Store.readNativeNotes(ctx, "source_kind='import'", nil)
	if err != nil || len(imported) != 1 || len(imported[0].Files) != 1 || imported[0].Files[0].Name == attachment {
		t.Fatalf("import used the revision attachment ID: %+v %v", imported, err)
	}
	history, err := api.Store.listNoteRevisions(ctx, 0)
	if err != nil || len(history.Revisions) != 1 {
		t.Fatalf("revisions: %+v %v", history, err)
	}
	input := rollbackNotesRequest{RevisionID: history.Revisions[0].ID}
	report, err := api.Store.rollbackNotes(ctx, input)
	if err != nil || len(report.SkippedModified) != 1 {
		t.Fatalf("rollback conflict: %+v %v", report, err)
	}
	input.ForceConflicts = true
	input.ConfirmedConflicts = []rollbackConflict{{report.SkippedModified[0].ID, report.SkippedModified[0].SourceHash}}
	report, err = api.Store.rollbackNotes(ctx, input)
	if err != nil || len(report.RolledBack) != 1 {
		t.Fatalf("restore original attachment: %+v %v", report, err)
	}
	for _, target := range [][2]string{{original.Name, attachment}, {imported[0].Name, imported[0].Files[0].Name}} {
		stored, file, err := api.Store.openNativeAttachment(ctx, target[1], target[0])
		if err != nil {
			t.Fatal(err)
		}
		file.Close()
		if stored.SHA256 != hashBytes(content) {
			t.Fatalf("attachment %s changed: %+v", target[1], stored)
		}
	}
}

func TestNativeMCPTopicCoverageBeyondCandidateLimit(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:read")
	ctx := t.Context()
	create := func(key, date, content string) Note {
		t.Helper()
		note, _, err := api.Records.createNative(ctx, key, CreateNote{Content: content}, "human", date+"T00:00:00.000000+00:00")
		if err != nil {
			t.Fatal(err)
		}
		return note
	}
	earliest := create("first", "2000-01-01", "orchard "+strings.Repeat("unrelated prose ", 200)+"#early #topic")
	for index := range 170 {
		create(fmt.Sprintf("recent-%d", index), "2020-01-01", "orchard orchard #topic")
	}
	body := strings.Repeat(strings.Repeat("orchard ", 253)+"\n\n", 200)
	importMCPFixture(t, api.Store, "---\nid: many-chunks\ncreated_at: 2021-01-01T00:00:00Z\ntags: [topic]\n---\n"+body)
	brief := mcpReadResult(t, api, token, "topic_brief", map[string]any{"query": "orchard", "mode": "keyword"})
	if brief["matched_notes"] != float64(172) || brief["first_create_time"] != "2000-01-01T00:00:00Z" ||
		brief["cooccurring_tags"].([]any)[0].(map[string]any)["count"] != float64(172) || len(brief["representatives"].([]any)) != 5 {
		t.Fatalf("incomplete brief: count=%v first=%v tags=%v", brief["matched_notes"], brief["first_create_time"], brief["cooccurring_tags"])
	}
	timeline := mcpReadResult(t, api, token, "note_timeline", map[string]any{"query": "orchard", "mode": "keyword", "buckets": 2})
	buckets := timeline["buckets"].([]any)
	if len(buckets) != 2 || buckets[0].(map[string]any)["from"] != "2000-01-01T00:00:00Z" || buckets[0].(map[string]any)["sample"].(map[string]any)["note"].(map[string]any)["name"] != earliest.Name {
		t.Fatal("default timeline omitted the earliest low-ranked note")
	}
}

func TestNativeAIManagementSession(t *testing.T) {
	api, settings, _ := nativeMCPFixture(t)
	client := NewClientAPI(api.App)
	base := "/api/app/v1/ai/tokens"
	if got := externalCall(api, "POST", "/mcp", "", ""); got.Code != 404 {
		t.Fatalf("unconfigured MCP: %d", got.Code)
	}
	if got := clientCall(client, "GET", base, "", nil, "", ""); got.Code != 401 {
		t.Fatalf(" unauthenticated token list: %d", got.Code)
	}
	account := accountSetup{Username: "owner", Password: "fixture-passphrase", SetupToken: api.App.localSessions.setupToken}
	if err := api.App.localSessions.claim(t.Context(), account); err != nil {
		t.Fatal(err)
	}
	raw, identity, err := api.App.localSessions.Login(t.Context(), account.Username, account.Password)
	if err != nil {
		t.Fatal(err)
	}
	cookie := &http.Cookie{Name: client.cookieName(), Value: raw}
	body := `{"name":"indexed reader","scopes":["notes:read"]}`
	origin := settings.Web.PublicOrigin
	if got := clientCall(client, "POST", base, body, cookie, origin, ""); got.Code != 403 {
		t.Fatalf("create without CSRF: %d %s", got.Code, got.Body)
	}
	response := clientCall(client, "POST", base, body, cookie, origin, identity.CSRFToken)
	var token createdAPIToken
	if response.Code != 201 || json.Unmarshal(response.Body.Bytes(), &token) != nil || token.Token == "" {
		t.Fatalf("create token: %d %s", response.Code, response.Body)
	}
	if got := externalCall(api, "POST", "/mcp", "", ""); got.Code != 401 {
		t.Fatalf("enabled MCP did not require auth: %d", got.Code)
	}
	mcpReadResult(t, api, token.Token, "list_memos", map[string]any{})
	if got := clientCall(client, "GET", base, "", cookie, "", ""); got.Code != 200 || strings.Contains(got.Body.String(), token.Token) {
		t.Fatalf("token list leaked plaintext: %d %s", got.Code, got.Body)
	}
	if got := clientCall(client, "DELETE", base+"/"+token.Credential.ID, "", cookie, origin, identity.CSRFToken); got.Code != 204 {
		t.Fatalf("revoke: %d %s", got.Code, got.Body)
	}
	if got := externalCall(api, "POST", "/mcp", token.Token, ""); got.Code != 404 {
		t.Fatalf("last token revoked on HTTP local origin: %d", got.Code)
	}
}

func TestNativeMCPThinkingReads(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:create", "notes:organize", "notes:read")
	seeds := []struct{ key, date, content string }{
		{"seed", "2020-01-03", "orchard journals #common #seed"},
		{"first", "2020-01-10", "orchard cuttings #common #seed #bridge"},
		{"second", "2020-03-15", strings.Repeat("orchard grafting plan\n", 290) + "\n#common #bridge"},
		{"archive", "2020-02-01", "orchard archive #bridge"},
		{"generic", "2020-02-01", "other #common"},
	}
	names := map[string]string{}
	for _, seed := range seeds {
		created := mcpReadResult(t, api, token, "create_note", map[string]any{
			"idempotency_key": seed.key, "create_time": seed.date + "T00:00:00Z", "content": seed.content})
		names[seed.key] = created["name"].(string)
		if seed.key == "archive" {
			mcpReadResult(t, api, token, "organize_note", map[string]any{"name": created["name"], "source_hash": created["source_hash"], "state": "ARCHIVED"})
		}
	}
	args := map[string]any{"query": "orchard", "mode": "keyword", "from": "2020-01-01", "until": "2020-04-01", "buckets": 3}
	result := mcpReadResult(t, api, token, "note_timeline", args)
	buckets := result["buckets"].([]any)
	if len(buckets) != 3 || buckets[0].(map[string]any)["sample"] == nil || buckets[1].(map[string]any)["sample"] != nil || buckets[2].(map[string]any)["sample"] == nil {
		t.Fatalf("wrong time buckets: %v", result)
	}
	args["include_archived"] = true
	result = mcpReadResult(t, api, token, "note_timeline", args)
	if got := result["buckets"].([]any)[1].(map[string]any)["sample"].(map[string]any)["note"].(map[string]any)["name"]; got != names["archive"] {
		t.Fatalf("archive not sampled: %v", got)
	}
	brief := mcpReadResult(t, api, token, "topic_brief", map[string]any{"query": "orchard", "mode": "keyword"})
	if brief["matched_notes"] != float64(3) || brief["first_create_time"] != "2020-01-03T00:00:00Z" || brief["last_create_time"] != "2020-03-15T00:00:00Z" ||
		brief["cooccurring_tags"].([]any)[0].(map[string]any)["count"] != float64(3) {
		t.Fatalf("incorrect topic brief: %v", brief)
	}
	for _, item := range brief["representatives"].([]any) {
		seen := map[string]bool{}
		for _, value := range item.(map[string]any)["matches"].([]any) {
			text := value.(map[string]any)["content"].(string)
			if seen[text] {
				t.Fatalf("duplicate topic chunk: %q", text)
			}
			seen[text] = true
		}
	}
	clues := mcpReadResult(t, api, token, "related_clues", map[string]any{"name": names["seed"]})
	gotNotes := clues["notes"].([]any)
	if len(gotNotes) != 2 || len(clues["tags"].([]any)) != 2 {
		t.Fatalf("wrong clue graph: %v", clues)
	}
	for i, key := range []string{"first", "second"} {
		got := gotNotes[i].(map[string]any)
		if got["hop"] != float64(i+1) || got["note"].(map[string]any)["name"] != names[key] {
			t.Fatalf("wrong hop: %v", got)
		}
	}
	page := mcpReadResult(t, api, token, "list_memos", map[string]any{})
	if len(page["notes"].([]any)) != 4 {
		t.Fatalf("default list: %v", page)
	}
	page = mcpReadResult(t, api, token, "list_memos", map[string]any{"include_archived": true})
	if len(page["notes"].([]any)) != 5 {
		t.Fatalf("archive-inclusive list: %v", page)
	}
}

func TestNativeMCPListTagsAndFilteredListMemos(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:create", "notes:organize", "notes:read")
	longBody := strings.Repeat("长笔记内容", 60) + "\n\n\n尾部主题 #开发 #C++"
	seeds := []struct {
		key, date, content string
		archive            bool
	}{
		{"n1", "2025-01-05", "游戏体验记录 #游戏 #GTA6", false},
		{"n2", "2025-01-10", "纯随笔没有标签", false},
		{"n3", "2025-02-01", longBody, false},
		{"n4", "2025-02-15", "又一条游戏笔记 #游戏", false},
		{"n5", "2025-03-01", "已归档笔记 #归档标签", true},
	}
	names := map[string]string{}
	for _, seed := range seeds {
		created := mcpReadResult(t, api, token, "create_note", map[string]any{
			"idempotency_key": seed.key, "create_time": seed.date + "T08:00:00Z", "content": seed.content})
		names[seed.key] = created["name"].(string)
		if seed.archive {
			mcpReadResult(t, api, token, "organize_note", map[string]any{
				"name": created["name"], "source_hash": created["source_hash"], "state": "ARCHIVED"})
		}
	}
	// list_tags default (NORMAL)
	tags := mcpReadResult(t, api, token, "list_tags", map[string]any{})
	if tags["total_notes"] != float64(4) || tags["untagged_notes"] != float64(1) || tags["total_tags"] != float64(4) {
		t.Fatalf("unexpected tag summary: %v", tags)
	}
	tagItems := tags["tags"].([]any)
	if len(tagItems) != 4 || tagItems[0].(map[string]any)["tag"] != "游戏" || tagItems[0].(map[string]any)["count"] != float64(2) {
		t.Fatalf("expected top tag 游戏(2), got: %v", tagItems)
	}
	// list_tags with limit & include_archived
	limited := mcpReadResult(t, api, token, "list_tags", map[string]any{"include_archived": true, "limit": 2})
	if limited["total_notes"] != float64(5) || limited["total_tags"] != float64(5) || len(limited["tags"].([]any)) != 2 {
		t.Fatalf("unexpected limited tag summary: %v", limited)
	}
	// list_memos filter by C++ tag (non-tagPattern) and compact view
	cppPage := mcpReadResult(t, api, token, "list_memos", map[string]any{"tags": []string{"C++"}, "view": "compact"})
	cppNotes := cppPage["notes"].([]any)
	if len(cppNotes) != 1 {
		t.Fatalf("expected 1 C++ note, got: %v", cppPage)
	}
	compact := cppNotes[0].(map[string]any)
	if compact["name"] != names["n3"] || compact["content"] != nil || compact["truncated"] != true ||
		compact["attachment_count"] != float64(0) || len([]rune(compact["preview"].(string))) != 160 {
		t.Fatalf("unexpected compact note: %v", compact)
	}
	// list_memos untagged
	untaggedPage := mcpReadResult(t, api, token, "list_memos", map[string]any{"untagged": true, "view": "compact"})
	if got := untaggedPage["notes"].([]any); len(got) != 1 || got[0].(map[string]any)["name"] != names["n2"] {
		t.Fatalf("unexpected untagged page: %v", untaggedPage)
	}
	// list_memos date filter + pagination + cursor mismatch guard
	page1 := mcpReadResult(t, api, token, "list_memos", map[string]any{
		"from": "2025-01-01", "until": "2025-02-10", "page_size": 2, "view": "compact"})
	tok := page1["next_page_token"].(string)
	if len(page1["notes"].([]any)) != 2 || tok == "" {
		t.Fatalf("expected 2 notes with cursor: %v", page1)
	}
	mcpReadError(t, api, token, "list_memos", map[string]any{
		"from": "2025-01-01", "until": "2025-02-10", "page_size": 2, "view": "full", "page_token": tok}, "INVALID_PAGE_TOKEN")
	mcpReadError(t, api, token, "list_memos", map[string]any{"tags": []string{"游戏"}, "untagged": true}, "INVALID_ARGUMENT")
	page2 := mcpReadResult(t, api, token, "list_memos", map[string]any{
		"from": "2025-01-01", "until": "2025-02-10", "page_size": 2, "view": "compact", "page_token": tok})
	if len(page2["notes"].([]any)) != 1 || page2["next_page_token"] != "" {
		t.Fatalf("expected final page of 1 note: %v", page2)
	}
}

func TestNativeMCPBatchOrganizeIdempotencyAndRevisionSummaries(t *testing.T) {
	api, _, token := nativeMCPFixture(t, "notes:create", "notes:organize", "notes:read")
	// Seed 133 notes, paginate via list_tags + list_memos(compact), then organize 45 in a single batch call (47 tags added)
	created := make([]map[string]any, 0, 133)
	for i := 0; i < 133; i++ {
		note := mcpReadResult(t, api, token, "create_note", map[string]any{
			"idempotency_key": fmt.Sprintf("seed-%03d", i),
			"content":         fmt.Sprintf("随笔内容 %03d", i),
		})
		created = append(created, note)
	}
	tagMap := mcpReadResult(t, api, token, "list_tags", map[string]any{})
	if tagMap["total_notes"] != float64(133) || tagMap["untagged_notes"] != float64(133) {
		t.Fatalf("unexpected initial tag summary: %v", tagMap)
	}
	scanned := []map[string]any{}
	var pageToken string
	for {
		args := map[string]any{"untagged": true, "view": "compact", "page_size": 100}
		if pageToken != "" {
			args["page_token"] = pageToken
		}
		page := mcpReadResult(t, api, token, "list_memos", args)
		for _, raw := range page["notes"].([]any) {
			scanned = append(scanned, raw.(map[string]any))
		}
		pageToken = page["next_page_token"].(string)
		if pageToken == "" {
			break
		}
	}
	if len(scanned) != 133 {
		t.Fatalf("expected 133 compact scanned notes, got %d", len(scanned))
	}
	ops := make([]map[string]any, 0, 45)
	for i := 0; i < 45; i++ {
		addTags := []string{"游戏"}
		if i < 2 {
			addTags = []string{"游戏", "GTA6"}
		}
		ops = append(ops, map[string]any{
			"name":        created[i]["name"],
			"source_hash": created[i]["source_hash"],
			"add_tags":    addTags,
		})
	}
	batch := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-games-01",
		"reason":          "统一游戏相关标签",
		"operations":      ops,
	})
	batchID := batch["batch_id"].(string)
	if batchID == "" || batch["total"] != float64(45) || batch["succeeded"] != float64(45) ||
		batch["changed"] != float64(45) || batch["failed"] != float64(0) {
		t.Fatalf("unexpected batch result: %v", batch)
	}
	// Exact idempotent replay returns identical response without extra revisions
	replay := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-games-01",
		"reason":          "统一游戏相关标签",
		"operations":      ops,
	})
	if replay["batch_id"] != batchID || replay["changed"] != float64(45) {
		t.Fatalf("unexpected replay: %v", replay)
	}
	// Same key + different arguments -> IDEMPOTENCY_CONFLICT
	mcpReadError(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-games-01",
		"reason":          "不同理由",
		"operations":      ops,
	}, "IDEMPOTENCY_CONFLICT")
	// Partial failure + no-op + all-failed replay
	partial := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-partial-01",
		"batch_id":        "custom-batch-2",
		"reason":          "混合批量测试",
		"operations": []map[string]any{
			// no-op (already has 游戏)
			{"name": created[0]["name"], "source_hash": batch["results"].([]any)[0].(map[string]any)["source_hash"], "add_tags": []string{"游戏"}},
			// real change
			{"name": created[50]["name"], "source_hash": created[50]["source_hash"], "add_tags": []string{"开发"}},
			// wrong hash
			{"name": created[51]["name"], "source_hash": strings.Repeat("0", 64), "add_tags": []string{"开发"}},
			// missing note
			{"name": "memos/missing-note", "source_hash": strings.Repeat("1", 64), "add_tags": []string{"开发"}},
			// invalid (no action)
			{"name": created[52]["name"], "source_hash": created[52]["source_hash"]},
		},
	})
	if partial["total"] != float64(5) || partial["succeeded"] != float64(2) || partial["changed"] != float64(1) || partial["failed"] != float64(3) {
		t.Fatalf("unexpected partial batch result: %v", partial)
	}
	// All-failed batch is still recorded in ledger and replayed identically
	allFailOps := []map[string]any{{"name": created[60]["name"], "source_hash": strings.Repeat("9", 64), "add_tags": []string{"想法"}}}
	allFail1 := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-allfail-01", "operations": allFailOps})
	allFail2 := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-allfail-01", "operations": allFailOps})
	if allFail1["failed"] != float64(1) || allFail1["batch_id"] != allFail2["batch_id"] {
		t.Fatalf("all-fail batch replay mismatch: %v vs %v", allFail1, allFail2)
	}
	// Duplicate name & >50 rejected at request level
	mcpReadError(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-dup",
		"operations": []map[string]any{
			{"name": created[70]["name"], "source_hash": created[70]["source_hash"], "add_tags": []string{"想法"}},
			{"name": created[70]["name"], "source_hash": created[70]["source_hash"], "add_tags": []string{"灵感"}},
		},
	}, "INVALID_ARGUMENT")
	tooMany := make([]map[string]any, 51)
	for i := 0; i < 51; i++ {
		tooMany[i] = map[string]any{"name": created[i]["name"], "source_hash": created[i]["source_hash"], "add_tags": []string{"超限"}}
	}
	mcpReadError(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-51", "operations": tooMany}, "INVALID_ARGUMENT")

	// List revisions (>50 total revisions -> tests single-connection tx safety + batch summaries!)
	list, err := api.Store.listNoteRevisions(t.Context(), 0)
	if err != nil {
		t.Fatalf("listNoteRevisions failed: %v", err)
	}
	if len(list.Revisions) != 50 || list.NextBefore == 0 {
		t.Fatalf("expected full page of 50 revisions with cursor, got len=%d next=%d", len(list.Revisions), list.NextBefore)
	}
	var foundGamesBatch *noteRevisionBatchSummary
	for i := range list.Batches {
		if list.Batches[i].BatchID == batchID {
			foundGamesBatch = &list.Batches[i]
		}
	}
	if foundGamesBatch == nil || foundGamesBatch.Total != 45 || foundGamesBatch.Active != 45 ||
		foundGamesBatch.NoteCount != 45 || foundGamesBatch.Reason != "统一游戏相关标签" {
		t.Fatalf("unexpected games batch summary: %+v (all=%+v)", foundGamesBatch, list.Batches)
	}

	// ExpectedLatestID guard: appending another write to the same batch triggers 409 BATCH_CHANGED
	mcpReadResult(t, api, token, "organize_note", map[string]any{
		"name": created[80]["name"], "source_hash": created[80]["source_hash"],
		"add_tags": []string{"游戏"}, "batch_id": batchID, "reason": "追加一条",
	})
	_, err = api.Store.rollbackNotes(t.Context(), rollbackNotesRequest{
		ActorID: foundGamesBatch.ActorID, BatchID: batchID, ExpectedLatestID: foundGamesBatch.LatestID,
	})
	var svcErr *ServiceError
	if !errors.As(err, &svcErr) || svcErr.Code != "BATCH_CHANGED" || svcErr.Status != 409 {
		t.Fatalf("expected 409 BATCH_CHANGED, got: %v", err)
	}
	// Reload and rollback with fresh latest_id succeeds for all 46 revisions
	list2, err := api.Store.listNoteRevisions(t.Context(), 0)
	if err != nil {
		t.Fatal(err)
	}
	var updatedGamesBatch *noteRevisionBatchSummary
	for i := range list2.Batches {
		if list2.Batches[i].BatchID == batchID {
			updatedGamesBatch = &list2.Batches[i]
		}
	}
	if updatedGamesBatch == nil || updatedGamesBatch.Total != 46 || updatedGamesBatch.Reason != "" {
		t.Fatalf("expected updated batch total=46 with mixed reason empty, got: %+v", updatedGamesBatch)
	}
	rb, err := api.Store.rollbackNotes(t.Context(), rollbackNotesRequest{
		ActorID: updatedGamesBatch.ActorID, BatchID: batchID, ExpectedLatestID: updatedGamesBatch.LatestID,
	})
	if err != nil || len(rb.RolledBack) != 46 {
		t.Fatalf("expected 46 rolled back, got: %+v err=%v", rb, err)
	}

	// Persistence error inside batch transaction rolls back the entire batch atomically
	if _, err := api.Store.state.Exec(`CREATE TRIGGER reject_batch_revision BEFORE INSERT ON note_revisions
		WHEN NEW.batch_id = 'fail-tx-batch' BEGIN SELECT RAISE(ABORT, 'revision failed'); END`); err != nil {
		t.Fatal(err)
	}
	defer api.Store.state.Exec(`DROP TRIGGER IF EXISTS reject_batch_revision`)
	mcpReadError(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-tx-fail",
		"batch_id":        "fail-tx-batch",
		"operations": []map[string]any{
			{"name": created[90]["name"], "source_hash": created[90]["source_hash"], "add_tags": []string{"原子性"}},
			{"name": created[91]["name"], "source_hash": created[91]["source_hash"], "add_tags": []string{"原子性"}},
		},
	}, "INTERNAL")
	check90 := mcpReadResult(t, api, token, "get_memo", map[string]any{"name": created[90]["name"]})
	if check90["source_hash"] != created[90]["source_hash"] {
		t.Fatalf("failed batch transaction mutated note: %v", check90)
	}

	// ExpectedLatestID rejects permanently deleted latest revision (latestID < expected)
	delBatch := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-del-check",
		"batch_id":        "del-check-batch",
		"operations": []map[string]any{
			{"name": created[92]["name"], "source_hash": created[92]["source_hash"], "add_tags": []string{"删检"}},
			{"name": created[93]["name"], "source_hash": created[93]["source_hash"], "add_tags": []string{"删检"}},
		},
	})
	if delBatch["changed"] != float64(2) {
		t.Fatalf("unexpected delBatch: %v", delBatch)
	}
	delList, err := api.Store.listNoteRevisions(t.Context(), 0)
	if err != nil {
		t.Fatal(err)
	}
	var delSummary *noteRevisionBatchSummary
	for i := range delList.Batches {
		if delList.Batches[i].BatchID == "del-check-batch" {
			delSummary = &delList.Batches[i]
		}
	}
	if delSummary == nil || delSummary.Total != 2 {
		t.Fatalf("missing del-check-batch summary: %+v", delList.Batches)
	}
	if _, err := api.Store.state.Exec(`DELETE FROM notes WHERE name=?`, created[93]["name"]); err != nil {
		t.Fatal(err)
	}
	_, err = api.Store.rollbackNotes(t.Context(), rollbackNotesRequest{
		ActorID: delSummary.ActorID, BatchID: "del-check-batch", ExpectedLatestID: delSummary.LatestID,
	})
	if !errors.As(err, &svcErr) || svcErr.Code != "BATCH_CHANGED" || svcErr.Status != 409 {
		t.Fatalf("expected 409 BATCH_CHANGED after latest revision deletion, got: %v", err)
	}

	// Literal tag value round-trip (#项目 vs 项目) + empty-string tag untagged consistency
	if _, err := api.Store.state.Exec(`UPDATE notes SET tags_json='["#项目"]' WHERE name=?`, created[95]["name"]); err != nil {
		t.Fatal(err)
	}
	if _, err := api.Store.state.Exec(`UPDATE notes SET tags_json='[""]' WHERE name=?`, created[96]["name"]); err != nil {
		t.Fatal(err)
	}
	if err := api.Store.rebuildNativeProjection(t.Context()); err != nil {
		t.Fatal(err)
	}
	literalPage := mcpReadResult(t, api, token, "list_memos", map[string]any{"tags": []string{"#项目"}, "view": "compact"})
	if got := literalPage["notes"].([]any); len(got) != 1 || got[0].(map[string]any)["name"] != created[95]["name"] {
		t.Fatalf("literal #项目 tag filter failed: %v", literalPage)
	}

	// Index publish failure after state commit -> INDEX_NOT_READY -> rebuild -> idempotent replay without duplicate revision
	if _, err := api.Store.index.Exec(`CREATE TRIGGER reject_index_publish BEFORE INSERT ON memos
		WHEN NEW.name = '` + created[97]["name"].(string) + `' BEGIN SELECT RAISE(ABORT, 'index disk full'); END`); err != nil {
		t.Fatal(err)
	}
	replayOps := []map[string]any{{"name": created[97]["name"], "source_hash": created[97]["source_hash"], "add_tags": []string{"故障重放"}}}
	mcpReadError(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-index-fail-01", "batch_id": "index-fail-batch", "operations": replayOps,
	}, "INTERNAL")
	if !api.Store.projectionDirty.Load() {
		t.Fatal("expected projectionDirty after index publish failure")
	}
	if got := externalCall(api, "POST", "/mcp", token, `{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}`); got.Code != 503 || !strings.Contains(got.Body.String(), "INDEX_NOT_READY") {
		t.Fatalf("expected 503 INDEX_NOT_READY while dirty, got: %d %s", got.Code, got.Body)
	}
	if _, err := api.Store.index.Exec(`DROP TRIGGER reject_index_publish`); err != nil {
		t.Fatal(err)
	}
	if err := api.Store.rebuildNativeProjection(t.Context()); err != nil {
		t.Fatal(err)
	}
	replayedAfterRecovery := mcpReadResult(t, api, token, "batch_organize_notes", map[string]any{
		"idempotency_key": "batch-index-fail-01", "batch_id": "index-fail-batch", "operations": replayOps,
	})
	if replayedAfterRecovery["changed"] != float64(1) || replayedAfterRecovery["batch_id"] != "index-fail-batch" {
		t.Fatalf("unexpected post-recovery replay: %v", replayedAfterRecovery)
	}
	var revCount int
	if err := api.Store.state.QueryRow(`SELECT COUNT(*) FROM note_revisions WHERE batch_id='index-fail-batch'`).Scan(&revCount); err != nil || revCount != 1 {
		t.Fatalf("expected exactly 1 revision after post-recovery replay, got %d err=%v", revCount, err)
	}
}
