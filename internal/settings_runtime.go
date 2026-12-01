package moerise

import (
	"context"
	"errors"
	"log/slog"
	"reflect"
	"sync"
	"time"
)

type runtimeReadKey struct{}

func (s *Store) runtimeReadContext(ctx context.Context) context.Context {
	return context.WithValue(ctx, runtimeReadKey{}, s.runtimeMu)
}

func releaseRuntimeRead(ctx context.Context) func() {
	if lock, ok := ctx.Value(runtimeReadKey{}).(*sync.RWMutex); ok && lock != nil {
		lock.RUnlock()
		return lock.RLock
	}
	return func() {}
}

type embeddingGeneration struct {
	id      uint64
	ctx     context.Context
	cancel  context.CancelFunc
	mu      sync.Mutex
	users   int
	retired EmbeddingProvider
}

func newEmbeddingGeneration(id uint64) *embeddingGeneration {
	ctx, cancel := context.WithCancel(context.Background())
	return &embeddingGeneration{id: id, ctx: ctx, cancel: cancel}
}

func (g *embeddingGeneration) retain() func() {
	if g == nil {
		return func() {}
	}
	g.mu.Lock()
	g.users++
	g.mu.Unlock()
	return func() {
		g.mu.Lock()
		defer g.mu.Unlock()
		g.users--
		if g.users == 0 && g.retired != nil {
			g.retired.Close()
			g.retired = nil
		}
	}
}

func (g *embeddingGeneration) retire(provider EmbeddingProvider) {
	g.cancel()
	g.mu.Lock()
	defer g.mu.Unlock()
	if provider == nil {
		return
	}
	if g.users == 0 {
		provider.Close()
	} else {
		g.retired = provider
	}
}

func (s *Store) embed(ctx context.Context, provider EmbeddingProvider, texts []string, purpose EmbeddingPurpose) (EmbeddingResult, error) {
	generation := s.embedding
	defer generation.retain()()
	result, err := func() (EmbeddingResult, error) {
		defer releaseRuntimeRead(ctx)()
		return provider.Embed(ctx, texts, purpose)
	}()
	if purpose == EmbeddingDocument && generation != nil && generation.ctx.Err() != nil {
		return EmbeddingResult{}, context.Canceled
	}
	return result, err
}

func (s *Store) lockRuntime() func() {
	if s.runtimeMu == nil {
		return func() {}
	}
	s.runtimeMu.RLock()
	return s.runtimeMu.RUnlock
}

func closeChannel(events *FeishuService, transport NotificationTransport) {
	if events != nil {
		if client, ok := events.Client.(*FeishuClient); ok {
			client.http.CloseIdleConnections()
		}
	}
	if delivery, ok := transport.(*FeishuDelivery); ok {
		delivery.http.CloseIdleConnections()
		if client, ok := delivery.images.(*FeishuClient); ok {
			client.http.CloseIdleConnections()
		}
	}
	if delivery, ok := transport.(*TelegramDelivery); ok {
		delivery.http.CloseIdleConnections()
	}
}

func (a *App) closeRuntime() {
	a.Notifications.closeResolvedTransports()
	a.Store.embedding.retire(a.Search.Provider)
	closeChannel(a.Feishu, a.Notifications.Transport)
}

func (a *App) UpdateSettings(ctx context.Context, update SettingsUpdate) (SettingsView, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	ticker := time.NewTicker(10 * time.Millisecond)
	defer ticker.Stop()
	for !a.runtimeMu.TryLock() {
		select {
		case <-ctx.Done():
			return SettingsView{}, failure("SETTINGS_BUSY", "Active operations are still using the settings; retry later", 503, true)
		case <-ticker.C:
		}
	}
	defer a.runtimeMu.Unlock()
	if err := ctx.Err(); err != nil {
		return SettingsView{}, err
	}
	settings, err := a.Store.prepareSettings(update)
	if err != nil {
		return SettingsView{}, err
	}
	replacements, err := a.prepareRuntime(settings)
	if err != nil {
		return SettingsView{}, err
	}
	settings.daily = a.Store.dailyTransition(settings, time.Now())
	if err := a.Store.saveRuntimeSettings(ctx, &settings); err != nil {
		replacements.close()
		return SettingsView{}, err
	}
	a.installRuntime(settings, replacements)
	return a.Store.settingsView(), nil
}

func (s *Store) saveRuntimeSettings(ctx context.Context, settings *Settings) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := s.retainNotificationChannels(settings); err != nil {
		return err
	}
	return s.persistSettings(*settings)
}

func (s *Store) dailyTransition(settings Settings, now time.Time) *dailySettings {
	old := s.Settings
	if old.daily != nil && now.Before(old.daily.Until) {
		return old.daily
	}
	if old.Timezone != settings.Timezone || !reflect.DeepEqual(old.Review, settings.Review) ||
		!reflect.DeepEqual(old.Notifications.Clocks(), settings.Notifications.Clocks()) {
		location, _ := time.LoadLocation(old.Timezone)
		day := now.In(location)
		until := time.Date(day.Year(), day.Month(), day.Day()+1, 0, 0, 0, 0, location)
		return &dailySettings{old.Timezone, old.Review, old.Notifications, until, s.productVersion}
	}
	return nil
}

type runtimeReplacements struct {
	embeddingChanged, channelChanged bool
	embedding                        EmbeddingProvider
	events                           *FeishuService
	transport                        NotificationTransport
}

func (a *App) prepareRuntime(settings Settings) (*runtimeReplacements, error) {
	old := a.Store.Settings
	replacements := &runtimeReplacements{
		embeddingChanged: !reflect.DeepEqual(old.Embedding, settings.Embedding),
		channelChanged:   !reflect.DeepEqual(old.Channel, settings.Channel),
	}
	var err error
	if replacements.embeddingChanged && settings.Embedding.Enabled {
		replacements.embedding, err = NewEmbeddingProvider(settings.Embedding)
		if err != nil {
			replacements.close()
			return nil, err
		}
	}
	if replacements.channelChanged {
		replacements.events = newFeishuService(settings.Channel, a.Store, a.Source, a.Records, a.Notifications)
		replacements.transport = newNotificationTransport(a.Store.channelForDelivery(settings.Channel), a.Store, a.Reviews, replacements.events)
	}
	return replacements, nil
}

func (a *App) installRuntime(settings Settings, replacements *runtimeReplacements) {
	if (replacements.embeddingChanged || a.Store.Settings.Stargazing.Enabled != settings.Stargazing.Enabled ||
		a.Store.Settings.Timezone != settings.Timezone) && a.Map != nil {
		a.Map.Reset()
	}
	oldChannel := a.Store.Settings.Channel
	if feishuReceiverConfig(oldChannel) != feishuReceiverConfig(settings.Channel) {
		a.Store.botStates.Delete([2]string{"feishu-app", configured(oldChannel.AppID)})
		a.Store.feishuGeneration++
	}
	a.Store.Settings, a.Notes.Settings = settings, settings
	if replacements.embeddingChanged {
		old := a.Store.embedding
		a.Store.embedding = newEmbeddingGeneration(old.id + 1)
		old.retire(a.Search.Provider)
		a.Search.Provider = replacements.embedding
		a.Search.mu.Lock()
		a.Search.matrix = nil
		a.Search.mu.Unlock()
		a.Vector = nil
		if a.Search.Provider != nil {
			a.Vector = NewVectorIndexService(a.Store, a.Source, a.Search.Provider)
		}
	}
	if replacements.channelChanged {
		a.Notifications.closeResolvedTransports()
		closeChannel(a.Feishu, a.Notifications.Transport)
		a.Feishu, a.Notifications.Transport = replacements.events, replacements.transport
		a.Notifications.transportKey = a.Notifications.channelKey()
	}
	a.Store.wakeBackground()
}

func feishuReceiverConfig(channel ChannelConfig) [6]string {
	return [6]string{channel.feishuMode(), configured(channel.AppID), configured(channel.AppSecret),
		configured(channel.VerificationToken), configured(channel.EncryptKey), configured(channel.UserOpenID)}
}

func (r *runtimeReplacements) close() {
	if r.embedding != nil {
		r.embedding.Close()
	}
	closeChannel(r.events, r.transport)
}

func runtimePause(ctx context.Context, delay time.Duration) error {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func (a *App) runVector(ctx context.Context) error {
	delay := time.Duration(0)
	for {
		if err := runtimePause(ctx, delay); err != nil {
			return err
		}
		worked, retry, err := a.vectorStep(ctx)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		switch {
		case errors.Is(err, context.Canceled):
			delay = 0
		case err != nil:
			slog.Warn("vector indexing failed", "code", errorCode(err))
			delay = retry
		case worked:
			delay = 0
		default:
			if err := waitRuntime(ctx, a.Store.vectorWake, time.Time{}); err != nil {
				return err
			}
			delay = 0
		}
		if worked {
			select {
			case a.Store.mapWake <- struct{}{}:
			default:
			}
		}
	}
}

func (a *App) vectorStep(ctx context.Context) (bool, time.Duration, error) {
	unlockBackground, err := a.Store.lockBackground(ctx)
	if err != nil {
		return false, 0, err
	}
	defer unlockBackground()
	defer a.Store.lockRuntime()()
	retry := time.Duration(a.Store.Settings.Sync.RetrySeconds) * time.Second
	if a.Vector == nil {
		return false, retry, nil
	}
	generation := a.Store.embedding
	job, cancel := context.WithCancel(a.Store.runtimeReadContext(ctx))
	stop := context.AfterFunc(generation.ctx, cancel)
	defer stop()
	defer cancel()
	worked, err := a.Vector.step(job)
	if generation.ctx.Err() != nil {
		return false, retry, context.Canceled
	}
	return worked, retry, err
}
