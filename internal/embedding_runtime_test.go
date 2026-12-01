package moerise

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type runtimeTestEmbedding struct {
	dimensions int
	invoke     func(context.Context, EmbeddingPurpose) error
	close      func()
}

func (p *runtimeTestEmbedding) Close() {
	if p.close != nil {
		p.close()
	}
}

func (p *runtimeTestEmbedding) Embed(ctx context.Context, texts []string, purpose EmbeddingPurpose) (EmbeddingResult, error) {
	if p.invoke != nil {
		if err := p.invoke(ctx, purpose); err != nil {
			return EmbeddingResult{}, err
		}
	}
	result := EmbeddingResult{Vectors: make([][]float32, len(texts))}
	for index := range result.Vectors {
		vector := make([]float32, p.dimensions)
		vector[0] = 1
		result.Vectors[index] = vector
	}
	return result, ctx.Err()
}

func nativeEmbeddingApp(t *testing.T) (*API, string, *runtimeTestEmbedding) {
	t.Helper()
	settings := nativeTestSettings(t)
	settings.Embedding = embeddingTestConfig("http://embedding.test")
	token := strings.Repeat("t", 40)
	settings.AccessTokens = []AccessToken{{"static", token, []string{"notes:read"}}}
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	api, err := NewAPI(app)
	if err != nil {
		t.Fatal(err)
	}
	app.Search.Provider.Close()
	provider := &runtimeTestEmbedding{dimensions: settings.Embedding.Dimensions}
	app.Search.Provider, app.Vector.Provider = provider, provider
	return api, token, provider
}

const runtimeSearchRequest = `{"mode":"semantic","query":"needle"}`

func TestNativeVectorBatchRechecksAuthoritativeNoteBeforeSending(t *testing.T) {
	for _, test := range []struct {
		name        string
		incremental bool
		deleted     bool
	}{
		{"building edit", false, false},
		{"building delete", false, true},
		{"incremental edit", true, false},
		{"incremental delete", true, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			api, _, _ := nativeEmbeddingApp(t)
			ctx := t.Context()
			provider := &indexEmbedding{dimensions: api.Store.Settings.Embedding.Dimensions}
			api.Vector.Provider = provider
			if _, _, err := api.Records.Create(ctx, "stable-note", CreateNote{Content: "stable body"}); err != nil {
				t.Fatal(err)
			}
			if test.incremental {
				finishIndex(t, api.Vector)
			}
			original, _, err := api.Records.Create(ctx, "pending-note", CreateNote{Content: "stale private body"})
			if err != nil {
				t.Fatal(err)
			}
			note, err := api.Store.readNativeNote(ctx, original.Name)
			if err != nil || note == nil {
				t.Fatalf("pending note: %+v %v", note, err)
			}
			if test.deleted {
				softDeleteNative(note)
			} else {
				note.Content = "replacement body"
			}
			refreshNativeHash(note)
			if err := transactionContext(ctx, api.Store.state, func(tx *sql.Tx) error {
				return api.Store.writeNativeNote(ctx, tx, note)
			}); err != nil {
				t.Fatal(err)
			}

			provider.texts = nil
			if worked, err := api.Vector.Step(ctx); err != nil || worked || len(provider.texts) != 0 {
				t.Fatalf("stale batch before projection publication: worked=%t sent=%v err=%v", worked, provider.texts, err)
			}
			if err := api.Store.publishNativeNotes(ctx, []storedNote{*note}); err != nil {
				t.Fatal(err)
			}
			finishIndex(t, api.Vector)
			var sentReplacement bool
			for _, text := range provider.texts {
				if text == original.Content {
					t.Fatal("original private body was sent to the provider")
				}
				sentReplacement = sentReplacement || text == note.Content
			}
			if sentReplacement == test.deleted {
				t.Fatalf("unexpected document batch after publication: %v", provider.texts)
			}
		})
	}
}

func TestEmbeddingDisableWhileDocumentOrQueryIsInFlight(t *testing.T) {
	for _, endpoint := range []string{"worker", "client", "external", "mcp"} {
		t.Run(endpoint, func(t *testing.T) {
			api, token, provider := nativeEmbeddingApp(t)
			if _, _, err := api.Records.Create(t.Context(), "first-vector", CreateNote{Content: "needle fixture"}); err != nil {
				t.Fatal(err)
			}
			if endpoint != "worker" {
				finishIndex(t, api.Vector)
			}
			started, released, cancelled, closed := make(chan struct{}), make(chan struct{}), make(chan struct{}), make(chan struct{})
			unblock := sync.OnceFunc(func() { close(released) })
			provider.close = func() { close(closed) }
			provider.invoke = func(ctx context.Context, purpose EmbeddingPurpose) error {
				close(started)
				if purpose == EmbeddingDocument {
					select {
					case <-ctx.Done():
						close(cancelled)
					case <-released:
					}
				}
				<-released
				return nil
			}

			ctx, stop := context.WithCancel(t.Context())
			var call func()
			var response *httptest.ResponseRecorder
			var workerErr error
			switch endpoint {
			case "worker":
				call = func() { workerErr = api.runVector(ctx) }
			case "client":
				owner := revisionOwnerClient(t, api.App, claimRevisionTestOwner(t, api.App))
				call = func() { response = owner(http.MethodPost, "/search", "", runtimeSearchRequest) }
			case "external":
				call = func() {
					response = externalCall(api, http.MethodPost, "/api/ext/v1/search", token, runtimeSearchRequest)
				}
			case "mcp":
				call = func() {
					req := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"semantic_search","arguments":`+
						runtimeSearchRequest+`}}`))
					req.Header.Set("Authorization", "Bearer "+token)
					req.Header.Set("Content-Type", "application/json")
					req.Header.Set("Accept", "application/json, text/event-stream")
					req.Header.Set("MCP-Protocol-Version", "2025-11-25")
					response = httptest.NewRecorder()
					api.ServeHTTP(response, req)
				}
			}
			done := make(chan struct{})
			go func() {
				defer close(done)
				call()
			}()
			t.Cleanup(func() { unblock(); stop(); <-done })
			select {
			case <-started:
			case <-done:
				t.Fatalf("request completed before using the model: %v %v", response, workerErr)
			case <-time.After(5 * time.Second):
				t.Fatal("request did not reach the model")
			}

			generation := api.Store.embedding.id
			settingsCtx, cancel := context.WithTimeout(t.Context(), time.Second)
			defer cancel()
			view, err := api.UpdateSettings(settingsCtx, settingsChange(1, `{"embedding":{"enabled":false}}`))
			if err != nil || view.Version != 2 || api.Store.embedding.id != generation+1 {
				t.Fatalf("disable while model blocked: %+v %v", view, err)
			}
			if endpoint == "worker" {
				select {
				case <-cancelled:
				case <-time.After(time.Second):
					t.Fatal("old document embedding was not cancelled")
				}
			}
			select {
			case <-closed:
				t.Fatal("provider closed while the model call was still on the stack")
			default:
			}
			unblock()
			select {
			case <-closed:
			case <-time.After(time.Second):
				t.Fatal("idle retired provider was not closed")
			}
			stop()
			<-done
			if endpoint == "worker" {
				var saved int
				err := api.Store.indexReader().QueryRow("SELECT count(*) FROM vector_cache").Scan(&saved)
				if !errors.Is(workerErr, context.Canceled) || err != nil || saved != 0 {
					t.Fatalf("old job published after disabling: saved=%d worker=%v db=%v", saved, workerErr, err)
				}
			} else {
				want := http.StatusServiceUnavailable
				if endpoint == "mcp" {
					want = http.StatusOK
				}
				if response.Code != want || !strings.Contains(response.Body.String(), "EMBEDDING_DISABLED") {
					t.Fatalf("old query survived disabling: %d %s", response.Code, response.Body)
				}
			}
		})
	}
}

func TestNativeSemanticSearchKeepsPublishedVectorsDuringCatchUp(t *testing.T) {
	api, token, provider := nativeEmbeddingApp(t)
	ctx := t.Context()
	create := func(key, content string) Note {
		t.Helper()
		note, _, err := api.Records.Create(ctx, key, CreateNote{Content: content})
		if err != nil {
			t.Fatal(err)
		}
		return note
	}
	stable := create("stable-vector", "needle stable")
	stale := create("stale-vector", "old body")
	initial := finishIndex(t, api.Vector)
	search := func(mode string) *httptest.ResponseRecorder {
		t.Helper()
		body := string(canonicalJSON(map[string]string{"mode": mode, "query": "needle"}))
		return externalCall(api, http.MethodPost, "/api/ext/v1/search", token, body)
	}
	first := readRevisionResponse[SearchResponse](t, search("semantic"), 200)
	matrix := api.Search.matrix
	if len(first.Results) != 2 || matrix == nil {
		t.Fatalf("initial matrix: %+v", first)
	}
	newNote := create("new-vector", "new note")
	body := "updated body"
	if _, err := api.Notes.Update(ctx, stale.Name, "replace-stale-vector", UpdateNote{Content: &body, SourceHash: stale.SourceHash}); err != nil {
		t.Fatal(err)
	}
	lagging := readRevisionResponse[SearchResponse](t, search("semantic"), 200)
	if !lagging.Semantic.Used || len(lagging.Results) != 1 || lagging.Results[0].Note.Name != stable.Name || api.Search.matrix != matrix {
		t.Fatalf("lagging projection reused stale vectors or displaced valid vectors: %+v", lagging)
	}
	ready := finishIndex(t, api.Vector)
	updated := readRevisionResponse[SearchResponse](t, search("semantic"), 200)
	names := map[string]bool{}
	for _, result := range updated.Results {
		names[result.Note.Name] = true
	}
	if !updated.Semantic.Used || len(names) != 3 || !names[newNote.Name] || !names[stale.Name] ||
		api.Search.matrix == matrix || ready.Active.ID != initial.Active.ID {
		t.Fatalf("incremental publication did not renew the matrix: %+v", updated)
	}
	provider.invoke = func(_ context.Context, _ EmbeddingPurpose) error {
		return upstreamError("EMBEDDING_UNAVAILABLE", "query model is offline")
	}
	fallback := readRevisionResponse[SearchResponse](t, search("hybrid"), 200)
	if fallback.Mode != "keyword" || fallback.Semantic.Used || len(fallback.Results) != 1 || fallback.Results[0].Note.Name != stable.Name {
		t.Fatalf("query model outage lost keyword search: %+v", fallback)
	}
	if response := search("semantic"); response.Code != 503 || !strings.Contains(response.Body.String(), "EMBEDDING_UNAVAILABLE") {
		t.Fatalf("explicit semantic failure: %d %s", response.Code, response.Body)
	}
}
