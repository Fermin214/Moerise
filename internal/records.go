package moerise

import (
	"context"
	"database/sql"
	"errors"
	"mime"
	"regexp"
	"strings"
	"unicode"
)

var idempotencyPattern = regexp.MustCompile(`^[a-zA-Z0-9._:-]{1,128}$`)
var tagPattern = regexp.MustCompile(`^[\p{L}\p{Nd}_-]+(/[\p{L}\p{Nd}_-]+)*$`)

func prepareNote(input CreateNote) (string, string, error) {
	if (strings.TrimSpace(input.Content) == "" && len(input.Attachments) == 0) || len(input.Content) > 65536 {
		return "", "", failure("INVALID_ARGUMENT", "A note requires content or attachments; content cannot exceed 65536 UTF-8 bytes", 422, false)
	}
	if err := validateAttachments(input.Attachments); err != nil {
		return "", "", err
	}
	return input.Content, noteRequestHash(input), nil
}

func validateAttachments(files []CreateAttachment) error {
	if len(files) > 10 {
		return failure("INVALID_ARGUMENT", "At most 10 attachments are allowed", 422, false)
	}
	total := 0
	for _, attachment := range files {
		mediaType, parameters, err := mime.ParseMediaType(attachment.Type)
		if !safeAttachmentFilename(attachment.Filename) ||
			err != nil || len(parameters) != 0 || mediaType != attachment.Type ||
			!strings.Contains(mediaType, "/") || len(attachment.Content) == 0 {
			return failure("INVALID_ARGUMENT", "Invalid attachment filename, MIME type or content", 422, false)
		}
		total += len(attachment.Content)
	}
	if total > 8*1024*1024 {
		return failure("INVALID_ARGUMENT", "Attachments exceed 8 MiB in total", 422, false)
	}
	return nil
}

func safeAttachmentFilename(name string) bool {
	return name != "" && len(name) <= 255 && !strings.ContainsAny(name, "/\\") &&
		!strings.ContainsFunc(name, unicode.IsControl) && strings.TrimSpace(name) == name && name != "." && name != ".."
}

func noteRequestHash(input CreateNote) string {
	// Hash file digests rather than retaining their bytes in product state.
	payload := map[string]any{"content": input.Content}
	if len(input.Attachments) > 0 {
		files := []map[string]string{}
		for _, attachment := range input.Attachments {
			files = append(files, map[string]string{"filename": attachment.Filename, "type": attachment.Type,
				"sha256": hashBytes(attachment.Content)})
		}
		payload["attachments"] = files
	}
	return hashBytes(canonicalJSON(payload))
}

func (s *Store) savedNoteHash(key string) (string, error) {
	var hash string
	err := s.state.QueryRow(`SELECT request_hash FROM note_writes
		WHERE instance_id = ? AND user_name = ? AND idempotency_key = ?`,
		s.Settings.Memos.InstanceID, s.Settings.Memos.User, key).Scan(&hash)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	return hash, err
}

type RecordService struct {
	Store         *Store
	Source        Source
	gate          chan struct{}
	fixtureCreate func(context.Context, string, CreateNote) (Note, int, error)
}

func NewRecordService(store *Store, source Source) *RecordService {
	return &RecordService{Store: store, Source: source}
}

func (s *RecordService) verify(ctx context.Context) error {
	if source, ok := s.Source.(nativeSource); ok {
		return source.store.requireReady(ctx)
	}
	version, err := s.Source.Identity(ctx)
	if err != nil {
		if healthErr := s.Store.SourceHealth(false, errorCode(err), ""); healthErr != nil {
			return healthErr
		}
		return err
	}
	return s.Store.SourceHealth(true, "", version)
}

func (s *RecordService) Create(ctx context.Context, key string, input CreateNote) (Note, int, error) {
	return s.create(ctx, key, input, "human")
}

func (s *RecordService) createFromBot(ctx context.Context, key string, input CreateNote) (Note, int, error) {
	return s.create(ctx, key, input, "bot")
}

func (s *RecordService) create(ctx context.Context, key string, input CreateNote, kind string) (Note, int, error) {
	if !idempotencyPattern.MatchString(key) {
		return Note{}, 0, failure("INVALID_ARGUMENT", "A valid Idempotency-Key header is required", 422, false)
	}
	if s.fixtureCreate != nil {
		return s.fixtureCreate(ctx, key, input)
	}
	return s.createNative(ctx, key, input, kind, "")
}
