package moerise

import (
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestClientPinnedNotesAndBough(t *testing.T) {
	api, _, _ := nativeMCPFixture(t)
	owner := revisionOwnerClient(t, api.App, claimRevisionTestOwner(t, api.App))
	path := func(note Note) string { return "/notes/" + strings.TrimPrefix(note.Name, "memos/") }
	first := readRevisionResponse[Note](t, owner(http.MethodPost, "/notes", "first", `{"content":"午后的阅读 #阅读"}`), 201)
	second := readRevisionResponse[Note](t, owner(http.MethodPost, "/notes", "second", `{"content":"再记一页 #阅读"}`), 201)
	legacyKey := "legacy-edit"
	legacyInput := map[string]string{"content": "午后的阅读札记 #阅读", "source_hash": first.SourceHash}
	legacyBody := string(canonicalJSON(legacyInput))
	first = readRevisionResponse[Note](t, owner(http.MethodPatch, path(first), legacyKey, legacyBody), 200)
	legacyHash := hashBytes(canonicalJSON(map[string]any{"name": first.Name, "input": legacyInput}))
	var persisted string
	if err := api.Store.state.QueryRow(`SELECT request_hash FROM note_writes WHERE idempotency_key=?`, "~update:"+hashBytes([]byte(legacyKey))).Scan(&persisted); err != nil || persisted != legacyHash {
		t.Fatalf("legacy hash = %q, want %q (%v)", persisted, legacyHash, err)
	}

	checkPin := func(fields map[string]json.RawMessage, want bool) {
		t.Helper()
		var pinned *bool
		if json.Unmarshal(fields["pinned"], &pinned) != nil || pinned == nil || *pinned != want {
			t.Fatalf("pinned = %s, want explicit %t", fields["pinned"], want)
		}
	}
	patch := func(note Note, pinned bool) string {
		t.Helper()
		body := canonicalJSON(map[string]any{"source_hash": note.SourceHash, "pinned": pinned})
		validateAPISchema(t, clientSchema(t, "ClientUpdateNote"), body)
		return string(body)
	}
	mapPoint := func(name, kind, reason string) {
		t.Helper()
		result := readRevisionResponse[struct {
			Points []struct {
				Name   string
				Kind   string
				Reason *string
			}
		}](t, owner(http.MethodGet, "/map", "", ""), 200)
		for _, point := range result.Points {
			if point.Name != name {
				continue
			}
			if point.Kind != kind || reason == "" && point.Reason != nil || reason != "" && (point.Reason == nil || *point.Reason != reason) {
				t.Fatalf("point %s = %+v, want %s (%s)", name, point, kind, reason)
			}
			return
		}
		t.Fatalf("missing point %s", name)
	}
	mapPoint(second.Name, "blossom", "recent")
	pinFirst := patch(first, true)
	pinResponse := owner(http.MethodPatch, path(first), "keep-first", pinFirst)
	pinned := readRevisionResponse[Note](t, pinResponse, 200)
	if !pinned.Pinned || pinned.Content != first.Content || pinned.Revision != first.Revision+1 || pinned.SourceHash == first.SourceHash {
		t.Fatalf("keep receipt = %+v", pinned)
	}
	if replay := readRevisionResponse[Note](t, owner(http.MethodPatch, path(first), "keep-first", pinFirst), 200); replay.Revision != pinned.Revision {
		t.Fatalf("keep replay = %+v", replay)
	}
	legacyReplay := readRevisionResponse[Note](t, owner(http.MethodPatch, path(first), legacyKey, legacyBody), 200)
	if legacyReplay.Revision != pinned.Revision || !legacyReplay.Pinned {
		t.Fatalf("legacy replay = %+v", legacyReplay)
	}
	conflict := owner(http.MethodPatch, path(first), "stale-unkeep", patch(first, false))
	assertSettingsError(t, conflict, 409, "SOURCE_CHANGED")
	mapPoint(first.Name, "blossom", "pinned")

	detail := owner(http.MethodGet, path(pinned), "", "")
	validateAPISchema(t, clientSchema(t, "ClientNote"), detail.Body.Bytes())
	checkPin(readRevisionResponse[map[string]json.RawMessage](t, detail, 200), true)
	type syncPage struct {
		Items  []map[string]json.RawMessage
		Cursor string `json:"next_cursor"`
	}
	full := readRevisionResponse[syncPage](t, owner(http.MethodGet, "/sync/notes", "", ""), 200)
	if len(full.Items) != 2 {
		t.Fatalf("full sync = %+v", full)
	}
	for _, item := range full.Items {
		checkPin(item, string(item["name"]) == `"`+first.Name+`"`)
	}
	pinnedSecond := readRevisionResponse[Note](t, owner(http.MethodPatch, path(second), "keep-second", patch(second, true)), 200)
	mapPoint(second.Name, "blossom", "pinned")
	mapPoint(first.Name, "red_bud", "")
	unpinResponse := owner(http.MethodPatch, path(second), "unkeep", patch(pinnedSecond, false))
	checkPin(readRevisionResponse[map[string]json.RawMessage](t, unpinResponse, 200), false)
	delta := readRevisionResponse[syncPage](t, owner(http.MethodGet, "/sync/notes?cursor="+url.QueryEscape(full.Cursor), "", ""), 200)
	if len(delta.Items) != 1 || string(delta.Items[0]["name"]) != `"`+second.Name+`"` {
		t.Fatalf("delta = %+v", delta)
	}
	checkPin(delta.Items[0], false)
	mapPoint(second.Name, "blossom", "recent")
}
