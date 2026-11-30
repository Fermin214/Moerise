package moerise

import (
	"context"
	"database/sql"
	"log/slog"
	"sync/atomic"
	"time"
)

type SyncService struct {
	Store         *Store
	Source        Source
	alive         atomic.Bool
	onAuthFailure func()
}

func NewSyncService(store *Store, source Source) *SyncService {
	return &SyncService{Store: store, Source: source}
}

func (s *SyncService) scan(ctx context.Context, run, job string, since *int64) error {
	for _, state := range []string{"NORMAL", "ARCHIVED"} {
		token, visited := "", map[string]bool{}
		for page := 0; ; page++ {
			if err := ctx.Err(); err != nil {
				return err
			}
			if page >= s.Store.Settings.Memos.MaxPages {
				return upstreamError("PAGINATION_LIMIT", "Memos pagination exceeded the configured limit")
			}
			memos, next, err := s.Source.(interface {
				ListPage(context.Context, string, *int64, string) ([]Memo, string, error)
			}).ListPage(ctx, state, since, token)
			if err != nil {
				return err
			}
			if err := s.Store.Stage(run, memos); err != nil {
				return err
			}
			if err := s.Store.Heartbeat(job); err != nil {
				return err
			}
			if next == "" {
				break
			}
			if visited[next] {
				return upstreamError("PAGINATION_LOOP", "Memos repeated a pagination token")
			}
			visited[next], token = true, next
		}
	}
	return nil
}

func (s *SyncService) handleSourceError(err error) error {
	if err == nil {
		return nil
	}
	code := errorCode(err)
	if (code == "UPSTREAM_AUTH" || code == "IDENTITY_MISMATCH" || code == "ACCOUNT_NOT_BOUND") && s.onAuthFailure != nil {
		s.onAuthFailure()
	}
	return err
}

func (s *SyncService) Sync(ctx context.Context, job Job) (map[string]any, error) {
	unlock, err := s.Store.lockBackground(ctx)
	if err != nil {
		return nil, err
	}
	defer unlock()
	version, err := s.Source.Identity(ctx)
	if err != nil {
		return nil, s.handleSourceError(err)
	}
	if err := s.Store.SourceHealth(true, "", version); err != nil {
		return nil, err
	}
	state, err := s.Store.Status()
	if err != nil {
		return nil, err
	}
	full := job.Mode == "full" || state.Watermark == nil
	started, run := time.Now().UTC(), newID()
	startSeq, err := s.Store.MaxChangeSeq()
	if err != nil {
		return nil, err
	}
	var since *int64
	if !full {
		watermark, err := time.Parse(time.RFC3339Nano, *state.Watermark)
		if err != nil {
			return nil, err
		}
		value := watermark.Unix() - int64(s.Store.Settings.Sync.OverlapSeconds)
		since = &value
	}
	defer s.Store.DiscardScan(run)
	restartedAtMinimum := false
	for {
		err := s.scan(ctx, run, job.ID, since)
		if err == nil && full {
			catchup := started.Unix() - int64(s.Store.Settings.Sync.OverlapSeconds)
			err = s.scan(ctx, run, job.ID, &catchup)
		}
		if err == errMemosPaginationRestartAtMinimum {
			if restartedAtMinimum {
				return nil, errMemosResponseTooLarge
			}
			restartedAtMinimum = true
		} else if err != errMemosPaginationRestart {
			if err != nil {
				return nil, s.handleSourceError(err)
			}
			break
		}
		// 重扫包含全量与追补两遍；清除旧暂存，避免发布重试前已删除的笔记。
		if err := s.Store.DiscardScan(run); err != nil {
			return nil, err
		}
	}
	absent := map[string]bool{}
	if full {
		names, err := s.Store.Names()
		if err != nil {
			return nil, err
		}
		staged, err := s.Store.StagedNames(run)
		if err != nil {
			return nil, err
		}
		for name := range names {
			if staged[name] {
				continue
			}
			fresh, err := s.Source.Get(ctx, name)
			if err != nil {
				return nil, s.handleSourceError(err)
			}
			if fresh == nil {
				absent[name] = true
			} else if err := s.Store.Stage(run, []Memo{*fresh}); err != nil {
				return nil, err
			}
			if err := s.Store.Heartbeat(job.ID); err != nil {
				return nil, err
			}
		}
	}
	if _, err := s.Source.Identity(ctx); err != nil {
		return nil, s.handleSourceError(err)
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	// Publish first: an interrupted watermark update must replay an already complete scan.
	result, err := s.Store.PublishScan(run, absent, startSeq)
	if err != nil {
		return nil, err
	}
	if err := s.Store.Advance(started.Format("2006-01-02T15:04:05.000000+00:00"), full); err != nil {
		return nil, err
	}
	if full {
		result["mode"] = "full"
	} else {
		result["mode"] = "incremental"
	}
	return result, nil
}

func (s *SyncService) Schedule() error {
	var pending bool
	if err := s.Store.state.QueryRow(`SELECT EXISTS(SELECT 1 FROM jobs WHERE instance_id=? AND status='pending')`, s.Store.Settings.Memos.InstanceID).Scan(&pending); err != nil || pending {
		return err
	}
	state, err := s.Store.Status()
	if err != nil {
		return err
	}
	age := func(value *string) time.Duration {
		if value == nil {
			return time.Duration(1<<63 - 1)
		}
		parsed, err := time.Parse(time.RFC3339Nano, *value)
		if err != nil {
			return time.Duration(1<<63 - 1)
		}
		return time.Since(parsed)
	}
	if age(state.LastFull) >= time.Duration(s.Store.Settings.Sync.FullSeconds)*time.Second {
		_, err = s.Store.Enqueue("full", false)
	} else if age(state.LastIncremental) >= time.Duration(s.Store.Settings.Sync.PollSeconds)*time.Second {
		_, err = s.Store.Enqueue("incremental", false)
	}
	return err
}

func (s *SyncService) Run(ctx context.Context) error {
	s.alive.Store(true)
	defer s.alive.Store(false)
	unlock := s.Store.lockRuntime()
	_, err := s.Store.Enqueue("full", false)
	unlock()
	if err != nil {
		return err
	}
	for ctx.Err() == nil {
		unlock := s.Store.lockRuntime()
		worked, err := s.runOne(ctx)
		unlock()
		if err != nil {
			return err
		}
		if worked {
			continue
		}
		unlock = s.Store.lockRuntime()
		next, err := s.deadline()
		unlock()
		if err != nil {
			return err
		}
		if err := waitRuntime(ctx, s.Store.syncWake, next); err != nil {
			return err
		}
	}
	return ctx.Err()
}

func (s *SyncService) deadline() (time.Time, error) {
	var available sql.NullFloat64
	if err := s.Store.state.QueryRow(`SELECT MIN(available_at) FROM jobs WHERE instance_id=? AND status='pending'`, s.Store.Settings.Memos.InstanceID).Scan(&available); err != nil {
		return time.Time{}, err
	}
	if available.Valid {
		return time.UnixMilli(int64(available.Float64 * 1000)), nil
	}
	state, err := s.Store.Status()
	if err != nil {
		return time.Time{}, err
	}
	if state.LastFull == nil || state.LastIncremental == nil {
		return time.Now(), nil
	}
	full, err := time.Parse(time.RFC3339Nano, *state.LastFull)
	if err != nil {
		return time.Time{}, err
	}
	incremental, err := time.Parse(time.RFC3339Nano, *state.LastIncremental)
	if err != nil {
		return time.Time{}, err
	}
	next := full.Add(time.Duration(s.Store.Settings.Sync.FullSeconds) * time.Second)
	poll := incremental.Add(time.Duration(s.Store.Settings.Sync.PollSeconds) * time.Second)
	if poll.Before(next) {
		next = poll
	}
	return next, nil
}

func (s *SyncService) runOne(ctx context.Context) (bool, error) {
	if err := s.Schedule(); err != nil {
		return false, err
	}
	job, err := s.Store.Claim()
	if err != nil || job == nil {
		return false, err
	}
	result, err := s.Sync(ctx, *job)
	if ctx.Err() != nil {
		return false, ctx.Err()
	}
	if err != nil {
		code := errorCode(err)
		if healthErr := s.Store.SourceHealth(false, code, ""); healthErr != nil {
			return false, healthErr
		}
		if retryErr := s.Store.Retry(*job, code); retryErr != nil {
			return false, retryErr
		}
		slog.Warn("sync failed", "code", code, "job", job.ID)
	} else {
		if err := s.Store.Complete(job.ID, result); err != nil {
			return false, err
		}
		slog.Info("sync succeeded", "mode", result["mode"], "observed", result["observed"], "changed", result["changed"], "removed", result["removed"])
	}
	return true, nil
}
