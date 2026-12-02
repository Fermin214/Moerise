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
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err := recoverPendingRestore(settings); err != nil {
		return err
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
	confirmUnreadable := len(options) != 0 && options[0].ConfirmUnreadableState
	if err := checkRestoreBinding(settings.StateDir, manifest, confirmUnreadable); err != nil {
		return err
	}
	staging, err := os.MkdirTemp(settings.StateDir, ".restore-")
	if err != nil {
		return err
	}
	defer func() {
		if _, err := os.Lstat(filepath.Join(settings.StateDir, restoreMarkerName)); errors.Is(err, os.ErrNotExist) {
			_ = os.RemoveAll(staging)
		}
	}()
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
	if safety == state || strings.HasPrefix(safety, state+string(filepath.Separator)) {
		return errors.New("the safety backup must be outside the state directory")
	}
	if _, err := os.Lstat(safety); !errors.Is(err, os.ErrNotExist) {
		return errors.New("safety backup destination already exists or cannot be accessed")
	}
	return nil
}

const restoreMarkerName = ".restore-pending.json"

var restoreSQLiteSuffixes = [...]string{"-wal", "-shm", "-journal"}

type pendingRestore struct {
	Staging           string `json:"staging"`
	HadOldAttachments bool   `json:"had_old_attachments"`
}

func installNativeBackup(settings Settings, staging string) (result error) {
	state := filepath.Join(settings.StateDir, "state.sqlite3")
	currentAttachments := filepath.Join(settings.StateDir, "attachments")
	oldAttachments, err := restorePathExists(currentAttachments, true)
	if err != nil {
		return err
	}
	if err := errors.Join(syncRestorePath(filepath.Join(staging, "attachments")), syncRestorePath(filepath.Join(staging, "state.sqlite3")), syncRestorePath(staging)); err != nil {
		return err
	}
	marker := pendingRestore{filepath.Base(staging), oldAttachments}
	if err := writePendingRestore(settings.StateDir, marker); err != nil {
		return err
	}
	defer func() {
		result = errors.Join(result, recoverPendingRestore(settings))
	}()
	if oldAttachments {
		if err := os.Rename(currentAttachments, filepath.Join(staging, "replaced-attachments")); err != nil {
			return err
		}
	}
	if err := os.Rename(filepath.Join(staging, "attachments"), currentAttachments); err != nil {
		return err
	}
	for _, suffix := range restoreSQLiteSuffixes {
		if err := os.Rename(state+suffix, filepath.Join(staging, "replaced"+suffix)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	if err := errors.Join(syncRestorePath(staging), syncRestorePath(settings.StateDir)); err != nil {
		return err
	}
	return os.Rename(filepath.Join(staging, "state.sqlite3"), state)
}

func writePendingRestore(stateDir string, marker pendingRestore) error {
	tmp, err := os.CreateTemp(stateDir, ".partial-restore-")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if err := errors.Join(json.NewEncoder(tmp).Encode(marker), tmp.Sync(), tmp.Close()); err != nil {
		return err
	}
	if err := os.Rename(tmp.Name(), filepath.Join(stateDir, restoreMarkerName)); err != nil {
		return err
	}
	return syncRestorePath(stateDir)
}

func recoverPendingRestore(settings Settings) (result error) {
	markerPath := filepath.Join(settings.StateDir, restoreMarkerName)
	data, err := os.ReadFile(markerPath)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	defer func() {
		if result != nil {
			result = fmt.Errorf("cannot recover interrupted restore: %w; recover manually with --safety-backup", result)
		}
	}()
	if err != nil {
		return err
	}
	var marker pendingRestore
	if err := json.Unmarshal(data, &marker); err != nil {
		return err
	}
	if filepath.Base(marker.Staging) != marker.Staging || !strings.HasPrefix(marker.Staging, ".restore-") || marker.Staging == restoreMarkerName {
		return errors.New("invalid restore staging directory")
	}
	staging := filepath.Join(settings.StateDir, marker.Staging)
	if exists, err := restorePathExists(staging, true); err != nil || !exists {
		return fmt.Errorf("restore staging directory is missing or invalid: %s", staging)
	}
	hasStagedState, err := restorePathExists(filepath.Join(staging, "state.sqlite3"), false)
	if err != nil {
		return err
	}
	if err := recoverRestoreAttachments(settings.StateDir, staging, marker.HadOldAttachments, hasStagedState); err != nil {
		return err
	}
	state := filepath.Join(settings.StateDir, "state.sqlite3")
	if hasStagedState {
		for _, suffix := range restoreSQLiteSuffixes {
			oldFile := filepath.Join(staging, "replaced"+suffix)
			exists, err := restorePathExists(oldFile, false)
			if err != nil {
				return err
			}
			if exists {
				if err := os.Rename(oldFile, state+suffix); err != nil {
					return err
				}
			}
		}
	} else {
		if exists, err := restorePathExists(state, false); err != nil || !exists {
			return errors.New("restored state.sqlite3 is missing or invalid")
		}
		index := filepath.Join(settings.IndexDir, "index.sqlite3")
		if err := removeDatabase(index); err != nil {
			return err
		}
		for _, path := range []string{index + "-journal", filepath.Join(settings.StateDir, ".setup-token")} {
			if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
				return err
			}
		}
		if err := syncRestorePath(settings.IndexDir); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	if err := errors.Join(syncRestorePath(staging), syncRestorePath(settings.StateDir)); err != nil {
		return err
	}
	if err := os.Remove(markerPath); err != nil {
		return err
	}
	if err := syncRestorePath(settings.StateDir); err != nil {
		return err
	}
	return os.RemoveAll(staging)
}

func recoverRestoreAttachments(stateDir, staging string, hadOld, revert bool) error {
	live := filepath.Join(stateDir, "attachments")
	staged := filepath.Join(staging, "attachments")
	replaced := filepath.Join(staging, "replaced-attachments")
	hasLive, liveErr := restorePathExists(live, true)
	hasStaged, stageErr := restorePathExists(staged, true)
	hasReplaced, replacedErr := restorePathExists(replaced, true)
	if err := errors.Join(liveErr, stageErr, replacedErr); err != nil {
		return err
	}
	mismatch := errors.New("restore attachment directories do not match the pending operation")
	if !revert {
		if !hasLive || hasStaged || hasReplaced != hadOld {
			return mismatch
		}
		return nil
	}
	if !hasStaged {
		if !hasLive || hasReplaced != hadOld {
			return mismatch
		}
		if err := os.Rename(live, staged); err != nil {
			return err
		}
		hasLive = false
	}
	if hasReplaced {
		if !hadOld || hasLive {
			return mismatch
		}
		return os.Rename(replaced, live)
	}
	if hasLive != hadOld {
		return mismatch
	}
	return nil
}

func restorePathExists(path string, directory bool) (bool, error) {
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if (directory && !info.IsDir()) || (!directory && !info.Mode().IsRegular()) {
		return false, fmt.Errorf("unexpected file type at %s", path)
	}
	return true, nil
}

func syncRestorePath(path string) error {
	file, err := os.Open(path)
	if err != nil {
		return err
	}
	return errors.Join(file.Sync(), file.Close())
}
