package moerise

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/text"
)

type storedAttachment struct {
	Name      string `json:"name"`
	Filename  string `json:"filename"`
	MediaType string `json:"type"`
	Size      int64  `json:"size"`
	SHA256    string `json:"sha256"`
	Key       string `json:"-"`
	CreatedAt string `json:"create_time"`
}

type storedNote struct {
	Memo
	Files       []storedAttachment
	DeletedFrom sql.NullString
	DeletedAt   sql.NullString
	Extras      string
	SourceKind  string
	SourceMeta  sql.NullString
}

func (note storedNote) memo() Memo {
	result := note.Memo
	result.Attachments = make([]map[string]any, 0, len(note.Files))
	for _, file := range note.Files {
		result.Attachments = append(result.Attachments, map[string]any{"name": file.Name,
			"memo": note.Name, "filename": file.Filename, "type": file.MediaType, "size": file.Size,
			"sha256": file.SHA256, "create_time": file.CreatedAt})
	}
	return result
}

const nativeNoteColumns = `name,user_name,content,state,visibility,create_time,update_time,tags_json,
	relations_json,pinned,source_hash,deleted_from_state,deleted_at,extras_json,source_kind,source_meta_json`

func (s *Store) readNativeNotes(ctx context.Context, condition string, args []any) ([]storedNote, error) {
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	result, err := readStoredNotes(ctx, s.state, instance, author, condition, args)
	if err != nil || len(result) == 0 {
		return result, err
	}
	names := make(map[string]int, len(result))
	for index := range result {
		names[result[index].Name] = index
	}
	query := `SELECT memo_name,name,filename,media_type,size_bytes,sha256,storage_key,create_time
		FROM note_attachments WHERE instance_id=? AND user_name=?`
	values := []any{instance, author}
	if len(result) == 1 {
		query += ` AND memo_name=?`
		values = append(values, result[0].Name)
	}
	rows, err := s.state.QueryContext(ctx, query+` ORDER BY create_time,name`, values...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var parent string
		var file storedAttachment
		if err := rows.Scan(&parent, &file.Name, &file.Filename, &file.MediaType, &file.Size,
			&file.SHA256, &file.Key, &file.CreatedAt); err != nil {
			return nil, err
		}
		if index, ok := names[parent]; ok {
			result[index].Files = append(result[index].Files, file)
		}
	}
	return result, rows.Err()
}

func readStoredNotes(ctx context.Context, db *sql.DB, instance, author, condition string, args []any) ([]storedNote, error) {
	rows, err := db.QueryContext(ctx, `SELECT `+nativeNoteColumns+` FROM notes WHERE instance_id=? AND user_name=? AND `+condition,
		append([]any{instance, author}, args...)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	notes := []storedNote{}
	for rows.Next() {
		var item storedNote
		var tags, relations string
		if err := rows.Scan(&item.Name, &item.Creator, &item.Content, &item.State, &item.Visibility,
			&item.CreateTime, &item.UpdateTime, &tags, &relations, &item.Pinned, &item.SourceHash,
			&item.DeletedFrom, &item.DeletedAt, &item.Extras, &item.SourceKind, &item.SourceMeta); err != nil {
			return nil, err
		}
		if err := json.Unmarshal([]byte(tags), &item.Tags); err != nil {
			return nil, err
		}
		if err := json.Unmarshal([]byte(relations), &item.Relations); err != nil {
			return nil, err
		}
		item.ContentHash = hashBytes([]byte(item.Content))
		notes = append(notes, item)
	}
	return notes, rows.Err()
}

func (s *Store) readNativeNote(ctx context.Context, name string) (*storedNote, error) {
	notes, err := s.readNativeNotes(ctx, "name=?", []any{name})
	if err != nil || len(notes) == 0 {
		return nil, err
	}
	return &notes[0], nil
}

func (s *Store) writeNativeNote(ctx context.Context, tx *sql.Tx, note storedNote) error {
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	_, err := tx.ExecContext(ctx, `INSERT INTO notes(instance_id,`+nativeNoteColumns+`)
		VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(instance_id,user_name,name) DO UPDATE SET
		content=excluded.content,state=excluded.state,visibility=excluded.visibility,create_time=excluded.create_time,
		update_time=excluded.update_time,tags_json=excluded.tags_json,relations_json=excluded.relations_json,
		pinned=excluded.pinned,source_hash=excluded.source_hash,deleted_from_state=excluded.deleted_from_state,
		deleted_at=excluded.deleted_at,extras_json=excluded.extras_json,source_kind=excluded.source_kind,
		source_meta_json=excluded.source_meta_json`,
		instance, note.Name, author, note.Content, note.State, note.Visibility, note.CreateTime, note.UpdateTime,
		string(canonicalJSON(note.Tags)), string(canonicalJSON(note.Relations)), note.Pinned, note.SourceHash,
		note.DeletedFrom, note.DeletedAt, note.Extras, note.SourceKind, note.SourceMeta)
	if err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM note_attachments WHERE instance_id=? AND user_name=? AND memo_name=?`,
		instance, author, note.Name); err != nil {
		return err
	}
	for _, file := range note.Files {
		if _, err := tx.ExecContext(ctx, `INSERT INTO note_attachments(instance_id,user_name,name,memo_name,filename,
			media_type,size_bytes,sha256,storage_key,create_time,deleted_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
			instance, author, file.Name, note.Name, file.Filename, file.MediaType, file.Size,
			file.SHA256, file.Key, file.CreatedAt, note.DeletedAt); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) publishNativeNotes(ctx context.Context, notes []storedNote) error {
	s.projectionDirty.Store(true)
	ctx = context.WithoutCancel(ctx)
	err := transactionContext(ctx, s.index, func(tx *sql.Tx) error {
		for _, note := range notes {
			if note.State == "DELETED" {
				if _, err := s.deleteMemoTx(tx, note.Name); err != nil {
					return err
				}
			} else if _, err := s.put(tx, note.memo()); err != nil {
				return err
			}
		}
		return s.advanceProjection(tx)
	})
	if err == nil {
		s.projectionDirty.Store(false)
		s.wakeBackground()
	}
	return err
}

func (s *Store) checkAttachmentQuota(ctx context.Context, tx *sql.Tx) error {
	var size int64
	if err := tx.QueryRowContext(ctx, `SELECT coalesce(sum(size_bytes),0) FROM
		(SELECT max(size_bytes) AS size_bytes FROM note_attachments GROUP BY storage_key)`).Scan(&size); err != nil {
		return err
	}
	if size > s.Settings.AttachmentQuota {
		return failure("ATTACHMENT_QUOTA", "Attachment storage quota exceeded", 413, false)
	}
	return nil
}

func (s *Store) attachmentDirectory() string {
	return filepath.Join(s.Settings.StateDir, "attachments")
}

func (s *Store) saveAttachmentBlob(data io.Reader, limit int64, expectedHash string) (key string, size int64, result error) {
	if err := os.MkdirAll(s.attachmentDirectory(), 0700); err != nil {
		return "", 0, err
	}
	tmp, err := os.CreateTemp(s.attachmentDirectory(), ".partial-")
	if err != nil {
		return "", 0, err
	}
	defer os.Remove(tmp.Name())
	size, err = io.Copy(tmp, io.LimitReader(data, limit+1))
	if err := errors.Join(err, tmp.Sync(), tmp.Close()); err != nil {
		return "", 0, err
	}
	if size > limit {
		return "", 0, failure("ATTACHMENT_QUOTA", "Attachment exceeds the size limit", 413, false)
	}
	key, err = fileHash(tmp.Name())
	if err != nil {
		return "", 0, err
	}
	if expectedHash != "" && key != expectedHash {
		return "", 0, errors.New("attachment SHA-256 mismatch")
	}
	target := filepath.Join(s.attachmentDirectory(), key)
	if exists, err := os.Lstat(target); err == nil && exists.Mode().IsRegular() && exists.Size() == size {
		return key, size, nil
	}
	if err := os.Rename(tmp.Name(), target); err != nil {
		return "", 0, err
	}
	return key, size, nil
}

func (s *Store) collectAttachmentBlobs(ctx context.Context, keys []string) error {
	s.attachmentMu.Lock()
	defer s.attachmentMu.Unlock()
	for _, key := range keys {
		if !validSourceHash(key) {
			continue
		}
		var exists bool
		if err := s.state.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM note_attachments WHERE storage_key=?)`, key).Scan(&exists); err != nil {
			return err
		}
		if !exists {
			if err := os.Remove(filepath.Join(s.attachmentDirectory(), key)); err != nil && !errors.Is(err, os.ErrNotExist) {
				return err
			}
		}
	}
	return nil
}

func (s *Store) collectOrphanAttachments(ctx context.Context) error {
	entries, err := os.ReadDir(s.attachmentDirectory())
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	keys := make([]string, 0, len(entries))
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".partial-") {
			if err := os.Remove(filepath.Join(s.attachmentDirectory(), entry.Name())); err != nil {
				return err
			}
		} else {
			keys = append(keys, entry.Name())
		}
	}
	return s.collectAttachmentBlobs(ctx, keys)
}

func (s *Store) appendNativeAttachments(note *storedNote, ledgerKey string, files []CreateAttachment) ([]string, error) {
	keys := make([]string, 0, len(files))
	for position, file := range files {
		attachment, err := s.saveNativeAttachment(s.nativeAttachmentName(ledgerKey, position), note.UpdateTime, file)
		if err != nil {
			return keys, err
		}
		note.Files = append(note.Files, attachment)
		keys = append(keys, attachment.Key)
	}
	return keys, nil
}

func (s *Store) saveNativeAttachment(name, created string, file CreateAttachment) (storedAttachment, error) {
	key, size, err := s.saveAttachmentBlob(bytes.NewReader(file.Content), 8<<20, "")
	return storedAttachment{name, file.Filename, file.Type, size, key, key, created}, err
}

func refreshNativeHash(note *storedNote) {
	memo := note.memo()
	memo.SourceHash, memo.ContentHash = "", ""
	note.SourceHash = hashBytes(canonicalJSON(memo))
	note.ContentHash = hashBytes([]byte(note.Content))
}

var nativeTagPattern = regexp.MustCompile(`(^|[\s\p{Z}\p{P}])#([\p{L}\p{N}\p{M}\p{So}_+&\x{200D}-]+(?:/[\p{L}\p{N}\p{M}\p{So}_+&\x{200D}-]+)*)`)

func nativeTags(content string) []string {
	tags := []string{}
	source := []byte(content)
	document := goldmark.DefaultParser().Parse(text.NewReader(source))
	_ = ast.Walk(document, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		if !entering {
			return ast.WalkContinue, nil
		}
		switch node.Kind() {
		case ast.KindCodeSpan, ast.KindCodeBlock, ast.KindFencedCodeBlock, ast.KindHTMLBlock,
			ast.KindRawHTML, ast.KindLink, ast.KindImage, ast.KindAutoLink:
			return ast.WalkSkipChildren, nil
		}
		if literal, ok := node.(*ast.Text); ok {
			for _, match := range nativeTagPattern.FindAllSubmatch(literal.Segment.Value(source), -1) {
				tag := ""
				for _, part := range strings.Split(string(match[2]), "/") {
					if tag != "" {
						tag += "/"
					}
					tag += part
					if !slices.Contains(tags, tag) {
						tags = append(tags, tag)
					}
				}
			}
		}
		return ast.WalkContinue, nil
	})
	return tags
}

func nativeNoteTime() string {
	return time.Now().UTC().Format("2006-01-02T15:04:05.000000+00:00")
}

func (s *Store) writeLedger(ctx context.Context, tx *sql.Tx, key, hash, resource string, attachmentNames []string) error {
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	_, err := tx.ExecContext(ctx, `INSERT INTO note_writes(instance_id,user_name,idempotency_key,request_hash,memo_name,
		status,created_at,updated_at,source_created) VALUES(?,?,?,?,?,'succeeded',?,?,1)
		ON CONFLICT(instance_id,user_name,idempotency_key) DO UPDATE SET
		status='succeeded',last_error=NULL,source_created=1,updated_at=excluded.updated_at`,
		instance, author, key, hash, resource, nowText(), nowText())
	if err != nil {
		return err
	}
	for position, name := range attachmentNames {
		if _, err := tx.ExecContext(ctx, `INSERT INTO attachment_writes(instance_id,user_name,idempotency_key,position,attachment_name)
			VALUES(?,?,?,?,?) ON CONFLICT(instance_id,user_name,idempotency_key,position) DO UPDATE SET attachment_name=excluded.attachment_name`,
			instance, author, key, position, name); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) writeNativeMutation(ctx context.Context, note storedNote, key, hash, resource string, newFiles []storedAttachment) error {
	names := make([]string, 0, len(newFiles))
	for _, file := range newFiles {
		names = append(names, file.Name)
	}
	if err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if err := s.writeNativeNote(ctx, tx, note); err != nil {
			return err
		}
		if len(newFiles) > 0 {
			if err := s.checkAttachmentQuota(ctx, tx); err != nil {
				return err
			}
		}
		if key == "" {
			return nil
		}
		return s.writeLedger(ctx, tx, key, hash, resource, names)
	}); err != nil {
		return err
	}
	return s.publishNativeNotes(ctx, []storedNote{note})
}

func (s *RecordService) createNative(ctx context.Context, key string, input CreateNote, kind string) (Note, int, error) {
	store := s.Store
	_, hash, err := prepareNote(input)
	if err != nil {
		return Note{}, 0, err
	}
	store.noteMu.Lock()
	defer store.noteMu.Unlock()
	if err := store.requireReady(ctx); err != nil {
		return Note{}, 0, err
	}
	instance, author := store.Settings.Memos.InstanceID, store.Settings.Memos.User
	name := "memos/" + derivedID(store.Settings.CursorSecret, "memo", instance, author, key)
	var savedHash, status string
	var sourceCreated bool
	err = store.state.QueryRowContext(ctx, `SELECT memo_name,request_hash,status,source_created FROM note_writes
		WHERE instance_id=? AND user_name=? AND idempotency_key=?`, instance, author, key).Scan(&name, &savedHash, &status, &sourceCreated)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return Note{}, 0, err
	}
	if savedHash != "" && savedHash != hash {
		return Note{}, 0, idempotencyConflict()
	}
	saved, err := store.readNativeNote(ctx, name)
	if err != nil {
		return Note{}, 0, err
	}
	if saved != nil && saved.State != "DELETED" {
		if savedHash != "" && status != "succeeded" {
			return store.finishLegacyCreation(ctx, saved, key, hash, input)
		}
		note := saved.memo().Note(store.Settings)
		note.AttachmentReceipts, err = buildReplayAttachmentReceipts(func(position int) (string, bool, error) {
			return s.existingAttachmentName(key, position)
		}, key, input.Attachments, note.Attachments)
		return note, 200, err
	}
	if saved != nil || status == "succeeded" || sourceCreated {
		return Note{}, 0, missingNote()
	}
	stamp := nativeNoteTime()
	note := storedNote{Memo: Memo{Name: name, Creator: author, Content: input.Content,
		State: "NORMAL", Visibility: "PRIVATE", CreateTime: stamp, UpdateTime: stamp,
		Tags: nativeTags(input.Content), Relations: []map[string]any{}}, Extras: "{}", SourceKind: kind}
	keys, err := store.appendNativeAttachments(&note, key, input.Attachments)
	if err != nil {
		return Note{}, 0, errors.Join(err, store.collectAttachmentBlobs(context.WithoutCancel(ctx), keys))
	}
	refreshNativeHash(&note)
	if err := store.writeNativeMutation(ctx, note, key, hash, name, note.Files); err != nil {
		return Note{}, 0, errors.Join(err, store.collectAttachmentBlobs(context.WithoutCancel(ctx), keys))
	}
	result := note.memo().Note(store.Settings)
	result.AttachmentReceipts, err = buildAttachmentReceipts(func(position int) (string, error) {
		return note.Files[position].Name, nil
	}, key, input.Attachments, result.Attachments)
	return result, 201, err
}

func idempotencyConflict() error {
	return failure("IDEMPOTENCY_CONFLICT", "This idempotency key belongs to a different request", 409, false)
}

func missingNote() error {
	return failure("SOURCE_NOT_FOUND", "Note is unavailable", 404, false)
}

func (s *NoteService) updateNative(ctx context.Context, name, key string, input UpdateNote, files []CreateAttachment) (Note, error) {
	store := s.Store
	store.noteMu.Lock()
	defer store.noteMu.Unlock()
	if err := store.requireReady(ctx); err != nil {
		return Note{}, err
	}
	note, err := store.readNativeNote(ctx, name)
	if err != nil {
		return Note{}, err
	}
	if note == nil || note.State == "DELETED" {
		return Note{}, missingNote()
	}
	writeKey := "~update:" + hashBytes([]byte(key))
	hash := hashBytes(canonicalJSON(map[string]any{"name": name, "input": input}))
	var saved, status, resource string
	var checkpoint sql.NullString
	err = store.state.QueryRowContext(ctx, `SELECT request_hash,status,memo_name,last_error FROM note_writes
		WHERE instance_id=? AND user_name=? AND idempotency_key=?`,
		store.Settings.Memos.InstanceID, store.Settings.Memos.User, writeKey).Scan(&saved, &status, &resource, &checkpoint)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return Note{}, err
	}
	if saved != "" && saved != hash {
		return Note{}, idempotencyConflict()
	}
	if status == "succeeded" {
		result := note.memo().Note(store.Settings)
		records := RecordService{Store: store}
		result.AttachmentReceipts, err = buildReplayAttachmentReceipts(func(position int) (string, bool, error) {
			return records.existingAttachmentName(writeKey, position)
		}, key, files, result.Attachments)
		return result, err
	}
	var legacyNames []string
	var completed int
	if saved != "" {
		legacyNames, err = store.legacyAttachmentNames(writeKey, files)
		if err != nil {
			return Note{}, err
		}
		input, completed, err = legacyUpdateRemaining(*note, input, files, legacyNames, checkpoint)
		if err != nil {
			return Note{}, err
		}
	} else if note.SourceHash != input.SourceHash {
		return Note{}, sourceChanged()
	}
	memo := note.memo()
	if err := validateUpdateParent(&memo, input, files[completed:]); err != nil {
		return Note{}, err
	}
	if input.Content != nil {
		note.Content, note.Tags = *input.Content, nativeTags(*input.Content)
	}
	if input.State != "" {
		note.State = input.State
	}
	if len(input.RemoveAttachments) > 0 {
		destinations, err := attachmentImageDestinations(note.Content)
		if err != nil {
			return Note{}, err
		}
		for _, destination := range destinations {
			link, err := url.Parse(destination)
			if err != nil {
				continue
			}
			for _, file := range input.RemoveAttachments {
				if strings.Contains(link.Path, "/"+file+"/") || strings.HasSuffix(link.Path, "/"+file) ||
					link.Path == file || strings.HasSuffix(link.Path, "/"+strings.TrimPrefix(file, "attachments/")+"/content") {
					return Note{}, attachmentReferenced()
				}
			}
		}
	}
	removed := []string{}
	note.Files = slices.DeleteFunc(note.Files, func(file storedAttachment) bool {
		if slices.Contains(input.RemoveAttachments, file.Name) {
			removed = append(removed, file.Key)
			return true
		}
		return false
	})
	note.UpdateTime = nativeNoteTime()
	firstFile := len(note.Files)
	var keys []string
	var linked []storedAttachment
	if saved != "" {
		linked, keys, err = store.resumeLegacyAttachments(note, legacyNames, files, completed)
	} else {
		keys, err = store.appendNativeAttachments(note, writeKey, files)
		linked = note.Files[firstFile:]
		resource = "memos/" + derivedID(store.Settings.CursorSecret, "memo", store.Settings.Memos.InstanceID, store.Settings.Memos.User, writeKey)
	}
	if err != nil {
		return Note{}, errors.Join(err, store.collectAttachmentBlobs(context.WithoutCancel(ctx), keys))
	}
	refreshNativeHash(note)
	err = store.writeNativeMutation(ctx, *note, writeKey, hash, resource, linked)
	err = errors.Join(err, store.collectAttachmentBlobs(context.WithoutCancel(ctx), append(removed, keys...)))
	if err != nil {
		return Note{}, err
	}
	result := note.memo().Note(store.Settings)
	result.AttachmentReceipts, err = buildAttachmentReceipts(func(position int) (string, error) {
		return linked[position].Name, nil
	}, key, files, result.Attachments)
	return result, err
}

func (s *Store) changeDeletedState(ctx context.Context, name, expectedHash string, restore bool) error {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return err
	}
	note, err := s.readNativeNote(ctx, name)
	if err != nil {
		return err
	}
	if note == nil {
		return missingNote()
	}
	if restore == (note.State != "DELETED") {
		return nil
	}
	if restore {
		note.State, note.DeletedFrom, note.DeletedAt = note.DeletedFrom.String, sql.NullString{}, sql.NullString{}
	} else {
		if !validSourceHash(expectedHash) || note.SourceHash != expectedHash {
			return sourceChanged()
		}
		note.DeletedFrom = sql.NullString{String: note.State, Valid: true}
		note.State = "DELETED"
		note.DeletedAt = sql.NullString{String: nowText(), Valid: true}
	}
	note.UpdateTime = nativeNoteTime()
	refreshNativeHash(note)
	return s.writeNativeMutation(ctx, *note, "", "", "", nil)
}

func (s *Store) purgeTrash(ctx context.Context, name, olderThan string) error {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return err
	}
	condition, args := `state='DELETED'`, []any{}
	if name != "" {
		condition += " AND name=?"
		args = append(args, name)
	}
	if olderThan != "" {
		condition += " AND deleted_at<=?"
		args = append(args, olderThan)
	}
	notes, err := s.readNativeNotes(ctx, condition, args)
	if err != nil {
		return err
	}
	keys := []string{}
	for _, note := range notes {
		for _, file := range note.Files {
			keys = append(keys, file.Key)
		}
	}
	if err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(ctx, `DELETE FROM notes WHERE instance_id=? AND user_name=? AND `+condition,
			append([]any{s.Settings.Memos.InstanceID, s.Settings.Memos.User}, args...)...)
		return err
	}); err != nil {
		return err
	}
	return s.collectAttachmentBlobs(context.WithoutCancel(ctx), keys)
}
