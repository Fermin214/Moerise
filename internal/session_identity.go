package moerise

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
)

type SessionUser struct {
	Name        string `json:"name"`
	DisplayName string `json:"display_name"`
}

type SessionIdentity struct {
	InstanceID         string      `json:"instance_id"`
	User               SessionUser `json:"user"`
	Timezone           string      `json:"timezone"`
	ExpiresAt          time.Time   `json:"expires_at"`
	CSRFToken          string      `json:"csrf_token"`
	StargazingEnabled  bool        `json:"stargazing_enabled"`
	Username           string      `json:"username"`
	DesktopLocal       bool        `json:"desktop_local,omitempty"`
	PasswordConfigured *bool       `json:"password_configured,omitempty"`

	sessionHash        string
	clientKind         string
	binding            string
	revision           int64
	authEpoch          uint64
	passwordConfigured bool
}

type sessionRequest struct {
	cancel context.CancelFunc
}

func stateEncryptionKey(value string) ([]byte, error) {
	key, err := base64.StdEncoding.DecodeString(value)
	if err != nil || len(key) != 32 {
		return nil, errors.New("web.state_encryption_key must be a base64 encoded 32-byte random key")
	}
	return key, nil
}

func (config *WebConfig) validate() error {
	if !config.Enabled && len(config.ExtraOrigins) == 0 {
		return nil
	}
	origin, err := canonicalWebOrigin(config.PublicOrigin)
	if err != nil {
		return err
	}
	config.PublicOrigin = origin
	httpsHosts := map[string]struct{}{}
	if primary, _ := url.Parse(origin); primary.Scheme == "https" {
		httpsHosts[strings.TrimSuffix(primary.Hostname(), ".")] = struct{}{}
	}
	extras := make([]string, 0, len(config.ExtraOrigins))
	for _, value := range config.ExtraOrigins {
		extra, err := canonicalWebOrigin(value)
		if err != nil || !strings.HasPrefix(extra, "https://") || extra == origin {
			return errors.New("web.extra_origins requires HTTPS origins distinct from web.public_origin")
		}
		if slices.Contains(extras, extra) {
			continue
		}
		address, _ := url.Parse(extra)
		host := strings.TrimSuffix(address.Hostname(), ".")
		if _, exists := httpsHosts[host]; exists {
			return errors.New("HTTPS origins must use distinct hostnames because session cookies are shared across ports")
		}
		httpsHosts[host] = struct{}{}
		extras = append(extras, extra)
	}
	if len(extras) > 4 {
		return errors.New("web.extra_origins allows at most four distinct origins")
	}
	config.ExtraOrigins = extras
	if !config.Enabled {
		return nil
	}
	_, err = stateEncryptionKey(config.StateEncryptionKey)
	return err
}

type sessionOriginKey struct{}

func (config WebConfig) requestOrigin(r *http.Request) (string, error) {
	if len(config.ExtraOrigins) == 0 {
		return config.PublicOrigin, nil
	}
	proto := r.Header.Values("X-Forwarded-Proto")
	if len(proto) > 1 || (len(proto) == 1 && proto[0] != "https") ||
		strings.ContainsAny(r.Host, "/?#\\@") {
		return "", originRejected()
	}
	scheme := "http"
	if r.TLS != nil || len(proto) == 1 {
		scheme = "https"
	} else if hasProxyHeaders(r.Header) || !loopbackPeer(r.RemoteAddr) {
		return "", originRejected()
	}
	origin, err := canonicalWebOrigin(scheme + "://" + r.Host)
	if err != nil || (origin != config.PublicOrigin && !slices.Contains(config.ExtraOrigins, origin)) {
		return "", originRejected()
	}
	return origin, nil
}

func hasProxyHeaders(header http.Header) bool {
	for name := range header {
		name = strings.ToLower(name)
		if name == "forwarded" || name == "via" || name == "x-real-ip" ||
			strings.HasPrefix(name, "x-forwarded-") || strings.HasPrefix(name, "cf-connecting-") {
			return true
		}
	}
	return false
}

func loopbackPeer(address string) bool {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		return false
	}
	ip, err := netip.ParseAddr(host)
	return err == nil && ip.Unmap().IsLoopback()
}

func originRejected() error {
	return failure("ORIGIN_REJECTED", "Request origin is not allowed", http.StatusForbidden, false)
}

func canonicalWebOrigin(value string) (string, error) {
	bad := errors.New("invalid configuration at web.public_origin")
	if !validOrigin(value) || strings.ContainsAny(value, `\#`) {
		return "", bad
	}
	origin, _ := url.Parse(value)
	if (origin.Path != "" && origin.Path != "/") || strings.HasSuffix(origin.Host, ":") {
		return "", bad
	}
	scheme, host := strings.ToLower(origin.Scheme), strings.ToLower(origin.Hostname())
	address, err := netip.ParseAddr(strings.TrimSuffix(host, "."))
	if err == nil {
		if address.Zone() != "" || (address.Is6() && !strings.HasPrefix(origin.Host, "[")) {
			return "", bad
		}
		host = address.String()
		if address.Is4In6() {
			ip := address.As16()
			host = "::ffff:" + strconv.FormatUint(uint64(ip[12])<<8|uint64(ip[13]), 16) +
				":" + strconv.FormatUint(uint64(ip[14])<<8|uint64(ip[15]), 16)
		}
	} else {
		labels := strings.Split(strings.TrimSuffix(host, "."), ".")
		if len(host) > 254 {
			return "", bad
		}
		for _, label := range labels {
			if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
				return "", bad
			}
			for _, ch := range label {
				if !(ch >= 'a' && ch <= 'z') && !(ch >= '0' && ch <= '9') && ch != '-' {
					return "", bad
				}
			}
		}
		last := labels[len(labels)-1]
		digits := "0123456789"
		if strings.HasPrefix(last, "0x") {
			last, digits = last[2:], "0123456789abcdef"
		}
		if strings.Trim(last, digits) == "" {
			return "", bad
		}
	}
	if scheme == "http" && strings.TrimSuffix(host, ".") != "localhost" && !address.Unmap().IsLoopback() {
		return "", errors.New("web.public_origin requires HTTPS or a loopback HTTP address")
	}
	port := origin.Port()
	if port != "" {
		number, err := strconv.ParseUint(port, 10, 16)
		if err != nil || number == 0 {
			return "", bad
		}
		port = strconv.FormatUint(number, 10)
		if (scheme == "http" && number == 80) || (scheme == "https" && number == 443) {
			port = ""
		}
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	return scheme + "://" + host, nil
}

func rawSessionID() (string, error) {
	data := make([]byte, 32)
	if _, err := rand.Read(data); err != nil {
		return "", sessionUnavailable()
	}
	return base64.RawURLEncoding.EncodeToString(data), nil
}

func sessionHash(rawID string) (string, error) {
	data, err := base64.RawURLEncoding.DecodeString(rawID)
	if err != nil || len(data) != 32 || base64.RawURLEncoding.EncodeToString(data) != rawID {
		return "", sessionUnauthorized()
	}
	return hashBytes([]byte(rawID)), nil
}

func sessionUnauthorized() error {
	return failure("SESSION_UNAUTHORIZED", "Please sign in again", http.StatusUnauthorized, false)
}

func sessionUnavailable() error {
	return upstreamError("SESSION_UNAVAILABLE", "The session service is unavailable")
}
