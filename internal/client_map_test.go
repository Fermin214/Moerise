package moerise

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestClientStargazingTogglePreservesIndexAndSnapshot(t *testing.T) {
	api, fixture := clientFixture(t)
	cookie, identity := settingsSession(t, api)
	calls := clientMapIndex(t, api)
	store := api.app.Store
	before, err := api.app.Map.Read(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	vectors, err := store.VectorStatusContext(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	version := store.productVersion
	toggle := func(enabled bool) {
		t.Helper()
		body := fmt.Sprintf(`{"version":%d,"settings":{"stargazing":{"enabled":%t}}}`, version, enabled)
		reply := clientCall(api, "PATCH", clientSettingsPath, body, cookie, fixture.settings.Web.PublicOrigin, identity.CSRFToken)
		if reply.Code != 200 {
			t.Fatalf("toggle: %d %s", reply.Code, reply.Body)
		}
		version++
		validateAPISchema(t, clientSchema(t, "SettingsView"), reply.Body.Bytes())
	}
	toggle(false)
	reply := clientCall(api, "GET", "/api/app/v1/map", "", cookie, "", "")
	var disabled MapResponse
	if reply.Code != 200 || json.Unmarshal(reply.Body.Bytes(), &disabled) != nil ||
		disabled.Status != "disabled" || disabled.DisabledReason != "stargazing" || len(disabled.Points) != 0 {
		t.Fatalf("disabled response: %d %s", reply.Code, reply.Body)
	}
	validateAPISchema(t, clientSchema(t, "MapResponse"), reply.Body.Bytes())
	assertSettingsError(t, clientCall(api, "POST", "/api/app/v1/map/rebuild", "", cookie,
		fixture.settings.Web.PublicOrigin, identity.CSRFToken), 409, "STARGAZING_DISABLED")
	if err := api.app.Map.Update(t.Context()); err != nil || calls.Load() != 1 {
		t.Fatalf("disabled stars scheduled a layout: %d %v", calls.Load(), err)
	}
	reply = clientCall(api, "GET", "/api/app/v1/session", "", cookie, "", "")
	var session SessionIdentity
	if reply.Code != 200 || json.Unmarshal(reply.Body.Bytes(), &session) != nil || session.StargazingEnabled {
		t.Fatalf("disabled session: %d %s", reply.Code, reply.Body)
	}
	validateAPISchema(t, clientSchema(t, "ClientSession"), reply.Body.Bytes())
	loaded, err := loadPersistedProduct(fixture.settings)
	if err != nil || loaded.Stargazing.Enabled || !loaded.Embedding.Enabled {
		t.Fatalf("persisted independent toggle: %+v %v", loaded.Stargazing, err)
	}
	toggle(true)
	restored, err := api.app.Map.Read(t.Context())
	if err != nil || !reflect.DeepEqual(before, restored) {
		t.Fatalf("snapshot changed: %+v %v", restored, err)
	}
	after, err := store.VectorStatusContext(t.Context())
	if err != nil || !reflect.DeepEqual(vectors, after) || !store.Settings.Embedding.Enabled {
		t.Fatalf("embedding index changed: %+v %v", after, err)
	}
}

func TestClientMapContractAndMachineIsolation(t *testing.T) {
	api, fixture := clientFixture(t)
	cookie, identity := settingsSession(t, api)
	path, origin := "/api/app/v1/map", fixture.settings.Web.PublicOrigin
	assertSettingsError(t, clientCall(api, "GET", path, "", nil, "", ""), 401, "SESSION_UNAUTHORIZED")
	response := clientCall(api, "GET", path, "", cookie, "", "")
	var result MapResponse
	if response.Code != 200 || json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Status != "disabled" {
		t.Fatalf("disabled response: %d %s", response.Code, response.Body)
	}
	validateAPISchema(t, clientSchema(t, "MapResponse"), response.Body.Bytes())
	clientMapIndex(t, api)
	response = clientCall(api, "GET", path, "", cookie, "", "")
	if response.Code != 200 || json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Status != "ready" ||
		len(result.Points) != 3 || len(result.LayoutVersion) != 64 || result.VectorGeneration == "" || result.ProjectionRevision < 1 ||
		response.Header().Get("Cache-Control") != "no-store" || response.Header().Get("X-Request-ID") == "" ||
		len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("map contract: %d %s %v", response.Code, response.Body, response.Header())
	}
	validateAPISchema(t, clientSchema(t, "MapResponse"), response.Body.Bytes())
	for _, secret := range []string{fixture.settings.Memos.Token, fixture.settings.Web.StateEncryptionKey, "vector_hash", "base_url"} {
		if strings.Contains(response.Body.String(), secret) {
			t.Fatalf("map leaked credential or internal field: %s", secret)
		}
	}
	for _, point := range result.Points {
		if point.Name == "memos/archived" && point.Excerpt != "" {
			t.Fatalf("archived point exposed excerpt: %+v", point)
		}
		if point.Name == "memos/a" && (point.Excerpt != "private body a" || point.CreateTime == "") {
			t.Fatalf("point missed expected excerpt or create_time: %+v", point)
		}
	}
	assertSettingsError(t, clientCall(api, "GET", path+"?layout_version=old", "", cookie, "", ""), 422, "INVALID_ARGUMENT")
	assertSettingsError(t, clientCall(api, "HEAD", path, "", cookie, "", ""), 405, "METHOD_NOT_ALLOWED")
	assertSettingsError(t, clientCall(api, "POST", path, `{}`, cookie, origin, identity.CSRFToken), 405, "METHOD_NOT_ALLOWED")
	request := httptest.NewRequest("GET", path, nil)
	request.AddCookie(cookie)
	request.Header.Set("Authorization", "Bearer "+fixture.settings.AccessTokens[0].Token)
	response = httptest.NewRecorder()
	api.ServeHTTP(response, request)
	assertSettingsError(t, response, 403, "FORBIDDEN")
	machine, err := NewAPI(api.app)
	if err != nil {
		t.Fatal(err)
	}
	for _, scope := range []string{"notes:read", "sync:read"} {
		machine.startup.AccessTokens[0].Scopes = []string{scope}
		request := httptest.NewRequest("GET", "/api/ext/v1/map", nil)
		request.Header.Set("Authorization", "Bearer "+fixture.settings.AccessTokens[0].Token)
		response := httptest.NewRecorder()
		machine.ServeHTTP(response, request)
		if response.Code != 403 {
			t.Fatalf("machine map enabled by %s scope: %d", scope, response.Code)
		}
	}
}

func TestClientMapAuthenticationAndSourceShareDeadline(t *testing.T) {
	api, _ := clientFixture(t)
	cookie, _ := settingsSession(t, api)
	clientMapIndex(t, api)
	var deadlines []time.Time
	for _, client := range []*http.Client{api.app.Sessions.(*SessionService).auth.client, api.app.Source.(*MemosClient).client,
		api.app.Notes.Source.(*MemosClient).client} {
		client.Timeout = 0
		transport := client.Transport
		client.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
			deadline, ok := r.Context().Deadline()
			if !ok {
				t.Error("map authentication or source has no deadline")
			}
			deadlines = append(deadlines, deadline)
			if err := runtimePause(r.Context(), time.Millisecond); err != nil {
				return nil, err
			}
			return transport.RoundTrip(r)
		})
	}
	started := time.Now()
	cached := clientCall(api, "GET", "/api/app/v1/map", "", cookie, "", "")
	if cached.Code != 200 || len(deadlines) != 0 {
		t.Fatalf("warm map read unexpectedly called upstream: %d %s %v", cached.Code, cached.Body, deadlines)
	}
	api.app.Sessions.(*SessionService).ClearCache()
	response := clientCall(api, "GET", "/api/app/v1/map", "", cookie, "", "")
	if response.Code != 200 || len(deadlines) < 2 {
		t.Fatalf("uncached map auth did not use bounded deadline: %d %s %v", response.Code, response.Body, deadlines)
	}
	for _, deadline := range deadlines {
		if !deadline.Equal(deadlines[0]) || deadline.Before(started) || deadline.After(started.Add(mapRequestTimeout+100*time.Millisecond)) {
			t.Fatalf("authentication and map used different budgets: %v", deadlines)
		}
	}
}

func TestClientMapDeadlineCoversAuthenticationAndLocks(t *testing.T) {
	for _, stage := range []string{"authentication", "runtime_lock", "session_lock"} {
		t.Run(stage, func(t *testing.T) {
			api, _ := clientFixture(t)
			cookie, _ := settingsSession(t, api)
			unlock := func() {}
			switch stage {
			case "authentication":
				api.app.Sessions.(*SessionService).ClearCache()
				api.app.Sessions.(*SessionService).auth.client.Transport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
					<-r.Context().Done()
					return nil, r.Context().Err()
				})
			case "runtime_lock":
				api.app.runtimeMu.Lock()
				unlock = api.app.runtimeMu.Unlock
			case "session_lock":
				api.app.Sessions.(*SessionService).ClearCache()
				hash, _ := sessionHash(cookie.Value)
				var err error
				unlock, err = api.app.Sessions.(*SessionService).lock(t.Context(), hash)
				if err != nil {
					t.Fatal(err)
				}
			}
			var once sync.Once
			defer once.Do(unlock)
			ctx, cancel := context.WithTimeout(t.Context(), 40*time.Millisecond)
			defer cancel()
			request := httptest.NewRequest("GET", "/api/app/v1/map", nil).WithContext(ctx)
			request.AddCookie(cookie)
			response := httptest.NewRecorder()
			start := time.Now()
			api.ServeHTTP(response, request)
			if time.Since(start) > 500*time.Millisecond {
				t.Fatal("map budget did not interrupt lock or authentication")
			}
			assertSettingsError(t, response, 503, "MAP_RESOURCE_LIMIT")
		})
	}
}

func TestClientMapLogoutCancelsColdSnapshotRead(t *testing.T) {
	api, _ := clientFixture(t)
	cookie, _ := settingsSession(t, api)
	clientMapIndex(t, api)
	api.app.Map.Reset()
	db := api.app.Store.index
	held, err := db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer held.Rollback()
	before := db.Stats().WaitCount
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { done <- clientCall(api, "GET", "/api/app/v1/map", "", cookie, "", "") }()
	deadline := time.Now().Add(time.Second)
	for db.Stats().WaitCount == before && time.Now().Before(deadline) {
		runtimePause(t.Context(), time.Millisecond)
	}
	if db.Stats().WaitCount == before {
		t.Fatal("snapshot read did not reach the held connection")
	}
	if err := api.app.Sessions.Logout(t.Context(), cookie.Value); err != nil {
		t.Fatal(err)
	}
	select {
	case response := <-done:
		assertSettingsError(t, response, 503, "MAP_REQUEST_CANCELED")
	case <-time.After(time.Second):
		t.Fatal("logout did not cancel snapshot read")
	}
	assertSettingsError(t, clientCall(api, "GET", "/api/app/v1/map", "", cookie, "", ""), 401, "SESSION_UNAUTHORIZED")
}

func TestMapNotDiscoverableOrCallableThroughMCP(t *testing.T) {
	api, _ := mcpReadFixture(t)
	for _, token := range []string{strings.Repeat("r", 40), strings.Repeat("f", 40), strings.Repeat("w", 40)} {
		reply := callMCP(t, api, token, "tools/list", map[string]any{})
		data, _ := json.Marshal(reply)
		for _, name := range []string{"get_map", "read_map", "get_cognitive_map", "rebuild_map"} {
			if strings.Contains(string(data), `"`+name+`"`) {
				t.Fatalf("map discovered: %s", name)
			}
			mcpUnknownTool(t, api, token, name)
		}
	}
}
