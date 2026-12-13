package moerise

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestAllowedLANAddress(t *testing.T) {
	for _, test := range []struct {
		address string
		allowed bool
	}{
		{"10.0.0.2", true}, {"172.16.1.2", true}, {"192.168.0.2", true},
		{"100.64.0.0", true}, {"100.127.255.255", true},
		{"100.63.255.255", false}, {"100.128.0.0", false}, {"8.8.8.8", false},
		{"127.0.0.1", false}, {"fd00::1", false},
	} {
		if got := allowedLANAddr(netip.MustParseAddr(test.address)); got != test.allowed {
			t.Errorf("allowedLANAddr(%s) = %t, want %t", test.address, got, test.allowed)
		}
	}
}

func TestLANCertificateChainAndAddressChange(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	now := time.Now()
	ca, err := loadLANAuthority(dir, false, now)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(ca.certificate)
	for _, host := range []string{"192.168.0.8", "192.168.0.10", "100.64.0.2"} {
		keys, err := ca.serverCertificate(net.ParseIP(host), now)
		if err != nil || len(keys.Certificate) != 2 || !bytes.Equal(keys.Certificate[1], ca.certificate.Raw) {
			t.Fatalf("server did not send the CA: %v", err)
		}
		leaf, err := x509.ParseCertificate(keys.Certificate[0])
		if err != nil {
			t.Fatal(err)
		}
		if _, err := leaf.Verify(x509.VerifyOptions{DNSName: host, Roots: roots}); err != nil {
			t.Fatal(err)
		}
		if err := leaf.VerifyHostname("192.168.0.99"); err == nil {
			t.Fatal("certificate is accepted for an unrelated address")
		}
	}
	loaded, err := loadLANAuthority(dir, false, now)
	if err != nil || loaded.fingerprint != ca.fingerprint {
		t.Fatalf("desktop did not retain its CA: %v", err)
	}
	reset, err := loadLANAuthority(dir, true, now)
	if err != nil || reset.fingerprint == ca.fingerprint {
		t.Fatalf("desktop CA did not rotate: %v", err)
	}
}

func TestLANPairingSessionLifecycle(t *testing.T) {
	root := t.TempDir()
	core, err := OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.Close)
	api, err := NewHandler(core.App)
	if err != nil {
		t.Fatal(err)
	}
	var config DesktopLANConfig
	core.startLAN(api, config, func(next DesktopLANConfig) error {
		config = next
		return nil
	}, func() ([]netip.Addr, error) { return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil })
	callLoop := func(method, path, body string, cookie *http.Cookie, csrf string) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequest(method, core.Origin+path, strings.NewReader(body))
		request.RemoteAddr = "127.0.0.1:1234"
		request.Header.Set("Origin", core.Origin)
		if body != "" {
			request.Header.Set("Content-Type", "application/json")
		}
		if cookie != nil {
			request.AddCookie(cookie)
			request.Header.Set("X-CSRF-Token", csrf)
		}
		response := httptest.NewRecorder()
		core.WrapHandler(api).ServeHTTP(response, request)
		return response
	}
	bootstrap, err := core.BootstrapURL()
	if err != nil {
		t.Fatal(err)
	}
	path := strings.TrimPrefix(bootstrap, core.Origin)
	bootstrapResponse := callLoop(http.MethodGet, path, "", nil, "")
	if bootstrapResponse.Code != http.StatusSeeOther {
		t.Fatalf("desktop login returned %d", bootstrapResponse.Code)
	}
	loopCookie := bootstrapResponse.Result().Cookies()[0]
	loopIdentity := readRevisionResponse[SessionIdentity](t, callLoop(http.MethodGet, "/api/app/v1/session", "", loopCookie, ""), 200)
	loopToken := loopIdentity.CSRFToken
	if initial := readRevisionResponse[DesktopLANStatus](t, callLoop(http.MethodGet, lanStatusPath, "", loopCookie, ""), 200); initial.Enabled {
		t.Fatal("desktop LAN is enabled by default")
	}
	status := readRevisionResponse[DesktopLANStatus](t, callLoop(http.MethodPatch, lanStatusPath, `{"enabled":true}`, loopCookie, loopToken), 200)
	if !status.Enabled || status.Origin == "" || config.Port == 0 {
		t.Fatalf("desktop LAN did not start: %+v", status)
	}
	if reply := callLoop(http.MethodPost, lanExchangePath, `{"token":"unused"}`, nil, ""); reply.Code != 404 {
		t.Fatalf("pairing exchange was available on loopback: %d", reply.Code)
	}
	pair := func() string {
		t.Helper()
		pairing := readRevisionResponse[LANPairing](t, callLoop(http.MethodPost, lanPairingPath, "", loopCookie, loopToken), 200)
		link, err := url.Parse(pairing.Payload)
		if err != nil || link.Scheme != "moerise-pair" || link.Host != "v1" || link.Query().Get("fp") != pairing.Fingerprint {
			t.Fatalf("invalid pairing link: %v", err)
		}
		return link.Query().Get("token")
	}
	old := pair()
	token := pair()
	readStatus := func() DesktopLANStatus {
		return readRevisionResponse[DesktopLANStatus](t, callLoop(http.MethodGet, lanStatusPath, "", loopCookie, ""), 200)
	}
	if status := readStatus(); status.Paired || !status.PairingPending {
		t.Fatalf("unexpected status with an unused pairing code: %+v", status)
	}
	ca, err := loadLANAuthority(core.App.Store.Settings.StateDir, false, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(ca.certificate)
	transport := &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}
	t.Cleanup(transport.CloseIdleConnections)
	client := &http.Client{Transport: transport, Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	callLAN := func(method, path, body, origin string, cookie *http.Cookie, csrf string) (int, *http.Cookie, SessionIdentity) {
		t.Helper()
		req, err := http.NewRequestWithContext(t.Context(), method, status.Origin+path, strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Origin", origin)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Idempotency-Key", "lan-note-on-phone")
		if cookie != nil {
			req.AddCookie(cookie)
			req.Header.Set("X-CSRF-Token", csrf)
		}
		response, err := client.Do(req)
		if err != nil {
			t.Error(err)
			return 0, nil, SessionIdentity{}
		}
		defer response.Body.Close()
		var identity SessionIdentity
		if response.StatusCode == 200 && (path == lanExchangePath || path == "/api/app/v1/session") {
			if err := json.NewDecoder(response.Body).Decode(&identity); err != nil {
				t.Error(err)
			}
		}
		var issued *http.Cookie
		if cookies := response.Cookies(); len(cookies) != 0 {
			issued = cookies[0]
		}
		return response.StatusCode, issued, identity
	}
	if code, _, _ := callLAN(http.MethodGet, path, "", status.Origin, nil, ""); code != 404 {
		t.Fatalf("desktop bootstrap was available in LAN: %d", code)
	}
	if code, _, _ := callLAN(http.MethodGet, lanStatusPath, "", status.Origin, nil, ""); code != 404 {
		t.Fatalf("desktop settings were available in LAN: %d", code)
	}
	payload := func(value string) string { return `{"token":"` + value + `"}` }
	if code, _, _ := callLAN(http.MethodPost, lanExchangePath, payload(token), core.Origin, nil, ""); code != 403 {
		t.Fatalf("exchange accepted a mismatched origin: %d", code)
	}
	if code, _, _ := callLAN(http.MethodPost, lanExchangePath, payload(old), status.Origin, nil, ""); code != 401 {
		t.Fatalf("refreshed token was accepted: %d", code)
	}
	start := make(chan struct{})
	type result struct {
		code     int
		cookie   *http.Cookie
		identity SessionIdentity
	}
	results := make(chan result, 2)
	var workers sync.WaitGroup
	for range 2 {
		workers.Go(func() {
			<-start
			code, cookie, identity := callLAN(http.MethodPost, lanExchangePath, payload(token), status.Origin, nil, "")
			results <- result{code, cookie, identity}
		})
	}
	close(start)
	workers.Wait()
	close(results)
	var issued result
	for response := range results {
		if response.code == 200 && issued.cookie == nil {
			issued = response
		} else if response.code != 401 {
			t.Fatalf("concurrent exchange returned %d", response.code)
		}
	}
	if issued.cookie == nil || !issued.cookie.Secure || !issued.cookie.HttpOnly || issued.cookie.Path != "/" ||
		issued.cookie.Name != sessionCookieName(status.Origin) || issued.identity.User != loopIdentity.User {
		t.Fatalf("exchange did not issue a secure session: %+v", issued.identity)
	}
	if status := readStatus(); !status.Paired || status.PairingPending {
		t.Fatalf("unexpected status after pairing: %+v", status)
	}
	if next := pair(); next == token {
		t.Fatal("pairing code did not change")
	}
	if status := readStatus(); !status.Paired || !status.PairingPending {
		t.Fatalf("unexpected status while pairing another device: %+v", status)
	}
	if code, _, _ := callLAN(http.MethodPost, "/api/app/v1/notes", `{"content":"csrf"}`, status.Origin, issued.cookie, ""); code != 403 {
		t.Fatalf("paired session bypassed CSRF: %d", code)
	}
	if code, _, _ := callLAN(http.MethodPost, "/api/app/v1/notes", `{"content":"手机离线记录"}`, status.Origin, issued.cookie, issued.identity.CSRFToken); code != 201 {
		t.Fatalf("paired mobile could not write a note: %d", code)
	}
	if code, _, _ := callLAN(http.MethodGet, "/api/app/v1/sync/notes", "", status.Origin, issued.cookie, ""); code != 200 {
		t.Fatalf("paired mobile could not sync: %d", code)
	}
	core.Close()
	transport.CloseIdleConnections()
	core, err = OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.Close)
	api, err = NewHandler(core.App)
	if err != nil {
		t.Fatal(err)
	}
	core.startLAN(api, config, func(next DesktopLANConfig) error {
		config = next
		return nil
	}, func() ([]netip.Addr, error) { return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil })
	if code, _, _ := callLAN(http.MethodGet, "/api/app/v1/session", "", status.Origin, issued.cookie, ""); code != 200 {
		t.Fatalf("paired session was lost after restarting: %d", code)
	}
	hash, err := sessionHash(issued.cookie.Value)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := core.App.Store.state.Exec(`UPDATE local_sessions SET expires_at=? WHERE session_hash=?`, time.Now().Add(time.Hour).Unix(), hash); err != nil {
		t.Fatal(err)
	}
	code, renewed, identity := callLAN(http.MethodGet, "/api/app/v1/session", "", status.Origin, issued.cookie, "")
	if code != 200 || renewed == nil || renewed.Value != issued.cookie.Value || !renewed.Secure ||
		identity.ExpiresAt.Before(time.Now().Add(localSessionLifetime-time.Minute)) {
		t.Fatalf("paired session was not renewed: %d %+v", code, identity)
	}
	local := core.App.localSessions
	lanContext := context.WithValue(t.Context(), lanOriginKey{}, status.Origin)
	activeIdentity, err := local.Authenticate(lanContext, issued.cookie.Value)
	if err != nil {
		t.Fatal(err)
	}
	active, release, err := local.BindRequest(lanContext, activeIdentity)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(release)
	if revoked := callLoop(http.MethodDelete, lanPairingPath, "", loopCookie, loopToken); revoked.Code != 204 {
		t.Fatalf("could not revoke paired sessions: %d", revoked.Code)
	}
	if active.Err() != context.Canceled {
		t.Fatal("revocation left a paired request active")
	}
	if code, _, _ := callLAN(http.MethodGet, "/api/app/v1/session", "", status.Origin, issued.cookie, ""); code != 401 {
		t.Fatalf("revoked session still authenticates: %d", code)
	}
	if disabled := readRevisionResponse[DesktopLANStatus](t, callLoop(http.MethodPatch, lanStatusPath, `{"enabled":false}`, loopCookie, loopToken), 200); disabled.Enabled || config.Enabled {
		t.Fatal("LAN listener remained enabled")
	}
}

func TestLANPairingExpiryAndFailedAttempts(t *testing.T) {
	core, err := OpenDesktopCore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.Close)
	s := core.App.localSessions
	origin := "https://192.168.1.10:8788"
	s.setLANOrigin(origin)
	ctx := context.WithValue(t.Context(), lanOriginKey{}, origin)
	makeCode := func() string {
		t.Helper()
		pairing, err := s.createLANPairing("192.168.1.10", 8788, strings.Repeat("a", 64))
		if err != nil {
			t.Fatal(err)
		}
		link, err := url.Parse(pairing.Payload)
		if err != nil {
			t.Fatal(err)
		}
		return link.Query().Get("token")
	}
	expired := makeCode()
	s.pairing.expires = time.Now().Add(-time.Minute)
	if _, _, err := s.exchangeLANPairing(ctx, expired); errorCode(err) != "PAIRING_REJECTED" {
		t.Fatal("expired pairing token was accepted")
	}
	valid := makeCode()
	for range 5 {
		if _, _, err := s.exchangeLANPairing(ctx, "wrong"); errorCode(err) != "PAIRING_REJECTED" {
			t.Fatal("incorrect pairing token was accepted")
		}
	}
	if _, _, err := s.exchangeLANPairing(ctx, valid); errorCode(err) != "PAIRING_REJECTED" {
		t.Fatal("token remained usable after five incorrect attempts")
	}
}
