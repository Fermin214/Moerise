package moerise

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"time"

	"github.com/gofrs/flock"
)

func AcquireWriter(directory string) (*flock.Flock, error) {
	if err := os.MkdirAll(directory, 0700); err != nil {
		return nil, err
	}
	lock := flock.New(filepath.Join(directory, ".writer.lock"))
	ok, err := lock.TryLock()
	if err != nil {
		return nil, err
	}
	if !ok {
		lock.Close()
		return nil, errors.New("Another Moerise writer is using this data directory")
	}
	return lock, nil
}

type Manifest struct {
	Format             int               `json:"format"`
	AppVersion         string            `json:"app_version"`
	CreatedAt          string            `json:"created_at"`
	InstanceID         string            `json:"instance_id"`
	User               string            `json:"user"`
	StateSHA256        string            `json:"state_sha256"`
	InstanceKeysSHA256 string            `json:"instance_keys_sha256,omitempty"`
	Projection         string            `json:"projection"`
	Attachments        map[string]string `json:"attachments"`
}

func fileHash(path string) (string, error) {
	file, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer file.Close()
	digest := sha256.New()
	if _, err := io.Copy(digest, file); err != nil {
		return "", err
	}
	return hex.EncodeToString(digest.Sum(nil)), nil
}

func checkDatabase(path string) error {
	db, err := openDB(path, true)
	if err != nil {
		return err
	}
	defer db.Close()
	var check string
	if err := db.QueryRow("PRAGMA integrity_check").Scan(&check); err != nil {
		return err
	}
	if check != "ok" {
		return errors.New("backup database failed the integrity check")
	}
	rows, err := db.Query("PRAGMA foreign_key_check")
	if err != nil {
		return err
	}
	defer rows.Close()
	if rows.Next() {
		return errors.New("backup database contains invalid references")
	}
	return rows.Err()
}

func verifySnapshot(settings Settings, snapshot string) error {
	if err := checkDatabase(snapshot); err != nil {
		return err
	}
	db, err := openDB(snapshot, true)
	if err != nil {
		return err
	}
	defer db.Close()
	var instance, user string
	if err := db.QueryRow("SELECT instance_id,user_name FROM bindings").Scan(&instance, &user); err != nil {
		return errors.New("backup has no instance binding")
	}
	if (settings.Memos.InstanceID != "" && instance != settings.Memos.InstanceID) ||
		(settings.Memos.User != "" && user != settings.Memos.User) {
		return errors.New("backup belongs to another instance or author")
	}
	applied, err := appliedMigrations(db)
	if err != nil {
		return err
	}
	for version, checksum := range applied {
		body, err := migrationSQL("state", version)
		if err != nil || hashBytes(body) != checksum {
			return errors.New("backup schema is incompatible with this Moerise version")
		}
	}
	return nil
}

func Backup(settings Settings, output string) (Manifest, error) {
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return Manifest{}, err
	}
	defer lock.Close()
	return backupOffline(settings, output)
}

func backupOffline(settings Settings, output string) (Manifest, error) {
	if err := settings.loadBinding(); err != nil {
		return Manifest{}, err
	}
	source := filepath.Join(settings.StateDir, "state.sqlite3")
	if _, err := os.Stat(source); err != nil {
		return Manifest{}, errors.New("no state database exists")
	}
	db, err := openDB(source, false)
	if err != nil {
		return Manifest{}, err
	}
	defer db.Close()
	return backupSnapshot(settings, db, output)
}

func (s *Store) Backup(output string) (Manifest, error) {
	s.attachmentMu.RLock()
	defer s.attachmentMu.RUnlock()
	return backupSnapshot(s.Settings, s.state, output)
}

func backupSnapshot(settings Settings, db *sql.DB, output string) (Manifest, error) {
	var manifest Manifest
	keysLock, err := lockInstanceKeys(settings.StateDir)
	if err != nil {
		return manifest, err
	}
	defer keysLock.Close()
	destination, err := filepath.Abs(output)
	if err != nil {
		return manifest, err
	}
	if _, err := os.Lstat(destination); !os.IsNotExist(err) {
		return manifest, errors.New("backup destination already exists or cannot be accessed")
	}
	if err := os.MkdirAll(filepath.Dir(destination), 0700); err != nil {
		return manifest, err
	}
	temp, err := os.MkdirTemp(filepath.Dir(destination), filepath.Base(destination)+".partial-")
	if err != nil {
		return manifest, err
	}
	defer os.RemoveAll(temp)
	snapshot := filepath.Join(temp, "state.sqlite3")
	if _, err := db.Exec("VACUUM INTO ?", snapshot); err != nil {
		return manifest, err
	}
	if err := restrictPrivateFile(snapshot); err != nil {
		return manifest, err
	}
	if err := verifySnapshot(settings, snapshot); err != nil {
		return manifest, err
	}
	checksum, err := fileHash(snapshot)
	if err != nil {
		return manifest, err
	}
	attachments, err := snapshotAttachmentHashes(snapshot)
	if err != nil {
		return manifest, err
	}
	if err := copySnapshotAttachments(settings.StateDir, temp, attachments); err != nil {
		return manifest, err
	}
	manifest = Manifest{Format: 2, AppVersion: Version, CreatedAt: nowText(),
		InstanceID: settings.Memos.InstanceID, User: settings.Memos.User, StateSHA256: checksum,
		Projection: "rebuild-from-state", Attachments: attachments}
	if _, err := readInstanceKeys(settings.StateDir); err == nil {
		keys := filepath.Join(temp, instanceKeysFile)
		if err := copyFileAtomic(filepath.Join(settings.StateDir, instanceKeysFile), keys); err != nil {
			return manifest, err
		}
		manifest.InstanceKeysSHA256, err = fileHash(keys)
		if err != nil {
			return manifest, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return manifest, err
	}
	data, err := json.MarshalIndent(manifest, "", "  ")
	if err != nil {
		return manifest, err
	}
	if err := os.WriteFile(filepath.Join(temp, "manifest.json"), append(data, '\n'), 0600); err != nil {
		return manifest, err
	}
	return manifest, os.Rename(temp, destination)
}

func removeDatabase(path string) error {
	for _, suffix := range []string{"", "-wal", "-shm"} {
		if err := os.Remove(path + suffix); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	return nil
}

const (
	restoreCoreResetSQL = `UPDATE sync_state SET watermark = NULL, last_full = NULL, last_incremental = NULL,
			source_ok = 0, index_generation = NULL;
		DELETE FROM jobs WHERE kind = 'sync';
		DELETE FROM client_sessions;`
	restoreBotAndDeliveryResetSQL = `DELETE FROM bot_cursors WHERE kind='qq';
		INSERT OR REPLACE INTO bot_restore SELECT instance_id,CAST(round(unixepoch('subsec')*1000) AS INTEGER) FROM bindings;
		UPDATE bot_inbox SET phase='restored',body=NULL,error_code='STATE_RESTORED'
			WHERE phase IN ('pending','reply','sending');
		WITH interrupted AS (
			SELECT p.root_id, MIN(p.position) AS first FROM review_delivery_parts p
			JOIN notifications n ON n.id=p.notification_id
			WHERE n.status IN ('pending','running','unknown','failed') GROUP BY p.root_id
		)
		UPDATE notifications SET status='skipped', last_error='PART_INTERRUPTED'
			WHERE status='pending' AND id IN (
				SELECT p.notification_id FROM review_delivery_parts p JOIN interrupted batch
				ON batch.root_id=p.root_id AND p.position>batch.first
			);
		UPDATE notifications SET status = 'unknown', last_error = 'STATE_RESTORED'
			WHERE status IN ('pending', 'running');
		UPDATE notification_attempts SET outcome = 'unknown' WHERE outcome = 'running';
		UPDATE channel_events SET status = 'processed', payload = NULL,
			reply_status = CASE WHEN result_kind IS NULL THEN 'skipped' ELSE 'unknown' END, last_error = 'STATE_RESTORED'
			WHERE status IN ('pending', 'processing', 'processed');
		UPDATE notifications SET status = 'skipped', last_error = 'STATE_RESTORED' WHERE status = 'unknown'
			AND source_event IN (SELECT message_id FROM channel_events WHERE reply_status = 'skipped');`
)

func resetRestoredState(db *sql.DB, full bool) error {
	query := "BEGIN IMMEDIATE;\n" + restoreCoreResetSQL + "\n"
	var native bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_sessions')`).Scan(&native); err != nil {
		return err
	}
	if native {
		query += "DELETE FROM local_sessions;\n"
	}
	var hasTokens bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='api_tokens')`).Scan(&hasTokens); err != nil {
		return err
	}
	if hasTokens {
		query += `UPDATE api_tokens SET revoked_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE revoked_at IS NULL;` + "\n"
	}
	var hasOAuth bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='oauth_grants')`).Scan(&hasOAuth); err != nil {
		return err
	}
	if hasOAuth {
		query += `DELETE FROM oauth_codes;
		DELETE FROM oauth_tokens;
		DELETE FROM oauth_refresh_tokens;
		UPDATE oauth_grants SET revoked_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE revoked_at IS NULL;` + "\n"
	}
	if full {
		var compact bool
		if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='delivery_logs')`).Scan(&compact); err != nil {
			return err
		}
		if compact {
			query += `DELETE FROM bot_cursors WHERE kind='qq';
            INSERT OR REPLACE INTO bot_restore SELECT instance_id,CAST(round(unixepoch('subsec')*1000) AS INTEGER) FROM bindings;
            UPDATE bot_inbox SET phase='restored',body=NULL,error_code='STATE_RESTORED' WHERE phase IN ('pending','reply','sending');
            UPDATE delivery_logs SET status='failed',last_error='STATE_RESTORED' WHERE status IN ('pending','running');` + "\n"
		} else {
			query += restoreBotAndDeliveryResetSQL + "\n"
		}
	}
	query += "PRAGMA user_version = 0;\nCOMMIT;\nPRAGMA wal_checkpoint(TRUNCATE);\nPRAGMA journal_mode = DELETE;"
	_, err := db.Exec(query)
	return err
}

func RebuildIndex(settings Settings) error {
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err := settings.loadBinding(); err != nil {
		return err
	}
	state, err := openDBWithOptions(filepath.Join(settings.StateDir, "state.sqlite3"), "FULL", true, false, 1)
	if err != nil {
		return err
	}
	var mode string
	modeErr := state.QueryRow(`SELECT mode FROM instance_state WHERE instance_id=?`, settings.Memos.InstanceID).Scan(&mode)
	if err := errors.Join(modeErr, state.Close()); err != nil {
		return err
	}
	if mode != "ready" {
		return errors.New("the local state is awaiting Memos migration")
	}
	if err := removeDatabase(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil {
		return err
	}
	store, err := NewStore(settings)
	if err != nil {
		return err
	}
	defer store.Close()
	return store.recoverNativeProjection(context.Background())
}

const maxAutoMigrationBackups = 5

type RollbackResult struct {
	BackupPath            string
	SafetyPath            string
	CrossVersion          bool
	DowngradeVersion      string
	MaxSnapshotMigration  string
	MaxCurrentMigration   string
	CurrentKnownMigration string
}

type backupEntry struct {
	path    string
	name    string
	modTime time.Time
}

func autoBackupDir(settings Settings) string {
	return filepath.Join(settings.StateDir, "backups")
}

func listAutoBackups(dir string) ([]backupEntry, error) {
	entries, err := os.ReadDir(dir)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	result := []backupEntry{}
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() || !strings.HasPrefix(name, "auto-pre-") || !strings.HasSuffix(name, ".sqlite3") {
			continue
		}
		info, err := entry.Info()
		if err != nil || !info.Mode().IsRegular() {
			continue
		}
		result = append(result, backupEntry{
			path:    filepath.Join(dir, name),
			name:    name,
			modTime: info.ModTime(),
		})
	}
	slices.SortFunc(result, func(a, b backupEntry) int {
		if !a.modTime.Equal(b.modTime) {
			if a.modTime.After(b.modTime) {
				return -1
			}
			return 1
		}
		return strings.Compare(b.name, a.name)
	})
	return result, nil
}

func pruneAutoBackups(dir string, keep int) error {
	backups, err := listAutoBackups(dir)
	if err != nil || len(backups) <= keep {
		return err
	}
	for _, entry := range backups[keep:] {
		if err := os.Remove(entry.path); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	return nil
}

func maybeAutoBackupState(db *sql.DB, settings Settings) error {
	var exists bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='schema_migrations')`).Scan(&exists); err != nil || !exists {
		return err
	}
	versions, _, applied, err := inspectMigrations(db, "state")
	if err != nil || len(applied) == 0 {
		return nil
	}
	hasPending := false
	for _, version := range versions {
		if applied[version] == "" {
			hasPending = true
			break
		}
	}
	if !hasPending {
		return nil
	}
	dir := autoBackupDir(settings)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	tempPath := filepath.Join(dir, ".partial-auto-pre-"+newID()+".sqlite3")
	defer os.Remove(tempPath)
	if _, err := db.Exec("VACUUM INTO ?", tempPath); err != nil {
		return err
	}
	if err := restrictPrivateFile(tempPath); err != nil {
		return err
	}
	if err := checkDatabase(tempPath); err != nil {
		return err
	}
	dest := filepath.Join(dir, fmt.Sprintf("auto-pre-%s-%s.sqlite3", Version, time.Now().UTC().Format("20060102T150405.000000000Z")))
	if err := os.Rename(tempPath, dest); err != nil {
		return err
	}
	return pruneAutoBackups(dir, maxAutoMigrationBackups)
}

func resolveRollbackBackup(settings Settings, backup string) (string, error) {
	dir := autoBackupDir(settings)
	if backup == "" {
		entries, err := listAutoBackups(dir)
		if err != nil {
			return "", err
		}
		if len(entries) == 0 {
			return "", errors.New("no automatic pre-migration backup found")
		}
		return entries[0].path, nil
	}
	candidate := backup
	if filepath.Base(candidate) == candidate {
		if _, err := os.Stat(candidate); errors.Is(err, os.ErrNotExist) {
			candidate = filepath.Join(dir, candidate)
		}
	}
	abs, err := filepath.Abs(candidate)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(abs)
	if err != nil {
		return "", err
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("rollback backup path must be a file")
	}
	return abs, nil
}

func maxMigrationKey(applied map[string]string) string {
	maxVersion := ""
	for version := range applied {
		if version > maxVersion {
			maxVersion = version
		}
	}
	return maxVersion
}

func restrictPrivateFile(path string) error {
	if runtime.GOOS == "windows" {
		return nil
	}
	return os.Chmod(path, 0600)
}

func copyFileAtomic(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(dst), ".partial-copy-*.sqlite3")
	if err != nil {
		return errors.Join(err, in.Close())
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)
	_, copyErr := io.Copy(tmp, in)
	if err := errors.Join(copyErr, in.Close(), tmp.Sync(), tmp.Close()); err != nil {
		return err
	}
	if err := restrictPrivateFile(tmpPath); err != nil {
		return err
	}
	return os.Rename(tmpPath, dst)
}

func reserveRollbackSafetyCopy(settings Settings, liveState string) (string, error) {
	dir := autoBackupDir(settings)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	dest := filepath.Join(dir, fmt.Sprintf("pre-rollback-%s.sqlite3", time.Now().UTC().Format("20060102T150405.000000000Z")))
	tmpPath := filepath.Join(dir, ".partial-safety-"+newID()+".sqlite3")
	defer os.Remove(tmpPath)
	db, err := openDBWithOptions(liveState, "FULL", true, false, 1)
	if err != nil {
		return "", err
	}
	_, vacuumErr := db.Exec("VACUUM INTO ?", tmpPath)
	if err := errors.Join(vacuumErr, db.Close()); err != nil {
		return "", err
	}
	if err := restrictPrivateFile(tmpPath); err != nil {
		return "", err
	}
	if err := verifySnapshot(settings, tmpPath); err != nil {
		return "", fmt.Errorf("rollback safety copy: %w", err)
	}
	if err := os.Rename(tmpPath, dest); err != nil {
		return "", err
	}
	return dest, nil
}

func Rollback(settings Settings, backup, safety string, options ...RestoreOptions) (RollbackResult, error) {
	return rollback(settings, backup, safety, os.Rename, options...)
}

func rollback(settings Settings, backup, safety string, install func(string, string) error, options ...RestoreOptions) (RollbackResult, error) {
	var result RollbackResult
	entries, err := migrations.ReadDir("migrations/state")
	if err != nil {
		return result, err
	}
	knownVersions := map[string]string{}
	for _, entry := range entries {
		if !entry.IsDir() && strings.HasSuffix(entry.Name(), ".sql") {
			version := strings.TrimSuffix(entry.Name(), ".sql")
			knownVersions[version] = version
		}
	}
	knownMigration := maxMigrationKey(knownVersions)
	if backup != "" {
		info, err := os.Stat(backup)
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return result, err
		}
		if err == nil && info.IsDir() {
			if safety == "" {
				return result, errors.New("rollback of a backup directory requires --safety-backup")
			}
			db, err := openDB(filepath.Join(backup, "state.sqlite3"), true)
			if err != nil {
				return result, err
			}
			applied, err := appliedMigrations(db)
			if err := errors.Join(err, db.Close()); err != nil {
				return result, err
			}
			if err := Restore(settings, backup, safety, options...); err != nil {
				return result, err
			}
			result = RollbackResult{BackupPath: backup, SafetyPath: safety,
				MaxSnapshotMigration: maxMigrationKey(applied), CurrentKnownMigration: knownMigration}
			if result.MaxSnapshotMigration < knownMigration {
				result.CrossVersion = true
				if result.MaxSnapshotMigration == "012" {
					result.DowngradeVersion = "0.5.0"
				}
			}
			return result, nil
		}
	}
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return result, err
	}
	defer lock.Close()
	snapshot, err := resolveRollbackBackup(settings, backup)
	if err != nil {
		return result, err
	}
	if err := verifySnapshot(settings, snapshot); err != nil {
		return result, err
	}
	snapDB, err := openDB(snapshot, true)
	if err != nil {
		return result, err
	}
	snapApplied, snapErr := appliedMigrations(snapDB)
	snapCloseErr := snapDB.Close()
	if err := errors.Join(snapErr, snapCloseErr); err != nil {
		return result, err
	}
	if len(snapApplied) == 0 {
		return result, errors.New("rollback snapshot contains no applied migrations")
	}
	result.BackupPath = snapshot
	result.MaxSnapshotMigration = maxMigrationKey(snapApplied)
	result.CurrentKnownMigration = knownMigration

	statePath := filepath.Join(settings.StateDir, "state.sqlite3")
	if _, statErr := os.Stat(statePath); statErr == nil {
		curDB, err := openDBWithOptions(statePath, "FULL", true, false, 1)
		if err != nil {
			return result, err
		}
		curApplied, err := appliedMigrations(curDB)
		if err := errors.Join(err, curDB.Close()); err != nil {
			return result, err
		}
		result.MaxCurrentMigration = maxMigrationKey(curApplied)
		if result.MaxCurrentMigration >= "011" {
			if safety == "" {
				return result, errors.New("rollback requires --safety-backup to save the native state and attachments")
			}
			if _, err := backupOffline(settings, safety); err != nil {
				return result, err
			}
			result.SafetyPath = safety
		} else {
			safetyPath, err := reserveRollbackSafetyCopy(settings, statePath)
			if err != nil {
				return result, err
			}
			result.SafetyPath = safetyPath
		}
		if err := checkpointRollbackState(statePath); err != nil {
			return result, err
		}
	} else if !os.IsNotExist(statErr) {
		return result, statErr
	}
	if result.MaxSnapshotMigration >= "011" {
		return result, errors.New("native rollback requires the complete backup directory")
	}
	if result.MaxSnapshotMigration < result.CurrentKnownMigration ||
		(result.MaxCurrentMigration != "" && result.MaxSnapshotMigration < result.MaxCurrentMigration) {
		result.CrossVersion = true
		if result.MaxSnapshotMigration <= "007" {
			result.DowngradeVersion = "0.2.0"
		} else if result.MaxSnapshotMigration == "009" {
			result.DowngradeVersion = "0.3.0"
		} else if result.MaxSnapshotMigration == "010" {
			result.DowngradeVersion = "0.4.0"
		}
	}

	input, err := os.Open(snapshot)
	if err != nil {
		return result, err
	}
	tmpFile, err := os.CreateTemp(settings.StateDir, "state.rollback-*.sqlite3")
	if err != nil {
		return result, errors.Join(err, input.Close())
	}
	tempPath := tmpFile.Name()
	defer removeDatabase(tempPath)
	_, copyErr := io.Copy(tmpFile, input)
	if err := errors.Join(copyErr, input.Close(), tmpFile.Sync(), tmpFile.Close()); err != nil {
		return result, err
	}
	if err := restrictPrivateFile(tempPath); err != nil {
		return result, err
	}
	db, err := openDB(tempPath, false)
	if err != nil {
		return result, err
	}
	resetErr := resetRestoredState(db, result.MaxSnapshotMigration >= "003")
	closeErr := db.Close()
	if err := errors.Join(resetErr, closeErr); err != nil {
		return result, err
	}
	if err := checkDatabase(tempPath); err != nil {
		return result, err
	}
	if err := replaceStateDatabase(statePath, tempPath, install); err != nil {
		return result, err
	}
	if err := removeDatabase(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil {
		return result, err
	}
	return result, nil
}
