package moerise

import (
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
)

func TestExtraOriginsConfigValidation(t *testing.T) {
	config := nativeTestSettings(t).Web
	config.PublicOrigin = "http://127.0.0.1:8787"
	for _, origins := range [][]string{
		{"http://localhost:3000"}, {"http://127.0.0.1:8787"}, {"https://example.com/path"},
		{"https://user@example.com"}, {"https://example.com?x=y"},
		{"https://a.example", "https://b.example", "https://c.example", "https://d.example", "https://e.example"},
	} {
		config.ExtraOrigins = origins
		if err := config.validate(); err == nil {
			t.Errorf("accepted extra origins %v", origins)
		}
	}
	config.PublicOrigin = "https://notes.example"
	config.ExtraOrigins = []string{"https://NOTES.example:443/"}
	if err := config.validate(); err == nil {
		t.Fatal("accepted a duplicate of the primary origin")
	}
	for _, origins := range [][]string{
		{"https://NOTES.example:8443"},
		{"https://a.example", "https://A.example.:8443"},
	} {
		config.ExtraOrigins = origins
		if err := config.validate(); err == nil || !strings.Contains(err.Error(), "distinct hostnames") {
			t.Errorf("accepted shared HTTPS cookie hostname %v: %v", origins, err)
		}
	}
	t.Setenv("MOERISE_EXTRA_ORIGINS", "https://A.example:443/, https://a.example, https://b.example:08443")
	settings := Settings{Web: config}
	if err := settings.loadEnvironment(); err != nil {
		t.Fatal(err)
	}
	if err := settings.Web.validate(); err != nil ||
		!slices.Equal(settings.Web.ExtraOrigins, []string{"https://a.example", "https://b.example:8443"}) {
		t.Fatalf("normalized extra origins: %v (%v)", settings.Web.ExtraOrigins, err)
	}
}

func TestLocalSessionsIsolateConfiguredOrigins(t *testing.T) {
	const primary, first, second = "http://127.0.0.1:8787", "https://first.example", "https://second.example:8443"
	settings := nativeTestSettings(t)
	settings.Web.PublicOrigin = primary
	settings.Web.ExtraOrigins = []string{first, second}
	app := openTestApp(t, settings)
	if err := app.localSessions.claim(t.Context(), accountSetup{
		Username: "owner", Password: "correct", SetupToken: app.localSessions.setupToken,
	}); err != nil {
		t.Fatal(err)
	}
	api := NewClientAPI(app)
	proxied := func(r *http.Request) {
		r.Host = "FIRST.example:443"
		r.Header.Set("X-Forwarded-Proto", "https")
		r.RemoteAddr = "192.0.2.10:37000"
	}
	call := func(method, target, body, origin string, cookie *http.Cookie, change func(*http.Request)) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, target, strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:37000"
		r.Header.Set("Content-Type", "application/json")
		if origin != "" {
			r.Header.Set("Origin", origin)
		}
		if cookie != nil {
			r.AddCookie(cookie)
		}
		if change != nil {
			change(r)
		}
		response := httptest.NewRecorder()
		api.ServeHTTP(response, r)
		return response
	}
	const sessionPath = "/api/app/v1/session"
	const login = `{"username":"owner","password":"correct"}`
	signIn := func(target, origin string, change func(*http.Request), secure bool) *http.Cookie {
		t.Helper()
		response := call(http.MethodPost, target+sessionPath, login, origin, nil, change)
		cookies := response.Result().Cookies()
		if response.Code != 200 || len(cookies) != 1 || cookies[0].Name != sessionCookieName(origin) ||
			cookies[0].Secure != secure || !cookies[0].HttpOnly {
			t.Fatalf("login for %s: %d %s", origin, response.Code, response.Body)
		}
		return cookies[0]
	}
	remote := signIn(primary, first, proxied, true)
	other := signIn(second, second, nil, true)
	local := signIn(primary, primary, nil, false)
	for _, item := range []struct {
		target string
		cookie *http.Cookie
		change func(*http.Request)
		status int
	}{
		{primary, remote, proxied, 200},
		{second, other, nil, 200},
		{primary, local, nil, 200},
		{primary, other, proxied, 401},
		{second, remote, nil, 401},
		{primary, remote, nil, 401},
		{second, local, nil, 401},
		{"https://other.example", remote, nil, 403},
		{primary, local, func(r *http.Request) { r.Header.Set("Forwarded", "proto=http") }, 403},
		{primary, remote, func(r *http.Request) {
			proxied(r)
			r.Header.Add("X-Forwarded-Proto", "https")
		}, 403},
	} {
		path := sessionPath
		if item.status == 200 {
			path = "/api/app/v1/sync/notes"
		}
		if got := call(http.MethodGet, item.target+path, "", "", item.cookie, item.change); got.Code != item.status {
			t.Fatalf("GET %s: got %d, want %d: %s", item.target, got.Code, item.status, got.Body)
		}
	}
	if response := call(http.MethodPost, primary+sessionPath, login, second, nil, proxied); response.Code != 403 ||
		!strings.Contains(response.Body.String(), "ORIGIN_REJECTED") {
		t.Fatalf("cross-origin write: %d %s", response.Code, response.Body)
	}
	app.Close()
	settings.Web.ExtraOrigins = []string{second}
	api = NewClientAPI(openTestApp(t, settings))
	if got := call(http.MethodGet, primary+sessionPath, "", "", remote, proxied); got.Code != 403 {
		t.Fatalf("removed HTTPS origin: %d", got.Code)
	}
	if got := call(http.MethodGet, second+sessionPath, "", "", remote, nil); got.Code != 401 {
		t.Fatalf("removed origin's cookie works on remaining HTTPS origin: %d", got.Code)
	}
	if got := call(http.MethodGet, second+sessionPath, "", "", other, nil); got.Code != 200 {
		t.Fatalf("remaining origin lost its persisted session: %d", got.Code)
	}

	api.app.Close()
	settings.Web.ExtraOrigins = []string{first, second}
	api = NewClientAPI(openTestApp(t, settings))
	if got := call(http.MethodGet, primary+sessionPath, "", "", remote, proxied); got.Code != 401 {
		t.Fatalf("re-added origin accepted its revoked cookie: %d %s", got.Code, got.Body)
	}
	remote = signIn(primary, first, proxied, true)
	if got := call(http.MethodGet, primary+sessionPath, "", "", remote, proxied); got.Code != 200 {
		t.Fatalf("re-added origin rejected a new session: %d %s", got.Code, got.Body)
	}

	api.app.Close()
	settings.Web.Enabled, settings.Web.ExtraOrigins = false, nil
	disabled := openTestApp(t, settings)
	if disabled.localSessions != nil {
		t.Fatal("disabling Web initialized local sessions")
	}
	disabled.Close()
	settings.Web.Enabled, settings.Web.ExtraOrigins = true, []string{first, second}
	api = NewClientAPI(openTestApp(t, settings))
	if got := call(http.MethodGet, primary+sessionPath, "", "", remote, proxied); got.Code != 401 {
		t.Fatalf("re-added origin accepted a cookie after removal with Web disabled: %d %s", got.Code, got.Body)
	}
	if got := call(http.MethodGet, primary+sessionPath, "", "", local, nil); got.Code != 200 {
		t.Fatalf("disabling Web revoked the retained primary origin: %d %s", got.Code, got.Body)
	}
	other = signIn(second, second, nil, true)

	app = api.app
	app.Close()
	settings.Web.PublicOrigin, settings.Web.ExtraOrigins = second, nil
	api = NewClientAPI(openTestApp(t, settings))
	if got := call(http.MethodGet, primary+sessionPath, "", "", other, func(r *http.Request) {
		r.Header.Set("Forwarded", "host=second.example;proto=https")
	}); got.Code != 200 {
		t.Fatalf("single-origin legacy proxy compatibility: %d %s", got.Code, got.Body)
	}
}
