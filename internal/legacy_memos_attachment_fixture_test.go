package moerise

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
)

func (m *MemosClient) DeleteAttachment(ctx context.Context, name string) error {
	if !attachmentPattern.MatchString(name) {
		return failure("INVALID_ARGUMENT", "Invalid attachment resource", 422, false)
	}
	var response map[string]any
	return m.do(ctx, http.MethodDelete, "/api/v1/"+name, nil, nil, &response)
}

func (m *MemosClient) GetAttachment(ctx context.Context, name string) (map[string]any, error) {
	if !attachmentPattern.MatchString(name) {
		return nil, failure("INVALID_ARGUMENT", "Invalid attachment resource", 422, false)
	}
	var raw map[string]any
	err := m.request(ctx, "/api/v1/"+name, nil, &raw)
	if errorCode(err) == "SOURCE_NOT_FOUND" {
		return nil, nil
	}
	return raw, err
}

func (m *MemosClient) DownloadAttachment(ctx context.Context, attachment map[string]any) (CreateAttachment, error) {
	name, _ := attachment["name"].(string)
	filename, _ := attachment["filename"].(string)
	kind, _ := attachment["type"].(string)
	if !attachmentPattern.MatchString(name) || filename == "" {
		return CreateAttachment{}, upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos image resource")
	}
	request, err := http.NewRequestWithContext(ctx, "GET", m.config.BaseURL+"/file/"+name+"/"+url.PathEscape(filename), nil)
	if err != nil {
		return CreateAttachment{}, err
	}
	request.Header.Set("Authorization", "Bearer "+m.config.Token)
	response, err := m.client.Do(request)
	if err != nil {
		return CreateAttachment{}, upstreamError("UPSTREAM_UNAVAILABLE", "Memos image download failed")
	}
	defer response.Body.Close()
	if response.StatusCode == 404 {
		return CreateAttachment{}, failure("SOURCE_NOT_FOUND", "Memos image is unavailable", 404, false)
	}
	if response.StatusCode != 200 {
		return CreateAttachment{}, upstreamError("UPSTREAM_UNAVAILABLE", "Memos image download failed")
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, 10*1024*1024+1))
	if err != nil {
		return CreateAttachment{}, upstreamError("UPSTREAM_UNAVAILABLE", "Memos image download failed")
	}
	if len(data) == 0 || len(data) > 10*1024*1024 {
		return CreateAttachment{}, failure("CHANNEL_IMAGE_SIZE", "Image must contain 1 byte to 10 MiB", 422, false)
	}
	return CreateAttachment{Filename: filename, Type: kind, Content: data}, nil
}

func (m *MemosClient) UploadAttachment(ctx context.Context, name, memo string, input CreateAttachment) error {
	if !attachmentPattern.MatchString(name) || !memoPattern.MatchString(memo) {
		return failure("INVALID_ARGUMENT", "Invalid attachment or memo resource", 422, false)
	}
	body, _ := json.Marshal(map[string]any{"filename": input.Filename, "type": input.Type,
		"content": input.Content, "memo": memo})
	var response map[string]any
	return m.do(ctx, http.MethodPost, "/api/v1/attachments",
		url.Values{"attachmentId": {strings.TrimPrefix(name, "attachments/")}}, body, &response)
}

func (m *MemosClient) OpenAttachment(ctx context.Context, file map[string]any, method, byteRange string) (*http.Response, error) {
	name, _ := file["name"].(string)
	filename, _ := file["filename"].(string)
	if !attachmentPattern.MatchString(name) || filename == "" ||
		(method != http.MethodGet && method != http.MethodHead) || !validByteRange(byteRange) {
		return nil, failure("INVALID_ARGUMENT", "Invalid attachment request", 422, false)
	}
	// Memos 0.31 的文件路由只注册 GET；HEAD 复用该响应头并立即关闭正文。
	request, err := http.NewRequestWithContext(ctx, http.MethodGet,
		m.config.BaseURL+"/file/"+name+"/"+url.PathEscape(filename), nil)
	if err != nil {
		return nil, upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos attachment path")
	}
	request.Header.Set("Authorization", "Bearer "+m.config.Token)
	request.Header.Set("Accept-Encoding", "identity")
	if byteRange != "" {
		request.Header.Set("Range", byteRange)
	}
	response, err := m.client.Do(request)
	if err != nil {
		return nil, upstreamError("UPSTREAM_UNAVAILABLE", "Memos attachment is unavailable")
	}
	switch response.StatusCode {
	case http.StatusOK, http.StatusPartialContent, http.StatusRequestedRangeNotSatisfiable:
		if response.ContentLength > browserAttachmentLimit {
			response.Body.Close()
			return nil, failure("ATTACHMENT_SIZE", "Attachment exceeds the 128 MiB download limit", 422, false)
		}
		return response, nil
	}
	response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		return nil, failure("SOURCE_NOT_FOUND", "Attachment is unavailable", 404, false)
	}
	if response.StatusCode == 401 || response.StatusCode == 403 {
		return nil, upstreamError("UPSTREAM_AUTH", "Memos rejected the configured credential")
	}
	return nil, upstreamError("UPSTREAM_UNAVAILABLE", "Memos attachment is unavailable")
}

func (m *MemosClient) CheckAttachmentRemoval(ctx context.Context, content string, names []string) error {
	destinations, err := attachmentImageDestinations(content)
	if err != nil {
		return err
	}
	var instance *url.URL
	loadedOrigin := false
	for _, destination := range destinations {
		parsed, err := url.Parse(destination)
		if err != nil || !strings.HasPrefix(parsed.Path, "/file/attachments/") {
			continue
		}
		if parsed.IsAbs() || parsed.Host != "" {
			if !loadedOrigin {
				var profile struct {
					InstanceURL string `json:"instanceUrl"`
				}
				if err := m.request(ctx, "/api/v1/instance/profile", nil, &profile); err != nil {
					return err
				}
				if origin := strings.TrimSpace(profile.InstanceURL); origin != "" {
					instance, err = url.Parse(origin)
					if err != nil || !instance.IsAbs() || instance.Host == "" {
						return upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos instance URL")
					}
				}
				loadedOrigin = true
			}
			// instanceUrl 是 Memos 的来源配置，不能用 Moerise PublicURL 代替。
			if parsed.Scheme == "" {
				withScheme := *parsed
				if instance != nil {
					withScheme.Scheme = instance.Scheme
				}
				if instance == nil || sameURLOrigin(&withScheme, instance) {
					return attachmentDeleteRejected()
				}
				continue
			}
			if instance == nil {
				return attachmentDeleteRejected()
			}
			if !sameURLOrigin(parsed, instance) {
				continue
			}
		}
		if parsed.RawQuery != "" || parsed.Fragment != "" || parsed.RawPath != "" ||
			strings.Contains(parsed.EscapedPath(), "%") {
			return attachmentDeleteRejected()
		}
		parts := strings.Split(strings.TrimPrefix(parsed.Path, "/file/attachments/"), "/")
		if (len(parts) != 1 && len(parts) != 2) || !attachmentPattern.MatchString("attachments/"+parts[0]) ||
			(len(parts) == 2 && parts[1] == "") {
			return attachmentDeleteRejected()
		}
		if slices.Contains(names, "attachments/"+parts[0]) {
			return attachmentReferenced()
		}
	}
	return nil
}
