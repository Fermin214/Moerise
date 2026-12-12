package moerise

import (
	"context"
	"io"
	"mime"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

const browserAttachmentLimit int64 = 128 << 20

var byteRangePattern = regexp.MustCompile(`^bytes=(?:[0-9]+-[0-9]*|-[0-9]+)$`)

type browserAttachmentSource interface {
	GetAttachment(context.Context, string) (map[string]any, error)
	OpenAttachment(context.Context, map[string]any, string, string) (*http.Response, error)
}

func inlineRasterImage(kind string) bool {
	switch kind {
	case "image/png", "image/jpeg", "image/gif", "image/webp", "image/avif":
		return true
	}
	return false
}

func validByteRange(value string) bool {
	if value == "" {
		return true
	}
	if len(value) > 64 || !byteRangePattern.MatchString(value) {
		return false
	}
	start, end, _ := strings.Cut(strings.TrimPrefix(value, "bytes="), "-")
	if start == "" {
		n, err := strconv.ParseInt(end, 10, 64)
		return err == nil && n > 0
	}
	first, err := strconv.ParseInt(start, 10, 64)
	if err != nil {
		return false
	}
	if end != "" {
		last, err := strconv.ParseInt(end, 10, 64)
		return err == nil && last >= first
	}
	return true
}

func (a *ClientAPI) serveAttachment(w http.ResponseWriter, r *http.Request, name, attachmentName string) error {
	if !memoPattern.MatchString(name) || !attachmentPattern.MatchString(attachmentName) {
		return failure("INVALID_RESOURCE", "Invalid attachment resource", 422, false)
	}
	if len(r.Header.Values("Range")) > 1 || !validByteRange(r.Header.Get("Range")) {
		return failure("INVALID_RANGE", "Only one valid byte range is supported", 416, false)
	}
	if source, ok := a.app.Source.(nativeSource); ok {
		return source.store.serveNativeAttachment(w, r, name, attachmentName)
	}
	notes := a.app.Notes
	if err := notes.Verify(r.Context()); err != nil {
		return err
	}
	parent, err := notes.fresh(r.Context(), name)
	if err != nil {
		return err
	}
	if parent == nil {
		return failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	}
	var linked map[string]any
	for _, item := range parent.Attachments {
		if item["name"] == attachmentName {
			linked = item
			break
		}
	}
	if linked == nil {
		return failure("SOURCE_NOT_FOUND", "Attachment is unavailable", 404, false)
	}
	source, ok := notes.Source.(browserAttachmentSource)
	if !ok {
		return upstreamError("UPSTREAM_PROTOCOL", "The source does not support file streaming")
	}
	file, err := source.GetAttachment(r.Context(), attachmentName)
	if err != nil {
		return err
	}
	if file == nil || file["name"] != attachmentName || file["memo"] != name ||
		file["filename"] != linked["filename"] || file["type"] != linked["type"] {
		return failure("SOURCE_NOT_FOUND", "Attachment is unavailable", 404, false)
	}
	response, err := source.OpenAttachment(r.Context(), file, r.Method, r.Header.Get("Range"))
	if err != nil {
		return err
	}
	defer response.Body.Close()
	// 发送响应头前再检查父笔记和身份，失败时不输出部分私人文件。
	fresh, err := notes.fresh(r.Context(), name)
	if err != nil {
		return err
	}
	if fresh == nil || fresh.SourceHash != parent.SourceHash {
		return failure("SOURCE_CHANGED", "Memo changed while opening the attachment", 409, true)
	}
	if err := notes.Verify(r.Context()); err != nil {
		return err
	}
	filename, _ := file["filename"].(string)
	kind, _ := file["type"].(string)
	disposition := "attachment"
	if inlineRasterImage(kind) {
		disposition = "inline"
	} else {
		kind = "application/octet-stream"
	}
	w.Header().Set("Content-Type", kind)
	w.Header().Set("Content-Disposition", mime.FormatMediaType(disposition, map[string]string{"filename": filename}))
	w.Header().Set("Content-Security-Policy", "sandbox; default-src 'none'")
	w.Header().Set("Accept-Ranges", "bytes")
	for _, key := range []string{"Content-Length", "Content-Range"} {
		if value := response.Header.Get(key); value != "" {
			w.Header().Set(key, value)
		}
	}
	w.WriteHeader(response.StatusCode)
	if r.Method != http.MethodHead {
		_, err = io.Copy(w, io.LimitReader(response.Body, browserAttachmentLimit))
		if err != nil {
			panic(http.ErrAbortHandler)
		}
		var extra [1]byte
		if n, err := response.Body.Read(extra[:]); n != 0 || (err != nil && err != io.EOF) {
			panic(http.ErrAbortHandler)
		}
	}
	return nil
}
