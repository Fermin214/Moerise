//go:build integration

package acceptance

import (
	"encoding/json"
	"fmt"
	"slices"
	"testing"

	moerise "moerise/internal"
)

func TestClientMapAcceptance(t *testing.T) {
	harness := newHarness(t)
	client := managedClient(t, harness)
	read := func() moerise.MapResponse {
		t.Helper()
		data, err := json.Marshal(client.call("GET", "/api/app/v1/map", nil, 200))
		if err != nil {
			t.Fatal(err)
		}
		var result moerise.MapResponse
		if err := json.Unmarshal(data, &result); err != nil || result.Algorithm != "bough-v1" {
			t.Fatalf("invalid Bough contract: %v %s", err, data)
		}
		return result
	}
	if empty := read(); empty.Status != "empty" || empty.Points == nil || len(empty.Points) != 0 {
		t.Fatalf("initial state: %+v", empty)
	}
	(&clientHarness{h: harness}).call("GET", "/api/app/v1/map", nil, 401)
	client.call("GET", "/api/app/v1/map?limit=1", nil, 422)
	for _, token := range []string{harness.reader, harness.operator} {
		for _, path := range []string{"/api/app/v1/map", "/api/ext/v1/map"} {
			harness.call(harness.base, path, "GET", token, nil, 403)
		}
	}
	contents := []string{"<img src=x onerror=alert(1)> #garden", "Balcony botanicals #garden", "A bicycle repair entry #work"}
	notes := make([]map[string]any, 0, len(contents))
	for index, content := range contents {
		client.key = fmt.Sprintf("bough-note-%d", index)
		notes = append(notes, client.call("POST", "/api/app/v1/notes", map[string]string{"content": content}, 201))
	}
	first := read()
	if first.Status != "ready" || first.Grouping != "tags" || len(first.Points) != len(notes) ||
		len(first.LayoutVersion) != 64 || len(first.LayoutFrame) != 64 || first.Bounds == nil || len(first.Branches) == 0 {
		t.Fatalf("ready shaped snapshot: %+v", first)
	}
	client.key = "bough-append"
	client.call("POST", "/api/app/v1/notes", map[string]string{"content": "Another entry #garden"}, 201)
	next := read()
	if next.LayoutFrame != first.LayoutFrame || next.LayoutVersion == first.LayoutVersion || len(next.Points) != len(notes)+1 {
		t.Fatal("append did not preserve frame and immediately update points")
	}
	for _, point := range first.Points {
		index := slices.IndexFunc(next.Points, func(post moerise.MapPoint) bool { return post.Name == point.Name })
		if index < 0 || next.Points[index].X != point.X || next.Points[index].Y != point.Y {
			t.Fatalf("append moved %s", point.Name)
		}
	}
	client.key = "bough-archive"
	client.call("PATCH", clientNotePath(notes[0]), map[string]any{"state": "ARCHIVED", "source_hash": notes[0]["source_hash"]}, 200)
	client.key = "bough-delete"
	client.call("DELETE", clientNotePath(notes[1]), map[string]any{"source_hash": notes[1]["source_hash"]}, 204)
	trimmed := read()
	if len(trimmed.Points) != 2 || trimmed.ProjectionRevision <= next.ProjectionRevision {
		t.Fatalf("archive or delete stayed visible: %+v", trimmed.Points)
	}
	queued := client.call("POST", "/api/app/v1/map/rebuild", nil, 202)
	if queued["status"] != "queued" || read().LayoutFrame == trimmed.LayoutFrame {
		t.Fatal("manual refresh did not change the frame")
	}
	settings := client.call("GET", "/api/app/v1/settings", nil, 200)
	client.call("PATCH", "/api/app/v1/settings", map[string]any{"version": settings["version"],
		"settings": map[string]any{"stargazing": map[string]bool{"enabled": false}}}, 200)
	if result := read(); result.Status != "disabled" || result.DisabledReason != "stargazing" {
		t.Fatalf("independent toggle: %+v", result)
	}
	client.call("POST", "/api/app/v1/map/rebuild", nil, 409)
}
