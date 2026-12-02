package moerise

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestClientStargazingTogglePreservesIndexAndSnapshot(t *testing.T) {
	api, fixture := clientFixture(t)
	cookie, identity := settingsSession(t, api)
	seedClientBough(t, api)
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
		reply := clientCall(api, "PATCH", clientSettingsPath, body, cookie, fixture.Web.PublicOrigin, identity.CSRFToken)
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
		fixture.Web.PublicOrigin, identity.CSRFToken), 409, "STARGAZING_DISABLED")
	reply = clientCall(api, "GET", "/api/app/v1/session", "", cookie, "", "")
	var session SessionIdentity
	if reply.Code != 200 || json.Unmarshal(reply.Body.Bytes(), &session) != nil || session.StargazingEnabled {
		t.Fatalf("disabled session: %d %s", reply.Code, reply.Body)
	}
	validateAPISchema(t, clientSchema(t, "ClientSession"), reply.Body.Bytes())
	loaded, err := loadPersistedProduct(fixture)
	if err != nil || loaded.Stargazing.Enabled || loaded.Embedding.Enabled {
		t.Fatalf("persisted independent toggle: %+v %v", loaded.Stargazing, err)
	}
	toggle(true)
	restored, err := api.app.Map.Read(t.Context())
	if err != nil || !reflect.DeepEqual(before, restored) {
		t.Fatalf("snapshot changed: %+v %v", restored, err)
	}
	after, err := store.VectorStatusContext(t.Context())
	if err != nil || !reflect.DeepEqual(vectors, after) || store.Settings.Embedding.Enabled {
		t.Fatalf("embedding index changed: %+v %v", after, err)
	}
}

func TestClientMapContractAndMachineIsolation(t *testing.T) {
	api, fixture := clientFixture(t)
	cookie, identity := settingsSession(t, api)
	path, origin := "/api/app/v1/map", fixture.Web.PublicOrigin
	assertSettingsError(t, clientCall(api, "GET", path, "", nil, "", ""), 401, "SESSION_UNAUTHORIZED")
	response := clientCall(api, "GET", path, "", cookie, "", "")
	var result MapResponse
	if response.Code != 200 || json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Status != "empty" {
		t.Fatalf("empty response: %d %s", response.Code, response.Body)
	}
	validateAPISchema(t, clientSchema(t, "MapResponse"), response.Body.Bytes())
	seedClientBough(t, api)
	response = clientCall(api, "GET", path, "", cookie, "", "")
	if response.Code != 200 || json.Unmarshal(response.Body.Bytes(), &result) != nil || result.Status != "ready" ||
		len(result.Points) != 2 || len(result.LayoutVersion) != 64 || result.Algorithm != boughAlgorithm || result.ProjectionRevision < 1 ||
		response.Header().Get("Cache-Control") != "no-store" || response.Header().Get("X-Request-ID") == "" ||
		len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("map contract: %d %s %v", response.Code, response.Body, response.Header())
	}
	validateAPISchema(t, clientSchema(t, "MapResponse"), response.Body.Bytes())
	for _, secret := range []string{fixture.Memos.Token, fixture.Web.StateEncryptionKey, "vector_hash", "base_url"} {
		if strings.Contains(response.Body.String(), secret) {
			t.Fatalf("map leaked credential or internal field: %s", secret)
		}
	}
	for _, point := range result.Points {
		if point.Name == "memos/archived" {
			t.Fatalf("archived point included: %+v", point)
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
	request.Header.Set("Authorization", "Bearer "+fixture.AccessTokens[0].Token)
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
		request.Header.Set("Authorization", "Bearer "+fixture.AccessTokens[0].Token)
		response := httptest.NewRecorder()
		machine.ServeHTTP(response, request)
		if response.Code != 403 {
			t.Fatalf("machine map enabled by %s scope: %d", scope, response.Code)
		}
	}
}

func TestClientMapLogoutCancelsColdSnapshotRead(t *testing.T) {
	api, _ := clientFixture(t)
	cookie, _ := settingsSession(t, api)
	seedClientBough(t, api)
	db := api.app.Store.indexReader()
	for range db.Stats().MaxOpenConnections {
		held, err := db.BeginTx(t.Context(), nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = held.Rollback() })
	}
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
	if err := api.app.localSessions.Logout(t.Context(), cookie.Value); err != nil {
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

func seedClientBough(t *testing.T, api *ClientAPI) {
	t.Helper()
	for _, name := range []string{"a", "b", "archived"} {
		raw := rawMemo(name, "private body "+name)
		if name == "archived" {
			raw["state"] = "ARCHIVED"
		}
		writeTestNote(t, api.app.Store, raw)
	}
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
