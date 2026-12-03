package moerise

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestPhase1SyncNotesConvergenceAndResetTriggers(t *testing.T) {
	api, settings := clientFixture(t)
	cookie, _ := settingsSession(t, api)
	capResp := clientCall(api, "GET", "/api/app/v1/capabilities", "", nil, "", "")
	var caps struct {
		Sync struct {
			Notes bool `json:"notes"`
		} `json:"sync"`
	}
	if capResp.Code != 200 || json.Unmarshal(capResp.Body.Bytes(), &caps) != nil || !caps.Sync.Notes {
		t.Fatalf("missing sync capability: %d %s", capResp.Code, capResp.Body.String())
	}

	store := api.app.Store
	expected := map[string]string{}
	for i := range 120 {
		id := fmt.Sprintf("n-%03d", i)
		raw := rawMemo(id, fmt.Sprintf("body %03d", i))
		raw["createTime"] = time.Date(2026, 1, 1, 0, i, 0, 0, time.UTC).Format(time.RFC3339)
		writeTestNote(t, store, raw)
		expected["memos/"+id] = raw["content"].(string)
	}

	fetch := func(cursor string, limit int) SyncNotesResponse {
		url := fmt.Sprintf("/api/app/v1/sync/notes?limit=%d", limit)
		if cursor != "" {
			url += "&cursor=" + cursor
		}
		resp := clientCall(api, "GET", url, "", cookie, "", "")
		if resp.Code != 200 {
			t.Fatalf("sync/notes %s: %d %s", url, resp.Code, resp.Body.String())
		}
		var out SyncNotesResponse
		if err := json.Unmarshal(resp.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out
	}

	replica := map[string]string{}
	apply := func(res SyncNotesResponse) {
		for _, item := range res.Items {
			replica[item.Name] = item.Content
		}
		for _, del := range res.Deleted {
			delete(replica, del)
		}
	}

	page1 := fetch("", 50)
	if page1.Mode != "full" || !page1.HasMore || len(page1.Items) != 50 {
		t.Fatalf("unexpected page1: mode=%s more=%v len=%d", page1.Mode, page1.HasMore, len(page1.Items))
	}
	apply(page1)

	mutated := rawMemo("n-005", "edited during full sync")
	mutated["createTime"] = time.Date(2026, 1, 1, 0, 5, 0, 0, time.UTC).Format(time.RFC3339)
	writeTestNote(t, store, mutated)
	expected["memos/n-005"] = "edited during full sync"
	removed, err := api.app.Notes.Get(t.Context(), "memos/n-110")
	if err != nil {
		t.Fatal(err)
	}
	if err := api.app.Notes.Delete(t.Context(), removed.Name, removed.SourceHash); err != nil {
		t.Fatal(err)
	}
	delete(expected, "memos/n-110")
	added := rawMemo("n-120", "created during full sync")
	added["createTime"] = time.Date(2026, 2, 1, 0, 0, 0, 0, time.UTC).Format(time.RFC3339)
	writeTestNote(t, store, added)
	expected["memos/n-120"] = "created during full sync"

	cursor := page1.NextCursor
	for range 5 {
		page := fetch(cursor, 50)
		if page.Mode == "reset" {
			t.Fatal("mid-sync delta unexpectedly triggered reset")
		}
		apply(page)
		cursor = page.NextCursor
		if !page.HasMore {
			break
		}
	}
	delta := fetch(cursor, 50)
	if delta.Mode != "delta" {
		t.Fatalf("expected delta follow-up, got %s", delta.Mode)
	}
	apply(delta)
	cursor = delta.NextCursor

	for i := range 3 {
		m := rawMemo(fmt.Sprintf("d-%d", i), fmt.Sprintf("delta %d", i))
		writeTestNote(t, store, m)
		expected[fmt.Sprintf("memos/d-%d", i)] = m["content"].(string)
	}
	d1 := fetch(cursor, 2)
	if d1.Mode != "delta" || !d1.HasMore || len(d1.Items) != 2 {
		t.Fatalf("expected paginated delta p1: %+v", d1)
	}
	_ = fetch(cursor, 2)
	apply(d1)
	input := CreateNote{Content: "mid-delta create"}
	created, status, err := api.app.Records.Create(t.Context(), "d-3", input)
	if err != nil || status != 201 {
		t.Fatalf("create during delta: status=%d err=%v", status, err)
	}
	expected[created.Name] = input.Content
	d2 := fetch(d1.NextCursor, 2)
	apply(d2)
	d3 := fetch(d2.NextCursor, 2)
	apply(d3)
	if !reflect.DeepEqual(replica, expected) {
		t.Fatalf("replica diverged from saved notes: got=%d want=%d", len(replica), len(expected))
	}

	if _, err := store.index.Exec(`UPDATE projection_meta SET min_change_seq = ?`, store.MaxChangeSeqNoErr()+1); err != nil {
		t.Fatal(err)
	}
	expired := fetch(d3.NextCursor, 50)
	if expired.Mode != "reset" {
		t.Fatalf("expected reset on expired delta min_change_seq, got %s", expired.Mode)
	}
	if _, err := store.index.Exec(`UPDATE projection_meta SET min_change_seq = 1`); err != nil {
		t.Fatal(err)
	}
	fullWithMinSeq := fetch("", 50)
	fullP2 := fetch(fullWithMinSeq.NextCursor, 50)
	if fullP2.Mode != "full" {
		t.Fatalf("multi-page full sync loop on non-zero min_change_seq: %s", fullP2.Mode)
	}

	api.app.Close()
	if err := os.Remove(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	api = NewClientAPI(openTestApp(t, settings))
	const resetPageSize = 50
	afterRebuild := fetch(d3.NextCursor, resetPageSize)
	if afterRebuild.Mode != "reset" || afterRebuild.SyncGeneration == d3.SyncGeneration {
		t.Fatalf("expected reset after rebuild-index: %+v", afterRebuild)
	}
	clear(replica)
	apply(afterRebuild)
	page := afterRebuild
	for remaining := (len(expected) - 1) / resetPageSize; page.HasMore && remaining > 0; remaining-- {
		page = fetch(page.NextCursor, resetPageSize)
		if page.Mode != "reset" || page.SyncGeneration != afterRebuild.SyncGeneration {
			t.Fatalf("expected reset continuation in the rebuilt generation: %+v", page)
		}
		apply(page)
	}
	if page.HasMore || !reflect.DeepEqual(replica, expected) {
		t.Fatalf("rebuilt replica diverged from saved notes: got=%d want=%d more=%t", len(replica), len(expected), page.HasMore)
	}
}

func (s *Store) MaxChangeSeqNoErr() int64 {
	seq, _ := s.MaxChangeSeq()
	return seq
}

func seedV020StateDB(settings Settings) error {
	if err := os.MkdirAll(settings.StateDir, 0700); err != nil {
		return err
	}
	db, err := openDB(filepath.Join(settings.StateDir, "state.sqlite3"), false)
	if err != nil {
		return err
	}
	defer db.Close()
	if _, err := db.Exec(`PRAGMA journal_mode = WAL;
		CREATE TABLE IF NOT EXISTS schema_migrations
		(version TEXT PRIMARY KEY, checksum TEXT NOT NULL, applied_at TEXT NOT NULL)`); err != nil {
		return err
	}
	for _, version := range []string{"001", "002", "003", "004", "005", "006", "007"} {
		body, err := migrationSQL("state", version)
		if err != nil {
			return err
		}
		if err := transaction(db, func(tx *sql.Tx) error {
			if _, err := tx.Exec(string(body)); err != nil {
				return err
			}
			_, err := tx.Exec("INSERT INTO schema_migrations VALUES (?, ?, ?)", version, hashBytes(body), nowText())
			return err
		}); err != nil {
			return err
		}
	}
	_, err = db.Exec("INSERT OR IGNORE INTO bindings VALUES (?, ?, ?, ?)",
		settings.Memos.InstanceID, settings.Memos.BaseURL, settings.Memos.User, nowText())
	return err
}

func runPhase1AutoBackupAndRollback(t *testing.T) {
	t.Helper()
	root := t.TempDir()
	settings := testSettings(t)
	settings.StateDir = filepath.Join(root, "state")
	settings.IndexDir = filepath.Join(root, "index")
	if err := os.MkdirAll(settings.StateDir, 0700); err != nil {
		t.Fatal(err)
	}
	cfgPath := filepath.Join(root, "config.json")
	cfgBytes, _ := json.Marshal(settings)
	if err := os.WriteFile(cfgPath, cfgBytes, 0600); err != nil {
		t.Fatal(err)
	}

	if err := seedV020StateDB(settings); err != nil {
		t.Fatal(err)
	}

	preUpgradeDB, err := openDB(filepath.Join(settings.StateDir, "state.sqlite3"), false)
	if err != nil {
		t.Fatal(err)
	}
	_, err = preUpgradeDB.Exec(`INSERT INTO notifications
		(id, instance_id, user_name, channel_key, logical_key, kind, local_date, status, platform_uuid, available_at, created_at, updated_at)
		VALUES ('n-pending', ?, ?, 'tg:1', 'lk-1', 'review', '2026-10-30', 'pending', 'pu-1', 0, '2026-10-30T00:00:00Z', '2026-10-30T00:00:00Z')`,
		settings.Memos.InstanceID, settings.Memos.User)
	if err := errors.Join(err, preUpgradeDB.Close()); err != nil {
		t.Fatal(err)
	}

	const originalBackup = "pre-v020.sqlite3"
	for i := range 7 {
		stateDB, err := openDB(filepath.Join(settings.StateDir, "state.sqlite3"), false)
		if err != nil {
			t.Fatal(err)
		}
		_, err = stateDB.Exec(`DELETE FROM schema_migrations WHERE version = '008'`)
		if err := errors.Join(err, stateDB.Close()); err != nil {
			t.Fatal(err)
		}
		upgraded, err := NewStore(settings)
		if err != nil {
			t.Fatalf("upgrade run %d failed: %v", i, err)
		}
		if err := upgraded.Close(); err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			backups, err := listAutoBackups(autoBackupDir(settings))
			if err != nil || len(backups) != 1 {
				t.Fatalf("initial backup: %v", err)
			}
			body, err := os.ReadFile(backups[0].path)
			if err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(filepath.Join(autoBackupDir(settings), originalBackup), body, 0600); err != nil {
				t.Fatal(err)
			}
		}
		time.Sleep(2 * time.Millisecond)
	}
	entries, err := listAutoBackups(autoBackupDir(settings))
	if err != nil || len(entries) != maxAutoMigrationBackups {
		t.Fatalf("expected max %d auto backups retained, got %d (%v)", maxAutoMigrationBackups, len(entries), err)
	}

	t.Chdir(root)
	for _, prefix := range []string{"./", "." + string(os.PathSeparator)} {
		if _, err := resolveRollbackBackup(settings, prefix+originalBackup); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("explicit backup path %q: %v", prefix+originalBackup, err)
		}
	}
	res, err := Rollback(settings, originalBackup, filepath.Join(t.TempDir(), "safety"))
	if err != nil || !res.CrossVersion || res.DowngradeVersion != "0.2.0" || res.MaxSnapshotMigration != "007" {
		t.Fatalf("rollback result unexpected: %+v err=%v", res, err)
	}
	if _, err := os.Stat(filepath.Join(settings.IndexDir, "index.sqlite3")); !os.IsNotExist(err) {
		t.Fatal("rollback did not clear index.sqlite3")
	}
	postRollbackDB, err := openDB(filepath.Join(settings.StateDir, "state.sqlite3"), true)
	if err != nil {
		t.Fatal(err)
	}
	defer postRollbackDB.Close()
	var notifStatus, notifErr string
	var restoreCount int
	if err := postRollbackDB.QueryRow(`SELECT status, COALESCE(last_error, '') FROM notifications WHERE id = 'n-pending'`).Scan(&notifStatus, &notifErr); err != nil {
		t.Fatal(err)
	}
	if err := postRollbackDB.QueryRow(`SELECT COUNT(*) FROM bot_restore WHERE instance_id = ?`, settings.Memos.InstanceID).Scan(&restoreCount); err != nil {
		t.Fatal(err)
	}
	applied, err := appliedMigrations(postRollbackDB)
	if err := errors.Join(err, postRollbackDB.Close()); err != nil {
		t.Fatal(err)
	}
	if notifStatus != "unknown" || notifErr != "STATE_RESTORED" || restoreCount != 1 {
		t.Fatalf("rollback did not reset notification/bot restore state: status=%s err=%s restores=%d", notifStatus, notifErr, restoreCount)
	}
	if applied["007"] == "" || applied["008"] != "" {
		t.Fatalf("unexpected migrations after rollback: %+v", applied)
	}
	if err := checkDatabase(filepath.Join(settings.StateDir, "state.sqlite3")); err != nil {
		t.Fatalf("state integrity check after rollback failed: %v", err)
	}

	reupgraded, err := NewStore(settings)
	if err != nil {
		t.Fatalf("upgrade after rollback failed: %v", err)
	}
	defer reupgraded.Close()
	if err := checkDatabase(filepath.Join(settings.StateDir, "state.sqlite3")); err != nil {
		t.Fatalf("reupgraded state integrity: %v", err)
	}
}

func TestAutoBackupRotationAndRollback(t *testing.T) {
	runPhase1AutoBackupAndRollback(t)
}

func TestPhase1Index004TagBackfillAndKeywordPaginationPast300(t *testing.T) {
	settings := testSettings(t)
	indexPath := filepath.Join(settings.IndexDir, "index.sqlite3")
	if err := os.MkdirAll(settings.IndexDir, 0700); err != nil {
		t.Fatal(err)
	}
	legacyDB, err := openDB(indexPath, false)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := legacyDB.Exec(`PRAGMA journal_mode = WAL;
		CREATE TABLE IF NOT EXISTS schema_migrations (version TEXT PRIMARY KEY, checksum TEXT NOT NULL, applied_at TEXT NOT NULL)`); err != nil {
		t.Fatal(err)
	}
	for _, v := range []string{"001", "002", "003"} {
		sqlBytes, readErr := migrationSQL("index", v)
		if readErr != nil {
			t.Fatal(readErr)
		}
		if _, execErr := legacyDB.Exec(string(sqlBytes)); execErr != nil {
			t.Fatal(execErr)
		}
		if _, execErr := legacyDB.Exec(`INSERT INTO schema_migrations(version, checksum, applied_at) VALUES (?, ?, ?)`, v, hashBytes(sqlBytes), nowText()); execErr != nil {
			t.Fatal(execErr)
		}
	}
	legacyMemo := rawMemo("legacy-tags", "body with tags")
	legacyMemo["tags"] = []string{"work", "中文", "123"}
	payload, _ := json.Marshal(map[string]any{
		"name":        legacyMemo["name"],
		"creator":     legacyMemo["creator"],
		"content":     legacyMemo["content"],
		"state":       legacyMemo["state"],
		"visibility":  legacyMemo["visibility"],
		"create_time": legacyMemo["createTime"],
		"update_time": legacyMemo["updateTime"],
		"tags":        legacyMemo["tags"],
	})
	if _, err := legacyDB.Exec(`INSERT INTO memos(instance_id, user_name, name, state, update_time, source_hash, content_hash, payload_json, observed_at)
		VALUES (?, ?, ?, 'NORMAL', '2026-01-01T00:00:00Z', 'sh-legacy', 'ch-legacy', ?, '2026-01-01T00:00:00Z')`,
		settings.Memos.InstanceID, settings.Memos.User, "memos/legacy-tags", string(payload)); err != nil {
		t.Fatal(err)
	}
	if err := legacyDB.Close(); err != nil {
		t.Fatal(err)
	}

	store, err := NewStore(settings)
	if err != nil {
		t.Fatalf("upgrading non-empty pre-004 index failed: %v", err)
	}
	defer func() { _ = store.Close() }()
	var backfilled []string
	rows, err := store.indexReader().Query(`SELECT tag FROM memo_tags WHERE memo_name = 'memos/legacy-tags' ORDER BY tag`)
	if err != nil {
		t.Fatal(err)
	}
	for rows.Next() {
		var tag string
		if err := rows.Scan(&tag); err != nil {
			t.Fatal(err)
		}
		backfilled = append(backfilled, tag)
	}
	_ = rows.Close()
	if !reflect.DeepEqual(backfilled, []string{"123", "work", "中文"}) {
		t.Fatalf("unexpected memo_tags backfill: %v", backfilled)
	}

	const total = 305
	for index := range total {
		text := fmt.Sprintf("kwneedle note %03d", index)
		if index == 0 {
			text += "\n\n" + strings.Repeat("extra kwneedle paragraph\n\n", 8)
		}
		writeTestNote(t, store, rawMemo(fmt.Sprintf("kw-%03d", index), text))
	}
	source := nativeSource{store}
	search := NewSearchService(store, source, nil)
	notes := NewNoteService(settings, store, source)
	var seen []string
	var firstToken string
	req := ClientSearchRequest{Query: "kwneedle", Mode: "keyword", State: "NORMAL", PageSize: 100}
	for {
		page, err := search.ClientPage(t.Context(), notes, req)
		if err != nil {
			t.Fatalf("keyword page err: %v", err)
		}
		for _, n := range page.Notes {
			seen = append(seen, n.Name)
		}
		if page.NextPageToken == "" {
			break
		}
		if firstToken == "" {
			firstToken = page.NextPageToken
		}
		req.PageToken = page.NextPageToken
	}
	if len(seen) != total {
		t.Fatalf("keyword search pagination truncated: got %d want %d", len(seen), total)
	}
	var legacyCursor clientSearchCursor
	if err := notes.readCursorLimit(firstToken, &legacyCursor, clientSearchTokenBytes); err != nil {
		t.Fatal(err)
	}
	legacyCursor.Offset = 0
	legacyCursor.Sources = []clientSearchSource{{Name: "memos/kw-000", Hash: "legacy-hash"}}
	legacyReq := ClientSearchRequest{Query: "kwneedle", Mode: "keyword", State: "NORMAL", PageSize: 100, PageToken: notes.signCursor(legacyCursor)}
	if _, err := search.ClientPage(t.Context(), notes, legacyReq); errorCode(err) != "INVALID_PAGE_TOKEN" {
		t.Fatalf("legacy keyword cursor with Sources must be rejected, got: %v", err)
	}
}
