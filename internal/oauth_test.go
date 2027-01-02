package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
	"github.com/modelcontextprotocol/go-sdk/oauthex"
	"moerise/web"
)

const chatgptProductionCIMD = `{
  "client_id": "https://chatgpt.com/oauth/client.json",
  "client_name": "ChatGPT",
  "redirect_uris": [
    "https://chatgpt.com/connector_platform_oauth_redirect",
    "https://chatgpt.com/connector/oauth/9hkloNF"
  ],
  "grant_types": ["authorization_code", "refresh_token"],
  "response_types": ["code"],
  "token_endpoint_auth_method": "private_key_jwt",
  "token_endpoint_auth_methods_supported": ["none", "private_key_jwt"],
  "jwks_uri": "https://chatgpt.com/.well-known/jwks.json"
}`

func mockJSONResponse(status int, body string, cacheControl string) *http.Response {
	header := http.Header{"Content-Type": []string{"application/json; charset=utf-8"}}
	if cacheControl != "" {
		header.Set("Cache-Control", cacheControl)
	}
	return &http.Response{
		StatusCode: status,
		Header:     header,
		Body:       io.NopCloser(strings.NewReader(body)),
	}
}

func oauthTestFixture(t *testing.T, extraOrigins ...string) (*App, http.Handler, *http.Cookie, string, string) {
	t.Helper()
	settings := nativeTestSettings(t)
	settings.Web.Enabled = true
	settings.Web.PublicOrigin = "https://notes.example.com"
	settings.Web.ExtraOrigins = extraOrigins
	settings.Web.StateEncryptionKey = "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	account := accountSetup{Username: "owner", Password: "fixture-passphrase", SetupToken: app.localSessions.setupToken}
	if err := app.localSessions.claim(t.Context(), account); err != nil {
		t.Fatal(err)
	}
	raw, identity, err := app.localSessions.Login(t.Context(), account.Username, account.Password)
	if err != nil {
		t.Fatal(err)
	}
	apiHandler, err := NewHandler(app)
	if err != nil {
		t.Fatal(err)
	}
	fullHandler := web.Handler("", apiHandler)
	cookie := &http.Cookie{Name: sessionCookieName(settings.Web.PublicOrigin), Value: raw}
	return app, fullHandler, cookie, identity.CSRFToken, settings.Web.PublicOrigin
}

func oauthRequest(handler http.Handler, method, target string, body string, contentType string, cookie *http.Cookie, origin, csrf, bearer string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, target, strings.NewReader(body))
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	if strings.HasPrefix(target, "https://") {
		req.Header.Set("X-Forwarded-Proto", "https")
	}
	if cookie != nil {
		req.AddCookie(cookie)
	}
	if origin != "" {
		req.Header.Set("Origin", origin)
	}
	if csrf != "" {
		req.Header.Set("X-CSRF-Token", csrf)
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	return rec
}

func TestOAuthAvailabilityAndDiscoveryFullStack(t *testing.T) {
	// 1. Unclaimed instance: OAuth discovery, token, and /mcp are all 404.
	settings := nativeTestSettings(t)
	settings.Web.Enabled = true
	settings.Web.PublicOrigin = "https://notes.example.com"
	settings.Web.StateEncryptionKey = "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="
	unclaimed, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(unclaimed.Close)
	unclaimedAPI, err := NewHandler(unclaimed)
	if err != nil {
		t.Fatal(err)
	}
	unclaimedFull := web.Handler("", unclaimedAPI)
	for _, tc := range []struct{ method, path string }{
		{http.MethodGet, oauthProtectedResourceMCPPath},
		{http.MethodGet, oauthAuthorizationServerPath},
		{http.MethodPost, oauthTokenPath},
		{http.MethodPost, "/mcp"},
	} {
		rec := oauthRequest(unclaimedFull, tc.method, settings.Web.PublicOrigin+tc.path, "", "", nil, "", "", "")
		if rec.Code != http.StatusNotFound {
			t.Fatalf("unclaimed %s %s: got %d %s", tc.method, tc.path, rec.Code, rec.Body.String())
		}
	}

	// 2. Desktop auto-created passwordless account: OAuth unavailable.
	desktopSettings := nativeTestSettings(t)
	desktopSettings.Web.Enabled = true
	desktopSettings.Web.PublicOrigin = "http://127.0.0.1:18787"
	desktopSettings.Web.StateEncryptionKey = "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="
	desktopApp, err := openApp(desktopSettings, true)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(desktopApp.Close)
	desktopHandler, err := NewHandler(desktopApp)
	if err != nil {
		t.Fatal(err)
	}
	if rec := oauthRequest(desktopHandler, http.MethodGet, desktopSettings.Web.PublicOrigin+oauthAuthorizationServerPath, "", "", nil, "", "", ""); rec.Code != http.StatusNotFound {
		t.Fatalf("passwordless desktop OAuth should be 404, got %d", rec.Code)
	}

	// 2b. HTTP non-HTTPS local origin (even with password configured) does NOT expose OAuth per RFC 8414 §2.
	httpSettings := nativeTestSettings(t)
	httpSettings.Web.Enabled = true
	httpSettings.Web.PublicOrigin = "http://localhost:3000"
	httpApp, err := OpenApp(httpSettings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(httpApp.Close)
	if err := httpApp.localSessions.claim(t.Context(), accountSetup{
		Username: "owner", Password: "fixture-passphrase", SetupToken: httpApp.localSessions.setupToken,
	}); err != nil {
		t.Fatal(err)
	}
	httpHandler, err := NewHandler(httpApp)
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{oauthProtectedResourceMCPPath, oauthAuthorizationServerPath} {
		if rec := oauthRequest(httpHandler, http.MethodGet, httpSettings.Web.PublicOrigin+path, "", "", nil, "", "", ""); rec.Code != http.StatusNotFound {
			t.Fatalf("HTTP issuer %s should be 404, got %d", path, rec.Code)
		}
	}

	// 3. Claimed instance through full web.Handler -> NewHandler stack.
	_, full, _, _, origin := oauthTestFixture(t)
	prm := oauthRequest(full, http.MethodGet, origin+oauthProtectedResourceMCPPath, "", "", nil, "", "", "")
	if prm.Code != http.StatusOK || prm.Header().Get("Access-Control-Allow-Origin") != "*" {
		t.Fatalf("PRM: %d %v %s", prm.Code, prm.Header(), prm.Body.String())
	}
	var prmDoc struct {
		Resource             string   `json:"resource"`
		AuthorizationServers []string `json:"authorization_servers"`
		ScopesSupported      []string `json:"scopes_supported"`
	}
	if err := json.Unmarshal(prm.Body.Bytes(), &prmDoc); err != nil {
		t.Fatal(err)
	}
	if prmDoc.Resource != origin+"/mcp" || !slices.Equal(prmDoc.AuthorizationServers, []string{origin}) ||
		!slices.Equal(prmDoc.ScopesSupported, []string{"notes:read", "reviews:read"}) {
		t.Fatalf("unexpected PRM: %+v", prmDoc)
	}

	asm := oauthRequest(full, http.MethodGet, origin+oauthAuthorizationServerPath, "", "", nil, "", "", "")
	if asm.Code != http.StatusOK || asm.Header().Get("Access-Control-Allow-Origin") != "*" {
		t.Fatalf("ASM: %d %v %s", asm.Code, asm.Header(), asm.Body.String())
	}
	var asmDoc map[string]any
	if err := json.Unmarshal(asm.Body.Bytes(), &asmDoc); err != nil {
		t.Fatal(err)
	}
	if asmDoc["issuer"] != origin || asmDoc["authorization_endpoint"] != origin+"/oauth/authorize" ||
		asmDoc["token_endpoint"] != origin+"/oauth/token" ||
		asmDoc["client_id_metadata_document_supported"] != true ||
		asmDoc["authorization_response_iss_parameter_supported"] != true {
		t.Fatalf("unexpected ASM: %+v", asmDoc)
	}
	if _, hasReg := asmDoc["registration_endpoint"]; hasReg {
		t.Fatalf("DCR registration_endpoint should not be advertised in v1: %+v", asmDoc)
	}

	// Unauthenticated /mcp returns 401 with RFC 9728 WWW-Authenticate (not overwritten by writeError).
	unauth := oauthRequest(full, http.MethodPost, origin+"/mcp", `{}`, "application/json", nil, "", "", "")
	wantHeader := `Bearer resource_metadata="` + origin + oauthProtectedResourceMCPPath + `", scope="notes:read reviews:read"`
	if unauth.Code != http.StatusUnauthorized || unauth.Header().Get("WWW-Authenticate") != wantHeader {
		t.Fatalf("unauthenticated /mcp: %d %q (want %q)", unauth.Code, unauth.Header().Get("WWW-Authenticate"), wantHeader)
	}
	invalid := oauthRequest(full, http.MethodPost, origin+"/mcp", `{}`, "application/json", nil, "", "", "moerise_oat_bad")
	if invalid.Code != http.StatusUnauthorized || !strings.Contains(invalid.Header().Get("WWW-Authenticate"), `error="invalid_token"`) {
		t.Fatalf("invalid token /mcp: %d %q", invalid.Code, invalid.Header().Get("WWW-Authenticate"))
	}

	// /oauth/authorize returns embedded HTML shell with strict CSP.
	authPage := oauthRequest(full, http.MethodGet, origin+"/oauth/authorize?response_type=code", "", "", nil, "", "", "")
	if authPage.Code != http.StatusOK || !strings.Contains(authPage.Header().Get("Content-Type"), "text/html") ||
		!strings.Contains(authPage.Header().Get("Content-Security-Policy"), "form-action 'self'") {
		t.Fatalf("auth page: %d %v", authPage.Code, authPage.Header())
	}
}

func TestOAuthCIMDTransportAndSSRFGuard(t *testing.T) {
	blocked := []string{
		"127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
		"100.64.0.1", "100.127.28.46", "169.254.169.254",
		"0.0.0.0", "198.18.0.1", "203.0.113.10", "224.0.0.1",
		"::1", "::", "fc00::1", "fe80::1", "2001:db8::1",
		"::ffff:127.0.0.1", "::ffff:100.64.0.1", "::ffff:10.0.0.5",
	}
	for _, raw := range blocked {
		if isPublicOAuthIP(netip.MustParseAddr(raw)) {
			t.Fatalf("expected %s to be blocked", raw)
		}
	}
	allowed := []string{"1.1.1.1", "8.8.8.8", "93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946"}
	for _, raw := range allowed {
		if !isPublicOAuthIP(netip.MustParseAddr(raw)) {
			t.Fatalf("expected %s to be allowed", raw)
		}
	}

	svc := newOAuthService()
	tr, ok := svc.cimdClient.Transport.(*http.Transport)
	if !ok || tr.Proxy != nil {
		t.Fatalf("CIMD transport must disable ProxyFromEnvironment")
	}
	if err := svc.cimdClient.CheckRedirect(nil, nil); err == nil {
		t.Fatal("CIMD client must reject redirects")
	}
	// Dialing loopback via real CIMD transport must be rejected before connecting.
	localSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{}`))
	}))
	t.Cleanup(localSrv.Close)
	if _, err := svc.cimdClient.Get(localSrv.URL + "/client.json"); err == nil {
		t.Fatal("real CIMD client unexpectedly connected to loopback TLS server")
	}
	for _, bad := range []string{
		"http://chatgpt.com/oauth/client.json",
		"https://chatgpt.com/",
		"https://chatgpt.com",
		"https://user:pass@chatgpt.com/oauth/client.json",
		"https://chatgpt.com/oauth/../client.json",
		"https://chatgpt.com/oauth/client.json#frag",
		"https://127.0.0.1/client.json",
		"https://100.64.0.1/client.json",
	} {
		if _, err := validateCIMDURL(bad); err == nil {
			t.Fatalf("expected validateCIMDURL to reject %q", bad)
		}
	}

	// Verify CIMD negotiation rejects private_key_jwt-only client and accepts ChatGPT production CIMD.
	parsed, _ := url.Parse("https://chatgpt.com/oauth/client.json")
	meta, err := parseCIMDDocument(parsed.String(), parsed, []byte(chatgptProductionCIMD))
	if err != nil || meta.ClientName != "ChatGPT" || !meta.AllowRefresh {
		t.Fatalf("ChatGPT production CIMD failed: %+v %v", meta, err)
	}
	pkOnly := `{"client_id":"https://pk.example/client.json","redirect_uris":["https://pk.example/cb"],"token_endpoint_auth_methods_supported":["private_key_jwt"]}`
	pkURL, _ := url.Parse("https://pk.example/client.json")
	if _, err := parseCIMDDocument(pkURL.String(), pkURL, []byte(pkOnly)); err == nil {
		t.Fatal("expected private_key_jwt-only CIMD to be rejected")
	}

	// Explicit empty arrays must be rejected (M1), while grant_types=["authorization_code"] disables refresh.
	for _, tc := range []struct {
		name        string
		doc         string
		wantErr     bool
		wantRefresh bool
	}{
		{
			name:    "empty response_types",
			doc:     `{"client_id":"https://c.example/m.json","redirect_uris":["https://c.example/cb"],"response_types":[]}`,
			wantErr: true,
		},
		{
			name:    "empty grant_types",
			doc:     `{"client_id":"https://c.example/m.json","redirect_uris":["https://c.example/cb"],"grant_types":[]}`,
			wantErr: true,
		},
		{
			name:    "empty token_endpoint_auth_methods_supported",
			doc:     `{"client_id":"https://c.example/m.json","redirect_uris":["https://c.example/cb"],"token_endpoint_auth_methods_supported":[]}`,
			wantErr: true,
		},
		{
			name:        "authorization_code only disables refresh",
			doc:         `{"client_id":"https://c.example/m.json","redirect_uris":["https://c.example/cb"],"grant_types":["authorization_code"]}`,
			wantErr:     false,
			wantRefresh: false,
		},
	} {
		u, _ := url.Parse("https://c.example/m.json")
		got, parseErr := parseCIMDDocument(u.String(), u, []byte(tc.doc))
		if tc.wantErr && parseErr == nil {
			t.Fatalf("%s: expected error, got %+v", tc.name, got)
		}
		if !tc.wantErr && (parseErr != nil || got.AllowRefresh != tc.wantRefresh) {
			t.Fatalf("%s: got (%+v, %v), want allowRefresh=%v", tc.name, got, parseErr, tc.wantRefresh)
		}
	}

	// Claude.ai production-style CIMD sample.
	claudeDoc := `{"client_id":"https://claude.ai/oauth/mcp-oauth-client-metadata","client_name":"Claude","redirect_uris":["https://claude.ai/api/mcp/auth_callback"],"grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_method":"none"}`
	claudeURL, _ := url.Parse("https://claude.ai/oauth/mcp-oauth-client-metadata")
	claudeMeta, err := parseCIMDDocument(claudeURL.String(), claudeURL, []byte(claudeDoc))
	if err != nil || claudeMeta.ClientName != "Claude" || claudeMeta.ClientHost != "claude.ai" || !claudeMeta.AllowRefresh {
		t.Fatalf("Claude CIMD failed: %+v %v", claudeMeta, err)
	}

	// Redirect query preservation (M6): preserve original query encoding & order byte-for-byte.
	orig := "https://nocache.example/cb?z=hello%20world&a=1&flag"
	built, err := buildOAuthRedirect(orig, map[string]string{"code": "abc", "state": "s1", "iss": "https://notes.example.com"})
	if err != nil || !strings.HasPrefix(built, orig+"&") {
		t.Fatalf("buildOAuthRedirect altered original query: %q", built)
	}

	// Loopback ephemeral port matching (RFC 8252).
	if !redirectURIMatches("http://127.0.0.1/callback", "http://127.0.0.1:54321/callback") {
		t.Fatal("expected loopback ephemeral port redirect to match")
	}
	if redirectURIMatches("https://chatgpt.com/cb", "https://chatgpt.com:8443/cb") {
		t.Fatal("non-loopback port change must not match")
	}
}

func TestOAuthHappyEyeballsDial(t *testing.T) {
	v6A := netip.MustParseAddr("2606:4700:4408::ac40:9bd1")
	v6B := netip.MustParseAddr("2a06:98c1:3101::6812:202f")
	v4A := netip.MustParseAddr("172.64.155.209")
	v4B := netip.MustParseAddr("104.18.32.47")

	// 1. Blackholed IPv6 falls back to IPv4 after fallbackDelay without exhausting total timeout.
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	var v6Canceled atomic.Bool
	start := time.Now()
	conn, err := dialOAuthPublicAddrs(ctx, []netip.Addr{v6A, v6B, v4A, v4B}, 30*time.Millisecond, func(dctx context.Context, ip netip.Addr) (net.Conn, error) {
		if ip.Is6() {
			<-dctx.Done()
			v6Canceled.Store(true)
			return nil, dctx.Err()
		}
		a, b := net.Pipe()
		t.Cleanup(func() { _ = b.Close() })
		return a, nil
	})
	if err != nil {
		t.Fatalf("expected IPv4 fallback to succeed, got %v", err)
	}
	_ = conn.Close()
	if elapsed := time.Since(start); elapsed >= 500*time.Millisecond {
		t.Fatalf("expected fast Happy Eyeballs fallback, took %v", elapsed)
	}
	deadline := time.Now().Add(500 * time.Millisecond)
	for !v6Canceled.Load() && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if !v6Canceled.Load() {
		t.Fatal("expected hung IPv6 dial to be canceled after IPv4 won")
	}

	// 2. Fast IPv6 wins before fallbackDelay and never dials IPv4.
	var v4Dialed atomic.Bool
	conn, err = dialOAuthPublicAddrs(t.Context(), []netip.Addr{v6A, v4A}, 200*time.Millisecond, func(_ context.Context, ip netip.Addr) (net.Conn, error) {
		if ip.Is4() {
			v4Dialed.Store(true)
			return nil, errors.New("should not dial IPv4")
		}
		a, b := net.Pipe()
		t.Cleanup(func() { _ = b.Close() })
		return a, nil
	})
	if err != nil {
		t.Fatalf("expected fast IPv6 to succeed, got %v", err)
	}
	_ = conn.Close()
	if v4Dialed.Load() {
		t.Fatal("IPv4 fallback should not be dialed when primary succeeds before delay")
	}

	// 3. Same-family blackholed first address splits deadline so second address still succeeds.
	ctx3, cancel3 := context.WithTimeout(t.Context(), 300*time.Millisecond)
	defer cancel3()
	conn, err = dialOAuthPublicAddrs(ctx3, []netip.Addr{v4A, v4B}, 30*time.Millisecond, func(dctx context.Context, ip netip.Addr) (net.Conn, error) {
		if ip == v4A {
			<-dctx.Done()
			return nil, dctx.Err()
		}
		a, b := net.Pipe()
		t.Cleanup(func() { _ = b.Close() })
		return a, nil
	})
	if err != nil {
		t.Fatalf("expected second same-family IP to succeed, got %v", err)
	}
	_ = conn.Close()
}

func TestOAuthChatGPTFlowDownscopeReplayAndRevocation(t *testing.T) {
	app, full, cookie, csrf, origin := oauthTestFixture(t)
	now := time.Date(2027, 1, 2, 12, 0, 0, 0, time.UTC)
	app.oauth.now = func() time.Time { return now }
	fetchCount := 0
	app.oauth.cimdFetch = func(_ context.Context, clientID string) (*http.Response, error) {
		fetchCount++
		switch clientID {
		case "https://chatgpt.com/oauth/client.json":
			return mockJSONResponse(200, chatgptProductionCIMD, "max-age=600"), nil
		case "https://nocache.example/client.json":
			doc := `{"client_id":"https://nocache.example/client.json","client_name":"NoCache","redirect_uris":["https://nocache.example/cb?foo=1"]}`
			return mockJSONResponse(200, doc, "no-store"), nil
		default:
			return mockJSONResponse(404, `{}`, ""), nil
		}
	}

	// Verifier containing RFC 7636 '.' and '~' characters.
	verifier := "abcdefghijklmnopqrstuvwxyz0123456789._~-ABCDE"
	challenge := pkceS256(verifier)
	redirectURI := "https://chatgpt.com/connector_platform_oauth_redirect"
	rawQuery := url.Values{
		"response_type":         {"code"},
		"client_id":             {"https://chatgpt.com/oauth/client.json"},
		"redirect_uri":          {redirectURI},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"state":                 {"st-123"},
		"scope":                 {"notes:read notes:create notes:edit offline_access"},
		"resource":              {origin + "/mcp"},
	}.Encode()

	// Inspect succeeds and keeps write scopes UNCHECKED by default.
	inspectBody, _ := json.Marshal(oauthInspectInput{RawQuery: "?" + rawQuery})
	insRec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/inspect", string(inspectBody), "application/json", cookie, origin, csrf, "")
	if insRec.Code != http.StatusOK {
		t.Fatalf("inspect: %d %s", insRec.Code, insRec.Body.String())
	}
	var inspected oauthInspectResponse
	if err := json.Unmarshal(insRec.Body.Bytes(), &inspected); err != nil {
		t.Fatal(err)
	}
	if inspected.ClientName != "ChatGPT" || inspected.ClientHost != "chatgpt.com" || inspected.RedirectHost != "chatgpt.com" ||
		!slices.Equal(inspected.DefaultScopes, []string{"notes:read"}) || !inspected.OfflineAccess {
		t.Fatalf("unexpected inspect response: %+v", inspected)
	}

	// Unknown-only scope must fail locally (no silent fallback to read).
	badScopeQuery := url.Values{
		"response_type":         {"code"},
		"client_id":             {"https://chatgpt.com/oauth/client.json"},
		"redirect_uri":          {redirectURI},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"scope":                 {"admin:everything"},
	}.Encode()
	badScopeBody, _ := json.Marshal(oauthInspectInput{RawQuery: badScopeQuery})
	if rec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/inspect", string(badScopeBody), "application/json", cookie, origin, csrf, ""); rec.Code != 422 {
		t.Fatalf("unknown-only scope should fail 422, got %d %s", rec.Code, rec.Body.String())
	}

	// Duplicate single-value parameter must be rejected.
	dupBody, _ := json.Marshal(oauthInspectInput{RawQuery: rawQuery + "&client_id=https://evil.example/c.json"})
	if rec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/inspect", string(dupBody), "application/json", cookie, origin, csrf, ""); rec.Code != 422 {
		t.Fatalf("duplicate client_id should fail 422, got %d", rec.Code)
	}

	// Deny flow includes RFC 9207 iss and preserves existing query parameters.
	noCacheQuery := url.Values{
		"response_type":         {"code"},
		"client_id":             {"https://nocache.example/client.json"},
		"redirect_uri":          {"https://nocache.example/cb?foo=1"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"state":                 {"deny-st"},
	}.Encode()
	denyBody, _ := json.Marshal(oauthAuthorizeInput{RawQuery: noCacheQuery, Decision: "deny"})
	denyRec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/authorize", string(denyBody), "application/json", cookie, origin, csrf, "")
	if denyRec.Code != 200 {
		t.Fatalf("deny: %d %s", denyRec.Code, denyRec.Body.String())
	}
	var denyResp oauthAuthorizeResponse
	_ = json.Unmarshal(denyRec.Body.Bytes(), &denyResp)
	denyURL, _ := url.Parse(denyResp.RedirectTo)
	if denyURL.Query().Get("error") != "access_denied" || denyURL.Query().Get("state") != "deny-st" ||
		denyURL.Query().Get("iss") != origin || denyURL.Query().Get("foo") != "1" {
		t.Fatalf("unexpected deny redirect: %s", denyResp.RedirectTo)
	}

	// Owner approves notes:read + notes:create for ChatGPT (cached CIMD avoids second fetch).
	allowBody, _ := json.Marshal(oauthAuthorizeInput{
		RawQuery: rawQuery,
		Decision: "allow",
		Scopes:   []string{"notes:read", "notes:create"},
	})
	allowRec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/authorize", string(allowBody), "application/json", cookie, origin, csrf, "")
	if allowRec.Code != 200 {
		t.Fatalf("allow: %d %s", allowRec.Code, allowRec.Body.String())
	}
	if fetchCount != 2 { // 1 for chatgpt (cached on allow), 1 for nocache
		t.Fatalf("expected CIMD cache hit for ChatGPT, fetchCount=%d", fetchCount)
	}
	var allowResp oauthAuthorizeResponse
	_ = json.Unmarshal(allowRec.Body.Bytes(), &allowResp)
	allowURL, _ := url.Parse(allowResp.RedirectTo)
	code := allowURL.Query().Get("code")
	if code == "" || allowURL.Query().Get("state") != "st-123" || allowURL.Query().Get("iss") != origin {
		t.Fatalf("unexpected allow redirect: %s", allowResp.RedirectTo)
	}

	// Wrong verifier fails without burning the code.
	badForm := url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"code_verifier": {"wrong-verifier-0123456789012345678901234567890"},
	}.Encode()
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, badForm, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("bad verifier: %d %s", rec.Code, rec.Body.String())
	}

	// Valid exchange (omitting redirect_uri per OAuth 2.1) succeeds.
	tokenForm := url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"code_verifier": {verifier},
		"resource":      {origin + "/mcp"},
	}.Encode()
	tokRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, tokenForm, "application/x-www-form-urlencoded", nil, "", "", "")
	if tokRec.Code != 200 {
		t.Fatalf("token exchange: %d %s", tokRec.Code, tokRec.Body.String())
	}
	var tok struct {
		AccessToken  string `json:"access_token"`
		TokenType    string `json:"token_type"`
		ExpiresIn    int    `json:"expires_in"`
		RefreshToken string `json:"refresh_token"`
		Scope        string `json:"scope"`
	}
	if err := json.Unmarshal(tokRec.Body.Bytes(), &tok); err != nil {
		t.Fatal(err)
	}
	if tok.AccessToken == "" || tok.RefreshToken == "" || tok.TokenType != "Bearer" || tok.ExpiresIn != 3600 {
		t.Fatalf("unexpected token response: %+v", tok)
	}

	// Call MCP tools/call create_note with the OAuth access token.
	callMCP := func(bearer string, payload map[string]any) *httptest.ResponseRecorder {
		raw, _ := json.Marshal(payload)
		req := httptest.NewRequest(http.MethodPost, origin+"/mcp", bytes.NewReader(raw))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept", "application/json, text/event-stream")
		req.Header.Set("Authorization", "Bearer "+bearer)
		req.Header.Set("X-Forwarded-Proto", "https")
		rec := httptest.NewRecorder()
		full.ServeHTTP(rec, req)
		return rec
	}
	createRec := callMCP(tok.AccessToken, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{
			"name": "create_note",
			"arguments": map[string]any{
				"content":         "OAuth created note #oauth",
				"idempotency_key": "oauth-note-1",
			},
		},
	})
	if createRec.Code != 200 || strings.Contains(createRec.Body.String(), `"isError":true`) {
		t.Fatalf("MCP create_note with OAuth token failed: %d %s", createRec.Code, createRec.Body.String())
	}

	// OAuth token cannot access /api/ext/v1: 404 without manual tokens, 401 when manual token exists.
	if rec := oauthRequest(full, http.MethodGet, origin+"/api/ext/v1/notes", "", "", nil, "", "", tok.AccessToken); rec.Code != 404 {
		t.Fatalf("/api/ext/v1 without manual tokens should be 404, got %d", rec.Code)
	}
	manualTok, err := app.Store.createAPIToken(t.Context(), createAPITokenRequest{Name: "manual", Scopes: []string{"notes:read"}})
	if err != nil {
		t.Fatal(err)
	}
	if rec := oauthRequest(full, http.MethodGet, origin+"/api/ext/v1/notes", "", "", nil, "", "", tok.AccessToken); rec.Code != 401 {
		t.Fatalf("/api/ext/v1 with OAuth token must be 401, got %d", rec.Code)
	}

	// Refresh with scope escalation must fail invalid_scope WITHOUT rotating the refresh token.
	escForm := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {tok.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"scope":         {"notes:read notes:edit"},
	}.Encode()
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, escForm, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 || !strings.Contains(rec.Body.String(), "invalid_scope") {
		t.Fatalf("scope escalation: %d %s", rec.Code, rec.Body.String())
	}

	// Refresh requesting ONLY offline_access (no business scopes) must fail invalid_scope without rotating.
	offlineOnlyForm := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {tok.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"scope":         {"offline_access"},
	}.Encode()
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, offlineOnlyForm, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 || !strings.Contains(rec.Body.String(), "invalid_scope") {
		t.Fatalf("offline_access-only refresh must fail invalid_scope: %d %s", rec.Code, rec.Body.String())
	}

	// Refresh with downscoping to notes:read only.
	narrowForm := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {tok.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"scope":         {"notes:read"},
	}.Encode()
	narrowRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, narrowForm, "application/x-www-form-urlencoded", nil, "", "", "")
	if narrowRec.Code != 200 {
		t.Fatalf("narrow refresh: %d %s", narrowRec.Code, narrowRec.Body.String())
	}
	var narrowTok struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		Scope        string `json:"scope"`
	}
	_ = json.Unmarshal(narrowRec.Body.Bytes(), &narrowTok)
	if narrowTok.Scope != "notes:read" {
		t.Fatalf("narrow scope = %q", narrowTok.Scope)
	}
	// Verify downscoped token CANNOT see or call create_note!
	listRec := callMCP(narrowTok.AccessToken, map[string]any{"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
	if listRec.Code != 200 || strings.Contains(listRec.Body.String(), `"create_note"`) || !strings.Contains(listRec.Body.String(), `"list_memos"`) {
		t.Fatalf("downscoped tools/list leaked write tool: %d %s", listRec.Code, listRec.Body.String())
	}
	blockedWrite := callMCP(narrowTok.AccessToken, map[string]any{
		"jsonrpc": "2.0", "id": 3, "method": "tools/call",
		"params": map[string]any{"name": "create_note", "arguments": map[string]any{"content": "blocked", "idempotency_key": "k2"}},
	})
	if !strings.Contains(blockedWrite.Body.String(), `"error"`) {
		t.Fatalf("downscoped create_note should fail: %s", blockedWrite.Body.String())
	}

	// Next refresh omitting scope still inherits full grant scope (RFC 6749 §6).
	fullRefreshForm := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {narrowTok.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
	}.Encode()
	fullRefreshRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, fullRefreshForm, "application/x-www-form-urlencoded", nil, "", "", "")
	if fullRefreshRec.Code != 200 {
		t.Fatalf("full refresh: %d %s", fullRefreshRec.Code, fullRefreshRec.Body.String())
	}
	var thirdTok struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		Scope        string `json:"scope"`
	}
	_ = json.Unmarshal(fullRefreshRec.Body.Bytes(), &thirdTok)
	if !strings.Contains(thirdTok.Scope, "notes:create") {
		t.Fatalf("refresh lost grant scope: %q", thirdTok.Scope)
	}

	// Unified /api/app/v1/ai/tokens lists both manual token and OAuth grant.
	listTokensRec := oauthRequest(full, http.MethodGet, origin+"/api/app/v1/ai/tokens", "", "", cookie, "", "", "")
	if listTokensRec.Code != 200 {
		t.Fatalf("list ai tokens: %d %s", listTokensRec.Code, listTokensRec.Body.String())
	}
	var tokenList apiTokenList
	_ = json.Unmarshal(listTokensRec.Body.Bytes(), &tokenList)
	var oauthEntry *apiToken
	for i := range tokenList.Tokens {
		if tokenList.Tokens[i].Kind == "oauth" {
			oauthEntry = &tokenList.Tokens[i]
		}
	}
	if len(tokenList.Tokens) != 2 || oauthEntry == nil || oauthEntry.Name != "ChatGPT" || oauthEntry.ClientHost != "chatgpt.com" {
		t.Fatalf("unexpected unified token list: %+v", tokenList.Tokens)
	}

	// Replay of already-rotated refresh token revokes the entire grant AND commits!
	replayRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, narrowForm, "application/x-www-form-urlencoded", nil, "", "", "")
	if replayRec.Code != 400 || !strings.Contains(replayRec.Body.String(), "invalid_grant") {
		t.Fatalf("refresh replay: %d %s", replayRec.Code, replayRec.Body.String())
	}
	// Newly issued thirdTok access & refresh must BOTH be revoked now!
	if rec := callMCP(thirdTok.AccessToken, map[string]any{"jsonrpc": "2.0", "id": 4, "method": "tools/list"}); rec.Code != 401 {
		t.Fatalf("access token still valid after refresh replay revocation: %d", rec.Code)
	}
	afterReplayRefresh := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {thirdTok.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
	}.Encode()
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, afterReplayRefresh, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("refresh token still valid after replay revocation: %d", rec.Code)
	}
	// Manual token remains unaffected.
	if rec := oauthRequest(full, http.MethodGet, origin+"/api/ext/v1/notes", "", "", nil, "", "", manualTok.Token); rec.Code != 200 {
		t.Fatalf("manual token affected by OAuth revocation: %d", rec.Code)
	}
}

func TestOAuthCodeReplayLogoutPasswordMultiOriginAndRestore(t *testing.T) {
	extra := "https://alt.example.com"
	app, full, cookie, csrf, origin := oauthTestFixture(t, extra)
	app.oauth.cimdFetch = func(_ context.Context, clientID string) (*http.Response, error) {
		return mockJSONResponse(200, chatgptProductionCIMD, "max-age=600"), nil
	}

	issueCode := func(c *http.Cookie, tokenCSRF string) (string, string) {
		t.Helper()
		verifier := "verifier-secret-012345678901234567890123456789"
		q := url.Values{
			"response_type":         {"code"},
			"client_id":             {"https://chatgpt.com/oauth/client.json"},
			"redirect_uri":          {"https://chatgpt.com/connector_platform_oauth_redirect"},
			"code_challenge":        {pkceS256(verifier)},
			"code_challenge_method": {"S256"},
		}.Encode()
		body, _ := json.Marshal(oauthAuthorizeInput{RawQuery: q, Decision: "allow", Scopes: []string{"notes:read"}})
		rec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/authorize", string(body), "application/json", c, origin, tokenCSRF, "")
		if rec.Code != 200 {
			t.Fatalf("authorize: %d %s", rec.Code, rec.Body.String())
		}
		var out oauthAuthorizeResponse
		_ = json.Unmarshal(rec.Body.Bytes(), &out)
		u, _ := url.Parse(out.RedirectTo)
		return u.Query().Get("code"), verifier
	}

	// 1. Cross-issuer isolation: code issued on origin A cannot be exchanged on origin B.
	code1, verifier1 := issueCode(cookie, csrf)
	exchangeForm := func(code, verifier string) string {
		return url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {"https://chatgpt.com/oauth/client.json"},
			"code_verifier": {verifier},
		}.Encode()
	}
	if rec := oauthRequest(full, http.MethodPost, extra+oauthTokenPath, exchangeForm(code1, verifier1), "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("cross-issuer code exchange must fail, got %d", rec.Code)
	}

	// Exchange on origin A succeeds, then token cannot be used on origin B.
	okRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(code1, verifier1), "application/x-www-form-urlencoded", nil, "", "", "")
	if okRec.Code != 200 {
		t.Fatalf("exchange on origin A: %d %s", okRec.Code, okRec.Body.String())
	}
	var tok1 struct {
		AccessToken string `json:"access_token"`
	}
	_ = json.Unmarshal(okRec.Body.Bytes(), &tok1)
	if rec := oauthRequest(full, http.MethodPost, extra+"/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", nil, "", "", tok1.AccessToken); rec.Code != 401 {
		t.Fatalf("cross-issuer /mcp access must fail 401, got %d", rec.Code)
	}

	// 2. Authorization code replay revokes the issued grant and commits.
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(code1, verifier1), "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("code replay: %d", rec.Code)
	}
	if rec := oauthRequest(full, http.MethodPost, origin+"/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", nil, "", "", tok1.AccessToken); rec.Code != 401 {
		t.Fatalf("grant still valid after code replay: %d", rec.Code)
	}

	// 3. Owner DELETE /api/app/v1/ai/tokens/{grant_id} revokes active OAuth grant.
	code2, verifier2 := issueCode(cookie, csrf)
	okRec2 := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(code2, verifier2), "application/x-www-form-urlencoded", nil, "", "", "")
	var tok2 struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
	}
	_ = json.Unmarshal(okRec2.Body.Bytes(), &tok2)
	// Grant authorized without offline_access must reject refresh requesting offline_access.
	addOfflineForm := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {tok2.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"scope":         {"notes:read offline_access"},
	}.Encode()
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, addOfflineForm, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 || !strings.Contains(rec.Body.String(), "invalid_scope") {
		t.Fatalf("adding offline_access on refresh must fail invalid_scope: %d %s", rec.Code, rec.Body.String())
	}
	listRec := oauthRequest(full, http.MethodGet, origin+"/api/app/v1/ai/tokens", "", "", cookie, "", "", "")
	var list apiTokenList
	_ = json.Unmarshal(listRec.Body.Bytes(), &list)
	if len(list.Tokens) != 1 || list.Tokens[0].Kind != "oauth" {
		t.Fatalf("expected 1 active OAuth grant, got %+v", list.Tokens)
	}
	delRec := oauthRequest(full, http.MethodDelete, origin+"/api/app/v1/ai/tokens/"+list.Tokens[0].ID, "", "", cookie, origin, csrf, "")
	if delRec.Code != 204 {
		t.Fatalf("delete oauth grant: %d %s", delRec.Code, delRec.Body.String())
	}
	if rec := oauthRequest(full, http.MethodPost, origin+"/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", nil, "", "", tok2.AccessToken); rec.Code != 401 {
		t.Fatalf("deleted oauth grant still worked: %d", rec.Code)
	}

	// 4. Logout invalidates unredeemed authorization code.
	code3, verifier3 := issueCode(cookie, csrf)
	if err := app.localSessions.Logout(t.Context(), cookie.Value); err != nil {
		t.Fatal(err)
	}
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(code3, verifier3), "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("unredeemed code must fail after logout, got %d %s", rec.Code, rec.Body.String())
	}

	// 4b. Authorization header at /oauth/token returns 401 with WWW-Authenticate (L1).
	authReq := httptest.NewRequest(http.MethodPost, origin+oauthTokenPath, strings.NewReader("grant_type=authorization_code"))
	authReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	authReq.Header.Set("Authorization", "Basic dXNlcjpwYXNz")
	authReq.Header.Set("X-Forwarded-Proto", "https")
	authRec := httptest.NewRecorder()
	full.ServeHTTP(authRec, authReq)
	if authRec.Code != http.StatusUnauthorized || !strings.Contains(authRec.Header().Get("WWW-Authenticate"), "Basic") {
		t.Fatalf("token endpoint Authorization rejection: %d %q", authRec.Code, authRec.Header().Get("WWW-Authenticate"))
	}

	// 4c. Real password change invalidates unredeemed code while keeping existing exchanged grant active.
	rawPw, idPw, err := app.localSessions.Login(t.Context(), "owner", "fixture-passphrase")
	if err != nil {
		t.Fatal(err)
	}
	cookiePw := &http.Cookie{Name: cookie.Name, Value: rawPw}
	exchangedCode, exchangedVerifier := issueCode(cookiePw, idPw.CSRFToken)
	exchangedRec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(exchangedCode, exchangedVerifier), "application/x-www-form-urlencoded", nil, "", "", "")
	if exchangedRec.Code != 200 {
		t.Fatalf("exchange before password change: %d %s", exchangedRec.Code, exchangedRec.Body.String())
	}
	var existingTok struct {
		AccessToken string `json:"access_token"`
	}
	_ = json.Unmarshal(exchangedRec.Body.Bytes(), &existingTok)
	unredeemedCode, unredeemedVerifier := issueCode(cookiePw, idPw.CSRFToken)
	if _, _, err := app.localSessions.changePassword(t.Context(), idPw, "fixture-passphrase", "new-fixture-passphrase", false); err != nil {
		t.Fatal(err)
	}
	if rec := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(unredeemedCode, unredeemedVerifier), "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("unredeemed code must fail after password change, got %d %s", rec.Code, rec.Body.String())
	}
	mcpReq := httptest.NewRequest(http.MethodPost, origin+"/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
	mcpReq.Header.Set("Content-Type", "application/json")
	mcpReq.Header.Set("Accept", "application/json, text/event-stream")
	mcpReq.Header.Set("Authorization", "Bearer "+existingTok.AccessToken)
	mcpReq.Header.Set("X-Forwarded-Proto", "https")
	mcpRec := httptest.NewRecorder()
	full.ServeHTTP(mcpRec, mcpReq)
	if mcpRec.Code != 200 {
		t.Fatalf("already-exchanged grant should survive password change, got %d %s", mcpRec.Code, mcpRec.Body.String())
	}

	// 5. Re-login with new password, issue grant + unredeemed code, backup & restore revokes ALL OAuth state.
	raw2, id2, err := app.localSessions.Login(t.Context(), "owner", "new-fixture-passphrase")
	if err != nil {
		t.Fatal(err)
	}
	cookie2 := &http.Cookie{Name: cookie.Name, Value: raw2}
	code4, verifier4 := issueCode(cookie2, id2.CSRFToken)
	okRec4 := oauthRequest(full, http.MethodPost, origin+oauthTokenPath, exchangeForm(code4, verifier4), "application/x-www-form-urlencoded", nil, "", "", "")
	if okRec4.Code != 200 {
		t.Fatalf("exchange before backup: %d", okRec4.Code)
	}
	var tok4 struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
	}
	_ = json.Unmarshal(okRec4.Body.Bytes(), &tok4)
	pendingCode, pendingVerifier := issueCode(cookie2, id2.CSRFToken)
	settings := app.Store.Settings
	backupDir := filepath.Join(t.TempDir(), "backup")
	app.Close()
	if _, err := Backup(settings, backupDir); err != nil {
		t.Fatal(err)
	}
	if err := Restore(settings, backupDir, filepath.Join(t.TempDir(), "safety")); err != nil {
		t.Fatal(err)
	}
	restored, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(restored.Close)
	restoredHandler, err := NewHandler(restored)
	if err != nil {
		t.Fatal(err)
	}
	if rec := oauthRequest(restoredHandler, http.MethodPost, origin+"/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "application/json", nil, "", "", tok4.AccessToken); rec.Code != 401 {
		t.Fatalf("OAuth access token survived restore: %d", rec.Code)
	}
	refreshAfterRestore := url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {tok4.RefreshToken},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
	}.Encode()
	if rec := oauthRequest(restoredHandler, http.MethodPost, origin+oauthTokenPath, refreshAfterRestore, "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("OAuth refresh token survived restore: %d %s", rec.Code, rec.Body.String())
	}
	if rec := oauthRequest(restoredHandler, http.MethodPost, origin+oauthTokenPath, exchangeForm(pendingCode, pendingVerifier), "application/x-www-form-urlencoded", nil, "", "", ""); rec.Code != 400 {
		t.Fatalf("OAuth unredeemed code survived restore: %d %s", rec.Code, rec.Body.String())
	}
	tokensAfterRestore, err := restored.Store.listAPITokens(t.Context())
	if err != nil || len(tokensAfterRestore.Tokens) != 0 {
		t.Fatalf("OAuth grants still listed after restore: %+v %v", tokensAfterRestore.Tokens, err)
	}
}

type slowReader struct {
	data   []byte
	offset int
	onRead func()
}

func (r *slowReader) Read(p []byte) (int, error) {
	if r.onRead != nil {
		r.onRead()
		r.onRead = nil
	}
	if r.offset >= len(r.data) {
		return 0, io.EOF
	}
	n := copy(p, r.data[r.offset:])
	r.offset += n
	return n, nil
}

func (r *slowReader) Close() error { return nil }

func TestOAuthCIMDReleasesRuntimeLockDuringBodyRead(t *testing.T) {
	app, full, cookie, csrf, origin := oauthTestFixture(t)
	bodyReadUnlocked := false
	app.oauth.cimdFetch = func(_ context.Context, _ string) (*http.Response, error) {
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body: &slowReader{
				data: []byte(chatgptProductionCIMD),
				onRead: func() {
					// If runtimeMu read lock is truly released during body read, TryLock must succeed!
					if app.runtimeMu.TryLock() {
						bodyReadUnlocked = true
						app.runtimeMu.Unlock()
					}
				},
			},
		}, nil
	}
	q := url.Values{
		"response_type":         {"code"},
		"client_id":             {"https://chatgpt.com/oauth/client.json"},
		"redirect_uri":          {"https://chatgpt.com/connector_platform_oauth_redirect"},
		"code_challenge":        {pkceS256("verifier-lock-test-012345678901234567890123456")},
		"code_challenge_method": {"S256"},
	}.Encode()
	body, _ := json.Marshal(oauthInspectInput{RawQuery: q})
	rec := oauthRequest(full, http.MethodPost, origin+"/api/app/v1/oauth/inspect", string(body), "application/json", cookie, origin, csrf, "")
	if rec.Code != 200 {
		t.Fatalf("inspect: %d %s", rec.Code, rec.Body.String())
	}
	if !bodyReadUnlocked {
		t.Fatal("runtimeMu read lock was still held while reading CIMD response body")
	}
}

type bearerRoundTripper struct {
	base  http.RoundTripper
	token string
}

func (b bearerRoundTripper) RoundTrip(r *http.Request) (*http.Response, error) {
	clone := r.Clone(r.Context())
	clone.Header.Set("Authorization", "Bearer "+b.token)
	return b.base.RoundTrip(clone)
}

func TestOAuthGoMCPSDKInterop(t *testing.T) {
	var handler http.Handler
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		handler.ServeHTTP(w, r)
	}))
	t.Cleanup(server.Close)

	settings := nativeTestSettings(t)
	settings.Web.Enabled = true
	settings.Web.PublicOrigin = server.URL
	settings.Web.StateEncryptionKey = "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="
	app, err := OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(app.Close)
	if err := app.localSessions.claim(t.Context(), accountSetup{
		Username: "owner", Password: "fixture-passphrase", SetupToken: app.localSessions.setupToken,
	}); err != nil {
		t.Fatal(err)
	}
	rawSession, identity, err := app.localSessions.Login(t.Context(), "owner", "fixture-passphrase")
	if err != nil {
		t.Fatal(err)
	}
	app.oauth.cimdFetch = func(_ context.Context, _ string) (*http.Response, error) {
		return mockJSONResponse(200, chatgptProductionCIMD, "max-age=600"), nil
	}
	apiHandler, err := NewHandler(app)
	if err != nil {
		t.Fatal(err)
	}
	handler = web.Handler("", apiHandler)

	// 1. Official Go MCP SDK discovery chain: 401 -> ParseWWWAuthenticate -> GetProtectedResourceMetadata -> GetAuthServerMeta.
	httpClient := server.Client()
	probeResp, err := httpClient.Post(server.URL+"/mcp", "application/json", strings.NewReader(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	probeResp.Body.Close()
	if probeResp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 from /mcp, got %d", probeResp.StatusCode)
	}
	challenges, err := oauthex.ParseWWWAuthenticate(probeResp.Header.Values("WWW-Authenticate"))
	if err != nil || len(challenges) == 0 || challenges[0].Params["resource_metadata"] == "" {
		t.Fatalf("ParseWWWAuthenticate failed: %+v %v", challenges, err)
	}
	prm, err := oauthex.GetProtectedResourceMetadata(t.Context(), challenges[0].Params["resource_metadata"], server.URL+"/mcp", httpClient)
	if err != nil || prm.Resource != server.URL+"/mcp" || len(prm.AuthorizationServers) != 1 {
		t.Fatalf("GetProtectedResourceMetadata failed: %+v %v", prm, err)
	}
	asMeta, err := oauthex.GetAuthServerMeta(t.Context(), prm.AuthorizationServers[0]+oauthAuthorizationServerPath, prm.AuthorizationServers[0], httpClient)
	if err != nil || asMeta.Issuer != server.URL || !asMeta.ClientIDMetadataDocumentSupported || asMeta.TokenEndpoint != server.URL+"/oauth/token" {
		t.Fatalf("GetAuthServerMeta failed: %+v %v", asMeta, err)
	}

	// 2. Owner approves notes:read + notes:create, client exchanges code for access token.
	verifier := "sdk-interop-verifier-01234567890123456789012345"
	authQuery := url.Values{
		"response_type":         {"code"},
		"client_id":             {"https://chatgpt.com/oauth/client.json"},
		"redirect_uri":          {"https://chatgpt.com/connector_platform_oauth_redirect"},
		"code_challenge":        {pkceS256(verifier)},
		"code_challenge_method": {"S256"},
		"resource":              {prm.Resource},
	}.Encode()
	authBody, _ := json.Marshal(oauthAuthorizeInput{RawQuery: authQuery, Decision: "allow", Scopes: []string{"notes:read", "notes:create"}})
	req, _ := http.NewRequestWithContext(t.Context(), http.MethodPost, server.URL+"/api/app/v1/oauth/authorize", bytes.NewReader(authBody))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", server.URL)
	req.Header.Set("X-CSRF-Token", identity.CSRFToken)
	req.AddCookie(&http.Cookie{Name: sessionCookieName(server.URL), Value: rawSession})
	authResp, err := httpClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var authOut oauthAuthorizeResponse
	_ = json.NewDecoder(authResp.Body).Decode(&authOut)
	authResp.Body.Close()
	redirectURL, _ := url.Parse(authOut.RedirectTo)
	code := redirectURL.Query().Get("code")

	tokResp, err := httpClient.PostForm(asMeta.TokenEndpoint, url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {"https://chatgpt.com/oauth/client.json"},
		"code_verifier": {verifier},
		"resource":      {prm.Resource},
	})
	if err != nil {
		t.Fatal(err)
	}
	var tokOut struct {
		AccessToken string `json:"access_token"`
	}
	_ = json.NewDecoder(tokResp.Body).Decode(&tokOut)
	tokResp.Body.Close()
	if tokOut.AccessToken == "" {
		t.Fatalf("empty access token from %s", asMeta.TokenEndpoint)
	}

	// 3. Connect official Go MCP SDK client over StreamableClientTransport using the OAuth Bearer token.
	authedClient := &http.Client{Transport: bearerRoundTripper{base: httpClient.Transport, token: tokOut.AccessToken}}
	mcpClient := mcp.NewClient(&mcp.Implementation{Name: "sdk-test", Version: "1.0.0"}, nil)
	session, err := mcpClient.Connect(t.Context(), &mcp.StreamableClientTransport{
		Endpoint:   server.URL + "/mcp",
		HTTPClient: authedClient,
	}, nil)
	if err != nil {
		t.Fatalf("SDK MCP connect failed: %v", err)
	}
	t.Cleanup(func() { _ = session.Close() })
	tools, err := session.ListTools(t.Context(), nil)
	if err != nil {
		t.Fatalf("SDK ListTools failed: %v", err)
	}
	var names []string
	for _, tool := range tools.Tools {
		names = append(names, tool.Name)
	}
	if !slices.Contains(names, "list_memos") || !slices.Contains(names, "create_note") || slices.Contains(names, "edit_note") {
		t.Fatalf("unexpected SDK tools list: %v", names)
	}
	res, err := session.CallTool(t.Context(), &mcp.CallToolParams{
		Name:      "create_note",
		Arguments: map[string]any{"content": "SDK interop note #sdk", "idempotency_key": "sdk-note-1"},
	})
	if err != nil || res.IsError {
		t.Fatalf("SDK CallTool failed: %+v %v", res, err)
	}
}
