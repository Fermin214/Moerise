package moerise

import (
	"context"
	"crypto/hmac"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

const lanPairingLifetime = 5 * time.Minute
const lanPairedClient = "lan-paired"

type lanOriginKey struct{}

type LANPairing struct {
	Hosts       []string  `json:"lan_ips"`
	Port        int       `json:"port"`
	Fingerprint string    `json:"ca_sha256"`
	ExpiresAt   time.Time `json:"expires_at"`
	Payload     string    `json:"qr_payload"`
}

type lanPairingToken struct {
	hash     string
	expires  time.Time
	failures int
}

func (s *localSessions) setLANOrigin(origin string) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	s.lanOrigin, s.pairing = origin, lanPairingToken{}
}

func (s *localSessions) createLANPairing(host string, port int, fingerprint string) (LANPairing, error) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	token, err := rawSessionID()
	if err != nil {
		return LANPairing{}, err
	}
	expires := time.Now().Add(lanPairingLifetime).UTC()
	s.pairing = lanPairingToken{hash: hashBytes([]byte(token)), expires: expires}
	query := url.Values{"hosts": {host}, "port": {strconv.Itoa(port)}, "fp": {fingerprint}, "token": {token}}
	link := url.URL{Scheme: "moerise-pair", Host: "v1", RawQuery: query.Encode()}
	return LANPairing{[]string{host}, port, fingerprint, expires, link.String()}, nil
}

func (s *localSessions) exchangeLANPairing(ctx context.Context, token string) (string, *SessionIdentity, error) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	origin, _ := ctx.Value(lanOriginKey{}).(string)
	rejected := failure("PAIRING_REJECTED", "Refresh the pairing link on your computer", http.StatusUnauthorized, false)
	if origin == "" || origin != s.lanOrigin || !time.Now().Before(s.pairing.expires) {
		return "", nil, rejected
	}
	if !hmac.Equal([]byte(hashBytes([]byte(token))), []byte(s.pairing.hash)) {
		s.pairing.failures++
		if s.pairing.failures >= 5 {
			s.pairing = lanPairingToken{}
		}
		return "", nil, rejected
	}
	identity, _, err := s.account(ctx)
	if err != nil {
		return "", nil, err
	}
	identity.clientKind = lanPairedClient
	raw, identity, err := s.issue(ctx, identity)
	if err == nil {
		s.pairing = lanPairingToken{}
	}
	return raw, identity, err
}

func (s *localSessions) revokeLANPairings(ctx context.Context) error {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	s.pairing = lanPairingToken{}
	rows, err := s.store.state.QueryContext(ctx, `DELETE FROM local_sessions WHERE instance_id=? AND client_kind=? RETURNING session_hash`,
		s.instance, lanPairedClient)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var hash string
		if err := rows.Scan(&hash); err != nil {
			return err
		}
		for request := range s.active[hash] {
			request.cancel()
		}
	}
	return rows.Err()
}
