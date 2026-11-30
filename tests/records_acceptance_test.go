//go:build integration

package acceptance

import (
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func requireRecordError(t *testing.T, result map[string]any, code string) {
	t.Helper()
	detail, ok := result["error"].(map[string]any)
	if !ok || detail["code"] != code {
		t.Fatalf("expected error %s, got %v", code, result)
	}
	if code == "WRITE_OUTCOME_UNKNOWN" && detail["retryable"] != true {
		t.Fatalf("unknown write outcome must be retryable: %v", result)
	}
}

func (h *harness) requireRecord(note map[string]any, name, content string, tags []string) string {
	h.t.Helper()
	actual, ok := note["name"].(string)
	if !ok || !strings.HasPrefix(actual, "memos/") || actual == "memos/" || (name != "" && actual != name) {
		h.t.Fatalf("unexpected record resource: %v", note)
	}
	if note["instance_id"] != h.settings.Memos.InstanceID || note["creator"] != h.settings.Memos.User ||
		note["visibility"] != "PRIVATE" || note["content"] != content || note["state"] != "NORMAL" ||
		note["url"] != "/notes/"+strings.TrimPrefix(actual, "memos/") {
		h.t.Fatalf("incorrect record identity, content, visibility, or source URL: %v", note)
	}
	for _, field := range []string{"create_time", "update_time", "source_hash"} {
		if value, ok := note[field].(string); !ok || value == "" {
			h.t.Fatalf("record is missing %s: %v", field, note)
		}
	}
	values, ok := note["tags"].([]any)
	if !ok {
		h.t.Fatalf("record tags must be an array: %v", note)
	}
	actualTags := make([]string, 0, len(values))
	for _, value := range values {
		tag, ok := value.(string)
		if !ok {
			h.t.Fatalf("invalid record tag: %v", value)
		}
		actualTags = append(actualTags, tag)
	}
	slices.Sort(actualTags)
	expectedTags := slices.Clone(tags)
	slices.Sort(expectedTags)
	if !slices.Equal(actualTags, expectedTags) {
		h.t.Fatalf("record tags=%v expected=%v", actualTags, expectedTags)
	}
	return actual
}

func (h *harness) requireSourceRecords(names ...string) {
	h.t.Helper()
	found := []string{}
	for _, state := range []string{"NORMAL", "ARCHIVED"} {
		for _, note := range h.allNotes(state) {
			found = append(found, note["name"].(string))
		}
	}
	slices.Sort(found)
	expected := slices.Clone(names)
	slices.Sort(expected)
	if !slices.Equal(found, expected) {
		h.t.Fatalf("local notes=%v expected=%v", found, expected)
	}
}

func TestRecordsAcceptance(t *testing.T) {
	h := newHarness(t)
	body := map[string]any{"content": "记录正文 #测试\nsecond line #parent/child"}
	key := "records.A-Z_a-z:0-9"
	requireRecordError(t, h.call(h.base, "/api/ext/v1/notes", "POST", h.reader, body, 403), "FORBIDDEN")
	requireRecordError(t, h.recordInProcess("", body, 422), "INVALID_ARGUMENT")
	requireRecordError(t, h.recordInProcess("bad/key", body, 422), "INVALID_ARGUMENT")
	requireRecordError(t, h.recordInProcess(strings.Repeat("k", 129), body, 422), "INVALID_ARGUMENT")
	h.requireSourceRecords()

	content := body["content"].(string)
	tags := []string{"parent", "parent/child", "测试"}
	name := h.requireRecord(h.recordInProcess(key, body, 201), "", content, tags)
	h.requireRecord(h.recordInProcess(key, body, 200), name, content, tags)
	conflict := map[string]any{"content": "different"}
	requireRecordError(t, h.recordInProcess(key, conflict, 409), "IDEMPOTENCY_CONFLICT")
	h.requireSourceRecords(name)

	plainBody := map[string]any{"content": "plain text without tags"}
	plainKey := strings.Repeat("k", 128)
	plainName := h.requireRecord(h.recordInProcess(plainKey, plainBody, 201), "", plainBody["content"].(string), nil)
	h.requireSourceRecords(name, plainName)
	snapshot := filepath.Join(h.root, "records-snapshot")

	edited := "#edited\n\nedited locally"
	h.updateNote(name, "record-edit", "", &edited)
	fresh := h.recordInProcess(key, body, 200)
	h.requireRecord(fresh, name, edited, []string{"edited"})
	h.deleteNote(plainName)
	requireRecordError(t, h.recordInProcess(plainKey, plainBody, 404), "SOURCE_NOT_FOUND")

	h.stop()
	h.command(true, "backup", "--output", snapshot)
	checkPersisted := func() {
		t.Helper()
		h.requireRecord(h.recordInProcess(key, body, 200), name, edited, []string{"edited"})
		requireRecordError(t, h.recordInProcess(key, conflict, 409), "IDEMPOTENCY_CONFLICT")
		requireRecordError(t, h.recordInProcess(plainKey, plainBody, 404), "SOURCE_NOT_FOUND")
		h.requireSourceRecords(name)
	}
	for _, operation := range []string{"restart", "rebuild-index", "restore"} {
		h.stop()
		switch operation {
		case "rebuild-index":
			h.command(true, "rebuild-index")
		case "restore":
			h.command(true, "restore", "--source", snapshot, "--safety-backup", filepath.Join(h.root, "records-before-restore"))
		}
		h.start()
		h.ready()
		checkPersisted()
		t.Logf("PASS record replay, conflict, fresh source, and deleted source after %s", operation)
	}
}
