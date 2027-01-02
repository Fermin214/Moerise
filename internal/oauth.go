package moerise

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	oauthProtectedResourceMCPPath = "/.well-known/oauth-protected-resource/mcp"
	oauthAuthorizationServerPath  = "/.well-known/oauth-authorization-server"
	oauthAuthorizePath            = "/oauth/authorize"
	oauthTokenPath                = "/oauth/token"

	oauthOfflineScope       = "offline_access"
	oauthCodeTTL            = 5 * time.Minute
	oauthAccessTokenTTL     = time.Hour
	oauthRefreshTokenTTL    = 90 * 24 * time.Hour
	oauthCIMDTimeout        = 5 * time.Second
	oauthHappyEyeballsDelay = 300 * time.Millisecond
	oauthCIMDMaxBytes       = 64 * 1024
	oauthCIMDCacheMax       = 64
	oauthCIMDDefaultTTL     = 5 * time.Minute
	oauthCIMDMaxTTL         = time.Hour
	oauthTokenMaxBodySize   = 16 * 1024
)

var (
	oauthMCPScopes      = []string{"notes:read", "reviews:read", "notes:create", "notes:organize", "notes:edit"}
	oauthReadScopes     = []string{"notes:read", "reviews:read"}
	oauthAllScopes      = []string{"notes:read", "reviews:read", "notes:create", "notes:organize", "notes:edit", oauthOfflineScope}
	oauthChallengeRegex = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
	oauthVerifierRegex  = regexp.MustCompile(`^[A-Za-z0-9._~-]{43,128}$`)
	oauthReservedParams = []string{"code", "state", "error", "error_description", "error_uri", "iss"}
)

var oauthBlockedPrefixes = mustParsePrefixes(
	"0.0.0.0/8",
	"10.0.0.0/8",
	"100.64.0.0/10",
	"127.0.0.0/8",
	"169.254.0.0/16",
	"172.16.0.0/12",
	"192.0.0.0/24",
	"192.0.2.0/24",
	"192.88.99.0/24",
	"192.168.0.0/16",
	"198.18.0.0/15",
	"198.51.100.0/24",
	"203.0.113.0/24",
	"224.0.0.0/4",
	"240.0.0.0/4",
	"255.255.255.255/32",
	"::/128",
	"::1/128",
	"64:ff9b::/96",
	"64:ff9b:1::/48",
	"100::/64",
	"2001::/23",
	"2001:db8::/32",
	"fc00::/7",
	"fe80::/10",
	"ff00::/8",
)

func mustParsePrefixes(values ...string) []netip.Prefix {
	prefixes := make([]netip.Prefix, 0, len(values))
	for _, value := range values {
		prefixes = append(prefixes, netip.MustParsePrefix(value))
	}
	return prefixes
}

func isPublicOAuthIP(addr netip.Addr) bool {
	if !addr.IsValid() {
		return false
	}
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() {
		return false
	}
	for _, prefix := range oauthBlockedPrefixes {
		if prefix.Contains(addr) {
			return false
		}
	}
	return true
}

type oauthService struct {
	cimdClient *http.Client
	cimdFetch  func(context.Context, string) (*http.Response, error)
	now        func() time.Time
	mu         sync.Mutex
	cache      map[string]cachedCIMD
}

type cachedCIMD struct {
	meta      cimdMetadata
	expiresAt time.Time
}

type cimdMetadata struct {
	ClientID     string
	ClientName   string
	ClientHost   string
	RedirectURIs []string
	AllowRefresh bool
}

type cimdDocument struct {
	ClientID                    string   `json:"client_id"`
	ClientName                  string   `json:"client_name"`
	RedirectURIs                []string `json:"redirect_uris"`
	GrantTypes                  []string `json:"grant_types"`
	ResponseTypes               []string `json:"response_types"`
	TokenEndpointAuthMethod     string   `json:"token_endpoint_auth_method"`
	TokenEndpointAuthMethodsSup []string `json:"token_endpoint_auth_methods_supported"`
}

func newOAuthService() *oauthService {
	transport := newCIMDTransport(nil)
	return &oauthService{
		cimdClient: &http.Client{
			Transport: transport,
			Timeout:   oauthCIMDTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("redirects are not permitted for client metadata documents")
			},
		},
		now:   func() time.Time { return time.Now().UTC() },
		cache: map[string]cachedCIMD{},
	}
}

func newCIMDTransport(resolver *net.Resolver) *http.Transport {
	if resolver == nil {
		resolver = net.DefaultResolver
	}
	dialer := &net.Dialer{Timeout: oauthCIMDTimeout, KeepAlive: 30 * time.Second}
	return &http.Transport{
		Proxy:                 nil,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          16,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   oauthCIMDTimeout,
		ExpectContinueTimeout: time.Second,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			if ip, err := netip.ParseAddr(host); err == nil {
				if !isPublicOAuthIP(ip) {
					return nil, errors.New("client metadata address is not public")
				}
				return dialer.DialContext(ctx, network, net.JoinHostPort(ip.Unmap().String(), port))
			}
			ips, err := resolver.LookupNetIP(ctx, "ip", host)
			if err != nil {
				return nil, err
			}
			if len(ips) == 0 {
				return nil, errors.New("client metadata host resolved no addresses")
			}
			var allowed []netip.Addr
			for _, ip := range ips {
				if !isPublicOAuthIP(ip) {
					return nil, errors.New("client metadata host resolved to a non-public address")
				}
				ip = ip.Unmap()
				if !slices.Contains(allowed, ip) {
					allowed = append(allowed, ip)
				}
			}
			return dialOAuthPublicAddrs(ctx, allowed, oauthHappyEyeballsDelay, func(attemptCtx context.Context, ip netip.Addr) (net.Conn, error) {
				return dialer.DialContext(attemptCtx, network, net.JoinHostPort(ip.String(), port))
			})
		},
	}
}

func dialOAuthPublicAddrs(
	ctx context.Context,
	addrs []netip.Addr,
	fallbackDelay time.Duration,
	dialAddr func(context.Context, netip.Addr) (net.Conn, error),
) (net.Conn, error) {
	if len(addrs) == 0 {
		return nil, errors.New("client metadata host resolved no addresses")
	}
	primaryIs6 := addrs[0].Is6()
	var primaries, fallbacks []netip.Addr
	for _, ip := range addrs {
		if ip.Is6() == primaryIs6 {
			primaries = append(primaries, ip)
		} else {
			fallbacks = append(fallbacks, ip)
		}
	}
	dialSerial := func(dctx context.Context, list []netip.Addr) (net.Conn, error) {
		var lastErr error
		for i, ip := range list {
			if err := dctx.Err(); err != nil {
				return nil, err
			}
			attemptCtx := dctx
			var cancel context.CancelFunc
			if deadline, ok := dctx.Deadline(); ok && len(list)-i > 1 {
				remaining := time.Until(deadline)
				if remaining <= 0 {
					return nil, dctx.Err()
				}
				share := remaining / time.Duration(len(list)-i)
				attemptCtx, cancel = context.WithTimeout(dctx, share)
			}
			conn, err := dialAddr(attemptCtx, ip)
			if cancel != nil {
				cancel()
			}
			if err == nil {
				return conn, nil
			}
			lastErr = err
			if dctx.Err() != nil {
				return nil, dctx.Err()
			}
		}
		return nil, lastErr
	}
	if len(fallbacks) == 0 {
		return dialSerial(ctx, primaries)
	}

	type dialResult struct {
		primary bool
		conn    net.Conn
		err     error
	}
	raceCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	results := make(chan dialResult, 2)
	var (
		mu      sync.Mutex
		claimed bool
	)
	start := func(primary bool, list []netip.Addr) {
		go func() {
			conn, err := dialSerial(raceCtx, list)
			if err == nil && conn != nil {
				mu.Lock()
				if claimed {
					mu.Unlock()
					_ = conn.Close()
					results <- dialResult{primary: primary, err: context.Canceled}
					return
				}
				claimed = true
				mu.Unlock()
			}
			results <- dialResult{primary: primary, conn: conn, err: err}
		}()
	}

	start(true, primaries)
	timer := time.NewTimer(fallbackDelay)
	defer timer.Stop()

	select {
	case res := <-results:
		if res.conn != nil {
			return res.conn, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		conn, fbErr := dialSerial(ctx, fallbacks)
		if fbErr == nil {
			return conn, nil
		}
		if res.err != nil {
			return nil, res.err
		}
		return nil, fbErr
	case <-timer.C:
		start(false, fallbacks)
		var primaryErr, fallbackErr error
		for range 2 {
			res := <-results
			if res.conn != nil {
				cancel()
				return res.conn, nil
			}
			if res.primary {
				primaryErr = res.err
			} else {
				fallbackErr = res.err
			}
		}
		if primaryErr != nil {
			return nil, primaryErr
		}
		return nil, fallbackErr
	}
}

func (a *App) oauthAvailable(ctx context.Context) (bool, error) {
	if !a.startup.Web.Enabled || a.localSessions == nil {
		return false, nil
	}
	if _, native := a.Source.(nativeSource); !native {
		return false, nil
	}
	if err := a.Store.requireReady(ctx); err != nil {
		return false, nil
	}
	var configured bool
	err := a.Store.state.QueryRowContext(ctx,
		`SELECT EXISTS(SELECT 1 FROM local_accounts WHERE instance_id=? AND password_configured=1)`,
		a.Store.Settings.Memos.InstanceID).Scan(&configured)
	return configured, err
}

func (a *App) oauthIssuer(r *http.Request) (string, bool, error) {
	available, err := a.oauthAvailable(r.Context())
	if err != nil || !available {
		return "", false, err
	}
	origin, err := a.startup.Web.requestOrigin(r)
	if err != nil || !strings.HasPrefix(origin, "https://") {
		return "", false, nil
	}
	return origin, true, nil
}

func oauthResourceURI(issuer string) string {
	return issuer + "/mcp"
}

func oauthWWWAuthenticate(issuer string, invalidToken bool) string {
	value := fmt.Sprintf(`Bearer resource_metadata=%q, scope=%q`,
		issuer+oauthProtectedResourceMCPPath, strings.Join(oauthReadScopes, " "))
	if invalidToken {
		value += `, error="invalid_token"`
	}
	return value
}

func setOAuthPublicCORS(w http.ResponseWriter, methods, headers string) {
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Access-Control-Allow-Methods", methods)
	w.Header().Set("Access-Control-Allow-Headers", headers)
	w.Header().Set("Access-Control-Max-Age", "600")
}

func (a *API) oauthMetadataRoute(w http.ResponseWriter, r *http.Request) (any, int, error) {
	setOAuthPublicCORS(w, "GET, HEAD, OPTIONS", "Authorization, Content-Type, MCP-Protocol-Version")
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return nil, 0, nil
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD, OPTIONS")
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", http.StatusMethodNotAllowed, false)
	}
	issuer, ok, err := a.oauthIssuer(r)
	if err != nil {
		return nil, 0, err
	}
	if !ok {
		return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
	}
	var payload any
	if r.URL.Path == oauthProtectedResourceMCPPath {
		payload = map[string]any{
			"resource":                 oauthResourceURI(issuer),
			"authorization_servers":    []string{issuer},
			"bearer_methods_supported": []string{"header"},
			"scopes_supported":         oauthReadScopes,
		}
	} else {
		payload = map[string]any{
			"issuer":                                         issuer,
			"authorization_endpoint":                         issuer + oauthAuthorizePath,
			"token_endpoint":                                 issuer + oauthTokenPath,
			"response_types_supported":                       []string{"code"},
			"grant_types_supported":                          []string{"authorization_code", "refresh_token"},
			"code_challenge_methods_supported":               []string{"S256"},
			"token_endpoint_auth_methods_supported":          []string{"none"},
			"scopes_supported":                               oauthAllScopes,
			"client_id_metadata_document_supported":          true,
			"authorization_response_iss_parameter_supported": true,
		}
	}
	if r.Method == http.MethodHead {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		return nil, 0, nil
	}
	return payload, http.StatusOK, nil
}

type oauthProtocolError struct {
	Status      int
	Code        string
	Description string
}

func (e *oauthProtocolError) Error() string { return e.Code + ": " + e.Description }

func writeOAuthError(w http.ResponseWriter, status int, code, description string) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")
	payload := map[string]string{"error": code}
	if description != "" {
		payload["error_description"] = description
	}
	writeJSON(w, status, payload)
}

func validateCIMDURL(raw string) (*url.URL, error) {
	if raw == "" || len(raw) > 512 || !utf8.ValidString(raw) || strings.ContainsFunc(raw, unicode.IsControl) {
		return nil, failure("INVALID_ARGUMENT", "Client identifier must be a valid HTTPS metadata URL", 422, false)
	}
	parsed, err := url.Parse(raw)
	if err != nil || !strings.EqualFold(parsed.Scheme, "https") || parsed.Host == "" ||
		parsed.User != nil || parsed.Fragment != "" || parsed.Opaque != "" {
		return nil, failure("INVALID_ARGUMENT", "Client identifier must be a valid HTTPS metadata URL", 422, false)
	}
	if parsed.Path == "" || parsed.Path == "/" {
		return nil, failure("INVALID_ARGUMENT", "Client identifier URL must include a non-root path", 422, false)
	}
	if strings.Contains(raw, "\\") || hasDotPathSegment(parsed.EscapedPath()) || hasDotPathSegment(parsed.Path) {
		return nil, failure("INVALID_ARGUMENT", "Client identifier URL path is invalid", 422, false)
	}
	host := strings.ToLower(parsed.Hostname())
	if host == "" {
		return nil, failure("INVALID_ARGUMENT", "Client identifier host is invalid", 422, false)
	}
	if ip, err := netip.ParseAddr(host); err == nil && !isPublicOAuthIP(ip) {
		return nil, failure("INVALID_ARGUMENT", "Client identifier host must be publicly reachable", 422, false)
	}
	return parsed, nil
}

func hasDotPathSegment(path string) bool {
	for _, seg := range strings.Split(path, "/") {
		if seg == "." || seg == ".." {
			return true
		}
		if decoded, err := url.PathUnescape(seg); err == nil && (decoded == "." || decoded == "..") {
			return true
		}
	}
	return false
}

func validateOAuthRedirectURI(raw string) (*url.URL, bool, error) {
	if raw == "" || len(raw) > 2048 || !utf8.ValidString(raw) || strings.ContainsFunc(raw, unicode.IsControl) || strings.Contains(raw, "\\") {
		return nil, false, errors.New("invalid redirect_uri")
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Host == "" || parsed.User != nil || parsed.Fragment != "" || parsed.Opaque != "" {
		return nil, false, errors.New("invalid redirect_uri")
	}
	scheme := strings.ToLower(parsed.Scheme)
	host := strings.ToLower(parsed.Hostname())
	loopback := isLoopbackHost(host)
	if scheme == "https" {
		if host == "" {
			return nil, false, errors.New("invalid redirect_uri host")
		}
	} else if scheme == "http" && loopback {
		// RFC 8252 native loopback callback
	} else {
		return nil, false, errors.New("redirect_uri must use https or loopback http")
	}
	if parsed.RawQuery != "" {
		values, err := url.ParseQuery(parsed.RawQuery)
		if err != nil {
			return nil, false, errors.New("invalid redirect_uri query")
		}
		for _, reserved := range oauthReservedParams {
			if values.Has(reserved) {
				return nil, false, errors.New("redirect_uri contains reserved OAuth parameters")
			}
		}
	}
	return parsed, loopback, nil
}

func isLoopbackHost(host string) bool {
	if host == "localhost" {
		return true
	}
	ip, err := netip.ParseAddr(host)
	return err == nil && ip.Unmap().IsLoopback()
}

func redirectURIMatches(registered, requested string) bool {
	if registered == requested {
		return true
	}
	regURL, regLoopback, err1 := validateOAuthRedirectURI(registered)
	reqURL, reqLoopback, err2 := validateOAuthRedirectURI(requested)
	if err1 != nil || err2 != nil || !regLoopback || !reqLoopback {
		return false
	}
	if strings.ToLower(regURL.Scheme) != "http" || strings.ToLower(reqURL.Scheme) != "http" {
		return false
	}
	if regURL.Port() != "" {
		return false
	}
	return strings.EqualFold(regURL.Hostname(), reqURL.Hostname()) &&
		regURL.Path == reqURL.Path &&
		regURL.RawPath == reqURL.RawPath &&
		regURL.RawQuery == reqURL.RawQuery
}

func sanitizeClientName(name, fallbackHost string) string {
	clean := strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return -1
		}
		return r
	}, name))
	if clean == "" {
		clean = fallbackHost
	}
	runes := []rune(clean)
	if len(runes) > 80 {
		clean = strings.TrimSpace(string(runes[:80]))
	}
	if clean == "" {
		return fallbackHost
	}
	return clean
}

func parseCIMDDocument(clientID string, parsedURL *url.URL, body []byte) (cimdMetadata, error) {
	var doc cimdDocument
	if err := json.Unmarshal(body, &doc); err != nil {
		return cimdMetadata{}, failure("INVALID_CLIENT", "Client metadata document is not valid JSON", 422, false)
	}
	if doc.ClientID != clientID {
		return cimdMetadata{}, failure("INVALID_CLIENT", "Client metadata client_id does not match URL", 422, false)
	}
	if len(doc.RedirectURIs) == 0 || len(doc.RedirectURIs) > 32 {
		return cimdMetadata{}, failure("INVALID_CLIENT", "Client metadata must declare valid redirect_uris", 422, false)
	}
	for _, uri := range doc.RedirectURIs {
		if _, _, err := validateOAuthRedirectURI(uri); err != nil {
			return cimdMetadata{}, failure("INVALID_CLIENT", "Client metadata contains an invalid redirect_uri", 422, false)
		}
	}
	// Negotiate public client authentication method ("none"):
	// Prefer plural token_endpoint_auth_methods_supported (ChatGPT production CIMD),
	// falling back to singular token_endpoint_auth_method only when plural is omitted (nil).
	if doc.TokenEndpointAuthMethodsSup != nil {
		if !slices.Contains(doc.TokenEndpointAuthMethodsSup, "none") {
			return cimdMetadata{}, failure("INVALID_CLIENT", "Client does not support public PKCE authentication", 422, false)
		}
	} else if doc.TokenEndpointAuthMethod != "" && doc.TokenEndpointAuthMethod != "none" {
		return cimdMetadata{}, failure("INVALID_CLIENT", "Client requires an unsupported authentication method", 422, false)
	}
	if doc.ResponseTypes != nil && !slices.Contains(doc.ResponseTypes, "code") {
		return cimdMetadata{}, failure("INVALID_CLIENT", "Client does not support authorization code flow", 422, false)
	}
	allowRefresh := true
	if doc.GrantTypes != nil {
		if !slices.Contains(doc.GrantTypes, "authorization_code") {
			return cimdMetadata{}, failure("INVALID_CLIENT", "Client does not support authorization_code grant", 422, false)
		}
		allowRefresh = slices.Contains(doc.GrantTypes, "refresh_token")
	}
	host := strings.ToLower(parsedURL.Hostname())
	return cimdMetadata{
		ClientID:     clientID,
		ClientName:   sanitizeClientName(doc.ClientName, host),
		ClientHost:   host,
		RedirectURIs: slices.Clone(doc.RedirectURIs),
		AllowRefresh: allowRefresh,
	}, nil
}

func cimdCacheTTL(header http.Header) (time.Duration, bool) {
	cc := strings.ToLower(header.Get("Cache-Control"))
	if strings.Contains(cc, "no-store") || strings.Contains(cc, "no-cache") {
		return 0, false
	}
	for _, part := range strings.Split(cc, ",") {
		part = strings.TrimSpace(part)
		if strings.HasPrefix(part, "max-age=") {
			secs, err := strconv.Atoi(strings.TrimPrefix(part, "max-age="))
			if err != nil || secs <= 0 {
				return 0, false
			}
			ttl := time.Duration(secs) * time.Second
			if ttl > oauthCIMDMaxTTL {
				ttl = oauthCIMDMaxTTL
			}
			return ttl, true
		}
	}
	return oauthCIMDDefaultTTL, true
}

func (o *oauthService) resolveCIMD(ctx context.Context, clientID string) (cimdMetadata, error) {
	parsedURL, err := validateCIMDURL(clientID)
	if err != nil {
		return cimdMetadata{}, err
	}
	now := o.now()
	o.mu.Lock()
	if entry, ok := o.cache[clientID]; ok && entry.expiresAt.After(now) {
		o.mu.Unlock()
		return entry.meta, nil
	}
	o.mu.Unlock()

	var (
		body   []byte
		header http.Header
	)
	fetch := func() error {
		relock := releaseRuntimeRead(ctx)
		defer relock()
		var (
			resp *http.Response
			err  error
		)
		if o.cimdFetch != nil {
			resp, err = o.cimdFetch(ctx, clientID)
		} else {
			req, reqErr := http.NewRequestWithContext(ctx, http.MethodGet, clientID, nil)
			if reqErr != nil {
				return reqErr
			}
			req.Header.Set("Accept", "application/json")
			req.Header.Set("User-Agent", "Moerise/"+Version)
			resp, err = o.cimdClient.Do(req)
		}
		if err != nil {
			return failure("INVALID_CLIENT", "Failed to fetch client metadata document", 422, false)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return failure("INVALID_CLIENT", "Client metadata document returned a non-200 status", 422, false)
		}
		mediaType, _, mediaErr := mime.ParseMediaType(resp.Header.Get("Content-Type"))
		if mediaErr != nil || (mediaType != "application/json" && !strings.HasSuffix(mediaType, "+json")) {
			return failure("INVALID_CLIENT", "Client metadata document must be JSON", 422, false)
		}
		limited := io.LimitReader(resp.Body, oauthCIMDMaxBytes+1)
		data, readErr := io.ReadAll(limited)
		if readErr != nil || len(data) > oauthCIMDMaxBytes {
			return failure("INVALID_CLIENT", "Client metadata document is unreadable or too large", 422, false)
		}
		body = data
		header = resp.Header.Clone()
		return nil
	}
	if err := fetch(); err != nil {
		return cimdMetadata{}, err
	}
	meta, err := parseCIMDDocument(clientID, parsedURL, body)
	if err != nil {
		return cimdMetadata{}, err
	}
	if ttl, cacheable := cimdCacheTTL(header); cacheable && ttl > 0 {
		o.mu.Lock()
		if len(o.cache) >= oauthCIMDCacheMax {
			for k, v := range o.cache {
				if !v.expiresAt.After(now) {
					delete(o.cache, k)
				}
			}
			if len(o.cache) >= oauthCIMDCacheMax {
				clear(o.cache)
			}
		}
		o.cache[clientID] = cachedCIMD{meta: meta, expiresAt: now.Add(ttl)}
		o.mu.Unlock()
	}
	return meta, nil
}

type oauthRawParams struct {
	values    map[string]string
	resources []string
}

func parseStrictOAuthParams(raw string) (oauthRawParams, error) {
	raw = strings.TrimPrefix(raw, "?")
	result := oauthRawParams{values: map[string]string{}}
	if raw == "" {
		return result, nil
	}
	for _, pair := range strings.Split(raw, "&") {
		if pair == "" {
			continue
		}
		kRaw, vRaw, _ := strings.Cut(pair, "=")
		key, err := url.QueryUnescape(kRaw)
		if err != nil {
			return result, errors.New("invalid query encoding")
		}
		val, err := url.QueryUnescape(vRaw)
		if err != nil {
			return result, errors.New("invalid query encoding")
		}
		if key == "resource" {
			result.resources = append(result.resources, val)
			continue
		}
		if _, exists := result.values[key]; exists {
			return result, fmt.Errorf("duplicate parameter %q", key)
		}
		result.values[key] = val
	}
	return result, nil
}

func resolveOAuthResource(resources []string, expected string) (string, error) {
	if len(resources) == 0 {
		return expected, nil
	}
	for _, res := range resources {
		if res != expected {
			return "", &oauthProtocolError{http.StatusBadRequest, "invalid_target", "Requested resource does not match this MCP server"}
		}
	}
	return expected, nil
}

type parsedAuthorizeRequest struct {
	Client          cimdMetadata
	RedirectURI     string
	RedirectHost    string
	State           string
	CodeChallenge   string
	Resource        string
	RequestedScopes []string
	DefaultScopes   []string
	OfflineAccess   bool
}

func parseOAuthScopeString(raw string) (business []string, offline bool, unknown []string) {
	seen := map[string]struct{}{}
	for _, token := range strings.Fields(raw) {
		if _, dup := seen[token]; dup {
			continue
		}
		seen[token] = struct{}{}
		if token == oauthOfflineScope {
			offline = true
			continue
		}
		if slices.Contains(oauthMCPScopes, token) {
			business = append(business, token)
			continue
		}
		unknown = append(unknown, token)
	}
	return business, offline, unknown
}

func (a *ClientAPI) validateAuthorizeRequest(ctx context.Context, issuer, rawQuery string) (parsedAuthorizeRequest, error) {
	params, err := parseStrictOAuthParams(rawQuery)
	if err != nil {
		return parsedAuthorizeRequest{}, failure("INVALID_ARGUMENT", "Authorization request parameters are malformed or duplicated", 422, false)
	}
	clientID := params.values["client_id"]
	redirectURI := params.values["redirect_uri"]
	responseType := params.values["response_type"]
	challenge := params.values["code_challenge"]
	challengeMethod := params.values["code_challenge_method"]
	state := params.values["state"]
	scopeRaw := params.values["scope"]

	if responseType != "code" {
		return parsedAuthorizeRequest{}, failure("INVALID_ARGUMENT", "Only response_type=code is supported", 422, false)
	}
	if challengeMethod != "S256" || !oauthChallengeRegex.MatchString(challenge) {
		return parsedAuthorizeRequest{}, failure("INVALID_ARGUMENT", "Valid PKCE S256 code_challenge is required", 422, false)
	}
	if len(state) > 1024 || !utf8.ValidString(state) || strings.ContainsFunc(state, unicode.IsControl) {
		return parsedAuthorizeRequest{}, failure("INVALID_ARGUMENT", "Invalid state parameter", 422, false)
	}
	resource, resErr := resolveOAuthResource(params.resources, oauthResourceURI(issuer))
	if resErr != nil {
		return parsedAuthorizeRequest{}, failure("INVALID_TARGET", "Requested resource does not match this MCP server", 422, false)
	}
	reqURL, _, uriErr := validateOAuthRedirectURI(redirectURI)
	if uriErr != nil {
		return parsedAuthorizeRequest{}, failure("INVALID_ARGUMENT", "Invalid redirect_uri", 422, false)
	}
	meta, err := a.app.oauth.resolveCIMD(ctx, clientID)
	if err != nil {
		return parsedAuthorizeRequest{}, err
	}
	matchedRedirect := false
	for _, allowed := range meta.RedirectURIs {
		if redirectURIMatches(allowed, redirectURI) {
			matchedRedirect = true
			break
		}
	}
	if !matchedRedirect {
		return parsedAuthorizeRequest{}, failure("INVALID_CLIENT", "redirect_uri is not registered in client metadata", 422, false)
	}

	requestedBusiness, offline, unknown := parseOAuthScopeString(scopeRaw)
	if strings.TrimSpace(scopeRaw) != "" && len(requestedBusiness) == 0 && !offline && len(unknown) > 0 {
		return parsedAuthorizeRequest{}, failure("INVALID_SCOPE", "Requested scope is not supported", 422, false)
	}

	// Default checked scopes on consent screen: ONLY read scopes.
	// Write scopes (notes:create, notes:organize, notes:edit) are never checked by default.
	var defaults []string
	if len(requestedBusiness) == 0 {
		defaults = slices.Clone(oauthReadScopes)
	} else {
		for _, s := range requestedBusiness {
			if slices.Contains(oauthReadScopes, s) {
				defaults = append(defaults, s)
			}
		}
	}
	return parsedAuthorizeRequest{
		Client:          meta,
		RedirectURI:     redirectURI,
		RedirectHost:    strings.ToLower(reqURL.Hostname()),
		State:           state,
		CodeChallenge:   challenge,
		Resource:        resource,
		RequestedScopes: requestedBusiness,
		DefaultScopes:   defaults,
		OfflineAccess:   offline,
	}, nil
}

func buildOAuthRedirect(baseURI string, extra map[string]string) (string, error) {
	parsed, err := url.Parse(baseURI)
	if err != nil {
		return "", err
	}
	added := url.Values{}
	for k, v := range extra {
		if v != "" {
			added.Set(k, v)
		}
	}
	encoded := added.Encode()
	if encoded != "" {
		if parsed.RawQuery != "" {
			parsed.RawQuery += "&" + encoded
		} else {
			parsed.RawQuery = encoded
		}
	}
	return parsed.String(), nil
}

type oauthInspectInput struct {
	RawQuery string `json:"raw_query"`
}

type oauthInspectResponse struct {
	ClientID        string   `json:"client_id"`
	ClientName      string   `json:"client_name"`
	ClientHost      string   `json:"client_host"`
	RedirectHost    string   `json:"redirect_host"`
	RequestedScopes []string `json:"requested_scopes"`
	DefaultScopes   []string `json:"default_scopes"`
	AvailableScopes []string `json:"available_scopes"`
	OfflineAccess   bool     `json:"offline_access"`
}

type oauthAuthorizeInput struct {
	RawQuery string   `json:"raw_query"`
	Decision string   `json:"decision"`
	Scopes   []string `json:"scopes,omitempty"`
}

type oauthAuthorizeResponse struct {
	RedirectTo string `json:"redirect_to"`
}

func (a *ClientAPI) oauthRoute(w http.ResponseWriter, r *http.Request, identity *SessionIdentity) (any, int, error) {
	if r.Method != http.MethodPost {
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", http.StatusMethodNotAllowed, false)
	}
	if lan, _ := r.Context().Value(lanOriginKey{}).(string); lan != "" {
		return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
	}
	issuer, ok, err := a.app.oauthIssuer(r)
	if err != nil {
		return nil, 0, err
	}
	if !ok {
		return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
	}
	switch r.URL.Path {
	case "/api/app/v1/oauth/inspect":
		var input oauthInspectInput
		if err := readClientJSON(w, r, 8192, []string{"raw_query"}, &input); err != nil {
			return nil, 0, err
		}
		parsed, err := a.validateAuthorizeRequest(r.Context(), issuer, input.RawQuery)
		if err != nil {
			return nil, 0, err
		}
		if err := a.app.localSessions.CheckActive(r.Context(), identity); err != nil {
			return nil, 0, err
		}
		if _, ok, err := a.app.oauthIssuer(r); err != nil {
			return nil, 0, err
		} else if !ok {
			return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
		}
		requested := parsed.RequestedScopes
		if requested == nil {
			requested = []string{}
		}
		defaults := parsed.DefaultScopes
		if defaults == nil {
			defaults = []string{}
		}
		return oauthInspectResponse{
			ClientID:        parsed.Client.ClientID,
			ClientName:      parsed.Client.ClientName,
			ClientHost:      parsed.Client.ClientHost,
			RedirectHost:    parsed.RedirectHost,
			RequestedScopes: requested,
			DefaultScopes:   defaults,
			AvailableScopes: slices.Clone(oauthMCPScopes),
			OfflineAccess:   parsed.OfflineAccess,
		}, http.StatusOK, nil

	case "/api/app/v1/oauth/authorize":
		var input oauthAuthorizeInput
		if err := readClientJSON(w, r, 8192, []string{"raw_query", "decision", "scopes"}, &input); err != nil {
			return nil, 0, err
		}
		if input.Decision != "allow" && input.Decision != "deny" {
			return nil, 0, failure("INVALID_ARGUMENT", "Decision must be allow or deny", 422, false)
		}
		parsed, err := a.validateAuthorizeRequest(r.Context(), issuer, input.RawQuery)
		if err != nil {
			return nil, 0, err
		}
		if err := a.app.localSessions.CheckActive(r.Context(), identity); err != nil {
			return nil, 0, err
		}
		if _, ok, err := a.app.oauthIssuer(r); err != nil {
			return nil, 0, err
		} else if !ok {
			return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
		}
		if input.Decision == "deny" {
			target, err := buildOAuthRedirect(parsed.RedirectURI, map[string]string{
				"error": "access_denied",
				"state": parsed.State,
				"iss":   issuer,
			})
			if err != nil {
				return nil, 0, err
			}
			return oauthAuthorizeResponse{RedirectTo: target}, http.StatusOK, nil
		}
		scopes, err := validateApprovedMCPScopes(input.Scopes)
		if err != nil {
			return nil, 0, err
		}
		code, err := a.app.Store.issueOAuthCode(r.Context(), a.app.oauth.now(), issuer, parsed, scopes, identity)
		if err != nil {
			return nil, 0, err
		}
		target, err := buildOAuthRedirect(parsed.RedirectURI, map[string]string{
			"code":  code,
			"state": parsed.State,
			"iss":   issuer,
		})
		if err != nil {
			return nil, 0, err
		}
		return oauthAuthorizeResponse{RedirectTo: target}, http.StatusOK, nil
	default:
		return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
	}
}

func validateApprovedMCPScopes(input []string) ([]string, error) {
	bad := failure("INVALID_ARGUMENT", "Select at least one valid MCP permission", 422, false)
	if len(input) == 0 || len(input) > len(oauthMCPScopes) {
		return nil, bad
	}
	scopes := slices.Clone(input)
	for _, s := range scopes {
		if !slices.Contains(oauthMCPScopes, s) {
			return nil, bad
		}
	}
	slices.Sort(scopes)
	scopes = slices.Compact(scopes)
	return scopes, nil
}

func randomOAuthSecret(prefix string) (string, error) {
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", err
	}
	return prefix + hex.EncodeToString(raw[:]), nil
}

func pkceS256(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func (s *Store) issueOAuthCode(ctx context.Context, now time.Time, issuer string, req parsedAuthorizeRequest, scopes []string, identity *SessionIdentity) (string, error) {
	rawCode, err := randomOAuthSecret("moerise_code_")
	if err != nil {
		return "", err
	}
	allowRefresh := 0
	if req.Client.AllowRefresh {
		allowRefresh = 1
	}
	offlineAccess := 0
	if req.OfflineAccess {
		offlineAccess = 1
	}
	expiresAt := now.Add(oauthCodeTTL).Unix()
	err = transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM oauth_codes WHERE expires_at<=?`, now.Unix()); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx, `INSERT INTO oauth_codes(
			code_hash,issuer,client_id,client_name,client_host,redirect_uri,code_challenge,
			resource,scopes_json,allow_refresh,offline_access,session_hash,binding_hash,password_epoch,expires_at)
			VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
			hashBytes([]byte(rawCode)), issuer, req.Client.ClientID, req.Client.ClientName, req.Client.ClientHost,
			req.RedirectURI, req.CodeChallenge, req.Resource, string(canonicalJSON(scopes)),
			allowRefresh, offlineAccess, identity.sessionHash, identity.binding, identity.revision, expiresAt)
		return err
	})
	return rawCode, err
}

func (a *API) oauthTokenRoute(w http.ResponseWriter, r *http.Request) (any, int, error) {
	setOAuthPublicCORS(w, "POST, OPTIONS", "Content-Type")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return nil, 0, nil
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", "POST, OPTIONS")
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", http.StatusMethodNotAllowed, false)
	}
	issuer, ok, err := a.oauthIssuer(r)
	if err != nil {
		return nil, 0, err
	}
	if !ok {
		return nil, 0, failure("NOT_FOUND", "Not Found", http.StatusNotFound, false)
	}
	if authHeader := r.Header.Get("Authorization"); authHeader != "" {
		scheme := "Basic"
		if parts := strings.Fields(authHeader); len(parts) > 0 && strings.EqualFold(parts[0], "Bearer") {
			scheme = "Bearer"
		}
		w.Header().Set("WWW-Authenticate", scheme+` realm="moerise"`)
		writeOAuthError(w, http.StatusUnauthorized, "invalid_client", "Client authentication via Authorization header is not supported")
		return nil, 0, nil
	}
	mediaType, _, mediaErr := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if mediaErr != nil || mediaType != "application/x-www-form-urlencoded" {
		writeOAuthError(w, http.StatusBadRequest, "invalid_request", "Expected application/x-www-form-urlencoded")
		return nil, 0, nil
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, oauthTokenMaxBodySize))
	if err != nil {
		writeOAuthError(w, http.StatusBadRequest, "invalid_request", "Failed to read request body")
		return nil, 0, nil
	}
	params, err := parseStrictOAuthParams(string(body))
	if err != nil {
		writeOAuthError(w, http.StatusBadRequest, "invalid_request", "Request parameters are malformed or duplicated")
		return nil, 0, nil
	}
	resource, resErr := resolveOAuthResource(params.resources, oauthResourceURI(issuer))
	if resErr != nil {
		var pErr *oauthProtocolError
		if errors.As(resErr, &pErr) {
			writeOAuthError(w, pErr.Status, pErr.Code, pErr.Description)
			return nil, 0, nil
		}
		writeOAuthError(w, http.StatusBadRequest, "invalid_target", "Invalid resource")
		return nil, 0, nil
	}

	var resp map[string]any
	switch params.values["grant_type"] {
	case "authorization_code":
		resp, err = a.Store.exchangeOAuthCode(r.Context(), a.oauth.now(), issuer, resource,
			params.values["code"], params.values["client_id"], params.values["redirect_uri"], params.values["code_verifier"])
	case "refresh_token":
		resp, err = a.Store.exchangeOAuthRefresh(r.Context(), a.oauth.now(), issuer, resource,
			params.values["refresh_token"], params.values["client_id"], params.values["scope"])
	case "":
		writeOAuthError(w, http.StatusBadRequest, "invalid_request", "grant_type is required")
		return nil, 0, nil
	default:
		writeOAuthError(w, http.StatusBadRequest, "unsupported_grant_type", "Unsupported grant_type")
		return nil, 0, nil
	}
	if err != nil {
		var pErr *oauthProtocolError
		if errors.As(err, &pErr) {
			writeOAuthError(w, pErr.Status, pErr.Code, pErr.Description)
			return nil, 0, nil
		}
		return nil, 0, err
	}
	return resp, http.StatusOK, nil
}

func formatOAuthTokenScope(scopes []string, includeOffline bool) string {
	out := slices.Clone(scopes)
	if includeOffline {
		out = append(out, oauthOfflineScope)
	}
	return strings.Join(out, " ")
}

func (s *Store) revokeOAuthGrantInTx(ctx context.Context, tx *sql.Tx, grantID, stamp string) (bool, error) {
	result, err := tx.ExecContext(ctx, `UPDATE oauth_grants SET revoked_at=coalesce(revoked_at,?) WHERE id=? AND revoked_at IS NULL`, stamp, grantID)
	if err != nil {
		return false, err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return false, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM oauth_tokens WHERE grant_id=?`, grantID); err != nil {
		return false, err
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM oauth_refresh_tokens WHERE grant_id=? AND rotated_at IS NULL`, grantID); err != nil {
		return false, err
	}
	return count > 0, nil
}

func (s *Store) pruneExpiredOAuthInTx(ctx context.Context, tx *sql.Tx, nowUnix int64) error {
	for _, stmt := range []string{
		`DELETE FROM oauth_codes WHERE expires_at<=?`,
		`DELETE FROM oauth_tokens WHERE expires_at<=?`,
		`DELETE FROM oauth_refresh_tokens WHERE expires_at<=?`,
	} {
		if _, err := tx.ExecContext(ctx, stmt, nowUnix); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) exchangeOAuthCode(ctx context.Context, now time.Time, issuer, resource, rawCode, clientID, redirectURI, verifier string) (map[string]any, error) {
	if rawCode == "" || clientID == "" || verifier == "" {
		return nil, &oauthProtocolError{http.StatusBadRequest, "invalid_request", "code, client_id, and code_verifier are required"}
	}
	if !oauthVerifierRegex.MatchString(verifier) {
		return nil, &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Invalid code_verifier"}
	}
	codeHash := hashBytes([]byte(rawCode))
	nowUnix := now.Unix()
	stamp := now.Format(nativeTimeLayout)

	var (
		response map[string]any
		protoErr *oauthProtocolError
	)

	// Acquire noteMu before state transaction to keep lock order identical across all grant revocation paths.
	s.noteMu.Lock()
	defer s.noteMu.Unlock()

	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if err := s.pruneExpiredOAuthInTx(ctx, tx, nowUnix); err != nil {
			return err
		}
		var (
			storedIssuer, storedClientID, clientName, clientHost string
			storedRedirect, challenge, storedResource            string
			scopesRaw, sessionHash, bindingHash                  string
			allowRefresh, offlineAccess                          int
			passwordEpoch, expiresAt                             int64
			usedAt, usedGrantID                                  sql.NullString
		)
		err := tx.QueryRowContext(ctx, `SELECT issuer,client_id,client_name,client_host,redirect_uri,
			code_challenge,resource,scopes_json,allow_refresh,offline_access,session_hash,binding_hash,
			password_epoch,expires_at,used_at,used_grant_id
			FROM oauth_codes WHERE code_hash=?`, codeHash).Scan(
			&storedIssuer, &storedClientID, &clientName, &clientHost, &storedRedirect,
			&challenge, &storedResource, &scopesRaw, &allowRefresh, &offlineAccess, &sessionHash, &bindingHash,
			&passwordEpoch, &expiresAt, &usedAt, &usedGrantID)
		if errors.Is(err, sql.ErrNoRows) {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Authorization code is invalid or expired"}
			return nil
		}
		if err != nil {
			return err
		}
		if usedAt.Valid {
			// Authorization code replay detected: revoke the previously issued grant and commit!
			if usedGrantID.Valid && usedGrantID.String != "" {
				if _, err := s.revokeOAuthGrantInTx(ctx, tx, usedGrantID.String, stamp); err != nil {
					return err
				}
			}
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Authorization code has already been used"}
			return nil
		}
		if expiresAt <= nowUnix || storedIssuer != issuer || storedClientID != clientID || storedResource != resource {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Authorization code is invalid or expired"}
			return nil
		}
		if redirectURI != "" && storedRedirect != redirectURI {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "redirect_uri mismatch"}
			return nil
		}
		if subtle.ConstantTimeCompare([]byte(pkceS256(verifier)), []byte(challenge)) != 1 {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "PKCE verification failed"}
			return nil
		}
		// Verify issuing session is still active and password_epoch has not changed.
		var sessionActive bool
		err = tx.QueryRowContext(ctx, `SELECT EXISTS(
			SELECT 1 FROM local_sessions ls
			JOIN local_accounts la ON la.instance_id=ls.instance_id AND la.author_id=ls.author_id
			WHERE ls.session_hash=? AND ls.instance_id=? AND ls.binding_hash=?
			  AND ls.expires_at>? AND ls.password_epoch=? AND la.password_epoch=? AND la.password_configured=1)`,
			sessionHash, s.Settings.Memos.InstanceID, bindingHash, nowUnix, passwordEpoch, passwordEpoch).Scan(&sessionActive)
		if err != nil {
			return err
		}
		if !sessionActive {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Authorization session is no longer active"}
			return nil
		}

		var scopes []string
		if err := json.Unmarshal([]byte(scopesRaw), &scopes); err != nil || len(scopes) == 0 {
			return errors.New("stored oauth code scopes corrupted")
		}
		grantID := newID()
		res, err := tx.ExecContext(ctx, `UPDATE oauth_codes SET used_at=?, used_grant_id=? WHERE code_hash=? AND used_at IS NULL`,
			stamp, grantID, codeHash)
		if err != nil {
			return err
		}
		rows, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if rows != 1 {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Authorization code has already been used"}
			return nil
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO oauth_grants(
			id,issuer,client_id,client_name,client_host,resource,scopes_json,allow_refresh,offline_access,created_at)
			VALUES(?,?,?,?,?,?,?,?,?,?)`,
			grantID, issuer, storedClientID, clientName, clientHost, resource, string(canonicalJSON(scopes)),
			allowRefresh, offlineAccess, stamp); err != nil {
			return err
		}
		accessRaw, err := randomOAuthSecret("moerise_oat_")
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO oauth_tokens(token_hash,grant_id,scopes_json,expires_at,created_at)
			VALUES(?,?,?,?,?)`,
			hashBytes([]byte(accessRaw)), grantID, string(canonicalJSON(scopes)), now.Add(oauthAccessTokenTTL).Unix(), stamp); err != nil {
			return err
		}
		result := map[string]any{
			"access_token": accessRaw,
			"token_type":   "Bearer",
			"expires_in":   int(oauthAccessTokenTTL.Seconds()),
			"scope":        formatOAuthTokenScope(scopes, offlineAccess == 1 && allowRefresh == 1),
		}
		if allowRefresh == 1 {
			refreshRaw, err := randomOAuthSecret("moerise_ort_")
			if err != nil {
				return err
			}
			if _, err := tx.ExecContext(ctx, `INSERT INTO oauth_refresh_tokens(token_hash,grant_id,expires_at,created_at)
				VALUES(?,?,?,?)`,
				hashBytes([]byte(refreshRaw)), grantID, now.Add(oauthRefreshTokenTTL).Unix(), stamp); err != nil {
				return err
			}
			result["refresh_token"] = refreshRaw
		}
		response = result
		return nil
	})
	if err != nil {
		return nil, err
	}
	if protoErr != nil {
		return nil, protoErr
	}
	return response, nil
}

func (s *Store) exchangeOAuthRefresh(ctx context.Context, now time.Time, issuer, resource, rawRefresh, clientID, requestedScope string) (map[string]any, error) {
	if rawRefresh == "" || clientID == "" {
		return nil, &oauthProtocolError{http.StatusBadRequest, "invalid_request", "refresh_token and client_id are required"}
	}
	refreshHash := hashBytes([]byte(rawRefresh))
	nowUnix := now.Unix()
	stamp := now.Format(nativeTimeLayout)

	var (
		response map[string]any
		protoErr *oauthProtocolError
	)

	s.noteMu.Lock()
	defer s.noteMu.Unlock()

	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if err := s.pruneExpiredOAuthInTx(ctx, tx, nowUnix); err != nil {
			return err
		}
		var (
			grantID, storedIssuer, storedClientID, storedResource, grantScopesRaw string
			allowRefresh, offlineAccess                                           int
			expiresAt                                                             int64
			rotatedAt                                                             sql.NullInt64
			revokedAt                                                             sql.NullString
		)
		err := tx.QueryRowContext(ctx, `SELECT r.grant_id,g.issuer,g.client_id,g.resource,g.scopes_json,
			g.allow_refresh,g.offline_access,r.expires_at,r.rotated_at,g.revoked_at
			FROM oauth_refresh_tokens r JOIN oauth_grants g ON g.id=r.grant_id
			WHERE r.token_hash=?`, refreshHash).Scan(
			&grantID, &storedIssuer, &storedClientID, &storedResource, &grantScopesRaw,
			&allowRefresh, &offlineAccess, &expiresAt, &rotatedAt, &revokedAt)
		if errors.Is(err, sql.ErrNoRows) {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Refresh token is invalid or expired"}
			return nil
		}
		if err != nil {
			return err
		}
		if storedIssuer != issuer || storedClientID != clientID || storedResource != resource {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Refresh token does not match client or resource"}
			return nil
		}
		if revokedAt.Valid || expiresAt <= nowUnix || allowRefresh != 1 {
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Refresh token is invalid or expired"}
			return nil
		}
		if rotatedAt.Valid {
			// Strict one-time refresh token rotation: replay revokes the entire grant and commits!
			if _, err := s.revokeOAuthGrantInTx(ctx, tx, grantID, stamp); err != nil {
				return err
			}
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Refresh token replay detected; authorization revoked"}
			return nil
		}
		var grantScopes []string
		if err := json.Unmarshal([]byte(grantScopesRaw), &grantScopes); err != nil || len(grantScopes) == 0 {
			return errors.New("stored oauth grant scopes corrupted")
		}
		tokenScopes := slices.Clone(grantScopes)
		includeOffline := offlineAccess == 1
		if strings.TrimSpace(requestedScope) != "" {
			reqBusiness, reqOffline, unknown := parseOAuthScopeString(requestedScope)
			if len(unknown) > 0 || len(reqBusiness) == 0 || (reqOffline && offlineAccess == 0) {
				protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_scope", "Requested scope exceeds original authorization"}
				return nil
			}
			for _, sc := range reqBusiness {
				if !slices.Contains(grantScopes, sc) {
					protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_scope", "Requested scope exceeds original authorization"}
					return nil
				}
			}
			slices.Sort(reqBusiness)
			tokenScopes = slices.Compact(reqBusiness)
			includeOffline = reqOffline
		}

		res, err := tx.ExecContext(ctx, `UPDATE oauth_refresh_tokens SET rotated_at=? WHERE token_hash=? AND rotated_at IS NULL`,
			nowUnix, refreshHash)
		if err != nil {
			return err
		}
		rows, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if rows != 1 {
			if _, err := s.revokeOAuthGrantInTx(ctx, tx, grantID, stamp); err != nil {
				return err
			}
			protoErr = &oauthProtocolError{http.StatusBadRequest, "invalid_grant", "Refresh token replay detected; authorization revoked"}
			return nil
		}
		accessRaw, err := randomOAuthSecret("moerise_oat_")
		if err != nil {
			return err
		}
		refreshRaw, err := randomOAuthSecret("moerise_ort_")
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO oauth_tokens(token_hash,grant_id,scopes_json,expires_at,created_at)
			VALUES(?,?,?,?,?)`,
			hashBytes([]byte(accessRaw)), grantID, string(canonicalJSON(tokenScopes)), now.Add(oauthAccessTokenTTL).Unix(), stamp); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO oauth_refresh_tokens(token_hash,grant_id,expires_at,created_at)
			VALUES(?,?,?,?)`,
			hashBytes([]byte(refreshRaw)), grantID, now.Add(oauthRefreshTokenTTL).Unix(), stamp); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `UPDATE oauth_grants SET last_used_at=max(coalesce(last_used_at,''),?) WHERE id=?`,
			stamp, grantID); err != nil {
			return err
		}
		response = map[string]any{
			"access_token":  accessRaw,
			"token_type":    "Bearer",
			"expires_in":    int(oauthAccessTokenTTL.Seconds()),
			"refresh_token": refreshRaw,
			"scope":         formatOAuthTokenScope(tokenScopes, includeOffline),
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	if protoErr != nil {
		return nil, protoErr
	}
	return response, nil
}

func (s *Store) authenticateOAuth(ctx context.Context, tokenHash, issuer string, now time.Time) (machineAccess, error) {
	access := machineAccess{Dynamic: true, OAuth: true}
	var scopesRaw []byte
	resource := oauthResourceURI(issuer)
	err := s.state.QueryRowContext(ctx, `SELECT g.id,g.client_name,t.scopes_json
		FROM oauth_tokens t JOIN oauth_grants g ON g.id=t.grant_id
		WHERE t.token_hash=? AND t.expires_at>? AND g.revoked_at IS NULL AND g.issuer=? AND g.resource=?`,
		tokenHash, now.Unix(), issuer, resource).Scan(&access.ID, &access.Name, &scopesRaw)
	if errors.Is(err, sql.ErrNoRows) {
		return machineAccess{}, invalidBearer()
	}
	if err != nil {
		return machineAccess{}, err
	}
	if err := json.Unmarshal(scopesRaw, &access.Scopes); err != nil {
		return machineAccess{}, err
	}
	_, _ = s.state.ExecContext(ctx, `UPDATE oauth_grants SET last_used_at=max(coalesce(last_used_at,''),?) WHERE id=?`,
		now.Format(nativeTimeLayout), access.ID)
	return access, nil
}
