package moerise

import (
	"bytes"
	"context"
	"database/sql"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"regexp"
	"time"
)

var attachmentPattern = regexp.MustCompile(`^attachments/[a-zA-Z0-9][a-zA-Z0-9-]{0,35}$`)

func (s *RecordService) existingAttachmentName(key string, position int) (string, bool, error) {
	settings := s.Store.Settings
	var name string
	err := s.Store.state.QueryRow(`SELECT attachment_name FROM attachment_writes
		WHERE instance_id = ? AND user_name = ? AND idempotency_key = ? AND position = ?`,
		settings.Memos.InstanceID, settings.Memos.User, key, position).Scan(&name)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	return name, err == nil, err
}

func buildAttachmentReceipts(resolveName func(int) (string, error), idempotencyKey string, digests []string, linked []map[string]any) ([]AttachmentReceipt, error) {
	return buildReplayAttachmentReceipts(func(pos int) (string, bool, error) {
		name, err := resolveName(pos)
		return name, true, err
	}, idempotencyKey, digests, linked)
}

func buildReplayAttachmentReceipts(resolveName func(int) (string, bool, error), idempotencyKey string, digests []string, linked []map[string]any) ([]AttachmentReceipt, error) {
	if len(digests) == 0 {
		return nil, nil
	}
	present := make(map[string]bool, len(linked))
	for _, item := range linked {
		if name, _ := item["name"].(string); name != "" {
			present[name] = true
		}
	}
	receipts := make([]AttachmentReceipt, 0, len(digests))
	for position, contentSHA := range digests {
		name, ok, err := resolveName(position)
		if err != nil {
			return nil, err
		}
		if !ok {
			if position < len(linked) {
				if legacy, _ := linked[position]["name"].(string); legacy != "" && present[legacy] {
					name = legacy
					ok = true
				}
			}
		}
		if !ok || !present[name] {
			return nil, upstreamError("UPSTREAM_PROTOCOL", "Memos did not link the uploaded attachment")
		}
		digest := hashBytes(canonicalJSON([]any{idempotencyKey, position, name, contentSHA}))
		receipts = append(receipts, AttachmentReceipt{
			Name:          name,
			Position:      position,
			ContentSHA256: contentSHA,
			ReceiptDigest: digest,
		})
	}
	return receipts, nil
}

func attachmentDigests(files []CreateAttachment, uploads []attachmentUploadMetadata) []string {
	digests := make([]string, 0, len(files)+len(uploads))
	for _, file := range files {
		digests = append(digests, hashBytes(file.Content))
	}
	for _, file := range uploads {
		digests = append(digests, file.SHA256)
	}
	return digests
}

type AttachmentStream struct {
	Filename string
	Type     string
	Size     int64
	Content  io.ReadCloser
}

type attachmentStreamSource interface {
	DownloadAttachment(context.Context, map[string]any) (AttachmentStream, error)
}

type multipartStream struct {
	io.Reader
	contentType string
	size        int64
}

func attachmentHTTPClient(client *http.Client) *http.Client {
	stream := *client
	stream.Timeout = 5 * time.Minute
	return &stream
}

func attachmentMultipart(field, value, fileField string, file AttachmentStream) (multipartStream, error) {
	var framing bytes.Buffer
	writer := multipart.NewWriter(&framing)
	if err := writer.WriteField(field, value); err != nil {
		return multipartStream{}, err
	}
	if _, err := writer.CreateFormFile(fileField, file.Filename); err != nil {
		return multipartStream{}, err
	}
	split := framing.Len()
	if err := writer.Close(); err != nil {
		return multipartStream{}, err
	}
	prefix, suffix := framing.Bytes()[:split], framing.Bytes()[split:]
	return multipartStream{io.MultiReader(bytes.NewReader(prefix), file.Content, bytes.NewReader(suffix)),
		writer.FormDataContentType(), int64(framing.Len()) + file.Size}, nil
}
