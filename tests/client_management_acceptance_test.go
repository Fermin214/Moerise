//go:build integration

package acceptance

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"net/url"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

func managedClient(t *testing.T, h *harness) *clientHarness {
	t.Helper()
	h.stop()
	h.settings.Web.Enabled = true
	h.settings.Web.PublicOrigin = h.base
	data, _ := json.Marshal(h.settings)
	if err := os.WriteFile(h.config, data, 0600); err != nil {
		t.Fatal(err)
	}
	h.start()
	c := &clientHarness{h: h}
	c.call("POST", "/api/app/v1/session",
		map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
	return c
}

func (c *clientHarness) enableEmbeddings(address, key string) {
	c.h.t.Helper()
	state := c.call("GET", "/api/app/v1/settings", nil, 200)
	c.call("PATCH", "/api/app/v1/settings", map[string]any{
		"version": state["version"], "settings": map[string]any{"embedding": map[string]any{
			"enabled": true, "base_url": address, "dimensions": 256, "batch_size": 2, "max_retries": 0,
		}}, "secrets": map[string]any{"embedding_api_key": map[string]string{"action": "replace", "value": key}},
	}, 200)
}

func clientNotePath(note map[string]any) string {
	return "/api/app/v1/notes/" + strings.TrimPrefix(note["name"].(string), "memos/")
}

func TestClientNativeExactTagsAcceptance(t *testing.T) {
	h := newHarness(t)
	c := managedClient(t, h)
	tags := []string{"C++", "R&D", "e\u0301", "👩‍💻"}
	c.key = "native-unicode-tags"
	native := c.call("POST", "/api/app/v1/notes",
		map[string]any{"content": "#" + strings.Join(tags, " #")}, 201)
	c.key = "native-tag-decoy"
	c.call("POST", "/api/app/v1/notes", map[string]string{"content": "#C #R #é #👩"}, 201)
	for _, tag := range tags {
		if !slices.Contains(native["tags"].([]any), any(tag)) {
			t.Fatalf("Core did not parse the native tag %q: %v", tag, native["tags"])
		}
		page := c.call("GET", "/api/app/v1/notes?tag="+url.QueryEscape(tag), nil, 200)
		rows := page["notes"].([]any)
		if len(rows) != 1 || rows[0].(map[string]any)["name"] != native["name"] {
			t.Fatalf("native tag %q did not filter exactly: %v", tag, page)
		}
	}
	query := url.Values{"tag": tags}
	page := c.call("GET", "/api/app/v1/notes?"+query.Encode(), nil, 200)
	if rows := page["notes"].([]any); len(rows) != 1 || rows[0].(map[string]any)["name"] != native["name"] {
		t.Fatalf("native tags did not combine exactly: %v", page)
	}
}

func TestClientMutationTimestampsAcceptance(t *testing.T) {
	h := newHarness(t)
	c := managedClient(t, h)
	c.key = "timestamp-create"
	native := c.call("POST", "/api/app/v1/notes", map[string]any{"content": "timestamps"}, 201)
	created := native["create_time"]
	for i, change := range []map[string]any{
		{"content": "edited timestamps"}, {"state": "ARCHIVED"}, {"state": "NORMAL"},
	} {
		native = c.call("GET", clientNotePath(native), nil, 200)
		change["source_hash"] = native["source_hash"]
		before := time.Now().UTC().Truncate(time.Second)
		c.key = fmt.Sprintf("timestamp-update-%d", i)
		native = c.call("PATCH", clientNotePath(native), change, 200)
		updated, err := time.Parse(time.RFC3339Nano, native["update_time"].(string))
		if err != nil || updated.Before(before) || native["create_time"] != created {
			t.Fatalf("mutation did not advance update_time while preserving create_time: %v, %v", native, err)
		}
	}
}

func TestClientAttachmentDeletionPreflightAcceptance(t *testing.T) {
	h := newHarness(t)
	c := managedClient(t, h)
	file := map[string]any{"filename": "资料.txt", "type": "text/plain",
		"content": base64.StdEncoding.EncodeToString([]byte("private attachment bytes\n"))}
	var picture bytes.Buffer
	if err := png.Encode(&picture, image.NewRGBA(image.Rect(0, 0, 1, 1))); err != nil {
		t.Fatal(err)
	}
	for _, syntax := range []string{"image", "reference-image", "link", "code", "fenced-code"} {
		c.key = "reference-create-" + syntax
		native := c.call("POST", "/api/app/v1/notes", map[string]any{
			"content": "caption", "attachments": []any{map[string]any{
				"filename": "picture.png", "type": "image/png",
				"content": base64.StdEncoding.EncodeToString(picture.Bytes()),
			}},
		}, 201)
		resource := native["attachments"].([]any)[0].(map[string]any)["name"].(string)
		destination := native["attachments"].([]any)[0].(map[string]any)["content_url"].(string)
		body := "![picture](" + destination + ")"
		switch syntax {
		case "reference-image":
			body = "![picture][pic]\n\n[pic]: " + destination
		case "link":
			body = "[download](" + destination + ")"
		case "code":
			body = "`" + body + "`"
		case "fenced-code":
			body = "```markdown\n" + body + "\n```"
		}
		c.key = "reference-body-" + syntax
		native = c.call("PATCH", clientNotePath(native),
			map[string]any{"source_hash": native["source_hash"], "content": body}, 200)
		native = c.call("GET", clientNotePath(native), nil, 200)
		c.key = "reference-delete-" + syntax
		remove := map[string]any{"source_hash": native["source_hash"], "content": body,
			"remove_attachments": []string{resource}}
		if syntax == "image" || syntax == "reference-image" {
			if syntax == "image" {
				c.key = "reference-reject-before-all-writes"
				c.call("PATCH", clientNotePath(native), map[string]any{
					"source_hash": native["source_hash"], "content": body + "\nchanged caption",
					"state": "ARCHIVED", "attachments": []any{file}, "remove_attachments": []string{resource},
				}, 422)
				c.key = "reference-delete-" + syntax
			}
			for range 2 {
				result := c.call("PATCH", clientNotePath(native), remove, 422)
				rejected := result["error"].(map[string]any)
				if rejected["code"] != "ATTACHMENT_REFERENCED" || rejected["retryable"] != false ||
					!strings.Contains(rejected["message"].(string), "memo content") {
					t.Fatalf("referenced image did not return a correctable error: %v", result)
				}
			}
			unchanged := c.call("GET", clientNotePath(native), nil, 200)
			if unchanged["source_hash"] != native["source_hash"] || len(unchanged["attachments"].([]any)) != 1 {
				t.Fatal("write preflight changed the rejected attachment, content, state or timestamp")
			}
			// 预检失败不占用幂等键；沿用草稿来源版本和键即可修正文后保存。
			remove["content"] = "corrected caption"
		}
		native = c.call("PATCH", clientNotePath(native), remove, 200)
		if len(native["attachments"].([]any)) != 0 {
			t.Fatalf("attachment deletion did not finish after reference correction: %v", native)
		}
	}
}
