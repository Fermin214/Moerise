package moerise

import (
	"bytes"
	"context"
	"database/sql"
	"errors"
	"sync"
	"time"

	"github.com/segmentio/encoding/json"
)

const mapRequestTimeout = 55 * time.Second

type boughCacheKey struct {
	instance, user, generation, timezone, date string
	revision, vectorRevision                   int64
	epoch                                      uint64
}

type boughCache struct {
	key      boughCacheKey
	response MapResponse
	body     boughJSON
}

type boughJSON []byte

func encodeBough(response *MapResponse) boughJSON {
	snapshot := *response
	snapshot.LayoutVersion = ""
	snapshot.GeneratedAt = ""
	encoded, _ := json.Marshal(snapshot)
	if snapshot.Status == "disabled" {
		return encoded
	}
	response.LayoutVersion = hashBytes(encoded)
	const field = `"layout_version":"`
	at := bytes.Index(encoded, []byte(field)) + len(field)
	generated, _ := json.Marshal(response.GeneratedAt)
	body := make([]byte, 0, len(encoded)+64+len(generated)+16)
	body = append(body, encoded[:at]...)
	body = append(body, response.LayoutVersion...)
	body = append(body, `","generated_at":`...)
	body = append(body, generated...)
	body = append(body, encoded[at+1:]...)
	return body
}

type MapService struct {
	Store *Store
	mu    sync.Mutex
	epoch uint64
	cache *boughCache
}

func NewMapService(store *Store) *MapService {
	return &MapService{Store: store}
}

func mapRequestError(ctx context.Context, err error) error {
	if errors.Is(ctx.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded) {
		return failure("MAP_RESOURCE_LIMIT", "Map request exceeded its time budget; retry later", 503, true)
	}
	return err
}

func (s *MapService) Read(ctx context.Context) (MapResponse, error) {
	return s.readAt(ctx, time.Now())
}

func (s *MapService) readAt(ctx context.Context, now time.Time) (_ MapResponse, result error) {
	snapshot, err := s.snapshotAt(ctx, now)
	if err != nil {
		return MapResponse{}, err
	}
	return snapshot.response, nil
}

func (s *MapService) snapshotAt(ctx context.Context, now time.Time) (_ *boughCache, result error) {
	ctx, cancel := context.WithTimeout(ctx, mapRequestTimeout)
	defer cancel()
	defer func() { result = mapRequestError(ctx, result) }()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	settings := s.Store.Settings
	if !settings.Stargazing.Enabled {
		response := newBoughResponse("disabled")
		response.DisabledReason = "stargazing"
		return &boughCache{response: response, body: encodeBough(&response)}, nil
	}
	location, err := time.LoadLocation(settings.Timezone)
	if err != nil {
		return nil, err
	}
	now = now.In(location)
	s.mu.Lock()
	epoch, cached := s.epoch, s.cache
	s.mu.Unlock()
	key := boughCacheKey{instance: settings.Memos.InstanceID, user: settings.Memos.User,
		timezone: settings.Timezone, date: now.Format(time.DateOnly), epoch: epoch}
	tx, err := s.Store.indexReader().BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if err := readBoughRevision(ctx, tx, &key, settings.Embedding); err != nil {
		return nil, err
	}
	if cached != nil && cached.key == key {
		return cached, ctx.Err()
	}
	documents, err := readBoughDocuments(ctx, tx, key, location, settings.Embedding.Dimensions)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	response := boughGeometry(documents, key, now)
	body := encodeBough(&response)
	snapshot := &boughCache{key, response, body}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	s.mu.Lock()
	if s.epoch == epoch && s.cache == cached {
		s.cache = snapshot
	}
	s.mu.Unlock()
	return snapshot, nil
}

func (s *MapService) Rebuild(ctx context.Context) error {
	if !s.Store.Settings.Stargazing.Enabled {
		return failure("STARGAZING_DISABLED", "Enable Bough before refreshing it", 409, false)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	s.mu.Lock()
	s.epoch++
	s.cache = nil
	s.mu.Unlock()
	return nil
}
