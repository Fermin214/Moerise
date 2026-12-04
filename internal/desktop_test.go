package moerise

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"moerise/web"
)

func TestDesktopConfigPreservesFixedOriginAndKeys(t *testing.T) {
	root := t.TempDir()
	paths, err := DesktopDataPaths(root)
	if err != nil {
		t.Fatal(err)
	}
	if paths.DesktopConfig != filepath.Join(root, "desktop.json") ||
		paths.WebView != filepath.Join(root, "webview2") || paths.Logs != filepath.Join(root, "logs") {
		t.Fatalf("desktop paths: %+v", paths)
	}
	preferred, err := net.Listen("tcp", "127.0.0.1:8787")
	if err == nil {
		t.Cleanup(func() { _ = preferred.Close() })
	}
	t.Setenv("TZ", "America/Chicago")
	t.Setenv("MOERISE_EXTRA_ORIGINS", "https://FIRST.example:443/, https://phone.example:8443")
	t.Setenv("MOERISE_PUBLIC_ORIGIN", "https://ignored.example")
	t.Setenv("MOERISE_STATE_DIR", filepath.Join(root, "ignored"))
	settings, listener, err := prepareDesktopConfig(paths)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	if !slices.Equal(settings.Web.ExtraOrigins, []string{"https://first.example", "https://phone.example:8443"}) {
		t.Fatalf("first-launch extra origins: %v", settings.Web.ExtraOrigins)
	}
	port := listener.Addr().(*net.TCPAddr).Port
	if port < 18787 || port > 18810 || settings.Web.PublicOrigin != "http://"+listener.Addr().String() {
		t.Fatalf("fallback origin = %q, port = %d", settings.Web.PublicOrigin, port)
	}
	path := filepath.Join(root, "config.json")
	t.Setenv("MOERISE_EXTRA_ORIGINS", "")
	t.Setenv("MOERISE_PUBLIC_ORIGIN", "")
	t.Setenv("MOERISE_STATE_DIR", "")
	persisted, err := LoadDeploymentSettings(path)
	if err != nil {
		t.Fatal(err)
	}
	key, keyErr := stateEncryptionKey(persisted.Web.StateEncryptionKey)
	cursor, cursorErr := base64.RawURLEncoding.DecodeString(persisted.CursorSecret)
	if !persisted.Web.Enabled || len(persisted.Web.ExtraOrigins) != 0 || keyErr != nil || cursorErr != nil || len(cursor) != 32 ||
		string(key) == string(cursor) || persisted.Timezone != "America/Chicago" ||
		persisted.StateDir != filepath.Join(root, "state") || persisted.IndexDir != filepath.Join(root, "index") {
		t.Fatal("desktop config did not persist valid settings")
	}
	if info, err := os.Stat(path); err != nil || runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
		t.Fatalf("desktop config permissions: %v, %v", info, err)
	}
	if _, _, err := prepareDesktopConfig(paths); err == nil || !strings.Contains(err.Error(), listener.Addr().String()) {
		t.Fatalf("expected occupied fixed port, got %v", err)
	}
	if err := listener.Close(); err != nil {
		t.Fatal(err)
	}
	t.Setenv("MOERISE_EXTRA_ORIGINS", "http://phone.example")
	if _, _, err := prepareDesktopConfig(paths); err == nil || !strings.Contains(err.Error(), "web.extra_origins") {
		t.Fatalf("invalid extra origins on restart: %v", err)
	}
	t.Setenv("MOERISE_EXTRA_ORIGINS", "https://phone.example")
	reopened, bound, err := prepareDesktopConfig(paths)
	if err != nil {
		t.Fatal(err)
	}
	defer bound.Close()
	if reopened.Web.PublicOrigin != persisted.Web.PublicOrigin ||
		reopened.StateDir != persisted.StateDir || reopened.IndexDir != persisted.IndexDir ||
		reopened.Web.StateEncryptionKey != persisted.Web.StateEncryptionKey || reopened.CursorSecret != persisted.CursorSecret ||
		!slices.Equal(reopened.Web.ExtraOrigins, []string{"https://phone.example"}) {
		t.Fatal("desktop config changed on restart")
	}
}

func TestDesktopConfigRequiresOriginalConfigForExistingState(t *testing.T) {
	root := t.TempDir()
	paths, err := DesktopDataPaths(root)
	if err != nil {
		t.Fatal(err)
	}
	stateDir := filepath.Join(root, "state")
	if err := os.MkdirAll(stateDir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(stateDir, "state.sqlite3"), []byte("existing state"), 0600); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(root, "config.json")
	if _, _, err := prepareDesktopConfig(paths); err == nil || !strings.Contains(err.Error(), "restore the original config.json") {
		t.Fatalf("missing config: %v", err)
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("unexpected replacement config")
	}
	const damaged = `{"web":{"enabled":true}}`
	if err := os.WriteFile(path, []byte(damaged), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := prepareDesktopConfig(paths); err == nil || !strings.Contains(err.Error(), "restore the original config.json") {
		t.Fatalf("damaged config: %v", err)
	}
	body, err := os.ReadFile(path)
	if err != nil || string(body) != damaged {
		t.Fatal("damaged config was replaced")
	}
}

func TestDesktopBootstrapUsesBoundLoopbackAndOneTimeCode(t *testing.T) {
	root := t.TempDir()
	desktop, err := OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(desktop.Close)
	if _, err := os.Stat(desktop.App.Store.setupTokenPath()); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("desktop core left a setup token")
	}
	api, err := NewHandler(desktop.App)
	if err != nil {
		t.Fatal(err)
	}
	plain := web.Handler("", api)
	wrapped := desktop.WrapHandler(plain)
	bootstrap, err := desktop.BootstrapURL()
	if err != nil {
		t.Fatal(err)
	}
	call := func(handler http.Handler, mutate func(*http.Request)) *httptest.ResponseRecorder {
		request := httptest.NewRequest(http.MethodGet, bootstrap, nil)
		request.RemoteAddr = "127.0.0.1:37100"
		if mutate != nil {
			mutate(request)
		}
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, request)
		return response
	}
	if response := call(plain, nil); response.Code != 404 {
		t.Fatalf("normal web handler exposed bootstrap: %d", response.Code)
	}
	for _, mutate := range []func(*http.Request){
		func(r *http.Request) { r.RemoteAddr = "192.0.2.1:37100" },
		func(r *http.Request) { r.Host = "notes.example.com" },
		func(r *http.Request) { r.Header.Set("X-Forwarded-Proto", "https") },
		func(r *http.Request) { r.Header.Set("X-Forwarded-Host", "notes.example.com") },
		func(r *http.Request) { r.Header.Set("Forwarded", "proto=https") },
		func(r *http.Request) { r.Method = http.MethodPost },
	} {
		if got := call(wrapped, mutate); got.Code != 404 || len(got.Result().Cookies()) != 0 {
			t.Fatalf("non-desktop bootstrap returned %d", got.Code)
		}
	}
	stop, done, server := serveDesktopTest(t, desktop, wrapped)
	client := &http.Client{Timeout: 3 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}}
	for _, path := range []string{"/", "/api/app/v1/capabilities"} {
		response, err := client.Get(desktop.Origin + path)
		if err != nil {
			t.Fatal(err)
		}
		var capabilities struct {
			SetupRequired bool `json:"setup_required"`
		}
		if strings.HasSuffix(path, "/capabilities") {
			err = json.NewDecoder(response.Body).Decode(&capabilities)
		}
		_ = response.Body.Close()
		if response.StatusCode != 200 || capabilities.SetupRequired || err != nil {
			t.Fatalf("%s: status %d, %v, %v", path, response.StatusCode, capabilities, err)
		}
	}
	response, err := client.Get(bootstrap)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	cookies := response.Cookies()
	if response.StatusCode != 303 || response.Header.Get("Location") != "/" || len(cookies) != 1 ||
		cookies[0].Name != "moerise_local_session" || cookies[0].Secure || !cookies[0].HttpOnly ||
		response.Header.Get("Cache-Control") != "no-store" || response.Header.Get("Referrer-Policy") != "no-referrer" {
		t.Fatalf("desktop bootstrap response: %s %v", response.Status, response.Header)
	}
	request, _ := http.NewRequest(http.MethodGet, desktop.Origin+"/api/app/v1/session", nil)
	request.AddCookie(cookies[0])
	session, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer session.Body.Close()
	var identity SessionIdentity
	if err := json.NewDecoder(session.Body).Decode(&identity); err != nil || session.StatusCode != 200 ||
		identity.User.DisplayName != "owner" || identity.Username != "owner" || identity.CSRFToken == "" ||
		!identity.DesktopLocal || identity.PasswordConfigured == nil || *identity.PasswordConfigured {
		t.Fatalf("desktop session: %s %v", session.Status, err)
	}
	if replay := call(wrapped, nil); replay.Code != 403 {
		t.Fatalf("bootstrap reuse: %d", replay.Code)
	}
	bootstrap, err = desktop.BootstrapURL()
	if err != nil {
		t.Fatal(err)
	}
	var redeemers sync.WaitGroup
	statuses := make(chan int, 2)
	for range 2 {
		redeemers.Go(func() { statuses <- call(wrapped, nil).Code })
	}
	redeemers.Wait()
	first, second := <-statuses, <-statuses
	if !((first == 303 && second == 403) || (first == 403 && second == 303)) {
		t.Fatalf("concurrent bootstrap redemption: %d and %d", first, second)
	}
	bootstrap, err = desktop.BootstrapURL()
	if err != nil {
		t.Fatal(err)
	}
	parsed, _ := url.Parse(bootstrap)
	hash, _ := sessionHash(parsed.Query().Get("code"))
	desktop.mutex.Lock()
	expires := desktop.bootstrap[hash]
	desktop.bootstrap[hash] = time.Now().Add(-time.Second)
	desktop.mutex.Unlock()
	if time.Until(expires) < 59*time.Second || call(wrapped, nil).Code != 403 {
		t.Fatal("desktop bootstrap expiry did not apply")
	}
	stop()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	_ = server.Close()
	log, err := os.ReadFile(filepath.Join(root, "logs", "core.log"))
	if err != nil || !bytes.Contains(log, []byte("service started")) || !bytes.Contains(log, []byte("service stopped")) ||
		bytes.Contains(log, []byte(desktopBootstrapPath)) {
		t.Fatalf("invalid desktop lifecycle log: %v", err)
	}
}

func TestDesktopAccountNamesAndPasswordRenewal(t *testing.T) {
	core, err := OpenDesktopCore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.Close)
	api := NewClientAPI(core.App)
	raw, identity, err := core.App.localSessions.bootstrapSession(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	call := func(method, path, body, session, csrf string, headers map[string]string) *httptest.ResponseRecorder {
		request := httptest.NewRequest(method, core.Origin+"/api/app/v1"+path, strings.NewReader(body))
		request.RemoteAddr = "127.0.0.1:37100"
		request.AddCookie(&http.Cookie{Name: api.cookieName(), Value: session})
		request.Header.Set("Origin", core.Origin)
		request.Header.Set("Content-Type", "application/json")
		request.Header.Set("X-CSRF-Token", csrf)
		for name, value := range headers {
			request.Header.Set(name, value)
		}
		response := httptest.NewRecorder()
		api.ServeHTTP(response, request)
		return response
	}
	for _, test := range []struct {
		body, csrf string
		status     int
	}{
		{`{"username":"new"}`, "", 403},
		{`{"display_name":"\n笔记"}`, identity.CSRFToken, 422},
		{`{"username":" "}`, identity.CSRFToken, 422},
		{`{}`, identity.CSRFToken, 422},
	} {
		if got := call(http.MethodPatch, "/account", test.body, raw, test.csrf, nil); got.Code != test.status {
			t.Fatalf("account validation = %d %s", got.Code, got.Body)
		}
	}
	renamed := readRevisionResponse[SessionIdentity](t, call(http.MethodPatch, "/account",
		`{"username":" NewOwner ","display_name":"纸上记"}`, raw, identity.CSRFToken, nil), 200)
	if renamed.Username != "newowner" || renamed.User.DisplayName != "纸上记" || renamed.User.Name != identity.User.Name ||
		renamed.PasswordConfigured == nil || *renamed.PasswordConfigured {
		t.Fatalf("renamed identity = %+v", renamed)
	}
	const changePath = "/account/password"
	const first = `{"new_password":"new passphrase"}`
	proxied := call(http.MethodPost, changePath, first, raw, identity.CSRFToken, map[string]string{"Via": "proxy"})
	if proxied.Code != 403 {
		t.Fatalf("proxied request bypassed current password: %d %s", proxied.Code, proxied.Body)
	}
	api = NewClientAPI(core.App)
	response := call(http.MethodPost, changePath, first, raw, identity.CSRFToken, nil)
	renewed := readRevisionResponse[SessionIdentity](t, response, 200)
	cookies := response.Result().Cookies()
	if len(cookies) != 1 || cookies[0].Value == raw || renewed.CSRFToken == identity.CSRFToken ||
		!renewed.DesktopLocal || renewed.PasswordConfigured == nil || !*renewed.PasswordConfigured ||
		renewed.User != renamed.User {
		t.Fatalf("renewed identity = %+v, cookies = %d", renewed, len(cookies))
	}
	if old := call(http.MethodGet, "/session", "", raw, "", nil); old.Code != 401 {
		t.Fatalf("old session still active: %d", old.Code)
	}
	newRaw := cookies[0].Value
	session := readRevisionResponse[SessionIdentity](t, call(http.MethodGet, "/session", "", newRaw, "", nil), 200)
	if session.CSRFToken != renewed.CSRFToken || session.Username != "newowner" {
		t.Fatalf("renewed session = %+v", session)
	}
	if bad := call(http.MethodPost, changePath, first, newRaw, renewed.CSRFToken, nil); bad.Code != 403 {
		t.Fatalf("second password update accepted omission: %d", bad.Code)
	}
	second := call(http.MethodPost, changePath, `{"current_password":"new passphrase","new_password":"second passphrase"}`, newRaw, renewed.CSRFToken, nil)
	readRevisionResponse[SessionIdentity](t, second, 200)
	if _, login, err := core.App.localSessions.Login(t.Context(), "newowner", "second passphrase"); err != nil || login.User != renamed.User {
		t.Fatalf("renamed login = %+v, %v", login, err)
	}
}

func TestDesktopPasswordMigrationPreservesLegacyAccount(t *testing.T) {
	root := t.TempDir()
	core, err := OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	if err := core.App.Store.resetLocalPassword(t.Context(), "legacy passphrase"); err != nil {
		core.Close()
		t.Fatal(err)
	}
	_, oldHash, err := core.App.localSessions.account(t.Context())
	if err != nil {
		core.Close()
		t.Fatal(err)
	}
	_, err = core.App.Store.state.Exec(`UPDATE local_accounts SET display_name='旧名 · 笔记',created_at='';
		ALTER TABLE local_accounts DROP COLUMN password_configured;
		DELETE FROM schema_migrations WHERE version='014';`)
	core.Close()
	if err != nil {
		t.Fatal(err)
	}
	core, err = OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.Close)
	account, hash, err := core.App.localSessions.account(t.Context())
	var created string
	dateErr := core.App.Store.state.QueryRow(`SELECT created_at FROM local_accounts`).Scan(&created)
	if err != nil || dateErr != nil || !account.passwordConfigured || account.Username != "owner" ||
		account.User.DisplayName != "旧名 · 笔记" || created != "" || hash != oldHash {
		t.Fatalf("legacy account changed: %+v %q %v %v", account, created, err, dateErr)
	}
	if _, _, err := core.App.localSessions.Login(t.Context(), "owner", "legacy passphrase"); err != nil {
		t.Fatal(err)
	}
}

func TestDesktopLogBoundsFilesAcrossRestarts(t *testing.T) {
	root := t.TempDir()
	log, err := openDesktopLog(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = log.Close() })
	writeBlock := func(log *desktopLog, mark byte) {
		t.Helper()
		data := bytes.Repeat([]byte{mark}, desktopLogLimit)
		if written, err := log.Write(data); err != nil || written != desktopLogLimit {
			t.Fatalf("write = %d, %v", written, err)
		}
	}
	writeBlock(log, 'a')
	writeBlock(log, 'b')
	if err := log.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := openDesktopLog(root)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	writeBlock(reopened, 'c')
	for name, mark := range map[string]byte{"core.log": 'c', "core.log.1": 'b'} {
		data, err := os.ReadFile(filepath.Join(root, name))
		if err != nil || len(data) != desktopLogLimit || data[0] != mark {
			t.Fatalf("%s: unexpected rotation, size=%d, err=%v", name, len(data), err)
		}
	}
	entries, err := os.ReadDir(root)
	if err != nil || len(entries) != 2 {
		t.Fatalf("rotated file count: %d, %v", len(entries), err)
	}
}

func serveDesktopTest(t *testing.T, desktop *DesktopCore, handler http.Handler) (context.CancelFunc, <-chan error, *http.Server) {
	t.Helper()
	ctx, stop := context.WithCancel(t.Context())
	done := make(chan error, 1)
	server := &http.Server{Handler: handler}
	go func() {
		err := desktop.App.Serve(ctx, desktop.Listener, server)
		desktop.App.Close()
		done <- err
		close(done)
	}()
	t.Cleanup(func() { stop(); <-done })
	return stop, done, server
}

func TestDesktopServeDrainsCommittedProjectionBeforeClosing(t *testing.T) {
	root := t.TempDir()
	desktop, err := OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(desktop.Close)
	store := desktop.App.Store
	api, err := NewHandler(desktop.App)
	if err != nil {
		t.Fatal(err)
	}
	raw, session, err := desktop.App.localSessions.bootstrapSession(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	conn, err := store.index.Conn(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	stop, done, server := serveDesktopTest(t, desktop, desktop.WrapHandler(web.Handler("", api)))
	t.Cleanup(func() { _ = conn.Close() })
	client := &http.Client{Timeout: 4 * time.Second}
	request, err := http.NewRequestWithContext(t.Context(), http.MethodPost, desktop.Origin+"/api/app/v1/notes",
		strings.NewReader(`{"content":"关库前完成投影"}`))
	if err != nil {
		t.Fatal(err)
	}
	request.AddCookie(&http.Cookie{Name: "moerise_local_session", Value: raw})
	request.Header.Set("Origin", desktop.Origin)
	request.Header.Set("X-CSRF-Token", session.CSRFToken)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Idempotency-Key", "desktop-drain")
	requestDone := make(chan struct{})
	go func() {
		defer close(requestDone)
		if response, err := client.Do(request); err == nil {
			_ = response.Body.Close()
		}
	}()
	deadline := time.NewTimer(3 * time.Second)
	defer deadline.Stop()
	for !store.projectionDirty.Load() {
		select {
		case <-deadline.C:
			t.Fatal("state write did not reach projection")
		case <-time.After(time.Millisecond):
		}
	}
	var content string
	if err := store.state.QueryRow(`SELECT content FROM notes`).Scan(&content); err != nil || content != "关库前完成投影" {
		t.Fatalf("expected committed note before stopping: %q %v", content, err)
	}
	stop()
	if err := server.Close(); err != nil {
		t.Fatal(err)
	}
	if lock, err := AcquireWriter(store.Settings.StateDir); err == nil {
		_ = lock.Close()
		t.Fatal("writer lock released before completing projection")
	}
	select {
	case err := <-done:
		t.Fatalf("ended before projection release: %v", err)
	case <-time.After(30 * time.Millisecond):
	}
	if err := conn.Close(); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	<-requestDone
	reopened, err := OpenDesktopCore(root)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	page, err := reopened.App.Store.Page("NORMAL", 10, nil)
	if err != nil || len(page) != 1 || page[0].Content != content {
		t.Fatalf("projection after reopen: %+v %v", page, err)
	}
}
