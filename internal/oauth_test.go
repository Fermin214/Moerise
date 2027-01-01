package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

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

	// Loopback ephemeral port matching (RFC 8252).
	if !redirectURIMatches("http://127.0.0.1/callback", "http://127.0.0.1:54321/callback") {
		t.Fatal("expected loopback ephemeral port redirect to match")
	}
	if redirectURIMatches("https://chatgpt.com/cb", "https://chatgpt.com:8443/cb") {
		t.Fatal("non-loopback port change must not match")
	}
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
		AccessToken string `json:"access_token"`
	}
	_ = json.Unmarshal(okRec2.Body.Bytes(), &tok2)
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

	// 5. Re-login, issue grant, backup & restore revokes all OAuth grants & tokens.
	raw2, id2, err := app.localSessions.Login(t.Context(), "owner", "fixture-passphrase")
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
		AccessToken string `json:"access_token"`
	}
	_ = json.Unmarshal(okRec4.Body.Bytes(), &tok4)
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
		t.Fatalf("OAuth token survived restore: %d", rec.Code)
	}
}
