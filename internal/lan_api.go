package moerise

import (
	"net/http"
	"strings"
	"time"
)

const (
	lanStatusPath      = "/api/app/v1/desktop/lan"
	lanPairingPath     = "/api/app/v1/desktop/lan-pairing"
	lanCertificatePath = "/api/app/v1/desktop/lan-certificate"
	lanExchangePath    = "/api/app/v1/pairing/exchange"
)

type LANExchangeRequest struct {
	Token string `json:"token"`
}

func isDesktopLANPath(path string) bool {
	return path == lanStatusPath || path == lanPairingPath || path == lanCertificatePath
}

func isLANClientPath(path, method string) bool {
	if !strings.HasPrefix(path, "/api/app/v1/") || strings.HasPrefix(path, "/api/app/v1/desktop/") {
		return false
	}
	return path != "/api/app/v1/setup" && !(path == "/api/app/v1/session" && method == http.MethodPost)
}

func (a *ClientAPI) exchangePairing(w http.ResponseWriter, r *http.Request, origin string) (any, int, error) {
	if r.Method != http.MethodPost {
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
	}
	if err := checkRequestOrigin(r, origin); err != nil {
		return nil, 0, err
	}
	if r.URL.RawQuery != "" {
		return nil, 0, failure("INVALID_ARGUMENT", "Unexpected query parameters", 422, false)
	}
	if !a.allowAttempts("lan:" + loginPeer(r)) {
		w.Header().Set("Retry-After", "60")
		return nil, 0, failure("RATE_LIMITED", "Too many pairing attempts", 429, true)
	}
	var input LANExchangeRequest
	if err := readClientJSON(w, r, 1024, []string{"token"}, &input); err != nil {
		return nil, 0, err
	}
	if err := a.app.Store.requireReady(r.Context()); err != nil {
		return nil, 0, err
	}
	raw, identity, err := a.app.localSessions.exchangeLANPairing(r.Context(), input.Token)
	if err != nil {
		return nil, 0, err
	}
	setLocalSessionCookie(w, origin, raw, identity.ExpiresAt)
	return a.sessionResponse(identity, false), 200, nil
}

func (a *ClientAPI) desktopLANRoute(w http.ResponseWriter, r *http.Request) (any, int, error) {
	lan := a.app.desktopLAN
	if r.URL.RawQuery != "" {
		return nil, 0, failure("INVALID_ARGUMENT", "Unexpected query parameters", 422, false)
	}
	switch {
	case r.URL.Path == lanStatusPath && r.Method == http.MethodGet:
		status, err := lan.status(r.Context())
		return status, 200, err
	case r.URL.Path == lanStatusPath && r.Method == http.MethodPatch:
		var input DesktopLANUpdate
		if err := readClientJSON(w, r, 1024, []string{"enabled", "address"}, &input); err != nil {
			return nil, 0, err
		}
		if input.Enabled == nil && input.Address == "" {
			return nil, 0, failure("INVALID_ARGUMENT", "Enabled or address is required", 422, false)
		}
		status, err := lan.configure(r.Context(), input)
		if err != nil {
			return nil, 0, unavailableLAN()
		}
		return status, 200, nil
	case r.URL.Path == lanPairingPath && r.Method == http.MethodPost:
		lan.mu.Lock()
		defer lan.mu.Unlock()
		if !lan.config.Enabled || lan.refreshLocked() != nil {
			return nil, 0, unavailableLAN()
		}
		server := lan.listener
		pairing, err := lan.sessions.createLANPairing(server.address, server.port, server.fingerprint)
		return pairing, 200, err
	case r.URL.Path == lanPairingPath && r.Method == http.MethodDelete:
		return nil, 204, lan.sessions.revokeLANPairings(r.Context())
	case r.URL.Path == lanCertificatePath && r.Method == http.MethodPost:
		lan.mu.Lock()
		defer lan.mu.Unlock()
		if err := lan.sessions.revokeLANPairings(r.Context()); err != nil {
			return nil, 0, err
		}
		lan.stopLocked()
		if _, err := loadLANAuthority(lan.directory, true, time.Now()); err != nil {
			return nil, 0, unavailableLAN()
		}
		if lan.config.Enabled && lan.refreshLocked() != nil {
			return nil, 0, unavailableLAN()
		}
		return lan.statusLocked(), 200, nil
	default:
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
	}
}

func unavailableLAN() error {
	return failure("LAN_UNAVAILABLE", "Connect the computer to a private network", 503, true)
}
