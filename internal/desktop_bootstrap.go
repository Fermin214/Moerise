package moerise

import (
	"context"
	"errors"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const desktopBootstrapPath = "/__desktop/bootstrap"
const desktopBootstrapLifetime = 60 * time.Second

type DesktopCore struct {
	App       *App
	Listener  net.Listener
	Origin    string
	host      string
	mutex     sync.Mutex
	bootstrap map[string]time.Time
}

func OpenDesktopCore(root string) (*DesktopCore, error) {
	paths, err := DesktopDataPaths(root)
	if err != nil {
		return nil, err
	}
	settings, listener, err := prepareDesktopConfig(paths)
	if err != nil {
		return nil, err
	}
	log, err := openDesktopLog(paths.Logs)
	if err != nil {
		_ = listener.Close()
		return nil, err
	}
	app, err := openApp(settings, true)
	if err != nil {
		_ = listener.Close()
		_ = log.Close()
		return nil, err
	}
	app.logger = slog.New(slog.NewTextHandler(log, nil))
	app.closers = append(app.closers, func() { _ = log.Close() })
	return &DesktopCore{App: app, Listener: listener, Origin: settings.Web.PublicOrigin,
		host: listener.Addr().String(), bootstrap: map[string]time.Time{}}, nil
}

func (d *DesktopCore) Close() {
	_ = d.Listener.Close()
	d.StopLAN()
	d.App.Close()
}

func (s *Store) initializeDesktopAccount(ctx context.Context) error {
	exists, err := s.hasLocalAccount(ctx)
	if err != nil || exists {
		return err
	}
	secret, err := rawSessionID()
	if err != nil {
		return err
	}
	return s.createLocalAccount(ctx, accountSetup{Username: "owner", Password: secret}, false)
}

func (d *DesktopCore) BootstrapURL() (string, error) {
	code, err := rawSessionID()
	if err != nil {
		return "", err
	}
	hash, err := sessionHash(code)
	if err != nil {
		return "", err
	}
	d.mutex.Lock()
	defer d.mutex.Unlock()
	now := time.Now()
	maps.DeleteFunc(d.bootstrap, func(_ string, expires time.Time) bool { return !now.Before(expires) })
	d.bootstrap[hash] = now.Add(desktopBootstrapLifetime)
	return d.Origin + desktopBootstrapPath + "?code=" + url.QueryEscape(code), nil
}

func (d *DesktopCore) WrapHandler(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != desktopBootstrapPath {
			next.ServeHTTP(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		if r.Method != http.MethodGet || r.Host != d.host || !loopbackPeer(r.RemoteAddr) ||
			r.TLS != nil || hasProxyHeaders(r.Header) {
			http.NotFound(w, r)
			return
		}
		query, err := url.ParseQuery(r.URL.RawQuery)
		if err != nil || len(query) != 1 || len(query["code"]) != 1 || !d.consumeBootstrap(query.Get("code")) {
			http.Error(w, "Invalid desktop bootstrap", http.StatusForbidden)
			return
		}
		d.App.runtimeMu.RLock()
		defer d.App.runtimeMu.RUnlock()
		raw, identity, err := d.App.localSessions.bootstrapSession(r.Context())
		if err != nil {
			writeClientError(w, err, newID())
			return
		}
		setLocalSessionCookie(w, d.Origin, raw, identity.ExpiresAt)
		http.Redirect(w, r, "/", http.StatusSeeOther)
	})
}

func (d *DesktopCore) consumeBootstrap(code string) bool {
	hash, err := sessionHash(code)
	if err != nil {
		return false
	}
	d.mutex.Lock()
	defer d.mutex.Unlock()
	expires := d.bootstrap[hash]
	delete(d.bootstrap, hash)
	return time.Now().Before(expires)
}

func (s *localSessions) bootstrapSession(ctx context.Context) (string, *SessionIdentity, error) {
	if !strings.HasPrefix(s.origin, "http://127.0.0.1:") {
		return "", nil, errors.New("desktop bootstrap requires a loopback origin")
	}
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	identity, _, err := s.account(ctx)
	if err != nil {
		return "", nil, err
	}
	return s.issue(ctx, identity)
}
