package moerise

import (
	"context"
	"database/sql"
	"encoding/json"
	"strconv"
	"sync"
)

func newFixtureRecordService(store *Store, source Source) *RecordService {
	result := NewRecordService(store, source)
	result.gate = make(chan struct{}, 1)
	result.fixtureCreate = result.createLegacy
	return result
}

func newFixtureNoteService(settings Settings, store *Store, source Source) *NoteService {
	result := NewNoteService(settings, store, source)
	result.fixtureUpdate = result.updateLegacy
	result.fixtureDelete = result.deleteLegacy
	return result
}

func NewApp(settings Settings, store *Store, source Source) *App {
	result := newApp(settings, store, source)
	result.Records.gate = make(chan struct{}, 1)
	result.Records.fixtureCreate = result.Records.createLegacy
	result.Notes.fixtureUpdate = result.Notes.updateLegacy
	result.Notes.fixtureDelete = result.Notes.deleteLegacy
	return result
}

type noteWrite struct {
	Name          string
	Status        string
	New           bool
	SourceCreated bool
}

func (s *Store) reserveNote(key, hash string) (noteWrite, error) {
	var result noteWrite
	err := transaction(s.state, func(tx *sql.Tx) error {
		stamp := nowText()
		inserted, err := tx.Exec(`INSERT OR IGNORE INTO note_writes
			(instance_id, user_name, idempotency_key, request_hash, memo_name, status, created_at, updated_at)
			VALUES (?, ?, ?, ?, ?, 'pending', ?, ?)`, s.Settings.Memos.InstanceID, s.Settings.Memos.User,
			key, hash, "memos/"+derivedID(s.Settings.CursorSecret, "memo", s.Settings.Memos.InstanceID, s.Settings.Memos.User, key), stamp, stamp)
		if err != nil {
			return err
		}
		changed, err := inserted.RowsAffected()
		if err != nil {
			return err
		}
		result.New = changed == 1
		var savedHash string
		if err := tx.QueryRow(`SELECT memo_name, status, request_hash, source_created FROM note_writes
			WHERE instance_id = ? AND user_name = ? AND idempotency_key = ?`,
			s.Settings.Memos.InstanceID, s.Settings.Memos.User, key).Scan(&result.Name, &result.Status, &savedHash, &result.SourceCreated); err != nil {
			return err
		}
		if savedHash != hash {
			return failure("IDEMPOTENCY_CONFLICT", "This idempotency key belongs to a different request", 409, false)
		}
		return nil
	})
	return result, err
}

func (s *Store) updateNoteWrite(key, status, code string) error {
	var lastError any
	if code != "" {
		lastError = code
	}
	_, err := s.state.Exec(`UPDATE note_writes SET status = ?, last_error = ?, updated_at = ?
		WHERE instance_id = ? AND user_name = ? AND idempotency_key = ?`,
		status, lastError, nowText(), s.Settings.Memos.InstanceID, s.Settings.Memos.User, key)
	return err
}

func (s *RecordService) createLegacy(ctx context.Context, key string, input CreateNote) (Note, int, error) {
	if !idempotencyPattern.MatchString(key) {
		return Note{}, 0, failure("INVALID_ARGUMENT", "A valid Idempotency-Key header is required", 422, false)
	}
	content, hash, err := prepareNote(input)
	if err != nil {
		return Note{}, 0, err
	}
	select {
	case s.gate <- struct{}{}:
		defer func() { <-s.gate }()
	case <-ctx.Done():
		return Note{}, 0, upstreamError("UPSTREAM_UNAVAILABLE", "The request was canceled before writing")
	}
	if err := ctx.Err(); err != nil {
		return Note{}, 0, upstreamError("UPSTREAM_UNAVAILABLE", "The request was canceled before writing")
	}
	write, err := s.Store.reserveNote(key, hash)
	if err != nil {
		return Note{}, 0, err
	}
	if err := s.verify(ctx); err != nil {
		return Note{}, 0, err
	}
	memo, err := s.Source.Get(ctx, write.Name)
	if err != nil {
		return Note{}, 0, err
	}
	if write.Status == "succeeded" {
		if memo == nil {
			if err := s.Store.Refresh(write.Name, nil); err != nil {
				return Note{}, 0, err
			}
			return Note{}, 0, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
		}
		if err := s.verify(ctx); err != nil {
			return Note{}, 0, err
		}
		receipts, err := buildReplayAttachmentReceipts(func(pos int) (string, bool, error) {
			return s.existingAttachmentName(key, pos)
		}, key, input.Attachments, memo.Attachments)
		if err != nil {
			return Note{}, 0, err
		}
		if err := s.Store.updateNoteWrite(key, "succeeded", ""); err != nil {
			return Note{}, 0, err
		}
		if err := s.Store.Refresh(memo.Name, memo); err != nil {
			return Note{}, 0, err
		}
		note := memo.Note(s.Store.Settings)
		note.AttachmentReceipts = receipts
		return note, 200, nil
	}
	if memo == nil && write.SourceCreated {
		return Note{}, 0, failure("SOURCE_NOT_FOUND", "The partially recorded memo was deleted", 404, false)
	}
	if memo != nil {
		return s.reconcile(ctx, key, memo, content, input, 200)
	}
	// Persist uncertainty before the network call so a crash cannot lose a sent write.
	if err := s.Store.updateNoteWrite(key, "unknown", ""); err != nil {
		return Note{}, 0, err
	}
	_, err = s.Source.(interface {
		Create(context.Context, string, string) (*Memo, error)
	}).Create(ctx, write.Name, content)
	status := 200
	if write.New {
		status = 201
	}
	conflict := errorCode(err) == "UPSTREAM_RESOURCE_EXISTS"
	if err != nil {
		switch errorCode(err) {
		case "UPSTREAM_AUTH", "UPSTREAM_REQUEST_REJECTED", "SOURCE_NOT_FOUND":
			if saveErr := s.Store.updateNoteWrite(key, "pending", errorCode(err)); saveErr != nil {
				return Note{}, 0, saveErr
			}
			return Note{}, 0, err
		case "UPSTREAM_RESOURCE_EXISTS":
			status = 200
		default:
			return s.unknown(key, errorCode(err))
		}
	}
	memo, err = s.Source.Get(ctx, write.Name)
	if err != nil {
		return s.unknown(key, errorCode(err))
	}
	if memo == nil {
		if conflict {
			return Note{}, 0, failure("WRITE_CONFLICT", "The reserved Memos resource is unavailable or belongs to another author", 409, false)
		}
		return s.unknown(key, "SOURCE_NOT_FOUND")
	}
	return s.reconcile(ctx, key, memo, content, input, status)
}

func (s *RecordService) unknown(key, code string) (Note, int, error) {
	if err := s.Store.updateNoteWrite(key, "unknown", code); err != nil {
		return Note{}, 0, err
	}
	return Note{}, 0, upstreamError("WRITE_OUTCOME_UNKNOWN", "Write outcome is unknown; retry the same request with the same Idempotency-Key")
}

func (s *RecordService) reconcile(ctx context.Context, key string, memo *Memo, content string, input CreateNote, status int) (Note, int, error) {
	if memo.Content != content || memo.Visibility != "PRIVATE" {
		return Note{}, 0, failure("WRITE_CONFLICT", "The reserved Memos resource differs from this request", 409, false)
	}
	if len(input.Attachments) > 0 {
		if _, err := s.Store.state.Exec(`UPDATE note_writes SET source_created = 1 WHERE
			instance_id = ? AND user_name = ? AND idempotency_key = ?`,
			s.Store.Settings.Memos.InstanceID, s.Store.Settings.Memos.User, key); err != nil {
			return Note{}, 0, err
		}
		var err error
		memo, err = s.attach(ctx, key, memo, input.Attachments)
		if err != nil {
			if errorCode(err) == "WRITE_CONFLICT" || errorCode(err) == "IDENTITY_MISMATCH" ||
				errorCode(err) == "SOURCE_NOT_FOUND" {
				return Note{}, 0, err
			}
			return s.unknown(key, errorCode(err))
		}
	}
	return s.finishWithAttachments(ctx, key, input.Attachments, memo, status)
}

func (s *RecordService) finish(ctx context.Context, key string, memo *Memo, status int) (Note, int, error) {
	return s.finishWithAttachments(ctx, key, nil, memo, status)
}

func (s *RecordService) finishWithAttachments(ctx context.Context, key string, files []CreateAttachment, memo *Memo, status int) (Note, int, error) {
	if err := s.verify(ctx); err != nil {
		return Note{}, 0, err
	}
	receipts, err := buildAttachmentReceipts(func(pos int) (string, error) {
		return s.attachmentName(key, pos)
	}, key, files, memo.Attachments)
	if err != nil {
		return Note{}, 0, err
	}
	if err := s.Store.updateNoteWrite(key, "succeeded", ""); err != nil {
		return Note{}, 0, err
	}
	if err := s.Store.Refresh(memo.Name, memo); err != nil {
		return Note{}, 0, err
	}
	note := memo.Note(s.Store.Settings)
	note.AttachmentReceipts = receipts
	return note, status, nil
}

type attachmentSource interface {
	GetAttachment(context.Context, string) (map[string]any, error)
	UploadAttachment(context.Context, string, string, CreateAttachment) error
}

func (s *RecordService) attachmentName(key string, position int) (string, error) {
	settings := s.Store.Settings
	_, err := s.Store.state.Exec(`INSERT OR IGNORE INTO attachment_writes
		(instance_id, user_name, idempotency_key, position, attachment_name) VALUES (?, ?, ?, ?, ?)`,
		settings.Memos.InstanceID, settings.Memos.User, key, position,
		"attachments/"+derivedID(settings.CursorSecret, "attachment", settings.Memos.InstanceID, settings.Memos.User, key, strconv.Itoa(position)))
	if err != nil {
		return "", err
	}
	var name string
	err = s.Store.state.QueryRow(`SELECT attachment_name FROM attachment_writes
		WHERE instance_id = ? AND user_name = ? AND idempotency_key = ? AND position = ?`,
		settings.Memos.InstanceID, settings.Memos.User, key, position).Scan(&name)
	return name, err
}

func (s *RecordService) attach(ctx context.Context, key string, memo *Memo, files []CreateAttachment) (*Memo, error) {
	source, ok := s.Source.(attachmentSource)
	if !ok {
		return nil, upstreamError("UPSTREAM_PROTOCOL", "Source does not support attachments")
	}
	names := []string{}
	for position, file := range files {
		name, err := s.attachmentName(key, position)
		if err != nil {
			return nil, err
		}
		names = append(names, name)
		if err := s.verify(ctx); err != nil {
			return nil, err
		}
		// Recheck the parent before each upload, including resumed partial requests.
		parent, err := s.Source.Get(ctx, memo.Name)
		if err != nil {
			return nil, err
		}
		if parent == nil {
			return nil, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
		}
		raw, err := source.GetAttachment(ctx, name)
		if err != nil {
			return nil, err
		}
		if raw == nil {
			if err := source.UploadAttachment(ctx, name, memo.Name, file); err != nil {
				return nil, err
			}
			raw, err = source.GetAttachment(ctx, name)
			if err != nil {
				return nil, err
			}
		}
		// Memos may strip image metadata and change size; the parent is the ownership boundary.
		if raw == nil || raw["name"] != name || raw["memo"] != memo.Name ||
			raw["filename"] != file.Filename || raw["type"] != file.Type {
			return nil, failure("WRITE_CONFLICT", "The reserved attachment differs from this request", 409, false)
		}
	}
	fresh, err := s.Source.Get(ctx, memo.Name)
	if err != nil {
		return nil, err
	}
	if fresh == nil {
		return nil, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	}
	for _, name := range names {
		found := false
		for _, attachment := range fresh.Attachments {
			if attachment["name"] == name {
				found = true
			}
		}
		if !found {
			return nil, upstreamError("UPSTREAM_PROTOCOL", "Memos did not link the uploaded attachment")
		}
	}
	return fresh, nil
}

type memoMutationSource interface {
	UpdateMemo(context.Context, string, *string, string) (*Memo, error)
	DeleteMemo(context.Context, string) error
}

type attachmentMutationSource interface {
	attachmentSource
	DeleteAttachment(context.Context, string) error
	CheckAttachmentRemoval(context.Context, string, []string) error
}

// The single-user service serializes mutations across NoteService instances.
var noteMutationMu sync.Mutex

func (s *NoteService) mutationMemo(ctx context.Context, name string) (*Memo, error) {
	if err := s.Verify(ctx); err != nil {
		return nil, err
	}
	memo, err := s.fresh(ctx, name)
	if err != nil {
		return nil, err
	}
	if memo == nil {
		return nil, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	}
	return memo, nil
}

func (s *NoteService) checkAttachmentRemoval(ctx context.Context, memo *Memo, input UpdateNote) error {
	if len(input.RemoveAttachments) == 0 {
		return nil
	}
	content := memo.Content
	if input.Content != nil {
		content = *input.Content
	}
	return s.Source.(attachmentMutationSource).CheckAttachmentRemoval(ctx, content, input.RemoveAttachments)
}

// Each intent contains only fingerprints. It shares the durable write journal and
// attachment-name ledger without retaining private content or attachment bytes.
func (s *NoteService) saveMutation(key string, journal noteMutation, status string) error {
	data, err := json.Marshal(journal)
	if err != nil {
		return err
	}
	_, err = s.Store.state.Exec(`UPDATE note_writes SET status = ?, last_error = ?, updated_at = ?
		WHERE instance_id = ? AND user_name = ? AND idempotency_key = ?`,
		status, string(data), nowText(), s.Settings.Memos.InstanceID, s.Settings.Memos.User, key)
	return err
}

func (s *NoteService) confirmMutationAttachment(ctx context.Context, memo *Memo, step noteMutationStep) error {
	if step.Kind != "add" && step.Kind != "remove" {
		return nil
	}
	raw, err := s.Source.(attachmentMutationSource).GetAttachment(ctx, step.Name)
	if err != nil {
		return err
	}
	if step.Kind == "remove" {
		if raw != nil {
			return failure("WRITE_CONFLICT", "The removed attachment still exists", 409, false)
		}
		return nil
	}
	if raw == nil || raw["name"] != step.Name || raw["memo"] != memo.Name ||
		raw["filename"] != step.File.Filename || raw["type"] != step.File.Type {
		return failure("WRITE_CONFLICT", "The reserved attachment differs from this request", 409, false)
	}
	return nil
}

func (s *NoteService) applyMutation(ctx context.Context, memo *Memo, step noteMutationStep, input UpdateNote) error {
	switch step.Kind {
	case "memo":
		source := s.Source.(memoMutationSource)
		_, err := source.UpdateMemo(ctx, memo.Name, input.Content, input.State)
		return err
	case "add", "remove":
		source := s.Source.(attachmentMutationSource)
		raw, err := source.GetAttachment(ctx, step.Name)
		if err != nil {
			return err
		}
		if raw != nil && (raw["name"] != step.Name || raw["memo"] != memo.Name) {
			return failure("WRITE_CONFLICT", "Attachment belongs to a different resource", 409, false)
		}
		fresh, err := s.mutationMemo(ctx, memo.Name)
		if err != nil {
			return err
		}
		if fresh.SourceHash != memo.SourceHash {
			return sourceChanged()
		}
		if step.Kind == "remove" {
			if raw == nil {
				return failure("WRITE_CONFLICT", "The linked attachment is unavailable", 409, false)
			}
			return source.DeleteAttachment(ctx, step.Name)
		}
		if raw != nil {
			return failure("WRITE_CONFLICT", "The reserved attachment is not linked as expected", 409, false)
		}
		// Replays always use this persisted resource name, even after a lost response.
		return source.UploadAttachment(ctx, step.Name, memo.Name, step.File)
	}
	return nil
}

func (s *NoteService) updateLegacy(ctx context.Context, name, key string, input UpdateNote, files []CreateAttachment) (Note, error) {
	if _, ok := s.Source.(memoMutationSource); !ok {
		return Note{}, upstreamError("UPSTREAM_PROTOCOL", "Source does not support memo mutations")
	}
	if len(files)+len(input.RemoveAttachments) > 0 {
		if _, ok := s.Source.(attachmentMutationSource); !ok {
			return Note{}, upstreamError("UPSTREAM_PROTOCOL", "Source does not support attachment mutations")
		}
	}
	noteMutationMu.Lock()
	defer noteMutationMu.Unlock()
	if err := ctx.Err(); err != nil {
		return Note{}, err
	}
	// '~' cannot occur in a public creation key, isolating both write namespaces.
	writeKey := "~update:" + hashBytes([]byte(key))
	hash := hashBytes(canonicalJSON(map[string]any{"name": name, "input": input}))
	saved, err := s.Store.savedNoteHash(writeKey)
	if err != nil {
		return Note{}, err
	}
	if saved != "" && saved != hash {
		return Note{}, failure("IDEMPOTENCY_CONFLICT", "This idempotency key belongs to a different request", 409, false)
	}
	memo, err := s.mutationMemo(ctx, name)
	if err != nil {
		return Note{}, err
	}
	if saved == "" {
		if memo.SourceHash != input.SourceHash {
			return Note{}, sourceChanged()
		}
		if err := validateUpdateParent(memo, input, files); err != nil {
			return Note{}, err
		}
		if err := s.checkAttachmentRemoval(ctx, memo, input); err != nil {
			return Note{}, err
		}
	}
	write, err := s.Store.reserveNote(writeKey, hash)
	if err != nil {
		return Note{}, err
	}
	var data sql.NullString
	if err := s.Store.state.QueryRow(`SELECT last_error FROM note_writes WHERE instance_id = ? AND user_name = ? AND idempotency_key = ?`,
		s.Settings.Memos.InstanceID, s.Settings.Memos.User, writeKey).Scan(&data); err != nil {
		return Note{}, err
	}
	journal := noteMutation{}
	if data.Valid {
		if json.Unmarshal([]byte(data.String), &journal) != nil || !validSourceHash(journal.Checkpoint) {
			return Note{}, upstreamError("WRITE_OUTCOME_UNKNOWN", "Invalid persisted mutation checkpoint")
		}
	} else {
		if memo.SourceHash != input.SourceHash {
			return Note{}, sourceChanged()
		}
		if err := validateUpdateParent(memo, input, files); err != nil {
			return Note{}, err
		}
		journal.Checkpoint = memo.SourceHash
		if err := s.saveMutation(writeKey, journal, "pending"); err != nil {
			return Note{}, err
		}
	}
	if write.Status == "succeeded" {
		if err := s.Verify(ctx); err != nil {
			return Note{}, err
		}
		records := newFixtureRecordService(s.Store, s.Source)
		receipts, err := buildReplayAttachmentReceipts(func(pos int) (string, bool, error) {
			return records.existingAttachmentName(writeKey, pos)
		}, key, files, memo.Attachments)
		if err != nil {
			return Note{}, err
		}
		note := memo.Note(s.Settings)
		note.AttachmentReceipts = receipts
		return note, nil
	}
	if saved != "" {
		if err := s.checkAttachmentRemoval(ctx, memo, input); err != nil {
			return Note{}, err
		}
	}
	steps := []noteMutationStep{}
	records := newFixtureRecordService(s.Store, s.Source)
	for position, file := range files {
		resource, err := records.attachmentName(writeKey, position)
		if err != nil {
			return Note{}, err
		}
		steps = append(steps, noteMutationStep{Kind: "add", Name: resource, File: file})
	}
	if input.Content != nil || input.State != "" {
		steps = append(steps, noteMutationStep{Kind: "memo"})
	}
	for _, resource := range input.RemoveAttachments {
		steps = append(steps, noteMutationStep{Kind: "remove", Name: resource})
	}
	if journal.Step < 0 || journal.Step > len(steps) || (journal.Step == len(steps) && journal.Pending != "") {
		return Note{}, upstreamError("WRITE_OUTCOME_UNKNOWN", "Invalid persisted mutation step")
	}
	for journal.Step < len(steps) {
		step := steps[journal.Step]
		memo, err = s.mutationMemo(ctx, name)
		if err != nil {
			return Note{}, err
		}
		applied := journal.Pending != "" && mutationApplied(memo, step, input, journal.Pending)
		if !applied {
			if memo.SourceHash != journal.Checkpoint {
				return Note{}, sourceChanged()
			}
			journal.Pending = mutationFingerprint(memo, step, input, true)
			if err := s.saveMutation(writeKey, journal, "unknown"); err != nil {
				return Note{}, err
			}
			// Memos 0.31 has no CAS. Identity and source rechecks bound each write.
			if err := s.applyMutation(ctx, memo, step, input); err != nil {
				return Note{}, err
			}
			memo, err = s.mutationMemo(ctx, name)
			if err != nil {
				return Note{}, err
			}
			if !mutationApplied(memo, step, input, journal.Pending) {
				return Note{}, sourceChanged()
			}
		}
		if err := s.confirmMutationAttachment(ctx, memo, step); err != nil {
			return Note{}, err
		}
		journal.Step++
		journal.Checkpoint, journal.Pending = memo.SourceHash, ""
		if err := s.saveMutation(writeKey, journal, "pending"); err != nil {
			return Note{}, err
		}
	}
	memo, err = s.mutationMemo(ctx, name)
	if err != nil {
		return Note{}, err
	}
	if memo.SourceHash != journal.Checkpoint {
		return Note{}, sourceChanged()
	}
	if err := s.Verify(ctx); err != nil {
		return Note{}, err
	}
	receipts, err := buildAttachmentReceipts(func(pos int) (string, error) {
		return records.attachmentName(writeKey, pos)
	}, key, files, memo.Attachments)
	if err != nil {
		return Note{}, err
	}
	if err := s.saveMutation(writeKey, journal, "succeeded"); err != nil {
		return Note{}, err
	}
	note := memo.Note(s.Settings)
	note.AttachmentReceipts = receipts
	return note, nil
}

func (s *NoteService) deleteLegacy(ctx context.Context, name, sourceHash string) error {
	if !memoPattern.MatchString(name) {
		return failure("INVALID_RESOURCE", "Invalid memo resource name", 422, false)
	}
	if !validSourceHash(sourceHash) {
		return failure("INVALID_ARGUMENT", "A valid source_hash is required", 422, false)
	}
	source, ok := s.Source.(memoMutationSource)
	if !ok {
		return upstreamError("UPSTREAM_PROTOCOL", "Source does not support memo mutations")
	}
	noteMutationMu.Lock()
	defer noteMutationMu.Unlock()
	if err := s.Verify(ctx); err != nil {
		return err
	}
	memo, err := s.fresh(ctx, name)
	if err != nil {
		return err
	}
	if memo == nil {
		return s.Verify(ctx)
	}
	if memo.SourceHash != sourceHash {
		return sourceChanged()
	}
	if err := source.DeleteMemo(ctx, name); err != nil && errorCode(err) != "SOURCE_NOT_FOUND" {
		return err
	}
	if err := s.Verify(ctx); err != nil {
		return err
	}
	fresh, err := s.fresh(ctx, name)
	if err != nil {
		return err
	}
	if fresh != nil {
		return upstreamError("WRITE_OUTCOME_UNKNOWN", "Memos did not confirm deletion; reload the note")
	}
	return s.Verify(ctx)
}
