package moerise

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"sync"
	"time"
)

type startupConfig struct {
	Web          WebConfig
	Memos        MemosConfig
	AccessTokens []AccessToken
}

type App struct {
	startup       startupConfig
	Store         *Store
	Source        Source
	Records       *RecordService
	Reviews       *ReviewService
	Search        *SearchService
	Map           *MapService
	Feishu        *FeishuService
	Notifications *NotificationService
	Vector        *VectorIndexService
	Notes         *NoteService
	Sessions      legacyClientSessions
	localSessions *localSessions
	closers       []func()
	closeOnce     sync.Once
	runtimeMu     sync.RWMutex
}

func newApp(settings Settings, store *Store, source Source) *App {
	settings = productSettings(store.Settings).apply(settings)
	a := &App{startup: startupConfig{Web: settings.Web, Memos: settings.Memos, AccessTokens: settings.AccessTokens},
		Store: store, Source: source}
	store.runtimeMu = &a.runtimeMu
	store.embedding = newEmbeddingGeneration(0)
	a.Notes = NewNoteService(settings, store, source)
	a.Records, a.Reviews = NewRecordService(store, source), NewReviewService(store, source)
	a.Search = NewSearchService(store, source, nil)
	a.Map = NewMapService(store)
	a.Notifications = NewNotificationService(store, a.Reviews, nil)
	a.Feishu = NewFeishuService(store, source, a.Records, a.Notifications)
	a.Notifications.resetTransport(store.deliveryChannel(), a.Feishu)
	a.Notifications.channelTransport = a.notificationTransport
	a.closers = append(a.closers, a.closeRuntime)
	return a
}

// OpenApp 负责 serve 使用的写锁、数据库和网络资源。
func OpenApp(settings Settings) (_ *App, result error) {
	var err error
	if err := settings.loadBinding(); err != nil {
		return nil, err
	}
	settings.Memos.PublicURL = ""
	settings.Memos.Token = ""
	settings, err = loadPersistedProduct(settings)
	if err != nil {
		return nil, err
	}
	if err := settings.Validate(); err != nil {
		return nil, err
	}
	var cleanup []func()
	defer func() {
		if result != nil {
			for i := len(cleanup) - 1; i >= 0; i-- {
				cleanup[i]()
			}
		}
	}()
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		return nil, err
	}
	cleanup = append(cleanup, func() { _ = lock.Close() })
	store, err := NewStore(settings)
	if err != nil {
		return nil, err
	}
	cleanup = append(cleanup, func() { _ = store.Close() })
	if err := store.recoverNativeProjection(context.Background()); err != nil {
		return nil, err
	}
	if err := store.collectOrphanAttachments(context.Background()); err != nil {
		return nil, err
	}
	if err := store.resetTransfers(); err != nil {
		return nil, err
	}
	source := nativeSource{store}
	a := newApp(settings, store, source)
	cleanup = append(cleanup, a.closers...)
	settings = store.Settings
	if settings.Embedding.Enabled {
		provider, err := NewEmbeddingProvider(settings.Embedding)
		if err != nil {
			return nil, err
		}
		a.Search.Provider = provider
		a.Vector = NewVectorIndexService(store, source, provider)
	}
	if settings.Web.Enabled {
		sessions, err := newLocalSessions(store)
		if err != nil {
			return nil, err
		}
		a.localSessions = sessions
	}
	a.closers = cleanup
	return a, nil
}

func (a *App) Close() {
	a.closeOnce.Do(func() {
		for i := len(a.closers) - 1; i >= 0; i-- {
			a.closers[i]()
		}
	})
}

func (a *App) Run(ctx context.Context, server *http.Server) error {
	workerCtx, cancel := context.WithCancel(context.Background())
	defer cancel()
	type outcome struct {
		name string
		err  error
	}
	done := make(chan outcome, 7)
	var workers sync.WaitGroup
	start := func(name string, run func(context.Context) error) {
		workers.Go(func() { done <- outcome{name, run(workerCtx)} })
	}
	if _, native := a.Source.(nativeSource); native {
		mode, err := a.Store.instanceMode(ctx)
		if err != nil {
			return err
		}
		if mode == "ready" {
			start("trash cleanup", a.Store.runTrashCleanup)
			start("channels", a.RunChannels)
			start("vector index", a.runVector)
			start("stars", a.runMap)
			start("layout health", a.Map.monitorLayout)
		}
	} else {
		start("channels", a.RunChannels)
		start("vector index", a.runVector)
		start("stars", a.runMap)
		start("layout health", a.Map.monitorLayout)
	}
	go func() { done <- outcome{"HTTP", server.ListenAndServe()} }()
	var result error
	select {
	case <-ctx.Done():
	case stopped := <-done:
		if stopped.err != nil && !errors.Is(stopped.err, http.ErrServerClosed) && !errors.Is(stopped.err, context.Canceled) {
			result = fmt.Errorf("%s stopped: %w", stopped.name, stopped.err)
		}
	}
	shutdownCtx, stop := context.WithTimeout(context.Background(), 30*time.Second)
	defer stop()
	if err := server.Shutdown(shutdownCtx); err != nil {
		_ = server.Close()
		if result == nil {
			result = err
		}
	}
	cancel()
	workers.Wait()
	return result
}
