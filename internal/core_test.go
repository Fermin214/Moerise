package moerise

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testSettings(t *testing.T) Settings {
	t.Helper()
	root := t.TempDir()
	s := DefaultSettings()
	s.Memos.InstanceID, s.Memos.BaseURL, s.Memos.PublicURL = "unit-instance", "http://memos:5230", "https://memos.example.com"
	s.Memos.User, s.Memos.Token, s.Memos.PageSize = "users/owner", strings.Repeat("u", 40), 2
	s.AccessTokens = []AccessToken{{"reader", strings.Repeat("r", 40), []string{"notes:read"}}, {"operator", strings.Repeat("o", 40), []string{"notes:read", "sync:read"}}}
	s.CursorSecret, s.StateDir, s.IndexDir = strings.Repeat("c", 40), filepath.Join(root, "state"), filepath.Join(root, "index")
	if err := s.Validate(); err != nil {
		t.Fatal(err)
	}
	return s
}

func testStore(t *testing.T, s Settings) *Store {
	t.Helper()
	store, err := NewStore(s)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	return store
}

func rawMemo(name, content string) map[string]any {
	return map[string]any{"name": "memos/" + name, "creator": "users/owner", "content": content,
		"state": "NORMAL", "visibility": "PRIVATE", "createTime": "2020-01-01T00:00:00Z", "updateTime": "2020-01-01T00:00:00Z"}
}

func testMemo(t *testing.T, name, content string) Memo {
	t.Helper()
	memo, err := normalizeMemo(rawMemo(name, content))
	if err != nil {
		t.Fatal(err)
	}
	return memo
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestRestoreRejectsCorruptionSchemaAndWriter(t *testing.T) {
	s := testSettings(t)
	store := testStore(t, s)
	snapshot := filepath.Join(t.TempDir(), "snapshot")
	if _, err := Backup(s, snapshot); err != nil {
		t.Fatal(err)
	}
	lock, err := AcquireWriter(s.StateDir)
	if err != nil {
		t.Fatal(err)
	}
	err = Restore(s, snapshot, filepath.Join(t.TempDir(), "blocked"))
	lock.Close()
	if err == nil || !strings.Contains(err.Error(), "Another Moerise writer") {
		t.Fatal("live restore was allowed")
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	file, err := os.OpenFile(filepath.Join(snapshot, "state.sqlite3"), os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = file.WriteString("corruption")
	file.Close()
	if err := Restore(s, snapshot, filepath.Join(t.TempDir(), "safety")); err == nil || !strings.Contains(err.Error(), "checksum") {
		t.Fatal("corrupt backup was accepted")
	}
}

func TestAPIContractAndSourceIsolation(t *testing.T) {
	s := testSettings(t)
	app := openTestApp(t, s)
	api, err := NewAPI(app)
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"a", "b", "c"} {
		writeTestNote(t, app.Store, rawMemo(name, "fresh"))
	}
	call := func(method, path, token, body string) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequest(method, path, strings.NewReader(body))
		if token != "" {
			request.Header.Set("Authorization", "Bearer "+token)
		}
		writer := httptest.NewRecorder()
		api.ServeHTTP(writer, request)
		return writer
	}
	for _, test := range []struct {
		method, path, token, body string
		status                    int
	}{
		{"GET", "/api/ext/v1/notes", "", "", 401},
		{"POST", "/api/ext/v1/sync", s.AccessTokens[0].Token, `{"mode":"full"}`, 403},
		{"POST", "/api/ext/v1/sync", s.AccessTokens[1].Token, `{"mode":"bad"}`, 403},
		{"POST", "/api/ext/v1/sync", s.AccessTokens[1].Token, `{"mode":"full","extra":true}`, 403},
		{"POST", "/api/ext/v1/sync", s.AccessTokens[1].Token, `{"mode":null}`, 403},
		{"GET", "/api/ext/v1/notes?page_size=0", s.AccessTokens[0].Token, "", 422},
		{"GET", "/api/ext/v1/notes/other", s.AccessTokens[0].Token, "", 404},
		{"GET", "/openapi.json", "", "", 200},
		{"GET", "/docs", "", "", 200},
		{"DELETE", "/api/ext/v1/sync", s.AccessTokens[1].Token, "", 403},
	} {
		response := call(test.method, test.path, test.token, test.body)
		if response.Code != test.status {
			t.Fatalf("%s %s: %d %s", test.method, test.path, response.Code, response.Body.String())
		}
		if response.Header().Get("Cache-Control") != "no-store" || response.Header().Get("X-Request-ID") == "" {
			t.Fatal("missing privacy or tracing headers")
		}
	}
	first := call("GET", "/api/ext/v1/notes?page_size=1", s.AccessTokens[0].Token, "")
	var page struct {
		Notes []Note `json:"notes"`
		Token string `json:"next_page_token"`
	}
	if err := json.Unmarshal(first.Body.Bytes(), &page); err != nil || len(page.Notes) != 1 || page.Token == "" || page.Notes[0].Content != "fresh" {
		t.Fatalf("incorrect first page: %s", first.Body.String())
	}
	if _, err := api.Notes.decodeCursor(page.Token, "ARCHIVED"); errorCode(err) != "INVALID_PAGE_TOKEN" {
		t.Fatal("cursor state was not enforced")
	}
	if _, err := api.Notes.decodeCursor(page.Token+"x", "NORMAL"); errorCode(err) != "INVALID_PAGE_TOKEN" {
		t.Fatal("cursor signature was not enforced")
	}
	var spec map[string]any
	if err := json.Unmarshal(openAPIJSON, &spec); err != nil {
		t.Fatal(err)
	}
}

func TestConfigRejectsUnknownAndInvalidValues(t *testing.T) {
	s := testSettings(t)
	for _, mutate := range []func(*Settings){
		func(s *Settings) { s.InstanceID = "../other" },
		func(s *Settings) { s.MaxImportBytes = -1 },
		func(s *Settings) { s.AttachmentQuota = -1 },
		func(s *Settings) { s.StateDir = s.IndexDir },
		func(s *Settings) { s.AccessTokens[0].Scopes = []string{"notes:delete"} },
		func(s *Settings) { s.Sync.PollSeconds = 0 },
	} {
		var clone Settings
		data, _ := json.Marshal(s)
		_ = json.Unmarshal(data, &clone)
		mutate(&clone)
		if clone.Validate() == nil {
			t.Fatal("invalid configuration accepted")
		}
	}
	var target Settings
	if strictJSON(strings.NewReader(`{"unexpected":"secret"}`), &target) == nil {
		t.Fatal("unknown config field accepted")
	}
	if strictJSON(strings.NewReader(`{} {}`), &target) == nil {
		t.Fatal("multiple JSON values accepted")
	}
}

func TestTimestampAndCanonicalHash(t *testing.T) {
	memo := testMemo(t, "example", "original")
	if memo.UpdateTime != "2020-01-01T00:00:00.000000+00:00" {
		t.Fatal(memo.UpdateTime)
	}
	if got := string(canonicalJSON(map[string]any{"z": "中文<>&", "a": []any{true, 1, nil}})); got != `{"a": [true, 1, null], "z": "中文<>&"}` {
		t.Fatal(got)
	}
	if _, err := time.Parse(time.RFC3339Nano, memo.UpdateTime); err != nil {
		t.Fatal(err)
	}
}

func TestOptionalAccessTokensDisableExternalAndMCP(t *testing.T) {
	s := testSettings(t)
	s.AccessTokens = nil
	if err := s.Validate(); err != nil {
		t.Fatalf("empty access_tokens rejected: %v", err)
	}
	api, err := NewAPI(openTestApp(t, s))
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ method, path string }{
		{"GET", "/api/ext/v1/notes"},
		{"POST", "/mcp"},
	} {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(`{}`))
		rec := httptest.NewRecorder()
		api.ServeHTTP(rec, req)
		if rec.Code != 404 {
			t.Fatalf("%s %s = %d, want 404", tc.method, tc.path, rec.Code)
		}
	}
}
