package moerise

import (
	"context"
	"database/sql"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sync/semaphore"
	_ "modernc.org/sqlite"
)

//go:embed migrations/*/*.sql
var migrations embed.FS

type Store struct {
	Settings         Settings
	state            *sql.DB
	index            *sql.DB
	indexRO          *sql.DB
	reviewMu         sync.Mutex
	background       *semaphore.Weighted
	productVersion   int64
	runtimeMu        *sync.RWMutex
	embedding        *embeddingGeneration
	botStates        sync.Map
	feishuGeneration uint64
	qqSendMu         sync.Mutex
	cooldownMu       sync.Mutex
	cooldowns        map[string]time.Time
	channelWake      chan struct{}
	vectorWake       chan struct{}
	noteMu           sync.Mutex
	attachmentMu     sync.RWMutex
	projectionDirty  atomic.Bool
}

func (s *Store) indexReader() *sql.DB {
	if s.indexRO != nil {
		return s.indexRO
	}
	return s.index
}

// 同步和向量构建按等待顺序共用后台名额，交互读取独立执行。
func (s *Store) lockBackground(ctx context.Context) (func(), error) {
	if err := s.background.Acquire(ctx, 1); err != nil {
		return nil, err
	}
	return func() { s.background.Release(1) }, nil
}

func databaseFileURL(path string) (url.URL, error) {
	absolute, err := filepath.Abs(path)
	if err != nil {
		return url.URL{}, err
	}
	slash := filepath.ToSlash(absolute)
	if !strings.HasPrefix(slash, "/") {
		slash = "/" + slash
	}
	return url.URL{Scheme: "file", Path: slash}, nil
}

func openDBWithOptions(path, syncMode string, readonly, immutable bool, maxConns int) (*sql.DB, error) {
	address, err := databaseFileURL(path)
	if err != nil {
		return nil, err
	}
	options := url.Values{}
	if readonly {
		options.Set("mode", "ro")
		options.Add("_pragma", "busy_timeout(15000)")
		if immutable {
			options.Set("immutable", "1")
		}
	} else {
		options.Add("_pragma", "foreign_keys(1)")
		options.Add("_pragma", "busy_timeout(15000)")
		options.Add("_pragma", "synchronous("+syncMode+")")
		options.Set("_txlock", "immediate")
	}
	address.RawQuery = options.Encode()
	db, err := sql.Open("sqlite", address.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(maxConns)
	db.SetMaxIdleConns(maxConns)
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func openDB(path string, readonly bool) (*sql.DB, error) {
	return openDBWithOptions(path, "FULL", readonly, readonly, 1)
}

func openIndexDB(path string) (*sql.DB, error) {
	return openDBWithOptions(path, "NORMAL", false, false, 1)
}

func openIndexReadPool(path string) (*sql.DB, error) {
	conns := max(4, runtime.GOMAXPROCS(0))
	return openDBWithOptions(path, "", true, false, conns)
}

func migrationSQL(kind, version string) ([]byte, error) {
	data, err := migrations.ReadFile("migrations/" + kind + "/" + version + ".sql")
	return []byte(strings.ReplaceAll(string(data), "\r\n", "\n")), err
}

func inspectMigrations(db *sql.DB, kind string) ([]string, map[string]string, map[string]string, error) {
	entries, err := migrations.ReadDir("migrations/" + kind)
	if err != nil {
		return nil, nil, nil, err
	}
	versions, known := []string{}, map[string]string{}
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".sql") {
			continue
		}
		version := strings.TrimSuffix(entry.Name(), ".sql")
		body, err := migrationSQL(kind, version)
		if err != nil {
			return nil, nil, nil, err
		}
		versions = append(versions, version)
		known[version] = hashBytes(body)
	}
	applied, err := appliedMigrations(db)
	if err != nil {
		return nil, nil, nil, err
	}
	for version, checksum := range applied {
		if known[version] == "" {
			return nil, nil, nil, fmt.Errorf("%s database requires a newer Moerise version", kind)
		}
		if known[version] != checksum {
			return nil, nil, nil, fmt.Errorf("changed %s migration: %s", kind, version)
		}
	}
	return versions, known, applied, nil
}

func migrate(db *sql.DB, kind string) error {
	if _, err := db.Exec(`PRAGMA journal_mode = WAL;
		CREATE TABLE IF NOT EXISTS schema_migrations
		(version TEXT PRIMARY KEY, checksum TEXT NOT NULL, applied_at TEXT NOT NULL)`); err != nil {
		return err
	}
	versions, known, applied, err := inspectMigrations(db, kind)
	if err != nil {
		return err
	}
	for _, version := range versions {
		if applied[version] != "" {
			continue
		}
		body, _ := migrationSQL(kind, version)
		if err := transaction(db, func(tx *sql.Tx) error {
			if _, err := tx.Exec(string(body)); err != nil {
				return err
			}
			_, err := tx.Exec("INSERT INTO schema_migrations VALUES (?, ?, ?)", version, known[version], nowText())
			return err
		}); err != nil {
			return err
		}
	}
	return nil
}

func appliedMigrations(db *sql.DB) (map[string]string, error) {
	rows, err := db.Query("SELECT version, checksum FROM schema_migrations")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := map[string]string{}
	for rows.Next() {
		var version, checksum string
		if err := rows.Scan(&version, &checksum); err != nil {
			return nil, err
		}
		result[version] = checksum
	}
	return result, rows.Err()
}

func transaction(db *sql.DB, action func(*sql.Tx) error) error {
	return transactionContext(context.Background(), db, action)
}

func transactionContext(ctx context.Context, db *sql.DB, action func(*sql.Tx) error) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := action(tx); err != nil {
		return err
	}
	return tx.Commit()
}

func NewStore(settings Settings) (*Store, error) {
	if err := settings.loadBinding(); err != nil {
		return nil, err
	}
	if settings.Memos.InstanceID == "" {
		settings.Memos.InstanceID = newID()
	}
	if settings.Memos.User == "" {
		settings.Memos.User = "users/" + newID()
	}
	for _, directory := range []string{settings.StateDir, settings.IndexDir} {
		if err := os.MkdirAll(directory, 0700); err != nil {
			return nil, err
		}
	}
	stateInfo, err := os.Stat(settings.StateDir)
	if err != nil {
		return nil, err
	}
	indexInfo, err := os.Stat(settings.IndexDir)
	if err != nil {
		return nil, err
	}
	if os.SameFile(stateInfo, indexInfo) {
		return nil, errors.New("state and index directories must be separate")
	}
	statePath := filepath.Join(settings.StateDir, "state.sqlite3")
	existingState := false
	if _, err := os.Stat(statePath); err == nil {
		existingState = true
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	state, err := openDB(statePath, false)
	if err != nil {
		return nil, err
	}
	if existingState {
		if err := maybeAutoBackupState(state, settings); err != nil {
			state.Close()
			return nil, err
		}
	}
	indexPath := filepath.Join(settings.IndexDir, "index.sqlite3")
	index, err := openIndexDB(indexPath)
	if err != nil {
		state.Close()
		return nil, err
	}
	store := &Store{Settings: settings, state: state, index: index, background: semaphore.NewWeighted(1),
		channelWake: make(chan struct{}, 1), vectorWake: make(chan struct{}, 1)}
	for _, migration := range []struct {
		db   *sql.DB
		kind string
	}{{state, "state"}, {index, "index"}} {
		if err := migrate(migration.db, migration.kind); err != nil {
			store.Close()
			return nil, err
		}
	}
	indexRO, err := openIndexReadPool(indexPath)
	if err != nil {
		store.Close()
		return nil, err
	}
	store.indexRO = indexRO
	if err := store.bind(); err != nil {
		store.Close()
		return nil, err
	}
	if err := store.initializeProductSettings(); err != nil {
		store.Close()
		return nil, err
	}
	if err := store.initializeBots(); err != nil {
		store.Close()
		return nil, err
	}
	return store, nil
}

func (s *Store) Close() error {
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	var errs []error
	if s.indexRO != nil {
		errs = append(errs, s.indexRO.Close())
	}
	for _, db := range []*sql.DB{s.index, s.state} {
		if db == nil {
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		_, _ = db.ExecContext(ctx, "PRAGMA wal_checkpoint(TRUNCATE)")
		cancel()
		errs = append(errs, db.Close())
	}
	return errors.Join(errs...)
}

func (s *Store) bind() error {
	instance, user := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	if err := transaction(s.state, func(tx *sql.Tx) error {
		var address, boundUser string
		err := tx.QueryRow("SELECT base_url, user_name FROM bindings WHERE instance_id = ?", instance).Scan(&address, &boundUser)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if err == nil && (address != s.Settings.Memos.BaseURL || boundUser != user) {
			return errors.New("source binding changed; use a new instance_id and data directories")
		}
		if _, err := tx.Exec("INSERT OR IGNORE INTO bindings VALUES (?, ?, ?, ?)", instance, s.Settings.Memos.BaseURL, user, nowText()); err != nil {
			return err
		}
		if _, err := tx.Exec(`INSERT OR IGNORE INTO instance_state(instance_id,mode,updated_at) VALUES (?,'ready',?)`, instance, nowText()); err != nil {
			return err
		}
		if _, err := tx.Exec("INSERT OR IGNORE INTO sync_state (instance_id, updated_at) VALUES (?, ?)", instance, nowText()); err != nil {
			return err
		}
		rows, err := tx.Query("SELECT id FROM jobs WHERE status = 'running' AND instance_id = ?", instance)
		if err != nil {
			return err
		}
		running := []string{}
		for rows.Next() {
			var id string
			if err := rows.Scan(&id); err != nil {
				rows.Close()
				return err
			}
			running = append(running, id)
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return err
		}
		for _, id := range running {
			var pending string
			err := tx.QueryRow("SELECT id FROM jobs WHERE instance_id = ? AND status = 'pending'", instance).Scan(&pending)
			if err == nil {
				if _, err := tx.Exec("UPDATE jobs SET mode = 'full' WHERE id = ?", pending); err != nil {
					return err
				}
				result, _ := json.Marshal(map[string]string{"merged_into": pending})
				if _, err := tx.Exec("UPDATE jobs SET status = 'succeeded', completed_at = ?, last_error = 'SUPERSEDED_AFTER_RESTART', result_json = ? WHERE id = ?", nowText(), string(result), id); err != nil {
					return err
				}
			} else if errors.Is(err, sql.ErrNoRows) {
				if _, err := tx.Exec("UPDATE jobs SET status = 'pending', mode = 'full', available_at = ?, lease_until = NULL WHERE id = ?", nowSeconds(), id); err != nil {
					return err
				}
			} else {
				return err
			}
		}
		return nil
	}); err != nil {
		return err
	}
	if err := transaction(s.index, func(tx *sql.Tx) error {
		if _, err := tx.Exec("DELETE FROM scan_memos"); err != nil {
			return err
		}
		_, err := tx.Exec("INSERT OR IGNORE INTO projection_meta (instance_id, generation, sync_generation) VALUES (?, ?, ?)", instance, newID(), newID())
		return err
	}); err != nil {
		return err
	}
	generation, err := s.Generation()
	if err != nil {
		return err
	}
	_, err = s.state.Exec(`UPDATE sync_state SET
		watermark = CASE WHEN index_generation = ? THEN watermark ELSE NULL END,
		last_full = CASE WHEN index_generation = ? THEN last_full ELSE NULL END,
		source_ok = 0, index_generation = ? WHERE instance_id = ?`, generation, generation, generation, instance)
	return err
}

func (s *Store) Status() (SyncStatus, error) {
	result := SyncStatus{Counts: map[string]int{"NORMAL": 0, "ARCHIVED": 0}, Jobs: []JobCount{}}
	var generation *string
	err := s.state.QueryRow(`SELECT instance_id, watermark, last_incremental, last_full,
		source_ok, index_generation, upstream_version, last_error, updated_at FROM sync_state WHERE instance_id = ?`,
		s.Settings.Memos.InstanceID).Scan(&result.InstanceID, &result.Watermark, &result.LastIncremental,
		&result.LastFull, &result.SourceOK, &generation, &result.UpstreamVersion, &result.LastError, &result.UpdatedAt)
	if err != nil {
		return result, err
	}
	if generation != nil {
		result.IndexGeneration = *generation
	}
	rows, err := s.state.Query("SELECT status, COUNT(*) FROM jobs WHERE instance_id = ? GROUP BY status", result.InstanceID)
	if err != nil {
		return result, err
	}
	for rows.Next() {
		var count JobCount
		if err := rows.Scan(&count.Status, &count.Count); err != nil {
			rows.Close()
			return result, err
		}
		result.Jobs = append(result.Jobs, count)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return result, err
	}
	rows, err = s.indexReader().Query("SELECT state, COUNT(*) FROM memos WHERE instance_id = ? AND user_name = ? GROUP BY state", result.InstanceID, s.Settings.Memos.User)
	if err != nil {
		return result, err
	}
	for rows.Next() {
		var state string
		var count int
		if err := rows.Scan(&state, &count); err != nil {
			rows.Close()
			return result, err
		}
		result.Counts[state] = count
	}
	err = rows.Err()
	rows.Close()
	if err == nil && s.Settings.Embedding.Enabled {
		result.VectorIndex, err = s.VectorStatus()
	}
	return result, err
}

func (s *Store) SourceHealth(ok bool, code, version string) error {
	return s.SourceHealthContext(context.Background(), ok, code, version)
}

func (s *Store) SourceHealthContext(ctx context.Context, ok bool, code, version string) error {
	var errorValue, versionValue any
	if code != "" {
		errorValue = code
	}
	if version != "" {
		versionValue = version
	}
	_, err := s.state.ExecContext(ctx, "UPDATE sync_state SET source_ok = ?, last_error = ?, upstream_version = COALESCE(?, upstream_version), updated_at = ? WHERE instance_id = ?", ok, errorValue, versionValue, nowText(), s.Settings.Memos.InstanceID)
	return err
}

func (s *Store) Generation() (string, error) {
	var result string
	err := s.indexReader().QueryRow("SELECT generation FROM projection_meta WHERE instance_id = ?", s.Settings.Memos.InstanceID).Scan(&result)
	return result, err
}

func (s *Store) SyncGeneration() (string, error) {
	var result string
	err := s.indexReader().QueryRow("SELECT sync_generation FROM projection_meta WHERE instance_id = ?", s.Settings.Memos.InstanceID).Scan(&result)
	return result, err
}

func (s *Store) MaxChangeSeq() (int64, error) {
	var seq int64
	err := s.indexReader().QueryRow("SELECT COALESCE(MAX(seq), 0) FROM memo_changes WHERE instance_id = ? AND user_name = ?",
		s.Settings.Memos.InstanceID, s.Settings.Memos.User).Scan(&seq)
	return seq, err
}

func scanJob(row interface{ Scan(...any) error }) (Job, error) {
	var job Job
	var result *string
	err := row.Scan(&job.ID, &job.InstanceID, &job.Kind, &job.Mode, &job.Status, &job.Attempts, &job.AvailableAt,
		&job.LeaseUntil, &job.CreatedAt, &job.StartedAt, &job.CompletedAt, &job.LastError, &result)
	if err == nil && result != nil {
		err = json.Unmarshal([]byte(*result), &job.Result)
	}
	return job, err
}

func (s *Store) Job(id string) (Job, error) {
	job, err := scanJob(s.state.QueryRow("SELECT * FROM jobs WHERE id = ? AND instance_id = ?", id, s.Settings.Memos.InstanceID))
	if errors.Is(err, sql.ErrNoRows) {
		err = failure("JOB_NOT_FOUND", "Job was not found", 404, false)
	}
	return job, err
}

func namesQuery(db *sql.DB, query string, args ...any) (map[string]bool, error) {
	rows, err := db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := map[string]bool{}
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return nil, err
		}
		result[name] = true
	}
	return result, rows.Err()
}
func (s *Store) Names() (map[string]bool, error) {
	return namesQuery(s.indexReader(), "SELECT name FROM memos WHERE instance_id = ? AND user_name = ?", s.Settings.Memos.InstanceID, s.Settings.Memos.User)
}
func syncMemoTags(tx *sql.Tx, instance, user, name string, tags []string) error {
	if _, err := tx.Exec("DELETE FROM memo_tags WHERE instance_id = ? AND user_name = ? AND memo_name = ?", instance, user, name); err != nil {
		return err
	}
	seen := map[string]bool{}
	for _, tag := range tags {
		if tag == "" || seen[tag] {
			continue
		}
		seen[tag] = true
		if _, err := tx.Exec("INSERT INTO memo_tags (instance_id, user_name, memo_name, tag) VALUES (?, ?, ?, ?)", instance, user, name, tag); err != nil {
			return err
		}
	}
	return nil
}

func recordMemoChange(tx *sql.Tx, instance, user, name string, deleted int) error {
	_, err := tx.Exec("INSERT INTO memo_changes (instance_id, user_name, name, deleted, updated_at) VALUES (?, ?, ?, ?, ?)",
		instance, user, name, deleted, nowText())
	return err
}

func (s *Store) put(tx *sql.Tx, memo Memo) (int, error) {
	payload, err := json.Marshal(memo)
	if err != nil {
		return 0, err
	}
	instance, user := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	result, err := tx.Exec(`INSERT INTO memos
		(instance_id, user_name, name, state, update_time, source_hash, content_hash, payload_json, observed_at, create_time, content, revision)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(instance_id, user_name, name) DO UPDATE SET
			state = excluded.state,
			update_time = excluded.update_time,
			source_hash = excluded.source_hash,
			content_hash = excluded.content_hash,
			payload_json = excluded.payload_json,
			observed_at = excluded.observed_at,
			create_time = excluded.create_time,
			content = excluded.content,
			revision = excluded.revision
		WHERE memos.revision < excluded.revision OR (memos.revision = excluded.revision AND memos.source_hash != excluded.source_hash)`,
		instance, user, memo.Name, memo.State, memo.UpdateTime, memo.SourceHash, memo.ContentHash, string(payload), nowText(), memo.CreateTime, memo.Content, memo.Revision)
	if err != nil {
		return 0, err
	}
	count, err := result.RowsAffected()
	if err != nil || count == 0 {
		return 0, err
	}
	if err := syncMemoTags(tx, instance, user, memo.Name, memo.Tags); err != nil {
		return 0, err
	}
	if err := replaceSearchMemo(tx, s.Settings, memo); err != nil {
		return 0, err
	}
	if err := recordMemoChange(tx, instance, user, memo.Name, 0); err != nil {
		return 0, err
	}
	return int(count), nil
}

func (s *Store) deleteMemoTx(tx *sql.Tx, name string) (int, error) {
	instance, user := s.Settings.Memos.InstanceID, s.Settings.Memos.User
	result, err := tx.Exec("DELETE FROM memos WHERE instance_id = ? AND user_name = ? AND name = ?", instance, user, name)
	if err != nil {
		return 0, err
	}
	count, err := result.RowsAffected()
	if err != nil || count == 0 {
		return 0, err
	}
	if err := recordMemoChange(tx, instance, user, name, 1); err != nil {
		return 0, err
	}
	return int(count), nil
}

func (s *Store) Refresh(name string, memo *Memo) error {
	return s.RefreshContext(context.Background(), name, memo)
}

func (s *Store) RefreshContext(ctx context.Context, name string, memo *Memo) error {
	defer s.wakeBackground()
	return transactionContext(ctx, s.index, func(tx *sql.Tx) error {
		if memo == nil {
			count, err := s.deleteMemoTx(tx, name)
			if err != nil || count == 0 {
				return err
			}
			return s.advanceProjection(tx)
		}
		count, err := s.put(tx, *memo)
		if err != nil || count == 0 {
			return err
		}
		return s.advanceProjection(tx)
	})
}

func (s *Store) advanceProjection(tx *sql.Tx) error {
	_, err := tx.Exec("UPDATE projection_meta SET revision = revision + 1 WHERE instance_id = ?", s.Settings.Memos.InstanceID)
	return err
}

type MCPListFilter struct {
	Tags         []string
	Untagged     bool
	CreatedFrom  *time.Time
	CreatedUntil *time.Time
}

type indexNoteKey struct {
	Name       string
	UpdateTime string
}

type MCPTagSummary struct {
	TotalNotes    int        `json:"total_notes"`
	UntaggedNotes int        `json:"untagged_notes"`
	TotalTags     int        `json:"total_tags"`
	Tags          []TagCount `json:"tags"`
}

func (s *Store) projectionRevision(ctx context.Context) (int64, error) {
	var revision int64
	err := s.indexReader().QueryRowContext(ctx, `SELECT revision FROM projection_meta WHERE instance_id = ?`,
		s.Settings.Memos.InstanceID).Scan(&revision)
	return revision, err
}

func (s *Store) TagSummary(ctx context.Context, state string, limit int) (MCPTagSummary, error) {
	result := MCPTagSummary{Tags: []TagCount{}}
	tx, err := s.indexReader().BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	where := "m.instance_id = ? AND m.user_name = ?"
	args := []any{s.Settings.Memos.InstanceID, s.Settings.Memos.User}
	if state == "ALL" {
		where += " AND m.state IN ('NORMAL','ARCHIVED')"
	} else {
		where += " AND m.state = ?"
		args = append(args, state)
	}
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*),
		COALESCE(SUM(CASE WHEN NOT EXISTS (
			SELECT 1 FROM memo_tags mt WHERE mt.instance_id = m.instance_id AND mt.user_name = m.user_name AND mt.memo_name = m.name
		) THEN 1 ELSE 0 END), 0)
		FROM memos m WHERE `+where, args...).Scan(&result.TotalNotes, &result.UntaggedNotes); err != nil {
		return result, err
	}
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(DISTINCT mt.tag)
		FROM memo_tags mt
		JOIN memos m ON m.instance_id = mt.instance_id AND m.user_name = mt.user_name AND m.name = mt.memo_name
		WHERE `+where, args...).Scan(&result.TotalTags); err != nil {
		return result, err
	}
	tagArgs := append(slices.Clone(args), limit)
	rows, err := tx.QueryContext(ctx, `SELECT mt.tag, COUNT(*) AS cnt
		FROM memo_tags mt
		JOIN memos m ON m.instance_id = mt.instance_id AND m.user_name = mt.user_name AND m.name = mt.memo_name
		WHERE `+where+`
		GROUP BY mt.tag ORDER BY cnt DESC, mt.tag ASC LIMIT ?`, tagArgs...)
	if err != nil {
		return result, err
	}
	defer rows.Close()
	for rows.Next() {
		var item TagCount
		if err := rows.Scan(&item.Tag, &item.Count); err != nil {
			return result, err
		}
		result.Tags = append(result.Tags, item)
	}
	return result, rows.Err()
}

func (s *Store) PageKeysFiltered(ctx context.Context, state string, filter MCPListFilter, size int, cursor []string) ([]indexNoteKey, int64, error) {
	tx, err := s.indexReader().BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return nil, 0, err
	}
	defer tx.Rollback()
	var revision int64
	if err := tx.QueryRowContext(ctx, `SELECT revision FROM projection_meta WHERE instance_id = ?`,
		s.Settings.Memos.InstanceID).Scan(&revision); err != nil {
		return nil, 0, err
	}
	where := "m.instance_id = ? AND m.user_name = ?"
	args := []any{s.Settings.Memos.InstanceID, s.Settings.Memos.User}
	if state == "ALL" {
		where += " AND m.state IN ('NORMAL','ARCHIVED')"
	} else {
		where += " AND m.state = ?"
		args = append(args, state)
	}
	if filter.Untagged {
		where += " AND NOT EXISTS (SELECT 1 FROM memo_tags mt WHERE mt.instance_id = m.instance_id AND mt.user_name = m.user_name AND mt.memo_name = m.name)"
	}
	for _, tag := range filter.Tags {
		where += " AND EXISTS (SELECT 1 FROM memo_tags mt WHERE mt.instance_id = m.instance_id AND mt.user_name = m.user_name AND mt.memo_name = m.name AND mt.tag = ?)"
		args = append(args, tag)
	}
	for _, bound := range []struct {
		value *time.Time
		op    string
	}{{filter.CreatedFrom, ">="}, {filter.CreatedUntil, "<"}} {
		if bound.value == nil {
			continue
		}
		where += " AND (julianday(substr(m.create_time, 1, 19)), CAST(substr(m.create_time, 21, 6) AS INTEGER)) " + bound.op + " (julianday(?), ?)"
		args = append(args, bound.value.UTC().Truncate(time.Second).Format(time.RFC3339),
			(bound.value.Nanosecond()+999)/1000)
	}
	if len(cursor) == 2 {
		where += " AND (m.update_time, m.name) < (?, ?)"
		args = append(args, cursor[0], cursor[1])
	}
	args = append(args, size)
	rows, err := tx.QueryContext(ctx, "SELECT m.name, m.update_time FROM memos m WHERE "+where+" ORDER BY m.update_time DESC, m.name DESC LIMIT ?", args...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	result := []indexNoteKey{}
	for rows.Next() {
		var key indexNoteKey
		if err := rows.Scan(&key.Name, &key.UpdateTime); err != nil {
			return nil, 0, err
		}
		result = append(result, key)
	}
	return result, revision, rows.Err()
}

func (s *Store) Page(state string, size int, cursor []string) ([]Memo, error) {
	where := "instance_id = ? AND user_name = ?"
	args := []any{s.Settings.Memos.InstanceID, s.Settings.Memos.User}
	if state == "ALL" {
		where += " AND state IN ('NORMAL','ARCHIVED')"
	} else {
		where += " AND state = ?"
		args = append(args, state)
	}
	if len(cursor) == 2 {
		where += " AND (update_time, name) < (?, ?)"
		args = append(args, cursor[0], cursor[1])
	}
	args = append(args, size)
	rows, err := s.indexReader().Query("SELECT payload_json FROM memos WHERE "+where+" ORDER BY update_time DESC, name DESC LIMIT ?", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := []Memo{}
	for rows.Next() {
		var data []byte
		if err := rows.Scan(&data); err != nil {
			return nil, err
		}
		memo, err := decodeMemo(data)
		if err != nil {
			return nil, err
		}
		result = append(result, memo)
	}
	return result, rows.Err()
}
