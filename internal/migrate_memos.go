package moerise

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

type MemosMigrationResult struct {
	Notes       int `json:"notes"`
	Attachments int `json:"attachments"`
}

func MigrateMemos(ctx context.Context, settings Settings, address, credential, publicURL string) (MemosMigrationResult, error) {
	var result MemosMigrationResult
	if !validOrigin(address) || credential == "" || strings.ContainsAny(credential, "\r\n") {
		return result, errors.New("migrate-memos requires an HTTP(S) URL and a personal access token")
	}
	if publicURL == "" {
		publicURL = settings.Memos.PublicURL
	}
	if publicURL != "" && !validOrigin(publicURL) {
		return result, errors.New("the old public Memos URL must be an HTTP(S) origin")
	}
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return result, err
	}
	defer lock.Close()
	store, err := NewStore(settings)
	if err != nil {
		return result, err
	}
	defer store.Close()
	mode, err := store.instanceMode(ctx)
	if err != nil {
		return result, err
	}
	if mode != "migrating_from_memos" {
		return result, errors.New("no Memos migration is pending for this instance")
	}
	config := MemosConfig{BaseURL: strings.TrimRight(address, "/"), User: store.Settings.Memos.User,
		Token: credential, PageSize: 50, MaxPages: 10000, TimeoutSeconds: 120}
	client := newMigrationMemosClient(config)
	defer client.Close()
	legacyOrigin, err := client.verifyIdentity(ctx)
	if err != nil {
		return result, err
	}
	if publicURL == "" {
		publicURL = config.BaseURL
		if validOrigin(legacyOrigin) {
			publicURL = legacyOrigin
		}
	}
	for {
		result, err = store.copyMemos(ctx, client)
		if err != errMemosPaginationRestart && err != errMemosPaginationRestartAtMinimum {
			break
		}
	}
	if err != nil {
		return result, errors.Join(err, store.collectOrphanAttachments(context.WithoutCancel(ctx)))
	}
	if err := store.rebuildNativeProjection(ctx); err != nil {
		return result, err
	}
	if err := store.markNativeProjectionReady(); err != nil {
		return result, err
	}
	_, err = store.state.ExecContext(ctx, `UPDATE instance_state SET mode='ready',migrated_from_url=?,
		cutover_completed_at=?,updated_at=? WHERE instance_id=? AND mode='migrating_from_memos'`,
		strings.TrimRight(publicURL, "/"), nowText(), nowText(), store.Settings.Memos.InstanceID)
	return result, err
}

func (s *Store) copyMemos(ctx context.Context, client *migrationMemosClient) (MemosMigrationResult, error) {
	result := MemosMigrationResult{}
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `DELETE FROM notes WHERE instance_id=? AND user_name=?`, instance, author); err != nil {
			return err
		}
		names, attachmentNames := map[string]bool{}, map[string]bool{}
		for _, state := range []string{"NORMAL", "ARCHIVED"} {
			tokens := map[string]bool{}
			token := ""
			for page := 0; ; page++ {
				if page >= client.config.MaxPages {
					return errors.New("Memos migration exceeded the page limit")
				}
				items, next, err := client.migrationPage(ctx, state, token)
				if err != nil {
					return err
				}
				for _, item := range items {
					memo, err := normalizeMemo(item)
					if err != nil {
						return err
					}
					if memo.Creator != author || memo.State != state || names[memo.Name] {
						return errors.New("Memos returned a duplicate or out-of-scope note")
					}
					names[memo.Name] = true
					delete(item, "content")
					note := storedNote{Memo: memo, Extras: string(canonicalJSON(item)), SourceKind: "import"}
					for _, attachment := range memo.Attachments {
						file, err := s.migrateMemosAttachment(ctx, client, memo, attachment)
						if err != nil {
							return err
						}
						if attachmentNames[file.Name] {
							return errors.New("Memos returned a duplicate attachment")
						}
						attachmentNames[file.Name] = true
						note.Files = append(note.Files, file)
					}
					if err := s.writeNativeNote(ctx, tx, &note); err != nil {
						return err
					}
				}
				if next == "" {
					break
				}
				if tokens[next] {
					return errors.New("Memos repeated a migration page token")
				}
				tokens[next], token = true, next
			}
		}
		if err := s.checkAttachmentQuota(ctx, tx); err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM notes WHERE instance_id=? AND user_name=?`, instance, author).Scan(&result.Notes); err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM note_attachments WHERE instance_id=? AND user_name=?`, instance, author).Scan(&result.Attachments); err != nil {
			return err
		}
		if result.Notes != len(names) || result.Attachments != len(attachmentNames) {
			return errors.New("Memos migration counts did not match the imported records")
		}
		return nil
	})
	return result, err
}

func (m *migrationMemosClient) migrationPage(ctx context.Context, state, token string) ([]map[string]any, string, error) {
	query := url.Values{
		"state": {state}, "filter": {"creator == '" + m.config.User + "'"},
		"orderBy": {"update_time asc"}, "pageSize": {strconv.Itoa(m.config.PageSize)},
	}
	if token != "" {
		query.Set("pageToken", token)
	}
	var response struct {
		Items []map[string]any `json:"memos"`
		Next  string           `json:"nextPageToken"`
	}
	err := m.request(ctx, "/api/v1/memos", query, &response)
	return response.Items, response.Next, err
}

func (s *Store) migrateMemosAttachment(ctx context.Context, client *migrationMemosClient, memo Memo, raw map[string]any) (storedAttachment, error) {
	name, _ := raw["name"].(string)
	file, err := client.GetAttachment(ctx, name)
	if err != nil {
		return storedAttachment{}, err
	}
	if file == nil || file["name"] != name || file["memo"] != memo.Name {
		return storedAttachment{}, fmt.Errorf("Memos attachment %q is missing or belongs to another note", name)
	}
	filename, _ := file["filename"].(string)
	media, _ := file["type"].(string)
	if !safeAttachmentFilename(filename) {
		return storedAttachment{}, fmt.Errorf("Memos attachment %q has an invalid filename", name)
	}
	if parsed, _, err := mime.ParseMediaType(media); err == nil {
		media = parsed
	} else {
		media = "application/octet-stream"
	}
	response, err := client.openAttachment(ctx, name, filename)
	if err != nil {
		return storedAttachment{}, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return storedAttachment{}, fmt.Errorf("Memos attachment %q could not be downloaded", name)
	}
	expected, _ := file["sha256"].(string)
	key, size, err := s.saveAttachmentBlob(response.Body, s.Settings.AttachmentQuota, expected)
	if err != nil {
		return storedAttachment{}, err
	}
	if declared, err := strconv.ParseInt(fmt.Sprint(file["size"]), 10, 64); err == nil && declared != size {
		return storedAttachment{}, fmt.Errorf("Memos attachment %q size does not match", name)
	}
	checksum, err := fileHash(filepath.Join(s.attachmentDirectory(), key))
	if err != nil || checksum != key {
		return storedAttachment{}, fmt.Errorf("Memos attachment %q failed SHA-256 verification", name)
	}
	return storedAttachment{name, filename, media, size, key, key, memo.CreateTime}, nil
}

var errMemosResponseTooLarge = upstreamError("UPSTREAM_PROTOCOL", "Memos response exceeded the size limit")
var errMemosPaginationRestart = upstreamError("UPSTREAM_PROTOCOL", "Memos pagination must restart with a smaller page size")
var errMemosPaginationRestartAtMinimum = upstreamError("UPSTREAM_PROTOCOL", "Memos pagination must restart with page size one")

type migrationMemosClient struct {
	config   MemosConfig
	client   *http.Client
	slots    chan struct{}
	pageSize atomic.Int64
}

func newMigrationMemosClient(config MemosConfig) *migrationMemosClient {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	client := &migrationMemosClient{config: config, client: &http.Client{
		Transport: transport, Timeout: time.Duration(config.TimeoutSeconds * float64(time.Second)),
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}, slots: make(chan struct{}, min(4, max(2, processCPUs())))}
	client.pageSize.Store(int64(config.PageSize))
	return client
}

func (m *migrationMemosClient) Close() { m.client.CloseIdleConnections() }

func (m *migrationMemosClient) request(ctx context.Context, path string, query url.Values, target any) error {
	if path != "/api/v1/memos" || query.Get("pageSize") == "" {
		return m.get(ctx, path, query, target)
	}
	size, err := strconv.Atoi(query.Get("pageSize"))
	if err != nil || size < 1 {
		return upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos page size")
	}
	for {
		size = min(size, int(m.pageSize.Load()))
		query.Set("pageSize", strconv.Itoa(size))
		err := m.get(ctx, path, query, target)
		if err != errMemosResponseTooLarge {
			return err
		}
		if size > 1 {
			size = max(1, size/2)
			for limit := m.pageSize.Load(); int64(size) < limit; limit = m.pageSize.Load() {
				if m.pageSize.CompareAndSwap(limit, int64(size)) {
					break
				}
			}
		} else if query.Get("pageToken") == "" {
			return err
		}
		if query.Get("pageToken") != "" {
			if m.pageSize.Load() == 1 {
				return errMemosPaginationRestartAtMinimum
			}
			return errMemosPaginationRestart
		}
	}
}

func (m *migrationMemosClient) get(ctx context.Context, path string, query url.Values, target any) error {
	select {
	case m.slots <- struct{}{}:
		defer func() { <-m.slots }()
	case <-ctx.Done():
		return ctx.Err()
	}
	address := m.config.BaseURL + path
	if len(query) > 0 {
		address += "?" + query.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, address, nil)
	if err != nil {
		return upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos request")
	}
	req.Header.Set("Authorization", "Bearer "+m.config.Token)
	response, err := m.client.Do(req)
	if err != nil {
		return upstreamError("UPSTREAM_UNAVAILABLE", "Memos is unavailable")
	}
	defer response.Body.Close()
	switch {
	case response.StatusCode == 401 || response.StatusCode == 403:
		return upstreamError("UPSTREAM_AUTH", "Memos rejected the configured credential")
	case response.StatusCode == 404:
		return failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	case response.StatusCode == http.StatusTooManyRequests:
		return upstreamError("UPSTREAM_RATE_LIMITED", "Memos rate limit reached; retry later")
	case response.StatusCode >= 300:
		return upstreamError("UPSTREAM_UNAVAILABLE", "Memos request failed")
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, 32*1024*1024+1))
	if err != nil {
		return upstreamError("UPSTREAM_PROTOCOL", "Invalid Memos response")
	}
	if len(data) > 32*1024*1024 {
		return errMemosResponseTooLarge
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	if err := decoder.Decode(target); err != nil {
		return upstreamError("UPSTREAM_PROTOCOL", "Memos returned invalid JSON")
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return upstreamError("UPSTREAM_PROTOCOL", "Memos returned invalid JSON")
	}
	return nil
}

func (m *migrationMemosClient) verifyIdentity(ctx context.Context) (string, error) {
	var profile struct {
		Version     string `json:"version"`
		InstanceURL string `json:"instanceUrl"`
	}
	if err := m.request(ctx, "/api/v1/instance/profile", nil, &profile); err != nil {
		return "", err
	}
	var identity struct {
		User struct {
			Name string `json:"name"`
		} `json:"user"`
	}
	if err := m.request(ctx, "/api/v1/auth/me", nil, &identity); err != nil {
		return "", err
	}
	if identity.User.Name != m.config.User {
		return "", upstreamError("IDENTITY_MISMATCH", "Memos account differs from the configured binding")
	}
	if !strings.HasPrefix(profile.Version, "0.31.") {
		return "", upstreamError("UNSUPPORTED_UPSTREAM", "This adapter requires Memos 0.31.x")
	}
	return strings.TrimSpace(profile.InstanceURL), nil
}

func (m *migrationMemosClient) GetAttachment(ctx context.Context, name string) (map[string]any, error) {
	if !attachmentPattern.MatchString(name) {
		return nil, errors.New("invalid Memos attachment ID")
	}
	var raw map[string]any
	err := m.request(ctx, "/api/v1/"+name, nil, &raw)
	return raw, err
}

func (m *migrationMemosClient) openAttachment(ctx context.Context, name, filename string) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, m.config.BaseURL+"/file/"+name+"/"+url.PathEscape(filename), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+m.config.Token)
	req.Header.Set("Accept-Encoding", "identity")
	return m.client.Do(req)
}
