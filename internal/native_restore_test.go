package moerise

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestInterruptedRestoreReconcilesDatabaseAndAttachmentsOnStartup(t *testing.T) {
	for _, test := range []struct {
		name      string
		committed bool
	}{
		{name: "before database replacement"},
		{name: "after database replacement", committed: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			settings := nativeTestSettings(t)
			app := openTestApp(t, settings)
			writeNote := func(body string) string {
				t.Helper()
				hash := hashBytes([]byte(body))
				_, status, err := app.Records.Create(t.Context(), hash, CreateNote{
					Content: body, Attachments: []CreateAttachment{
						{Filename: "note.txt", Type: "text/plain", Content: []byte(body)},
					},
				})
				if err != nil || status != 201 {
					t.Fatalf("create note: %d %v", status, err)
				}
				return hash
			}
			newHash := writeNote("备份正文")
			app.Close()
			backup := filepath.Join(t.TempDir(), "backup")
			if _, err := Backup(settings, backup); err != nil {
				t.Fatal(err)
			}
			app = openTestApp(t, settings)
			oldHash := writeNote("备份后的正文")
			app.Close()
			staging, err := os.MkdirTemp(settings.StateDir, ".restore-")
			if err != nil {
				t.Fatal(err)
			}
			stagedState := filepath.Join(staging, "state.sqlite3")
			if err := copyFileAtomic(filepath.Join(backup, "state.sqlite3"), stagedState); err != nil {
				t.Fatal(err)
			}
			if err := copySnapshotAttachments(backup, staging, map[string]string{newHash: newHash}); err != nil {
				t.Fatal(err)
			}
			if err := writePendingRestore(settings.StateDir, pendingRestore{filepath.Base(staging), true}); err != nil {
				t.Fatal(err)
			}
			attachments := filepath.Join(settings.StateDir, "attachments")
			if err := os.Rename(attachments, filepath.Join(staging, "replaced-attachments")); err != nil {
				t.Fatal(err)
			}
			if err := os.Rename(filepath.Join(staging, "attachments"), attachments); err != nil {
				t.Fatal(err)
			}
			liveState := filepath.Join(settings.StateDir, "state.sqlite3")
			if test.committed {
				if err := os.Rename(stagedState, liveState); err != nil {
					t.Fatal(err)
				}
			}
			reopened := openTestApp(t, settings)
			hashes, err := snapshotAttachmentHashes(liveState)
			if err != nil {
				t.Fatal(err)
			}
			want := map[string]string{newHash: "备份正文"}
			if !test.committed {
				want[oldHash] = "备份后的正文"
			}
			files, err := os.ReadDir(attachments)
			if err != nil || len(files) != len(want) || len(hashes) != len(want) {
				t.Fatalf("attachment directory and database do not match: %v %v %v", files, hashes, err)
			}
			for hash, body := range want {
				content, err := os.ReadFile(filepath.Join(attachments, hash))
				if err != nil || string(content) != body || hashes[hash] != hash {
					t.Fatalf("attachment %s: %q %v", hash, content, err)
				}
			}
			var notes int
			if err := reopened.Store.state.QueryRow("SELECT COUNT(*) FROM notes").Scan(&notes); err != nil || notes != len(want) {
				t.Fatalf("restored notes: %d %v", notes, err)
			}
			for _, name := range []string{staging, filepath.Join(settings.StateDir, restoreMarkerName)} {
				if _, err := os.Stat(name); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("restore left %s: %v", name, err)
				}
			}
		})
	}
}

func TestInterruptedRestoreRejectsStartupWithMissingStaging(t *testing.T) {
	settings := nativeTestSettings(t)
	app := openTestApp(t, settings)
	app.Close()
	attachments := filepath.Join(settings.StateDir, "attachments")
	if err := os.MkdirAll(attachments, 0700); err != nil {
		t.Fatal(err)
	}
	blob := []byte("保留以便人工恢复")
	orphan := filepath.Join(attachments, hashBytes(blob))
	if err := os.WriteFile(orphan, blob, 0600); err != nil {
		t.Fatal(err)
	}
	if err := writePendingRestore(settings.StateDir, pendingRestore{".restore-missing", true}); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenApp(settings)
	if reopened != nil {
		reopened.Close()
	}
	if err == nil || !strings.Contains(err.Error(), "--safety-backup") {
		t.Fatalf("startup error = %v, want manual restore instructions", err)
	}
	if data, err := os.ReadFile(orphan); err != nil || string(data) != string(blob) {
		t.Fatalf("startup modified attachments: %q %v", data, err)
	}
}
