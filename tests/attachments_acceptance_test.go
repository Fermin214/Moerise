//go:build integration

package acceptance

import (
	"encoding/base64"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
)

func TestAttachmentsAcceptance(t *testing.T) {
	h := newHarness(t)
	c := managedClient(t, h)
	files := []map[string]string{
		{"filename": "first.txt", "type": "text/plain", "content": base64.StdEncoding.EncodeToString([]byte("first file"))},
		{"filename": "second.txt", "type": "text/plain", "content": base64.StdEncoding.EncodeToString([]byte("second file"))},
	}
	body := map[string]any{"attachments": files}
	note := c.call("POST", "/api/app/v1/notes", body, 201)
	name := note["name"]
	for _, item := range note["attachments"].([]any) {
		attachment := item.(map[string]any)
		target := attachment["content_url"].(string)
		req, _ := http.NewRequest("GET", h.base+target, nil)
		req.AddCookie(c.cookie)
		req.Header.Set("Range", "bytes=0-2")
		response, err := h.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		data, err := io.ReadAll(response.Body)
		response.Body.Close()
		if err != nil || len(data) != 3 || !strings.HasPrefix(attachment["filename"].(string), string(data)) || response.StatusCode != 206 {
			t.Fatalf("attachment range: %d %q %v", response.StatusCode, data, err)
		}
	}
	h.stop()
	snapshot := filepath.Join(h.root, "attachment-backup")
	h.command(true, "backup", "--output", snapshot)
	h.command(true, "rebuild-index")
	h.command(true, "restore", "--source", snapshot, "--safety-backup", filepath.Join(h.root, "attachment-safety"))
	h.start()
	c.call("POST", "/api/app/v1/session", map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
	replay := c.call("POST", "/api/app/v1/notes", body, 200)
	if replay["name"] != name || len(replay["attachments"].([]any)) != 2 || len(replay["attachment_receipts"].([]any)) != 2 {
		t.Fatalf("attachment resources changed on replay: %v", replay)
	}
}
