package moerise

import (
	"context"
	"database/sql"
	"errors"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

type nativeSource struct{ store *Store }

type nativeAttachmentFile struct {
	*os.File
	unlock func()
}

func (f *nativeAttachmentFile) Close() error {
	defer f.unlock()
	return f.File.Close()
}

type sessionReader struct {
	io.ReadSeeker
	ctx context.Context
}

func (r sessionReader) Read(data []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.ReadSeeker.Read(data)
}

type sessionWriter struct {
	http.ResponseWriter
	ctx context.Context
}

func (w sessionWriter) Write(data []byte) (int, error) {
	if err := w.ctx.Err(); err != nil {
		return 0, err
	}
	return w.ResponseWriter.Write(data)
}

type deletedNote struct {
	Note
	DeletedAt string `json:"deleted_at"`
}

type trashPage struct {
	Notes []deletedNote `json:"notes"`
}

func (s nativeSource) Identity(ctx context.Context) (string, error) {
	return Version, s.store.requireReady(ctx)
}

func (s nativeSource) Get(ctx context.Context, name string) (*Memo, error) {
	note, err := s.store.readNativeNote(ctx, name)
	if err != nil || note == nil || note.State == "DELETED" {
		return nil, err
	}
	memo := note.memo()
	return &memo, nil
}

func (s *Store) openNativeAttachment(ctx context.Context, name, parent string) (_ storedAttachment, _ *nativeAttachmentFile, err error) {
	s.attachmentMu.RLock()
	defer func() {
		if err != nil {
			s.attachmentMu.RUnlock()
		}
	}()
	var file storedAttachment
	var modified string
	err = s.state.QueryRowContext(ctx, `SELECT a.name,a.filename,a.media_type,a.size_bytes,a.sha256,
		a.storage_key,a.create_time,n.update_time FROM note_attachments a
		JOIN notes n ON n.instance_id=a.instance_id AND n.user_name=a.user_name AND n.name=a.memo_name
		WHERE a.instance_id=? AND a.user_name=? AND a.name=? AND (?='' OR a.memo_name=?)
		AND a.deleted_at IS NULL AND n.state<>'DELETED'`,
		s.Settings.Memos.InstanceID, s.Settings.Memos.User, name, parent, parent).
		Scan(&file.Name, &file.Filename, &file.MediaType, &file.Size, &file.SHA256,
			&file.Key, &file.CreatedAt, &modified)
	if errors.Is(err, sql.ErrNoRows) {
		return file, nil, failure("SOURCE_NOT_FOUND", "Attachment is unavailable", 404, false)
	}
	if err != nil {
		return file, nil, err
	}
	if !validSourceHash(file.Key) {
		return file, nil, errors.New("invalid attachment storage key")
	}
	content, err := os.Open(filepath.Join(s.attachmentDirectory(), file.Key))
	if err != nil {
		return file, nil, err
	}
	return file, &nativeAttachmentFile{File: content, unlock: s.attachmentMu.RUnlock}, nil
}

func (s nativeSource) DownloadAttachment(ctx context.Context, attachment map[string]any) (CreateAttachment, error) {
	name, _ := attachment["name"].(string)
	file, content, err := s.store.openNativeAttachment(ctx, name, "")
	if err != nil {
		return CreateAttachment{}, err
	}
	defer content.Close()
	if file.Size > 8<<20 {
		return CreateAttachment{}, failure("ATTACHMENT_QUOTA", "Attachment exceeds the delivery size limit", 413, false)
	}
	data, err := io.ReadAll(io.LimitReader(content, 8<<20+1))
	if err == nil && int64(len(data)) != file.Size {
		err = errors.New("attachment size changed")
	}
	return CreateAttachment{Filename: file.Filename, Type: file.MediaType, Content: data}, err
}

func (s *Store) serveNativeAttachment(w http.ResponseWriter, r *http.Request, parent, name string) error {
	file, content, err := s.openNativeAttachment(r.Context(), name, parent)
	if err != nil {
		return err
	}
	defer content.Close()
	header := make([]byte, 512)
	size, err := content.ReadAt(header, 0)
	if err != nil && err != io.EOF {
		return err
	}
	kind, disposition := "application/octet-stream", "attachment"
	detected := http.DetectContentType(header[:size])
	if size >= 12 && string(header[4:8]) == "ftyp" &&
		(string(header[8:12]) == "avif" || string(header[8:12]) == "avis") {
		detected = "image/avif"
	}
	switch file.MediaType {
	case "image/png", "image/jpeg", "image/gif", "image/webp", "image/avif":
		if detected == file.MediaType {
			kind, disposition = file.MediaType, "inline"
		}
	}
	w.Header().Set("Content-Type", kind)
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Content-Disposition", mime.FormatMediaType(disposition, map[string]string{"filename": file.Filename}))
	w.Header().Set("Content-Security-Policy", "sandbox; default-src 'none'")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	created, _ := time.Parse(time.RFC3339Nano, file.CreatedAt)
	http.ServeContent(sessionWriter{w, r.Context()}, r, file.Filename, created, sessionReader{content, r.Context()})
	if r.Context().Err() != nil {
		panic(http.ErrAbortHandler)
	}
	return nil
}

func (s *Store) runTrashCleanup(ctx context.Context) error {
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	for {
		if err := s.cleanupTrash(ctx); err != nil && ctx.Err() == nil {
			slog.Warn("trash cleanup failed", "code", errorCode(err))
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}

func (s *Store) cleanupTrash(ctx context.Context) error {
	defer s.lockRuntime()()
	if err := s.cleanupImportPreviews(time.Now()); err != nil {
		return err
	}
	return s.purgeTrash(ctx, "", time.Now().UTC().AddDate(0, 0, -30).Format("2006-01-02T15:04:05.000000Z"))
}

func (a *ClientAPI) trashRoute(r *http.Request) (any, int, error) {
	store := a.app.Store
	tail := strings.TrimPrefix(r.URL.Path, "/api/app/v1/trash")
	if tail == "" {
		switch r.Method {
		case http.MethodGet:
			notes, err := store.readNativeNotes(r.Context(), `state='DELETED' ORDER BY deleted_at DESC,name`, nil)
			if err != nil {
				return nil, 0, err
			}
			result := make([]deletedNote, 0, len(notes))
			for _, note := range notes {
				result = append(result, deletedNote{clientNote(note.memo().Note(store.Settings)), note.DeletedAt.String})
			}
			return trashPage{Notes: result}, 200, nil
		case http.MethodDelete:
			return nil, 204, store.purgeTrash(r.Context(), "", "")
		}
	} else {
		segments := strings.Split(strings.TrimPrefix(tail, "/"), "/")
		name := "memos/" + segments[0]
		if memoPattern.MatchString(name) {
			if len(segments) == 1 && r.Method == http.MethodDelete {
				return nil, 204, store.purgeTrash(r.Context(), name, "")
			}
			if len(segments) == 2 && segments[1] == "restore" && r.Method == http.MethodPost {
				return nil, 204, store.changeDeletedState(r.Context(), name, "", true)
			}
		}
	}
	return nil, 0, failure("NOT_FOUND", "Not Found", 404, false)
}
