package moerise

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"
	"unicode"
)

var accessScopes = []string{"notes:read", "reviews:read", "sync:read", "notes:create", "notes:organize", "notes:edit"}

type machineAccess struct {
	ID, Name string
	Scopes   []string
	Dynamic  bool
}

type machineAccessKey struct{}

func requestAccess(ctx context.Context) machineAccess {
	access, _ := ctx.Value(machineAccessKey{}).(machineAccess)
	return access
}

func requireScope(access machineAccess, scope string) error {
	if !slices.Contains(access.Scopes, scope) {
		return failure("FORBIDDEN", "This token does not permit this operation", 403, false)
	}
	return nil
}

func invalidBearer() error {
	return failure("UNAUTHENTICATED", "Invalid Bearer token", 401, false)
}

type apiToken struct {
	ID         string   `json:"id"`
	Name       string   `json:"name"`
	Scopes     []string `json:"scopes"`
	CreatedAt  string   `json:"created_at"`
	LastUsedAt *string  `json:"last_used_at"`
	RevokedAt  *string  `json:"revoked_at"`
}

type apiTokenList struct {
	Tokens []apiToken `json:"tokens"`
}

type createAPITokenRequest struct {
	Name   string   `json:"name"`
	Scopes []string `json:"scopes"`
}

type createdAPIToken struct {
	Credential apiToken `json:"credential"`
	Token      string   `json:"token"`
}

func (s *Store) createAPIToken(ctx context.Context, input createAPITokenRequest) (createdAPIToken, error) {
	name := strings.TrimSpace(input.Name)
	bad := failure("INVALID_ARGUMENT", "Invalid token name or permissions", 422, false)
	if name == "" || len(name) > 80 || strings.ContainsFunc(name, unicode.IsControl) ||
		len(input.Scopes) == 0 || len(input.Scopes) > len(accessScopes) {
		return createdAPIToken{}, bad
	}
	scopes := slices.Clone(input.Scopes)
	for _, scope := range scopes {
		if !slices.Contains(accessScopes, scope) {
			return createdAPIToken{}, bad
		}
	}
	slices.Sort(scopes)
	scopes = slices.Compact(scopes)
	var secret [32]byte
	if _, err := rand.Read(secret[:]); err != nil {
		return createdAPIToken{}, err
	}
	value := "moerise_" + hex.EncodeToString(secret[:])
	item := apiToken{ID: newID(), Name: name, Scopes: scopes, CreatedAt: nowText()}
	_, err := s.state.ExecContext(ctx, `INSERT INTO api_tokens(id,name,token_hash,scopes_json,created_at) VALUES(?,?,?,?,?)`,
		item.ID, item.Name, hashBytes([]byte(value)), string(canonicalJSON(item.Scopes)), item.CreatedAt)
	return createdAPIToken{Credential: item, Token: value}, err
}

func (s *Store) listAPITokens(ctx context.Context) (apiTokenList, error) {
	result := apiTokenList{Tokens: []apiToken{}}
	rows, err := s.state.QueryContext(ctx, `SELECT id,name,scopes_json,created_at,last_used_at,revoked_at
		FROM api_tokens WHERE revoked_at IS NULL ORDER BY created_at DESC,id DESC`)
	if err != nil {
		return result, err
	}
	defer rows.Close()
	for rows.Next() {
		var token apiToken
		var scopes []byte
		if err := rows.Scan(&token.ID, &token.Name, &scopes, &token.CreatedAt, &token.LastUsedAt, &token.RevokedAt); err != nil {
			return result, err
		}
		if err := json.Unmarshal(scopes, &token.Scopes); err != nil {
			return result, err
		}
		result.Tokens = append(result.Tokens, token)
	}
	return result, rows.Err()
}

func (s *Store) authenticateDynamic(ctx context.Context, hash string) (machineAccess, error) {
	access := machineAccess{Dynamic: true}
	var scopes []byte
	err := s.state.QueryRowContext(ctx, `UPDATE api_tokens SET last_used_at=max(coalesce(last_used_at,''),?)
		WHERE token_hash=? AND revoked_at IS NULL RETURNING id,name,scopes_json`, nowText(), hash).
		Scan(&access.ID, &access.Name, &scopes)
	if errors.Is(err, sql.ErrNoRows) {
		return access, invalidBearer()
	}
	if err != nil {
		return access, err
	}
	return access, json.Unmarshal(scopes, &access.Scopes)
}

func (s *Store) hasDynamicTokens(ctx context.Context) (bool, error) {
	var exists bool
	err := s.state.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM api_tokens WHERE revoked_at IS NULL)`).Scan(&exists)
	return exists, err
}

func (s *Store) revokeAPIToken(ctx context.Context, id string) error {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	result, err := s.state.ExecContext(ctx, `UPDATE api_tokens SET revoked_at=coalesce(revoked_at,?) WHERE id=?`, nowText(), id)
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err == nil && count == 0 {
		return failure("NOT_FOUND", "Token was not found", 404, false)
	}
	return err
}

func (s *Store) checkMachineWriter(ctx context.Context, access machineAccess) error {
	if !access.Dynamic {
		return nil
	}
	var active bool
	err := s.state.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM api_tokens WHERE id=? AND revoked_at IS NULL)`, access.ID).Scan(&active)
	if err == nil && !active {
		return invalidBearer()
	}
	return err
}

func (a *ClientAPI) apiTokensRoute(w http.ResponseWriter, r *http.Request) (any, int, error) {
	store, path := a.app.Store, r.URL.Path
	const base = "/api/app/v1/ai/tokens"
	switch {
	case path == base && r.Method == http.MethodGet:
		result, err := store.listAPITokens(r.Context())
		return result, 200, err
	case path == base && r.Method == http.MethodPost:
		var input createAPITokenRequest
		if err := readClientJSON(w, r, 4096, []string{"name", "scopes"}, &input); err != nil {
			return nil, 0, err
		}
		result, err := store.createAPIToken(r.Context(), input)
		return result, 201, err
	case r.Method == http.MethodDelete && uuidPattern.MatchString(strings.TrimPrefix(path, base+"/")):
		return nil, 204, store.revokeAPIToken(r.Context(), strings.TrimPrefix(path, base+"/"))
	default:
		return nil, 0, failure("NOT_FOUND", "Not Found", 404, false)
	}
}
