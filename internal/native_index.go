package moerise

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"path/filepath"
)

func (s *Settings) loadBinding() error {
	if s.InstanceID != "" {
		s.Memos.InstanceID = s.InstanceID
	}
	path := filepath.Join(s.StateDir, "state.sqlite3")
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	instance, address, author, err := readStateBinding(path)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	if s.Memos.InstanceID != "" && s.Memos.InstanceID != instance {
		return errors.New("configured instance_id differs from the state directory")
	}
	s.Memos.InstanceID, s.Memos.BaseURL, s.Memos.User = instance, address, author
	return nil
}

func readStateBinding(path string) (instance, address, author string, err error) {
	db, err := openDBWithOptions(path, "FULL", true, false, 1)
	if err != nil {
		return "", "", "", err
	}
	defer db.Close()
	var exists bool
	if err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='bindings')`).Scan(&exists); err != nil {
		return "", "", "", err
	}
	if !exists {
		return "", "", "", sql.ErrNoRows
	}
	err = db.QueryRow(`SELECT instance_id, base_url, user_name FROM bindings`).Scan(&instance, &address, &author)
	return instance, address, author, err
}

func (s *Store) instanceMode(ctx context.Context) (string, error) {
	var mode string
	err := s.state.QueryRowContext(ctx, `SELECT mode FROM instance_state WHERE instance_id=?`, s.Settings.Memos.InstanceID).Scan(&mode)
	return mode, err
}

func (s *Store) requireReady(ctx context.Context) error {
	mode, err := s.instanceMode(ctx)
	if err != nil {
		return err
	}
	if mode != "ready" {
		return failure("MIGRATING_FROM_MEMOS", "The instance is awaiting Memos migration", 503, true)
	}
	if s.projectionDirty.Load() {
		return failure("INDEX_NOT_READY", "The note index must be rebuilt", 503, true)
	}
	return nil
}

func (s *Store) recoverNativeProjection(ctx context.Context) error {
	mode, err := s.instanceMode(ctx)
	if err != nil || mode != "ready" {
		return err
	}
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	var count, projectedCount int64
	var latest, projectedLatest string
	if err := s.state.QueryRowContext(ctx, `SELECT count(*),coalesce(max(update_time),'') FROM notes
		WHERE instance_id=? AND user_name=? AND state<>'DELETED'`, instance, author).Scan(&count, &latest); err != nil {
		return err
	}
	if err := s.indexReader().QueryRowContext(ctx, `SELECT count(*),coalesce(max(update_time),'') FROM memos
		WHERE instance_id=? AND user_name=?`, instance, author).Scan(&projectedCount, &projectedLatest); err != nil {
		return err
	}
	current := count == projectedCount && latest == projectedLatest
	if current {
		current, err = s.matchProjectionHashes(ctx, instance, author)
		if err != nil {
			return err
		}
	}
	if !current {
		if err := s.rebuildNativeProjection(ctx); err != nil {
			return err
		}
	}
	return s.markNativeProjectionReady()
}

func (s *Store) matchProjectionHashes(ctx context.Context, instance, author string) (bool, error) {
	source, err := s.state.QueryContext(ctx, `SELECT name,source_hash,revision FROM notes
		WHERE instance_id=? AND user_name=? AND state<>'DELETED' ORDER BY name`, instance, author)
	if err != nil {
		return false, err
	}
	defer source.Close()
	projection, err := s.indexReader().QueryContext(ctx, `SELECT name,source_hash,revision FROM memos
		WHERE instance_id=? AND user_name=? ORDER BY name`, instance, author)
	if err != nil {
		return false, err
	}
	defer projection.Close()
	for source.Next() {
		if !projection.Next() {
			return false, projection.Err()
		}
		var noteKey, noteHash, indexKey, indexHash string
		var noteRevision, indexRevision int64
		if err := errors.Join(source.Scan(&noteKey, &noteHash, &noteRevision),
			projection.Scan(&indexKey, &indexHash, &indexRevision)); err != nil {
			return false, err
		}
		if noteKey != indexKey || noteHash != indexHash || noteRevision != indexRevision {
			return false, nil
		}
	}
	return !projection.Next(), errors.Join(source.Err(), projection.Err())
}

func (s *Store) markNativeProjectionReady() error {
	generation, err := s.Generation()
	if err != nil {
		return err
	}
	stamp := nowText()
	_, err = s.state.Exec(`UPDATE sync_state SET source_ok=1, last_error=NULL, index_generation=?,
		last_full=coalesce(last_full,?), updated_at=? WHERE instance_id=?`, generation, stamp, stamp, s.Settings.Memos.InstanceID)
	return err
}

func (s *Store) rebuildNativeProjection(ctx context.Context) error {
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	notes, err := s.readNativeNotes(ctx, "state<>'DELETED'", nil)
	if err != nil {
		return err
	}
	err = transactionContext(ctx, s.index, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM memos WHERE instance_id=? AND user_name=?`, instance, author); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `DELETE FROM memo_changes WHERE instance_id=? AND user_name=?`, instance, author); err != nil {
			return err
		}
		for _, note := range notes {
			if _, err := s.put(tx, note.memo()); err != nil {
				return err
			}
		}
		var projected int
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM memos WHERE instance_id=? AND user_name=?`, instance, author).Scan(&projected); err != nil {
			return err
		}
		if projected != len(notes) {
			return errors.New("rebuilt note index has an inconsistent count")
		}
		_, err := tx.ExecContext(ctx, `UPDATE projection_meta SET generation=?,sync_generation=?,revision=revision+1 WHERE instance_id=?`,
			newID(), newID(), instance)
		return err
	})
	if err == nil {
		s.projectionDirty.Store(false)
		s.projectionBump.Add(1)
		s.wakeBackground()
	}
	return err
}
