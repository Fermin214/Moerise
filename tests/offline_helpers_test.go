//go:build integration

package acceptance

import (
	"context"
	"encoding/json"
	"errors"

	moerise "moerise/internal"
)

// withOfflineApp holds the same writer lock as serve while exercising shared
// business services. Resources close before the subprocess starts again.
func (h *harness) withOfflineApp(call func(*moerise.App)) {
	h.t.Helper()
	h.stop()
	defer h.start()
	app, err := moerise.OpenApp(h.settings)
	if err != nil {
		h.t.Fatal(err)
	}
	defer app.Close()
	call(app)
}

func (h *harness) updateNote(name, key, state string, content *string) {
	h.t.Helper()
	h.withOfflineApp(func(app *moerise.App) {
		note, err := app.Notes.GetLocal(h.t.Context(), name)
		if err != nil {
			h.t.Fatal(err)
		}
		if _, err := app.Notes.Update(h.t.Context(), name, key,
			moerise.UpdateNote{Content: content, State: state, SourceHash: note.SourceHash}); err != nil {
			h.t.Fatal(err)
		}
	})
}

func (h *harness) deleteNote(name string) {
	h.t.Helper()
	h.withOfflineApp(func(app *moerise.App) {
		note, err := app.Notes.GetLocal(h.t.Context(), name)
		if err != nil {
			h.t.Fatal(err)
		}
		if err := app.Notes.Delete(h.t.Context(), name, note.SourceHash); err != nil {
			h.t.Fatal(err)
		}
	})
}

func businessResult(h *harness, value any, status int, err error, expected int) map[string]any {
	h.t.Helper()
	if err != nil {
		var service *moerise.ServiceError
		if !errors.As(err, &service) {
			h.t.Fatal(err)
		}
		status = service.Status
		value = map[string]any{"error": map[string]any{
			"code": service.Code, "message": service.Message, "retryable": service.Retryable,
		}}
	}
	if status != expected {
		h.t.Fatalf("business result: status=%d expected=%d value=%+v err=%v", status, expected, value, err)
	}
	data, err := json.Marshal(value)
	if err != nil {
		h.t.Fatal(err)
	}
	var result map[string]any
	if err := json.Unmarshal(data, &result); err != nil {
		h.t.Fatal(err)
	}
	return result
}

func (h *harness) recordInProcess(key string, input any, expected int) map[string]any {
	h.t.Helper()
	var result map[string]any
	h.withOfflineApp(func(app *moerise.App) {
		result = h.recordUsingApp(app, key, input, expected)
	})
	return result
}

func (h *harness) recordUsingApp(app *moerise.App, key string, input any, expected int) map[string]any {
	h.t.Helper()
	data, err := json.Marshal(input)
	if err != nil {
		h.t.Fatal(err)
	}
	var body moerise.CreateNote
	if err := json.Unmarshal(data, &body); err != nil {
		h.t.Fatal(err)
	}
	note, status, err := app.Records.Create(context.Background(), key, body)
	return businessResult(h, note, status, err, expected)
}
