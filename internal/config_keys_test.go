package moerise

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
)

func TestManagedKeysConcurrentFirstLoad(t *testing.T) {
	settings := nativeTestSettings(t)
	settings.CursorSecret, settings.Web.StateEncryptionKey = "", ""
	const starts = 8
	type result struct {
		settings Settings
		err      error
	}
	results := make(chan result, starts)
	var workers sync.WaitGroup
	for range starts {
		workers.Go(func() {
			candidate := settings
			err := candidate.resolveInstanceKeys(true)
			results <- result{candidate, err}
		})
	}
	workers.Wait()
	close(results)
	keys, err := readInstanceKeys(settings.StateDir)
	if err != nil || keys.CursorSecret == "" || keys.StateEncryptionKey == "" {
		t.Fatalf("managed keys unavailable: %v", err)
	}
	for result := range results {
		if result.err != nil || result.settings.CursorSecret != keys.CursorSecret ||
			result.settings.Web.StateEncryptionKey != keys.StateEncryptionKey {
			t.Fatalf("first load did not reuse the installed keys: %v", result.err)
		}
	}
	if info, err := os.Stat(filepath.Join(settings.StateDir, instanceKeysFile)); err != nil ||
		runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
		t.Fatalf("managed key file has incorrect permissions: %v", err)
	}
}

func TestManagedKeysRespectDeploymentOverrides(t *testing.T) {
	settings := nativeTestSettings(t)
	explicit := settings.CursorSecret
	encryptionKey := settings.Web.StateEncryptionKey
	settings.Web.StateEncryptionKey = ""
	if err := settings.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	keys, err := readInstanceKeys(settings.StateDir)
	if err != nil || keys.CursorSecret != "" || keys.StateEncryptionKey != settings.Web.StateEncryptionKey {
		t.Fatalf("the managed file should contain only the missing key: %v", err)
	}
	settings.CursorSecret = ""
	if err := settings.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	if settings.CursorSecret == "" || settings.CursorSecret == explicit || settings.Web.StateEncryptionKey != keys.StateEncryptionKey {
		t.Fatal("adding the cursor secret changed the saved encryption key")
	}
	settings.CursorSecret = explicit
	settings.Web.StateEncryptionKey = encryptionKey
	if err := settings.resolveInstanceKeys(true); err != nil || settings.CursorSecret != explicit || settings.Web.StateEncryptionKey != encryptionKey {
		t.Fatalf("managed file overrode explicit keys: %v", err)
	}
}

func TestManagedKeysProtectExistingCiphertext(t *testing.T) {
	settings := nativeTestSettings(t)
	settings.CursorSecret, settings.Web.StateEncryptionKey = "", ""
	config := filepath.Join(settings.StateDir, "config.json")
	data, err := json.Marshal(map[string]any{
		"state_dir": settings.StateDir, "index_dir": settings.IndexDir,
		"web": map[string]any{"enabled": true, "public_origin": settings.Web.PublicOrigin},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(config, data, 0600); err != nil {
		t.Fatal(err)
	}
	legacy := settings
	legacy.Web.Enabled = false
	legacy.CursorSecret = strings.Repeat("c", 40)
	if err := testStore(t, legacy).Close(); err != nil {
		t.Fatal(err)
	}
	resolved, err := LoadSettings(config)
	if err != nil {
		t.Fatalf("unencrypted state did not upgrade: %v", err)
	}
	if err := testStore(t, resolved).Close(); err != nil {
		t.Fatal(err)
	}
	keyPath := filepath.Join(settings.StateDir, instanceKeysFile)
	if err := os.Remove(keyPath); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadSettings(config); !errors.Is(err, missingStateKey) {
		t.Fatalf("expected the original key to be required: %v", err)
	}
	if _, err := os.Stat(keyPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("startup regenerated keys for encrypted state: %v", err)
	}
}

func TestManagedKeysBackupAndRestore(t *testing.T) {
	settings := nativeTestSettings(t)
	settings.CursorSecret, settings.Web.StateEncryptionKey = "", ""
	source := settings
	source.Timezone = "Asia/Tokyo"
	if err := source.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	store := testStore(t, source)
	backup := filepath.Join(t.TempDir(), "backup")
	manifest, err := store.Backup(backup)
	if err != nil || manifest.InstanceKeysSHA256 == "" {
		t.Fatalf("backup omitted managed keys: %v", err)
	}
	target := settings
	target.StateDir, target.IndexDir = t.TempDir(), t.TempDir()
	replaced := target
	if err := replaced.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	safety := filepath.Join(t.TempDir(), "replaced")
	wrong := target
	wrong.Web.StateEncryptionKey = replaced.Web.StateEncryptionKey
	if err := Restore(wrong, backup, safety); err == nil {
		t.Fatal("restore accepted the wrong explicit key")
	}
	keys, err := readInstanceKeys(target.StateDir)
	if err != nil || keys.StateEncryptionKey != replaced.Web.StateEncryptionKey {
		t.Fatalf("failed restore changed target keys: %v", err)
	}
	if err := Restore(target, backup, safety); err != nil {
		t.Fatal(err)
	}
	keys, err = readInstanceKeys(safety)
	if err != nil || keys.StateEncryptionKey != replaced.Web.StateEncryptionKey {
		t.Fatalf("safety copy omitted the replaced keys: %v", err)
	}
	if err := target.loadBinding(); err != nil {
		t.Fatal(err)
	}
	if err := target.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	target, err = loadPersistedProduct(target)
	if err != nil || target.Timezone != source.Timezone || target.CursorSecret != source.CursorSecret {
		t.Fatalf("restored state did not load with its saved keys: %v", err)
	}
}

func TestManagedKeysRestoredAfterInstallFailure(t *testing.T) {
	target := nativeTestSettings(t)
	target.CursorSecret = ""
	if err := target.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	stage := t.TempDir()
	incoming := target
	incoming.StateDir, incoming.CursorSecret = stage, ""
	if err := incoming.resolveInstanceKeys(true); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(stage, "attachments"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := installNativeBackup(target, stage); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected install to fail on missing database: %v", err)
	}
	keys, err := readInstanceKeys(target.StateDir)
	if err != nil || keys.CursorSecret != target.CursorSecret {
		t.Fatalf("failed install did not roll back the managed file: %v", err)
	}
}
