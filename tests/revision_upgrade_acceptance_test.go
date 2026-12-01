//go:build integration

package acceptance

import (
	"encoding/base64"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestUpgradeV050RevisionRollbackAcceptance(t *testing.T) {
	baseline := os.Getenv("MOERISE_V050_BINARY")
	if baseline == "" {
		t.Fatal("MOERISE_V050_BINARY must point to the released v0.5.0 binary")
	}
	baseline, err := filepath.Abs(baseline)
	if err != nil {
		t.Fatal(err)
	}
	if version, err := exec.CommandContext(t.Context(), baseline, "version").Output(); err != nil || strings.TrimSpace(string(version)) != "0.5.0" {
		t.Fatalf("invalid v0.5.0 binary: %q %v", version, err)
	}
	h := newNativeHarness(t, baseline)
	old := managedClient(t, h)
	h.ready()
	const originalBody = "升级前笔记 #中文"
	const attachmentBody = "旧版写入的附件\n"
	const syncPath = "/api/app/v1/sync/notes"
	create := map[string]any{"content": originalBody, "attachments": []map[string]string{
		{"filename": "升级附件.txt", "type": "text/plain", "content": base64.StdEncoding.EncodeToString([]byte(attachmentBody))},
	}}
	old.key = "v050-native-create"
	original := old.call(http.MethodPost, "/api/app/v1/notes", create, 201)
	if _, exists := original["revision"]; exists {
		t.Fatalf("v0.5.0 unexpectedly returned a revision: %v", original)
	}
	path := clientNotePath(original)
	baselineSync := old.call(http.MethodGet, syncPath, nil, 200)
	preUpgrade := filepath.Join(h.root, "v050-backup")
	h.stop()
	h.command(true, "backup", "--output", preUpgrade)

	h.binary = buildHarnessBinary(t, filepath.Join(h.root, "upgraded"))
	h.start()
	h.ready()
	login := func() *clientHarness {
		client := &clientHarness{h: h}
		client.call(http.MethodPost, "/api/app/v1/session",
			map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
		return client
	}
	owner, other := login(), login()
	detail := owner.call(http.MethodGet, path, nil, 200)
	assertNote := func(note, expected map[string]any, revision int) {
		t.Helper()
		if note["name"] != expected["name"] || note["content"] != expected["content"] ||
			note["source_hash"] != expected["source_hash"] || note["revision"] != float64(revision) {
			t.Fatalf("note does not match version %d: got %v expected %v", revision, note, expected)
		}
	}
	assertNote(detail, original, 1)
	syncNote := func(previous map[string]any, mode string, expected map[string]any, revision int) map[string]any {
		t.Helper()
		page := owner.call(http.MethodGet, syncPath+"?cursor="+url.QueryEscape(previous["next_cursor"].(string)), nil, 200)
		if items := page["items"].([]any); page["mode"] != mode || len(items) != 1 {
			t.Fatalf("unexpected %s sync page: %v", mode, page)
		} else {
			assertNote(items[0].(map[string]any), expected, revision)
		}
		return page
	}
	reset := syncNote(baselineSync, "reset", detail, 1)

	lostWrite := map[string]any{"content": "回执丢失的编辑", "source_hash": original["source_hash"]}
	owner.key = "lost-edit"
	owner.call(http.MethodPatch, path, lostWrite, 200)
	first := other.call(http.MethodGet, path, nil, 200)
	if first["revision"] != float64(2) || first["content"] != lostWrite["content"] {
		t.Fatalf("first write was not committed: %v", first)
	}
	other.key = "other-session-edit"
	const finalBody = "另一端确认的新正文"
	latest := other.call(http.MethodPatch, path, map[string]any{"content": finalBody, "source_hash": first["source_hash"]}, 200)
	if latest["content"] != finalBody || latest["revision"] != float64(3) {
		t.Fatalf("unexpected edit receipt: %v", latest)
	}
	assertNote(owner.call(http.MethodPatch, path, lostWrite, 200), latest, 3)
	owner.key = old.key
	assertNote(owner.call(http.MethodPost, "/api/app/v1/notes", create, 200), latest, 3)
	assertNote(owner.call(http.MethodGet, path, nil, 200), latest, 3)
	syncNote(reset, "delta", latest, 3)

	h.stop()
	safety := filepath.Join(h.root, "before-v050-rollback")
	if output := h.command(true, "rollback", "--backup", preUpgrade, "--safety-backup", safety); !strings.Contains(output, "switch binary/image back to 0.5.0") {
		t.Fatalf("rollback did not report the downgrade: %s", output)
	}
	h.binary = baseline
	h.start()
	h.ready()
	restoredClient := login()
	restored := restoredClient.call(http.MethodGet, path, nil, 200)
	if _, exists := restored["revision"]; exists || restored["content"] != originalBody || restored["source_hash"] != original["source_hash"] {
		t.Fatalf("v0.5.0 did not read the original note after rollback: %v", restored)
	}
	attachments := restored["attachments"].([]any)
	if len(attachments) != 1 || attachments[0].(map[string]any)["name"] != original["attachments"].([]any)[0].(map[string]any)["name"] {
		t.Fatalf("rollback changed the attachment reference: %v", attachments)
	}
	target := attachments[0].(map[string]any)["content_url"].(string)
	request, err := http.NewRequestWithContext(t.Context(), http.MethodGet, h.base+target, nil)
	if err != nil {
		t.Fatal(err)
	}
	request.AddCookie(restoredClient.cookie)
	response, err := h.client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if data, err := io.ReadAll(response.Body); err != nil || response.StatusCode != http.StatusOK || string(data) != attachmentBody {
		t.Fatalf("v0.5.0 did not return original attachment bytes: status=%d body=%q error=%v", response.StatusCode, data, err)
	}
}
