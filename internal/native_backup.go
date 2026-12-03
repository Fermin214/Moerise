package moerise

import (
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"strings"
)

func snapshotAttachmentHashes(snapshot string) (map[string]string, error) {
	digests := map[string]string{}
	db, err := openDB(snapshot, true)
	if err != nil {
		return nil, err
	}
	defer db.Close()
	var exists bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='note_attachments')`).Scan(&exists); err != nil || !exists {
		return digests, err
	}
	query := `SELECT DISTINCT storage_key,sha256 FROM note_attachments`
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='note_revisions')`).Scan(&exists); err != nil {
		return nil, err
	}
	if exists {
		query += ` UNION SELECT json_extract(f.value,'$.sha256'),json_extract(f.value,'$.sha256')
			FROM note_revisions r,json_each(r.before_attachments_json) f WHERE f.type='object'`
	}
	rows, err := db.Query(query)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var key, digest string
		if err := rows.Scan(&key, &digest); err != nil {
			return nil, err
		}
		if !validSourceHash(key) || key != digest {
			return nil, errors.New("invalid attachment digest in snapshot")
		}
		digests[key] = digest
	}
	return digests, rows.Err()
}

func copySnapshotAttachments(source, destination string, hashes map[string]string) error {
	input := filepath.Join(source, "attachments")
	output := filepath.Join(destination, "attachments")
	if err := os.MkdirAll(output, 0700); err != nil {
		return err
	}
	for key, hash := range hashes {
		from, to := filepath.Join(input, key), filepath.Join(output, key)
		info, err := os.Lstat(from)
		if err != nil || !info.Mode().IsRegular() {
			return fmt.Errorf("attachment %s is missing or invalid", key)
		}
		if err := copyFileAtomic(from, to); err != nil {
			return err
		}
		checksum, err := fileHash(to)
		if err != nil || checksum != hash {
			return fmt.Errorf("attachment %s failed SHA-256 verification", key)
		}
	}
	return nil
}

type RestoreOptions struct {
	ConfirmUnreadableState bool
}

func Restore(settings Settings, source, safety string, options ...RestoreOptions) error {
	if safety == "" {
		return errors.New("restore requires --safety-backup")
	}
	if settings.InstanceID != "" {
		settings.Memos.InstanceID = settings.InstanceID
	}
	if err := checkSafetyPath(settings.StateDir, safety); err != nil {
		return err
	}
	data, err := os.ReadFile(filepath.Join(source, "manifest.json"))
	if err != nil {
		return err
	}
	var manifest Manifest
	if err := json.Unmarshal(data, &manifest); err != nil || manifest.Format != 2 {
		return errors.New("restore requires a format 2 backup")
	}
	if !instancePattern.MatchString(manifest.InstanceID) || !userPattern.MatchString(manifest.User) {
		return errors.New("backup manifest has no valid instance binding")
	}
	if (settings.Memos.InstanceID != "" && settings.Memos.InstanceID != manifest.InstanceID) ||
		(settings.Memos.User != "" && settings.Memos.User != manifest.User) {
		return errors.New("backup belongs to another instance or author")
	}
	settings.Memos.InstanceID, settings.Memos.User = manifest.InstanceID, manifest.User
	snapshot := filepath.Join(source, "state.sqlite3")
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	confirmUnreadable := len(options) != 0 && options[0].ConfirmUnreadableState
	if err := checkRestoreBinding(settings.StateDir, manifest, confirmUnreadable); err != nil {
		return err
	}
	staging, err := os.MkdirTemp(settings.StateDir, ".restore-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(staging)
	stageState := filepath.Join(staging, "state.sqlite3")
	if err := copyFileAtomic(snapshot, stageState); err != nil {
		return err
	}
	checksum, err := fileHash(stageState)
	if err != nil || checksum != manifest.StateSHA256 {
		return errors.New("backup database checksum is invalid")
	}
	if err := verifySnapshot(settings, stageState); err != nil {
		return err
	}
	hashes, err := snapshotAttachmentHashes(stageState)
	if err != nil || !maps.Equal(hashes, manifest.Attachments) {
		return errors.New("the attachment manifest does not match the backup database")
	}
	if err := copySnapshotAttachments(source, staging, hashes); err != nil {
		return err
	}
	db, err := openDB(stageState, false)
	if err != nil {
		return err
	}
	updateErr := resetRestoredState(db, true)
	if err := errors.Join(updateErr, db.Close()); err != nil {
		return err
	}
	if err := checkDatabase(stageState); err != nil {
		return err
	}
	if err := saveReplacedState(settings.StateDir, safety); err != nil {
		return err
	}
	return installNativeBackup(settings, staging)
}

func checkRestoreBinding(stateDir string, manifest Manifest, confirmUnreadable bool) error {
	state := filepath.Join(stateDir, "state.sqlite3")
	if _, err := os.Lstat(state); errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	instance, _, author, err := readStateBinding(state)
	if err != nil || !instancePattern.MatchString(instance) || !userPattern.MatchString(author) {
		if confirmUnreadable {
			return nil
		}
		return fmt.Errorf("cannot verify the existing instance and author; use --confirm-unreadable-state after verifying backup instance %q and author %q", manifest.InstanceID, manifest.User)
	}
	if instance != manifest.InstanceID || author != manifest.User {
		return errors.New("backup belongs to another instance or author")
	}
	return nil
}

func saveReplacedState(stateDir, safety string) (result error) {
	if err := os.MkdirAll(filepath.Dir(safety), 0700); err != nil {
		return err
	}
	if err := os.Mkdir(safety, 0700); err != nil {
		return err
	}
	defer func() {
		if result != nil {
			result = errors.Join(result, os.RemoveAll(safety))
		}
	}()
	for _, name := range []string{"state.sqlite3", "state.sqlite3-wal", "state.sqlite3-shm", "state.sqlite3-journal"} {
		source := filepath.Join(stateDir, name)
		if _, err := os.Stat(source); errors.Is(err, os.ErrNotExist) {
			continue
		} else if err != nil {
			return err
		}
		if err := copyFileAtomic(source, filepath.Join(safety, name)); err != nil {
			return err
		}
	}
	attachments := filepath.Join(stateDir, "attachments")
	if _, err := os.Stat(attachments); errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	return os.CopyFS(filepath.Join(safety, "attachments"), os.DirFS(attachments))
}

func checkSafetyPath(state, safety string) error {
	state, err := filepath.Abs(state)
	if err != nil {
		return err
	}
	safety, err = filepath.Abs(safety)
	if err != nil {
		return err
	}
	relative, err := filepath.Rel(state, safety)
	if err == nil && relative != ".." && !strings.HasPrefix(relative, ".."+string(filepath.Separator)) {
		return errors.New("the safety backup must be outside the state directory")
	}
	if _, err := os.Lstat(safety); !errors.Is(err, os.ErrNotExist) {
		return errors.New("safety backup destination already exists or cannot be accessed")
	}
	return nil
}

func installNativeBackup(settings Settings, staging string) error {
	state := filepath.Join(settings.StateDir, "state.sqlite3")
	currentAttachments := filepath.Join(settings.StateDir, "attachments")
	replacedAttachments := filepath.Join(staging, "replaced-attachments")
	oldAttachments := true
	if err := os.Rename(currentAttachments, replacedAttachments); err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return err
		}
		oldAttachments = false
	}
	if err := os.Rename(filepath.Join(staging, "attachments"), currentAttachments); err != nil {
		if oldAttachments {
			err = errors.Join(err, os.Rename(replacedAttachments, currentAttachments))
		}
		return err
	}
	if err := replaceStateDatabase(state, filepath.Join(staging, "state.sqlite3"), os.Rename); err != nil {
		err = errors.Join(err, os.Rename(currentAttachments, filepath.Join(staging, "attachments")))
		if oldAttachments {
			err = errors.Join(err, os.Rename(replacedAttachments, currentAttachments))
		}
		return err
	}
	if err := removeDatabase(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil {
		return err
	}
	if err := os.Remove(filepath.Join(settings.StateDir, ".setup-token")); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

func checkpointRollbackState(state string) error {
	db, err := openDB(state, false)
	if err != nil {
		return err
	}
	var busy, frames, checkpointed int
	err = db.QueryRow(`PRAGMA wal_checkpoint(TRUNCATE)`).Scan(&busy, &frames, &checkpointed)
	if err := errors.Join(err, db.Close()); err != nil {
		return fmt.Errorf("checkpoint before rollback: %w", err)
	}
	if busy != 0 || frames != checkpointed {
		return errors.New("cannot checkpoint the current state before rollback")
	}
	return nil
}

func replaceStateDatabase(state, replacement string, install func(string, string) error) (result error) {
	staging, err := os.MkdirTemp(filepath.Dir(state), ".replaced-state-*")
	if err != nil {
		return err
	}
	moved := []string{}
	defer func() {
		if result != nil {
			var restoreErr error
			for _, suffix := range moved {
				restoreErr = errors.Join(restoreErr, os.Rename(filepath.Join(staging, "state.sqlite3"+suffix), state+suffix))
			}
			if restoreErr != nil {
				result = errors.Join(result, fmt.Errorf("cannot restore database sidecars from %s: %w", staging, restoreErr))
				return
			}
		}
		_ = os.RemoveAll(staging)
	}()
	for _, suffix := range []string{"-wal", "-shm", "-journal"} {
		err := os.Rename(state+suffix, filepath.Join(staging, "state.sqlite3"+suffix))
		if err == nil {
			moved = append(moved, suffix)
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	return install(replacement, state)
}
