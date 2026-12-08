package moerise

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"
)

const attachmentUploadLifetime = 24 * time.Hour
const attachmentFilenameHeader = "X-Attachment-Filename"

type UploadedAttachmentRef struct {
	Token string `json:"token"`
}

type attachmentUploadMetadata struct {
	Filename string `json:"filename"`
	Type     string `json:"type"`
	Size     int64  `json:"size"`
	SHA256   string `json:"sha256"`
}

type UploadedAttachment struct {
	UploadedAttachmentRef
	attachmentUploadMetadata
}

type attachmentUploadExpired struct {
	*ServiceError
	Positions []int
}

func (e *attachmentUploadExpired) Unwrap() error { return e.ServiceError }

func (s *Store) uploadDirectory() string { return filepath.Join(s.attachmentDirectory(), ".uploads") }

func (s *Store) uploadSignature(payload string) []byte {
	mac := hmac.New(sha256.New, []byte(s.Settings.CursorSecret))
	_, _ = mac.Write([]byte(strings.Join([]string{"attachment-upload-v1", s.Settings.Memos.InstanceID, s.Settings.Memos.User, payload}, "\x00")))
	return mac.Sum(nil)
}

func (s *Store) resolveAttachmentUploads(refs []UploadedAttachmentRef) ([]attachmentUploadMetadata, error) {
	if len(refs) == 0 {
		return nil, nil
	}
	uploads := make([]attachmentUploadMetadata, len(refs))
	for i, ref := range refs {
		payload, signature, _ := strings.Cut(ref.Token, ".")
		if len(payload) > 4096 || len(signature) != base64.RawURLEncoding.EncodedLen(sha256.Size) {
			return nil, failure("INVALID_ARGUMENT", "Invalid attachment upload token", 422, false)
		}
		sig, err := base64.RawURLEncoding.DecodeString(signature)
		if err != nil || !hmac.Equal(sig, s.uploadSignature(payload)) {
			return nil, failure("INVALID_ARGUMENT", "Invalid attachment upload token", 422, false)
		}
		data, err := base64.RawURLEncoding.DecodeString(payload)
		if err != nil || json.Unmarshal(data, &uploads[i]) != nil || !validSourceHash(uploads[i].SHA256) {
			return nil, failure("INVALID_ARGUMENT", "Invalid attachment upload token", 422, false)
		}
	}
	return uploads, nil
}

type contextReader struct {
	io.Reader
	ctx context.Context
}

func (r contextReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.Reader.Read(p)
}

func (s *Store) stageAttachment(ctx context.Context, filename, kind string, data io.Reader, finish func() error) (UploadedAttachment, error) {
	if !validAttachmentMetadata(filename, kind) {
		return UploadedAttachment{}, failure("INVALID_ARGUMENT", "Invalid attachment filename or MIME type", 422, false)
	}
	dir := s.uploadDirectory()
	key, size, err := saveAttachmentBlob(dir, contextReader{data, ctx}, s.Settings.AttachmentQuota, "", func(tmp, target string) error {
		if finish != nil {
			if err := finish(); err != nil {
				return err
			}
		}
		s.noteMu.Lock()
		defer s.noteMu.Unlock()
		if err := ctx.Err(); err != nil {
			return err
		}
		info, err := os.Stat(tmp)
		if err != nil {
			return err
		}
		if info.Size() == 0 {
			return failure("INVALID_ARGUMENT", "Attachment must not be empty", 422, false)
		}
		now := time.Now()
		if err := os.Chtimes(tmp, now, now); err != nil {
			return err
		}
		return os.Rename(tmp, target)
	})
	if err != nil {
		return UploadedAttachment{}, err
	}
	meta := attachmentUploadMetadata{filename, kind, size, key}
	payload := base64.RawURLEncoding.EncodeToString(canonicalJSON(meta))
	token := payload + "." + base64.RawURLEncoding.EncodeToString(s.uploadSignature(payload))
	return UploadedAttachment{UploadedAttachmentRef{token}, meta}, nil
}

func (a *ClientAPI) uploadAttachment(w http.ResponseWriter, r *http.Request) (any, int, error) {
	media, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if media != "multipart/form-data" {
		return nil, 0, failure("UNSUPPORTED_MEDIA_TYPE", "Expected multipart/form-data", 415, false)
	}
	invalid := failure("INVALID_ARGUMENT", "Expected exactly one multipart file field", 422, false)
	streamDeadlines(w)
	controller := http.NewResponseController(w)
	defer interruptStream(r.Context(), controller.SetReadDeadline)()
	reader, err := r.MultipartReader()
	if err != nil {
		return nil, 0, invalid
	}
	part, err := reader.NextRawPart()
	if err != nil || part.FormName() != "file" || part.Header.Get("Content-Transfer-Encoding") != "" {
		return nil, 0, invalid
	}
	_, params, _ := mime.ParseMediaType(part.Header.Get("Content-Disposition"))
	filename := params["filename"]
	if filename == "" {
		return nil, 0, invalid
	}
	if encoded := r.Header.Get(attachmentFilenameHeader); encoded != "" {
		filename, err = url.PathUnescape(encoded)
		if err != nil || !utf8.ValidString(filename) {
			return nil, 0, failure("INVALID_ARGUMENT", "Invalid attachment filename", 422, false)
		}
	}
	kind, _, _ := mime.ParseMediaType(part.Header.Get("Content-Type"))
	if kind == "" {
		kind = "application/octet-stream"
	}
	uploaded, err := a.app.Store.stageAttachment(r.Context(), filename, kind, part, func() error {
		if _, err := reader.NextRawPart(); err != io.EOF {
			return invalid
		}
		return nil
	})
	if errors.Is(err, io.ErrUnexpectedEOF) {
		return nil, 0, invalid
	}
	return uploaded, http.StatusCreated, err
}

func interruptStream(ctx context.Context, deadline func(time.Time) error) func() {
	done := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(done)
		_ = deadline(time.Now())
	})
	return func() {
		if !stop() {
			<-done
		}
	}
}

func (s *Store) linkAttachmentUploads(uploads []attachmentUploadMetadata) error {
	var expired []int
	links := make(map[string]struct{})
	cutoff := time.Now().Add(-attachmentUploadLifetime)
	for i, file := range uploads {
		info, err := os.Lstat(filepath.Join(s.attachmentDirectory(), file.SHA256))
		if err == nil && info.Mode().IsRegular() && info.Size() == file.Size {
			continue
		}
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		info, err = os.Lstat(filepath.Join(s.uploadDirectory(), file.SHA256))
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		if err != nil || !info.Mode().IsRegular() || info.Size() != file.Size || info.ModTime().Before(cutoff) {
			expired = append(expired, i)
			continue
		}
		links[file.SHA256] = struct{}{}
	}
	if len(expired) > 0 {
		return &attachmentUploadExpired{&ServiceError{"ATTACHMENT_UPLOAD_EXPIRED", "Upload the missing attachments again", 409, true}, expired}
	}
	for hash := range links {
		if err := os.Link(filepath.Join(s.uploadDirectory(), hash), filepath.Join(s.attachmentDirectory(), hash)); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) cleanupAttachmentUploads(now time.Time) error {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	entries, err := os.ReadDir(s.uploadDirectory())
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	for _, entry := range entries {
		info, err := entry.Info()
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return err
		}
		if info.Mode().IsRegular() && info.ModTime().Before(now.Add(-attachmentUploadLifetime)) {
			if err := os.Remove(filepath.Join(s.uploadDirectory(), entry.Name())); err != nil && !errors.Is(err, os.ErrNotExist) {
				return err
			}
		}
	}
	return nil
}
