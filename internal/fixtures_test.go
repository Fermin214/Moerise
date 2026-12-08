package moerise

import (
	"context"
	"database/sql"
	"testing"
)

func openTestApp(t *testing.T, settings Settings) *App {
	t.Helper()
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	return app
}

func writeTestNote(t *testing.T, store *Store, raw map[string]any, files ...CreateAttachment) storedNote {
	t.Helper()
	memo, err := normalizeMemo(raw)
	if err != nil {
		t.Fatal(err)
	}
	memo.Creator = store.Settings.Memos.User
	note := storedNote{Memo: memo, SourceKind: "import", Extras: "{}"}
	if _, err := store.appendNativeAttachments(&note, note.Name, files, nil); err != nil {
		t.Fatal(err)
	}
	ctx := t.Context()
	if err := transactionContext(ctx, store.state, func(tx *sql.Tx) error {
		if err := tx.QueryRowContext(ctx, `SELECT coalesce(max(revision),0) FROM notes WHERE instance_id=? AND user_name=? AND name=?`,
			store.Settings.Memos.InstanceID, store.Settings.Memos.User, note.Name).Scan(&note.Revision); err != nil {
			return err
		}
		refreshNativeHash(&note)
		return store.writeNativeNote(ctx, tx, &note)
	}); err != nil {
		t.Fatal(err)
	}
	if err := store.publishNativeNotes(ctx, []storedNote{note}); err != nil {
		t.Fatal(err)
	}
	return note
}

func reviewAppFixture(t *testing.T, settings Settings, count int) *App {
	t.Helper()
	app := openTestApp(t, settings)
	for _, raw := range reviewTestMemos(count) {
		writeTestNote(t, app.Store, raw)
	}
	return app
}

type testSource struct {
	identity func(context.Context) (string, error)
	get      func(context.Context, string) (*Memo, error)
}

func (s testSource) Identity(ctx context.Context) (string, error) {
	if s.identity != nil {
		return s.identity(ctx)
	}
	return Version, ctx.Err()
}

func (s testSource) Get(ctx context.Context, name string) (*Memo, error) {
	if s.get != nil {
		return s.get(ctx, name)
	}
	return nil, ctx.Err()
}

func memoTestSource(memos map[string]map[string]any) testSource {
	return testSource{get: func(ctx context.Context, name string) (*Memo, error) {
		return testSourceMemo(ctx, memos[name])
	}}
}

func testSourceMemo(ctx context.Context, raw map[string]any) (*Memo, error) {
	if raw == nil || ctx.Err() != nil {
		return nil, ctx.Err()
	}
	memo, err := normalizeMemo(raw)
	return &memo, err
}

func sourceFixture(t *testing.T, memos map[string]map[string]any) (*Store, Source) {
	t.Helper()
	settings := testSettings(t)
	store := testStore(t, settings)
	for _, memo := range memos {
		refreshIndexMemo(t, store, memo)
	}
	return store, memoTestSource(memos)
}
