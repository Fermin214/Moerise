package moerise

import (
	"bytes"
	"context"
	"crypto/hmac"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

type loginWindow struct {
	start time.Time
	count int
	next  time.Time
}

type ClientAPI struct {
	app                   *App
	telemetryClient       *http.Client
	channelCheckTransport http.RoundTripper
	mu                    sync.Mutex
	limits                map[string]loginWindow
}

func NewClientAPI(app *App) *ClientAPI {
	return &ClientAPI{app: app, limits: map[string]loginWindow{}, telemetryClient: telemetryTransport()}
}

func NewHandler(app *App) (http.Handler, error) {
	machine, err := NewAPI(app)
	if err != nil {
		return nil, err
	}
	client := NewClientAPI(app)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/app/v1" || strings.HasPrefix(r.URL.Path, "/api/app/v1/") {
			client.ServeHTTP(w, r)
			return
		}
		machine.ServeHTTP(w, r)
	}), nil
}

func writeClientError(w http.ResponseWriter, err error, id string) {
	var service *ServiceError
	if !errors.As(err, &service) {
		service = &ServiceError{"INTERNAL", "Internal service error", 500, true}
	}
	detail := map[string]any{
		"code": service.Code, "message": service.Message, "retryable": service.Retryable, "request_id": id,
	}
	var expired *attachmentUploadExpired
	if errors.As(err, &expired) {
		detail["positions"] = expired.Positions
	}
	writeJSON(w, service.Status, map[string]any{"error": detail})
}

func (a *ClientAPI) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	check, mapRead, liveRead := isCandidateCheck(r), isMapRead(r), isLiveListRead(r)
	if check || mapRead || liveRead {
		// 认证、运行资源等待及业务调用共享代理超时以内的预算。
		timeout := modelCheckTimeout
		if mapRead {
			timeout = mapRequestTimeout
		} else if liveRead {
			timeout = liveListRequestTimeout
		}
		ctx, cancel := context.WithTimeout(r.Context(), timeout)
		defer cancel()
		r = r.WithContext(ctx)
	}
	id := newID()
	w.Header().Set("X-Request-ID", id)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	defer func() {
		if recovered := recover(); recovered != nil {
			if recovered == http.ErrAbortHandler {
				panic(recovered)
			}
			writeClientError(w, errors.New("client handler panic"), id)
		}
	}()
	unlock := func() {}
	if mapRead || liveRead {
		if err := a.lockTimedRequest(r.Context()); err != nil {
			if mapRead {
				err = mapRequestError(r.Context(), err)
			} else {
				err = liveListRequestError(r.Context(), err)
			}
			writeClientError(w, err, id)
			return
		}
		defer a.app.runtimeMu.RUnlock()
		r = r.WithContext(a.app.Store.runtimeReadContext(r.Context()))
	} else if !check && (r.URL.Path != "/api/app/v1/settings" || r.Method != http.MethodPatch) {
		a.app.runtimeMu.RLock()
		if isDesktopLANPath(r.URL.Path) {
			unlock = sync.OnceFunc(a.app.runtimeMu.RUnlock)
			defer unlock()
		} else {
			defer a.app.runtimeMu.RUnlock()
		}
		r = r.WithContext(a.app.Store.runtimeReadContext(r.Context()))
	}
	result, status, err := a.route(w, r, unlock)
	if check {
		err = candidateCheckError(r, err)
	}
	if mapRead {
		err = mapRequestError(r.Context(), err)
	}
	if liveRead {
		err = liveListRequestError(r.Context(), err)
	}
	if err != nil {
		writeClientError(w, err, id)
	} else if status == -1 {
		return
	} else if status == http.StatusNoContent {
		w.WriteHeader(status)
	} else if snapshot, ok := result.(boughJSON); ok {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write(snapshot)
	} else {
		writeJSON(w, status, result)
	}
}

func (a *ClientAPI) cookieName() string {
	return sessionCookieName(a.app.startup.Web.PublicOrigin)
}

func sessionCookieName(origin string) string {
	if strings.HasPrefix(origin, "https://") {
		return "__Host-moerise_session"
	}
	return "moerise_local_session"
}

func setLocalSessionCookie(w http.ResponseWriter, origin, rawID string, expires time.Time) {
	cookie := &http.Cookie{Name: sessionCookieName(origin), Value: rawID, Path: "/", HttpOnly: true,
		Secure: strings.HasPrefix(origin, "https://"), SameSite: http.SameSiteLaxMode,
		Expires: expires}
	if rawID == "" {
		cookie.MaxAge = -1
		cookie.Expires = time.Unix(1, 0)
	} else {
		cookie.MaxAge = max(1, int(time.Until(expires).Seconds()))
	}
	http.SetCookie(w, cookie)
}

func (a *ClientAPI) lockTimedRequest(ctx context.Context) error {
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		if a.app.runtimeMu.TryRLock() {
			return nil
		}
		if err := runtimePause(ctx, 10*time.Millisecond); err != nil {
			return err
		}
	}
}

func rawLocalSession(r *http.Request, origin string) (string, error) {
	cookies := r.CookiesNamed(sessionCookieName(origin))
	if len(cookies) != 1 {
		return "", sessionUnauthorized()
	}
	return cookies[0].Value, nil
}

func checkRequestOrigin(r *http.Request, origin string) error {
	if len(r.Header.Values("Origin")) != 1 || r.Header.Get("Origin") != origin {
		return originRejected()
	}
	return nil
}

func checkCSRF(r *http.Request, identity *SessionIdentity) error {
	value := r.Header.Get("X-CSRF-Token")
	if len(r.Header.Values("X-CSRF-Token")) != 1 || value == "" ||
		!hmac.Equal([]byte(value), []byte(identity.CSRFToken)) {
		return failure("CSRF_REJECTED", "Invalid CSRF token", 403, false)
	}
	return nil
}

func readClientJSON(w http.ResponseWriter, r *http.Request, size int64, fields []string, target any) error {
	bad := failure("INVALID_ARGUMENT", "Invalid request parameters", 422, false)
	contentType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || contentType != "application/json" {
		return failure("UNSUPPORTED_MEDIA_TYPE", "Expected application/json", 415, false)
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, size))
	var limit *http.MaxBytesError
	if size == maxNoteWriteJSON && errors.As(err, &limit) {
		return failure("NOTE_REQUEST_TOO_LARGE", "Note request exceeds 16 MiB", 413, false)
	}
	if err != nil || !utf8.Valid(data) {
		return bad
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	token, err := decoder.Token()
	if err != nil || token != json.Delim('{') {
		return bad
	}
	seen := map[string]bool{}
	for decoder.More() {
		token, err := decoder.Token()
		key, ok := token.(string)
		if err != nil || !ok || seen[key] || !slices.Contains(fields, key) {
			return bad
		}
		seen[key] = true
		var value json.RawMessage
		if decoder.Decode(&value) != nil || bytes.Equal(bytes.TrimSpace(value), []byte("null")) {
			return bad
		}
	}
	if strictJSON(bytes.NewReader(data), target) != nil {
		return bad
	}
	return nil
}

func loginPeer(r *http.Request) string {
	address, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		address = r.RemoteAddr
	}
	return address
}

func (a *ClientAPI) allowLogin(r *http.Request, username string) bool {
	return a.allowAttempts("ip:"+loginPeer(r), "account:"+hashBytes([]byte(strings.ToLower(strings.TrimSpace(username)))))
}

func (a *ClientAPI) allowAttempts(keys ...string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := time.Now()
	if len(a.limits) > 2048 {
		for key, entry := range a.limits {
			if now.Sub(entry.start) >= time.Minute {
				delete(a.limits, key)
			}
		}
		if len(a.limits) > 2048 {
			return false
		}
	}
	for _, key := range keys {
		entry := a.limits[key]
		if now.Sub(entry.start) < time.Minute && (entry.count >= 10 || now.Before(entry.next)) {
			return false
		}
	}
	for _, key := range keys {
		entry := a.limits[key]
		if now.Sub(entry.start) >= time.Minute {
			entry = loginWindow{start: now}
		}
		entry.count++
		if entry.count >= 3 {
			entry.next = now.Add(time.Duration(1<<min(entry.count-3, 5)) * time.Second)
		}
		a.limits[key] = entry
	}
	return true
}

func clientQueryError(r *http.Request) error {
	if r.URL.RawQuery == "" {
		return nil
	}
	switch r.URL.Path {
	case "/api/app/v1/notes", "/api/app/v1/sync/notes", "/api/app/v1/tags", "/api/app/v1/calendar", "/api/app/v1/admin/notifications":
		if r.Method == http.MethodGet {
			return nil
		}
	case "/api/app/v1/attachments", "/api/app/v1/capabilities", "/api/app/v1/session", "/api/app/v1/account", "/api/app/v1/account/password", "/api/app/v1/settings", "/api/app/v1/telemetry",
		"/api/app/v1/models", "/api/app/v1/models/embedding/check", "/api/app/v1/channels/check", "/api/app/v1/map", "/api/app/v1/map/rebuild",
		"/api/app/v1/search", "/api/app/v1/reviews/daily", "/api/app/v1/walks/start", "/api/app/v1/walks/next",
		"/api/app/v1/oauth/inspect", "/api/app/v1/oauth/authorize":
	default:
		if !strings.HasPrefix(r.URL.Path, "/api/app/v1/notes/") &&
			!strings.HasPrefix(r.URL.Path, "/api/app/v1/admin/notifications/") {
			return nil
		}
	}
	return failure("INVALID_ARGUMENT", "Unexpected query parameters", 422, false)
}

func (a *ClientAPI) desktopLocalRequest(r *http.Request, origin string) bool {
	if !a.app.desktopLocal || !strings.HasPrefix(origin, "http://127.0.0.1:") || origin != "http://"+r.Host ||
		r.TLS != nil || !loopbackPeer(r.RemoteAddr) || hasProxyHeaders(r.Header) {
		return false
	}
	return len(r.Header.Values("Origin")) == 0 || checkRequestOrigin(r, origin) == nil
}

func (a *ClientAPI) sessionResponse(identity *SessionIdentity, desktopLocal bool) *SessionIdentity {
	identity.Timezone = a.app.Store.Settings.Timezone
	identity.StargazingEnabled = a.app.Store.Settings.Stargazing.Enabled
	if desktopLocal {
		identity.DesktopLocal = true
		identity.PasswordConfigured = &identity.passwordConfigured
	}
	return identity
}

func (a *ClientAPI) route(w http.ResponseWriter, r *http.Request, unlock func()) (any, int, error) {
	notFound := failure("NOT_FOUND", "Not Found", 404, false)
	local := a.app.localSessions
	if !a.app.startup.Web.Enabled || local == nil {
		return nil, 0, notFound
	}
	lan, _ := r.Context().Value(lanOriginKey{}).(string)
	origin := lan
	if origin == "" {
		var err error
		origin, err = a.app.startup.Web.requestOrigin(r)
		if err != nil {
			return nil, 0, err
		}
	}
	r = r.WithContext(context.WithValue(r.Context(), sessionOriginKey{}, origin))
	if len(r.Header.Values("Authorization")) != 0 {
		return nil, 0, failure("FORBIDDEN", "Client requests require a browser session", 403, false)
	}
	if err := clientQueryError(r); err != nil {
		return nil, 0, err
	}
	path, method := r.URL.Path, r.Method
	desktopLocal := a.desktopLocalRequest(r, origin)
	if path == lanExchangePath {
		if lan == "" || a.app.desktopLAN == nil {
			return nil, 0, notFound
		}
		return a.exchangePairing(w, r, origin)
	}
	if isDesktopLANPath(path) && (!desktopLocal || a.app.desktopLAN == nil) {
		return nil, 0, notFound
	}
	if path == "/api/app/v1/setup" {
		exists, err := a.app.Store.hasLocalAccount(r.Context())
		if err != nil {
			return nil, 0, err
		}
		if exists {
			return nil, 0, notFound
		}
		if method != http.MethodPost {
			return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
		}
		if err := checkRequestOrigin(r, origin); err != nil {
			return nil, 0, err
		}
		var body accountSetup
		if err := readClientJSON(w, r, 8192, []string{"username", "display_name", "password", "setup_token"}, &body); err != nil {
			return nil, 0, err
		}
		return nil, 204, local.claim(r.Context(), body)
	}
	if method != http.MethodGet && method != http.MethodHead {
		if err := checkRequestOrigin(r, origin); err != nil {
			return nil, 0, err
		}
	}
	if path == "/api/app/v1/capabilities" {
		if method != http.MethodGet {
			return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
		}
		result := map[string]any{"login_methods": []string{"password"}, "notes": "ready",
			"version": Version, "telemetry": map[string]any{"schema": 1, "allowed": telemetryEnabled(a.app.Store.Settings)},
			"sync": map[string]bool{"notes": true}}
		exists, err := a.app.Store.hasLocalAccount(r.Context())
		if err != nil {
			return nil, 0, err
		}
		mode, err := a.app.Store.instanceMode(r.Context())
		if err != nil {
			return nil, 0, err
		}
		result["setup_required"] = !exists
		result["notes"] = mode
		result["sync"] = map[string]bool{"notes": mode == "ready"}
		return result, 200, nil
	}
	if err := a.app.Store.requireReady(r.Context()); err != nil {
		return nil, 0, err
	}
	if path == "/api/app/v1/session" && method == http.MethodPost {
		var body ClientLogin
		if err := readClientJSON(w, r, 8192, []string{"username", "password"}, &body); err != nil {
			return nil, 0, err
		}
		if body.Username == "" || len(body.Username) > 256 || body.Password == "" || len(body.Password) > 4096 {
			return nil, 0, failure("INVALID_ARGUMENT", "Username and password are required", 422, false)
		}
		if !a.allowLogin(r, body.Username) {
			w.Header().Set("Retry-After", "60")
			return nil, 0, failure("RATE_LIMITED", "Too many login attempts", 429, true)
		}
		rawID, identity, err := local.Login(r.Context(), body.Username, body.Password)
		if err != nil {
			return nil, 0, err
		}
		setLocalSessionCookie(w, origin, rawID, identity.ExpiresAt)
		return a.sessionResponse(identity, desktopLocal), 200, nil
	}
	rawID, cookieErr := rawLocalSession(r, origin)
	if path == "/api/app/v1/session" && method == http.MethodDelete {
		if cookieErr != nil {
			setLocalSessionCookie(w, origin, "", time.Time{})
			return nil, 204, nil
		}
		identity, err := local.LocalIdentity(r.Context(), rawID)
		if err != nil && errorCode(err) != "SESSION_UNAUTHORIZED" {
			return nil, 0, err
		}
		if identity != nil {
			if err := checkCSRF(r, identity); err != nil {
				return nil, 0, err
			}
			if err := local.Logout(r.Context(), rawID); err != nil {
				return nil, 0, err
			}
		}
		setLocalSessionCookie(w, origin, "", time.Time{})
		return nil, 204, nil
	}
	if cookieErr != nil {
		return nil, 0, cookieErr
	}
	identity, err := local.Authenticate(r.Context(), rawID)
	if err != nil {
		return nil, 0, err
	}
	if method != http.MethodGet && method != http.MethodHead {
		if err := checkCSRF(r, identity); err != nil {
			return nil, 0, err
		}
	}
	previousExpiry := identity.ExpiresAt
	ctx, release, err := local.BindRequest(r.Context(), identity)
	if err != nil {
		return nil, 0, err
	}
	defer release()
	r = r.WithContext(ctx)
	if identity.ExpiresAt.After(previousExpiry) || (identity.clientKind == lanPairedClient && path == "/api/app/v1/session" && method == http.MethodGet) {
		setLocalSessionCookie(w, origin, rawID, identity.ExpiresAt)
	}
	if method != http.MethodGet && method != http.MethodHead {
		if err := local.CheckActive(r.Context(), identity); err != nil {
			return nil, 0, err
		}
	}
	if isDesktopLANPath(path) {
		unlock()
		return a.desktopLANRoute(w, r)
	}
	if strings.HasPrefix(path, "/api/app/v1/ai/") {
		if strings.HasPrefix(path, "/api/app/v1/ai/tokens/") || path == "/api/app/v1/ai/tokens" {
			return a.apiTokensRoute(w, r)
		}
		return a.noteRevisionsRoute(w, r)
	}
	if strings.HasPrefix(path, "/api/app/v1/oauth/") {
		return a.oauthRoute(w, r, identity)
	}
	switch path {
	case "/api/app/v1/attachments":
		if method == http.MethodPost {
			return a.uploadAttachment(w, r)
		}
	case "/api/app/v1/export":
		if local == nil || method != http.MethodGet {
			return nil, 0, notFound
		}
		streamDeadlines(w)
		w.Header().Set("Content-Type", "application/zip")
		w.Header().Set("Content-Disposition", `attachment; filename="moerise-notes.zip"`)
		if err := a.app.Store.exportZip(r.Context(), sessionWriter{w, r.Context()}); err != nil {
			panic(http.ErrAbortHandler)
		}
		return nil, -1, nil
	case "/api/app/v1/import/preview", "/api/app/v1/import/commit", "/api/app/v1/import/cancel":
		if local == nil || method != http.MethodPost {
			return nil, 0, notFound
		}
		if path == "/api/app/v1/import/preview" {
			return a.previewImport(w, r, identity)
		}
		return a.finishImport(w, r, identity)
	case "/api/app/v1/account":
		if method != http.MethodPatch {
			return nil, 0, notFound
		}
		var body updateAccountRequest
		if err := readClientJSON(w, r, 4096, []string{"username", "display_name"}, &body); err != nil {
			return nil, 0, err
		}
		if err := local.updateAccount(r.Context(), identity, body); err != nil {
			return nil, 0, err
		}
		return a.sessionResponse(identity, desktopLocal), 200, nil
	case "/api/app/v1/account/password":
		if local == nil || method != http.MethodPost {
			return nil, 0, notFound
		}
		var body changePasswordRequest
		if err := readClientJSON(w, r, 16384, []string{"current_password", "new_password"}, &body); err != nil {
			return nil, 0, err
		}
		if !a.allowLogin(r, identity.Username) {
			w.Header().Set("Retry-After", "60")
			return nil, 0, failure("RATE_LIMITED", "Too many authentication attempts", 429, true)
		}
		raw, renewed, err := local.changePassword(r.Context(), identity, body.Current, body.Next, desktopLocal)
		if err != nil {
			return nil, 0, err
		}
		if desktopLocal {
			setLocalSessionCookie(w, origin, raw, renewed.ExpiresAt)
			return a.sessionResponse(renewed, true), 200, nil
		}
		setLocalSessionCookie(w, origin, "", time.Time{})
		return nil, 204, nil
	case "/api/app/v1/telemetry":
		return a.forwardTelemetry(r)
	case "/api/app/v1/session":
		if method == http.MethodGet {
			return a.sessionResponse(identity, desktopLocal), 200, nil
		}
	case "/api/app/v1/settings":
		return a.settingsRoute(w, r)
	case "/api/app/v1/models", "/api/app/v1/models/embedding/check":
		return a.modelsRoute(w, r)
	case "/api/app/v1/channels/check":
		return a.channelsCheckRoute(w, r)
	case "/api/app/v1/map", "/api/app/v1/map/rebuild":
		return a.mapRoute(r)
	case "/api/app/v1/search":
		return a.searchRoute(w, r)
	case "/api/app/v1/reviews/daily", "/api/app/v1/walks/start", "/api/app/v1/walks/next":
		return a.discoveryRoute(w, r)
	case "/api/app/v1/sync/notes":
		return a.syncNotesRoute(w, r)
	case "/api/app/v1/notes":
		if method == http.MethodGet {
			query, err := url.ParseQuery(r.URL.RawQuery)
			if err != nil {
				return nil, 0, failure("INVALID_ARGUMENT", "Invalid list parameters", 422, false)
			}
			args, err := parseNoteList(query, true)
			if err != nil {
				return nil, 0, err
			}
			result, err := a.app.Notes.ListLocal(r.Context(), args)
			for i := range result.Notes {
				result.Notes[i] = clientNote(result.Notes[i])
			}
			return result, 200, err
		}
		if method == http.MethodPost {
			var body ClientCreateNote
			if err := readClientJSON(w, r, maxNoteWriteJSON, []string{"content", "attachments", "uploaded_attachments"}, &body); err != nil {
				return nil, 0, err
			}
			if err := local.CheckActive(r.Context(), identity); err != nil {
				return nil, 0, err
			}
			note, status, err := a.app.Records.Create(r.Context(), r.Header.Get("Idempotency-Key"),
				CreateNote(body))
			return clientNote(note), status, err
		}
	case "/api/app/v1/tags", "/api/app/v1/calendar":
		if method != http.MethodGet {
			break
		}
		query, err := url.ParseQuery(r.URL.RawQuery)
		if err != nil {
			return nil, 0, failure("INVALID_ARGUMENT", "Invalid aggregation parameters", 422, false)
		}
		for key, values := range query {
			if len(values) != 1 || (key != "state" && !(path == "/api/app/v1/calendar" && key == "month")) {
				return nil, 0, failure("INVALID_ARGUMENT", "Invalid aggregation parameters", 422, false)
			}
		}
		if path == "/api/app/v1/tags" {
			tags, err := a.app.Notes.TagsLocal(r.Context(), query.Get("state"))
			return map[string]any{"tags": tags}, 200, err
		}
		days, err := a.app.Notes.CalendarLocal(r.Context(), query.Get("state"), query.Get("month"))
		return map[string]any{"month": query.Get("month"), "days": days}, 200, err
	default:
		if local != nil && (path == "/api/app/v1/trash" || strings.HasPrefix(path, "/api/app/v1/trash/")) {
			return a.trashRoute(r)
		}
		if strings.HasPrefix(path, "/api/app/v1/notes/") {
			return a.noteRoute(w, r)
		}
		if path == "/api/app/v1/admin/notifications" || strings.HasPrefix(path, "/api/app/v1/admin/notifications/") {
			return a.notifications(w, r, identity)
		}
		return nil, 0, notFound
	}
	return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
}

func (a *ClientAPI) notifications(w http.ResponseWriter, r *http.Request, identity *SessionIdentity) (any, int, error) {
	tail := strings.TrimPrefix(r.URL.Path, "/api/app/v1/admin/notifications")
	if tail == "" && r.Method == http.MethodGet {
		query, err := url.ParseQuery(r.URL.RawQuery)
		if err != nil {
			return nil, 0, failure("INVALID_ARGUMENT", "Invalid notification parameters", 422, false)
		}
		for key, values := range query {
			if (key != "kind" && key != "status") || len(values) != 1 {
				return nil, 0, failure("INVALID_ARGUMENT", "Invalid notification parameters", 422, false)
			}
		}
		items, err := a.app.Notifications.List(query.Get("status"), query.Get("kind"))
		return map[string]any{"notifications": items}, 200, err
	}
	parts := strings.Split(strings.TrimPrefix(tail, "/"), "/")
	if len(parts) == 1 && parts[0] != "" && r.Method == http.MethodGet {
		result, err := a.app.Notifications.Detail(parts[0])
		return result, 200, err
	}
	if len(parts) == 2 && parts[1] == "retry" && r.Method == http.MethodPost {
		var body struct{}
		if err := readClientJSON(w, r, 65536, nil, &body); err != nil {
			return nil, 0, err
		}
		if err := a.app.localSessions.CheckActive(r.Context(), identity); err != nil {
			return nil, 0, err
		}
		result, err := a.app.Notifications.Retry(r.Context(), parts[0])
		return result, 200, err
	}
	return nil, 0, failure("NOT_FOUND", "Not Found", 404, false)
}
