package moerise

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"golang.org/x/crypto/argon2"
)

const passwordPrefix = "$argon2id$v=19$m=65536,t=3,p=4$"
const localSessionLifetime = 30 * 24 * time.Hour

type localSessions struct {
	store      *Store
	instance   string
	author     string
	bindings   map[string]string
	origin     string
	setupToken string
	securityMu sync.Mutex
	active     map[string]map[*sessionRequest]struct{}
	lanOrigin  string
	pairing    lanPairingToken
}

type accountSetup struct {
	Username    string `json:"username"`
	DisplayName string `json:"display_name,omitempty"`
	Password    string `json:"password"`
	SetupToken  string `json:"setup_token"`
}

type changePasswordRequest struct {
	Current string `json:"current_password,omitempty"`
	Next    string `json:"new_password"`
}

type updateAccountRequest struct {
	Username    *string `json:"username,omitempty"`
	DisplayName *string `json:"display_name,omitempty"`
}

func encodeLocalPassword(password string, salt []byte) []byte {
	return argon2.IDKey([]byte(password), salt, 3, 64*1024, 4, 32)
}

func hashLocalPassword(password string) (string, error) {
	if password == "" || len(password) > 4096 || !utf8.ValidString(password) || strings.ContainsRune(password, 0) {
		return "", failure("INVALID_ARGUMENT", "A valid password is required", 422, false)
	}
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	encoding := base64.RawStdEncoding
	return passwordPrefix + encoding.EncodeToString(salt) + "$" + encoding.EncodeToString(encodeLocalPassword(password, salt)), nil
}

func verifyLocalPassword(password, hash string) bool {
	if !strings.HasPrefix(hash, passwordPrefix) {
		return false
	}
	saltText, keyText, ok := strings.Cut(strings.TrimPrefix(hash, passwordPrefix), "$")
	if !ok {
		return false
	}
	encoding := base64.RawStdEncoding.Strict()
	salt, saltErr := encoding.DecodeString(saltText)
	expected, keyErr := encoding.DecodeString(keyText)
	return saltErr == nil && keyErr == nil && len(salt) == 16 && len(expected) == 32 &&
		subtle.ConstantTimeCompare(expected, encodeLocalPassword(password, salt)) == 1
}

func normalizeLogin(name string) string { return strings.ToLower(strings.TrimSpace(name)) }

func (s *Store) hasLocalAccount(ctx context.Context) (bool, error) {
	var exists bool
	err := s.state.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM local_accounts WHERE instance_id=?)`, s.Settings.Memos.InstanceID).Scan(&exists)
	return exists, err
}

func (s *Store) setupTokenPath() string { return filepath.Join(s.Settings.StateDir, ".setup-token") }

func (s *Store) claimLocalAccount(ctx context.Context, input accountSetup) error {
	return s.createLocalAccount(ctx, input, true)
}

func (s *Store) createLocalAccount(ctx context.Context, input accountSetup, configured bool) error {
	username := normalizeLogin(input.Username)
	display := strings.TrimSpace(input.DisplayName)
	if display == "" {
		display = strings.TrimSpace(input.Username)
	}
	if username == "" || len(username) > 256 || len(display) > 256 ||
		!utf8.ValidString(username) || !utf8.ValidString(display) ||
		strings.ContainsFunc(username, unicode.IsControl) || strings.ContainsFunc(display, unicode.IsControl) {
		return failure("INVALID_ARGUMENT", "A valid username and display name are required", 422, false)
	}
	password, err := hashLocalPassword(input.Password)
	if err != nil {
		return err
	}
	stamp := nowText()
	result, err := s.state.ExecContext(ctx, `INSERT INTO local_accounts(instance_id,author_id,login_name,
		display_name,password_hash,password_updated_at,created_at,password_configured) VALUES(?,?,?,?,?,?,?,?)
		ON CONFLICT(instance_id) DO NOTHING`,
		s.Settings.Memos.InstanceID, s.Settings.Memos.User, username, display, password, stamp, stamp, configured)
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if count == 0 {
		return failure("NOT_FOUND", "Not Found", 404, false)
	}
	if err := os.Remove(s.setupTokenPath()); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

func (s *Store) localSessionBindings() map[string]string {
	web := s.Settings.Web
	bindings := make(map[string]string, len(web.ExtraOrigins)+1)
	origins := append([]string{web.PublicOrigin}, web.ExtraOrigins...)
	for _, value := range origins {
		origin, err := canonicalWebOrigin(value)
		if err == nil {
			bindings[origin] = hashBytes(canonicalJSON([]string{s.Settings.Memos.InstanceID, s.Settings.Memos.User, origin}))
		}
	}
	return bindings
}

func (s *Store) pruneLocalSessions(ctx context.Context, bindings map[string]string, desktop bool) error {
	query := `DELETE FROM local_sessions WHERE instance_id=?`
	args := make([]any, 1, len(bindings)+1)
	args[0] = s.Settings.Memos.InstanceID
	if desktop {
		query += ` AND client_kind<>'lan-paired'`
	}
	if len(bindings) != 0 {
		query += ` AND binding_hash NOT IN (` + strings.Repeat("?,", len(bindings)-1) + `?)`
		for _, binding := range bindings {
			args = append(args, binding)
		}
	}
	_, err := s.state.ExecContext(ctx, query, args...)
	return err
}

func newLocalSessions(store *Store, bindings map[string]string) (*localSessions, error) {
	result := &localSessions{store: store, instance: store.Settings.Memos.InstanceID, author: store.Settings.Memos.User, origin: store.Settings.Web.PublicOrigin, bindings: bindings,
		active: map[string]map[*sessionRequest]struct{}{}}
	ctx := context.Background()
	exists, err := store.hasLocalAccount(ctx)
	if err != nil {
		return nil, err
	}
	if exists {
		if err := os.Remove(store.setupTokenPath()); err != nil && !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		return result, nil
	}
	result.setupToken = strings.TrimSpace(os.Getenv("MOERISE_SETUP_TOKEN"))
	if result.setupToken != "" {
		return result, nil
	}
	token, err := os.ReadFile(store.setupTokenPath())
	if err == nil && strings.TrimSpace(string(token)) != "" {
		if err := restrictPrivateFile(store.setupTokenPath()); err != nil {
			return nil, err
		}
		result.setupToken = strings.TrimSpace(string(token))
		return result, nil
	}
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	result.setupToken, err = rawSessionID()
	if err != nil {
		return nil, err
	}
	if err := os.WriteFile(store.setupTokenPath(), []byte(result.setupToken+"\n"), 0600); err != nil {
		return nil, err
	}
	if err := restrictPrivateFile(store.setupTokenPath()); err != nil {
		return nil, err
	}
	return result, nil
}

func (s *localSessions) binding(ctx context.Context) string {
	origin, ok := ctx.Value(sessionOriginKey{}).(string)
	if !ok {
		origin = s.origin
	}
	if lan, _ := ctx.Value(lanOriginKey{}).(string); lan != "" {
		return hashBytes(canonicalJSON([]string{s.instance, s.author, lan}))
	}
	return s.bindings[origin]
}

func (s *localSessions) claim(ctx context.Context, input accountSetup) error {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	exists, err := s.store.hasLocalAccount(ctx)
	if err != nil {
		return err
	}
	if exists {
		return failure("NOT_FOUND", "Not Found", 404, false)
	}
	if s.setupToken == "" || subtle.ConstantTimeCompare(
		[]byte(hashBytes([]byte(input.SetupToken))), []byte(hashBytes([]byte(s.setupToken)))) != 1 {
		return failure("SETUP_TOKEN_REJECTED", "The setup token is invalid", 403, false)
	}
	if err := s.store.claimLocalAccount(ctx, input); err != nil {
		return err
	}
	s.setupToken = ""
	return nil
}

func (s *localSessions) Login(ctx context.Context, username, password string) (string, *SessionIdentity, error) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	identity, hash, err := s.account(ctx)
	if err != nil {
		return "", nil, err
	}
	if !verifyLocalPassword(password, hash) || identity.Username != normalizeLogin(username) {
		return "", nil, failure("INVALID_CREDENTIALS", "Username or password is incorrect", 401, false)
	}
	return s.issue(ctx, identity)
}

func (s *localSessions) account(ctx context.Context) (*SessionIdentity, string, error) {
	var hash string
	identity := &SessionIdentity{InstanceID: s.store.Settings.Memos.InstanceID, binding: s.binding(ctx)}
	if identity.binding == "" {
		return nil, "", sessionUnauthorized()
	}
	err := s.store.state.QueryRowContext(ctx, `SELECT author_id,display_name,password_epoch,login_name,password_hash,password_configured
		FROM local_accounts WHERE instance_id=?`, identity.InstanceID).
		Scan(&identity.User.Name, &identity.User.DisplayName, &identity.revision, &identity.Username, &hash, &identity.passwordConfigured)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, "", sessionUnauthorized()
	}
	return identity, hash, err
}

func (s *localSessions) issue(ctx context.Context, identity *SessionIdentity) (string, *SessionIdentity, error) {
	now := time.Now().UTC()
	raw, err := prepareLocalSession(identity, now)
	if err != nil {
		return "", nil, err
	}
	err = transactionContext(ctx, s.store.state, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM local_sessions WHERE expires_at<=?`, now.Unix()); err != nil {
			return err
		}
		return insertLocalSession(ctx, tx, identity, now)
	})
	return raw, identity, err
}

func prepareLocalSession(identity *SessionIdentity, now time.Time) (string, error) {
	if identity.clientKind == "" {
		identity.clientKind = "login"
	}
	raw, err := rawSessionID()
	if err != nil {
		return "", err
	}
	identity.CSRFToken, err = rawSessionID()
	if err != nil {
		return "", err
	}
	identity.ExpiresAt = now.Add(localSessionLifetime).Truncate(time.Second)
	identity.sessionHash = hashBytes([]byte(raw))
	return raw, nil
}

func insertLocalSession(ctx context.Context, tx *sql.Tx, identity *SessionIdentity, now time.Time) error {
	_, err := tx.ExecContext(ctx, `INSERT INTO local_sessions(session_hash,instance_id,author_id,binding_hash,
		csrf_token,password_epoch,expires_at,last_seen_at,client_kind) VALUES(?,?,?,?,?,?,?,?,?)`, identity.sessionHash,
		identity.InstanceID, identity.User.Name, identity.binding, identity.CSRFToken, identity.revision, identity.ExpiresAt.Unix(), now.Unix(),
		identity.clientKind)
	return err
}

func (s *localSessions) identity(ctx context.Context, hash string) (*SessionIdentity, error) {
	result := &SessionIdentity{InstanceID: s.store.Settings.Memos.InstanceID, sessionHash: hash, binding: s.binding(ctx)}
	var expires int64
	kind := "login"
	if lan, _ := ctx.Value(lanOriginKey{}).(string); lan != "" {
		kind = lanPairedClient
	}
	err := s.store.state.QueryRowContext(ctx, `SELECT a.author_id,a.display_name,s.csrf_token,s.password_epoch,s.expires_at,a.login_name,a.password_configured
		FROM local_sessions s JOIN local_accounts a ON a.instance_id=s.instance_id AND a.author_id=s.author_id
		WHERE s.session_hash=? AND s.instance_id=? AND s.binding_hash=? AND s.password_epoch=a.password_epoch AND s.expires_at>? AND s.client_kind=?`,
		hash, result.InstanceID, result.binding, time.Now().Unix(), kind).
		Scan(&result.User.Name, &result.User.DisplayName, &result.CSRFToken, &result.revision, &expires, &result.Username, &result.passwordConfigured)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, sessionUnauthorized()
	}
	result.ExpiresAt = time.Unix(expires, 0).UTC()
	result.clientKind = kind
	return result, err
}

func (s *localSessions) Authenticate(ctx context.Context, rawID string) (*SessionIdentity, error) {
	hash, err := sessionHash(rawID)
	if err != nil {
		return nil, err
	}
	return s.identity(ctx, hash)
}

func (s *localSessions) LocalIdentity(ctx context.Context, raw string) (*SessionIdentity, error) {
	return s.Authenticate(ctx, raw)
}

func (s *localSessions) CheckActive(ctx context.Context, identity *SessionIdentity) error {
	_, err := s.identity(ctx, identity.sessionHash)
	return err
}

func (s *localSessions) BindRequest(ctx context.Context, identity *SessionIdentity) (context.Context, func(), error) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	current, err := s.identity(ctx, identity.sessionHash)
	if err != nil {
		return ctx, nil, err
	}
	now := time.Now().UTC()
	identity.ExpiresAt = current.ExpiresAt
	if current.clientKind == lanPairedClient && current.ExpiresAt.Sub(now) < localSessionLifetime/2 {
		identity.ExpiresAt = now.Add(localSessionLifetime).Truncate(time.Second)
		if _, err := s.store.state.ExecContext(ctx, `UPDATE local_sessions SET expires_at=?, last_seen_at=? WHERE session_hash=?`,
			identity.ExpiresAt.Unix(), now.Unix(), identity.sessionHash); err != nil {
			return ctx, nil, err
		}
	} else if _, err := s.store.state.ExecContext(ctx, `UPDATE local_sessions SET last_seen_at=? WHERE session_hash=? AND last_seen_at<?`,
		now.Unix(), identity.sessionHash, now.Unix()-300); err != nil {
		return ctx, nil, err
	}
	active, cancel := context.WithCancel(ctx)
	request := &sessionRequest{cancel}
	if s.active[identity.sessionHash] == nil {
		s.active[identity.sessionHash] = map[*sessionRequest]struct{}{}
	}
	s.active[identity.sessionHash][request] = struct{}{}
	return active, func() {
		cancel()
		s.securityMu.Lock()
		defer s.securityMu.Unlock()
		delete(s.active[identity.sessionHash], request)
		if len(s.active[identity.sessionHash]) == 0 {
			delete(s.active, identity.sessionHash)
		}
	}, nil
}

func (s *localSessions) Logout(ctx context.Context, rawID string) error {
	hash, err := sessionHash(rawID)
	if err != nil {
		return err
	}
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	if _, err := s.store.state.ExecContext(ctx, `DELETE FROM local_sessions WHERE session_hash=?`, hash); err != nil {
		return err
	}
	for request := range s.active[hash] {
		request.cancel()
	}
	return nil
}

func (s *Store) resetLocalPassword(ctx context.Context, password string) error {
	secret, err := hashLocalPassword(password)
	if err != nil {
		return err
	}
	return transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		return replaceLocalPassword(ctx, tx, s.Settings.Memos.InstanceID, secret)
	})
}

func replaceLocalPassword(ctx context.Context, tx *sql.Tx, instance, secret string) error {
	result, err := tx.ExecContext(ctx, `UPDATE local_accounts SET password_hash=?,password_epoch=password_epoch+1,
		password_updated_at=?,password_configured=1 WHERE instance_id=?`, secret, nowText(), instance)
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if count != 1 {
		return errors.New("the local account has not been initialized")
	}
	_, err = tx.ExecContext(ctx, `DELETE FROM local_sessions WHERE instance_id=?`, instance)
	return err
}

func (s *localSessions) changePassword(ctx context.Context, identity *SessionIdentity, current, next string, desktopLocal bool) (string, *SessionIdentity, error) {
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	if err := s.CheckActive(ctx, identity); err != nil {
		return "", nil, err
	}
	account, hash, err := s.account(ctx)
	if err != nil {
		return "", nil, err
	}
	if !(desktopLocal && !account.passwordConfigured && current == "") && !verifyLocalPassword(current, hash) {
		return "", nil, failure("INVALID_CREDENTIALS", "Current password is incorrect", 403, false)
	}
	secret, err := hashLocalPassword(next)
	if err != nil {
		return "", nil, err
	}
	var raw string
	now := time.Now().UTC()
	if desktopLocal {
		account.revision++
		account.passwordConfigured = true
		raw, err = prepareLocalSession(account, now)
		if err != nil {
			return "", nil, err
		}
	}
	if err := transactionContext(ctx, s.store.state, func(tx *sql.Tx) error {
		if err := replaceLocalPassword(ctx, tx, identity.InstanceID, secret); err != nil {
			return err
		}
		if desktopLocal {
			return insertLocalSession(ctx, tx, account, now)
		}
		return nil
	}); err != nil {
		return "", nil, err
	}
	for _, requests := range s.active {
		for request := range requests {
			request.cancel()
		}
	}
	clear(s.active)
	return raw, account, nil
}

func (s *localSessions) updateAccount(ctx context.Context, identity *SessionIdentity, input updateAccountRequest) error {
	bad := failure("INVALID_ARGUMENT", "A valid username or display name is required", 422, false)
	if input.Username == nil && input.DisplayName == nil {
		return bad
	}
	for _, name := range []*string{input.Username, input.DisplayName} {
		if name == nil {
			continue
		}
		if !utf8.ValidString(*name) || strings.ContainsFunc(*name, unicode.IsControl) {
			return bad
		}
		*name = strings.TrimSpace(*name)
		if name == input.Username {
			*name = normalizeLogin(*name)
		}
		if *name == "" || len(*name) > 256 {
			return bad
		}
	}
	s.securityMu.Lock()
	defer s.securityMu.Unlock()
	if err := s.CheckActive(ctx, identity); err != nil {
		return err
	}
	return s.store.state.QueryRowContext(ctx, `UPDATE local_accounts
		SET login_name=coalesce(?,login_name),display_name=coalesce(?,display_name)
		WHERE instance_id=? RETURNING login_name,display_name,password_configured`,
		input.Username, input.DisplayName, identity.InstanceID).
		Scan(&identity.Username, &identity.User.DisplayName, &identity.passwordConfigured)
}

func ConfigureLocalAccount(ctx context.Context, settings Settings, username, display, password string, reset bool) error {
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	store, err := NewStore(settings)
	if err != nil {
		return err
	}
	defer store.Close()
	if reset {
		return store.resetLocalPassword(ctx, password)
	}
	if err := store.claimLocalAccount(ctx, accountSetup{Username: username, DisplayName: display, Password: password}); err != nil {
		return fmt.Errorf("initialize account: %w", err)
	}
	return nil
}
