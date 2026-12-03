package moerise

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestLegacyRollbackPreservesWALOnFailedReplacement(t *testing.T) {
	for _, invalidSafety := range []bool{false, true} {
		name := "replacementFails"
		if invalidSafety {
			name = "safetyVerificationFails"
		}
		t.Run(name, func(t *testing.T) {
			settings := testSettings(t)
			source := filepath.Join(t.TempDir(), "state.sqlite3")
			db, err := openDB(source, false)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = db.Close() })
			if _, err := db.Exec(`CREATE TABLE schema_migrations` +
				` (version TEXT PRIMARY KEY, checksum TEXT NOT NULL, applied_at TEXT NOT NULL)`); err != nil {
				t.Fatal(err)
			}
			for _, version := range []string{"001", "002", "003", "004", "005", "006", "007"} {
				body, err := migrationSQL("state", version)
				if err != nil {
					t.Fatal(err)
				}
				if _, err := db.Exec(string(body)); err != nil {
					t.Fatal(err)
				}
				if _, err := db.Exec(`INSERT INTO schema_migrations VALUES (?, ?, ?)`, version, hashBytes(body), nowText()); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := db.Exec(`INSERT INTO bindings VALUES (?, ?, ?, ?)`, settings.Memos.InstanceID,
				settings.Memos.BaseURL, settings.Memos.User, nowText()); err != nil {
				t.Fatal(err)
			}
			if _, err := db.Exec(`CREATE TABLE rollback_marker (value TEXT); PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0;`); err != nil {
				t.Fatal(err)
			}
			snapshot := filepath.Join(t.TempDir(), "legacy.sqlite3")
			if _, err := db.Exec("VACUUM INTO ?", snapshot); err != nil {
				t.Fatal(err)
			}
			if _, err := db.Exec(`INSERT INTO rollback_marker VALUES ('已提交到 WAL')`); err != nil {
				t.Fatal(err)
			}
			if invalidSafety {
				if _, err := db.Exec(`UPDATE bindings SET user_name = 'users/other'`); err != nil {
					t.Fatal(err)
				}
			}
			if err := os.MkdirAll(settings.StateDir, 0700); err != nil {
				t.Fatal(err)
			}
			state := filepath.Join(settings.StateDir, "state.sqlite3")
			for _, suffix := range []string{"", "-wal", "-shm"} {
				if err := copyFileAtomic(source+suffix, state+suffix); err != nil {
					t.Fatal(err)
				}
			}
			replacementErr := errors.New("replacement denied")
			called := false
			result, err := rollback(settings, snapshot, "", func(_, destination string) error {
				called = true
				if _, err := os.Stat(destination + "-wal"); !errors.Is(err, os.ErrNotExist) {
					t.Error("WAL was not staged before replacement")
				}
				assertRollbackMarker(t, destination, true)
				return replacementErr
			})
			if invalidSafety {
				if err == nil || called || result.SafetyPath != "" {
					t.Fatalf("invalid safety copy allowed replacement: %v, %+v", err, result)
				}
			} else {
				if !called || !errors.Is(err, replacementErr) {
					t.Fatalf("expected replacement failure: %v", err)
				}
				assertRollbackMarker(t, result.SafetyPath, true)
			}
			assertRollbackMarker(t, state, false)
		})
	}
}

func assertRollbackMarker(t *testing.T, path string, immutable bool) {
	t.Helper()
	db, err := openDBWithOptions(path, "FULL", true, immutable, 1)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var content string
	if err := db.QueryRow(`SELECT value FROM rollback_marker`).Scan(&content); err != nil || content != "已提交到 WAL" {
		t.Fatalf("WAL commit missing at %s: %q %v", path, content, err)
	}
}
