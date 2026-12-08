package moerise

import (
	"context"
	"mime"
	"regexp"
	"strings"
	"unicode"
)

var idempotencyPattern = regexp.MustCompile(`^[a-zA-Z0-9._:-]{1,128}$`)
var tagPattern = regexp.MustCompile(`^[\p{L}\p{Nd}_-]+(/[\p{L}\p{Nd}_-]+)*$`)

const maxNoteWriteJSON = 16 << 20

func prepareNote(input CreateNote) error {
	if input.Attachments != nil && input.UploadedAttachments != nil {
		return failure("INVALID_ARGUMENT", "Use only one attachment field", 422, false)
	}
	if strings.TrimSpace(input.Content) == "" && len(input.Attachments)+len(input.UploadedAttachments) == 0 {
		return failure("INVALID_ARGUMENT", "A note requires content or attachments", 422, false)
	}
	return validateAttachments(input.Attachments)
}

func validateAttachments(files []CreateAttachment) error {
	for _, file := range files {
		if !validAttachmentMetadata(file.Filename, file.Type) || len(file.Content) == 0 {
			return failure("INVALID_ARGUMENT", "Invalid attachment filename, MIME type or content", 422, false)
		}
	}
	return nil
}

func validAttachmentMetadata(filename, kind string) bool {
	media, params, err := mime.ParseMediaType(kind)
	return safeAttachmentFilename(filename) && err == nil && len(params) == 0 && media == kind && strings.Contains(media, "/")
}

func safeAttachmentFilename(name string) bool {
	return name != "" && len(name) <= 255 && !strings.ContainsAny(name, "/\\") &&
		!strings.ContainsFunc(name, unicode.IsControl) && strings.TrimSpace(name) == name && name != "." && name != ".."
}

func noteRequestHash(input CreateNote, uploads []attachmentUploadMetadata, kind string) string {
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
	if len(uploads) > 0 {
		if kind == "bot" {
			files := make([]map[string]string, 0, len(uploads))
			for _, file := range uploads {
				files = append(files, map[string]string{"filename": file.Filename, "type": file.Type, "sha256": file.SHA256})
			}
			payload["attachments"] = files
		} else {
			payload["uploaded_attachments"] = uploads
		}
	}
	return hashBytes(canonicalJSON(payload))
}

type RecordService struct {
	Store  *Store
	Source Source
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
	return s.createNative(ctx, key, input, kind, "")
}
