//go:build windows

package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"sync"
	"time"

	"moerise/cmd/moerise-desktop/internal/desktop"
	moerise "moerise/internal"
	"moerise/web"
)

type readyListener struct {
	net.Listener
	ready chan struct{}
	once  sync.Once
}

func (listener *readyListener) Accept() (net.Conn, error) {
	listener.once.Do(func() { close(listener.ready) })
	return listener.Listener.Accept()
}

type localService struct {
	*moerise.DesktopCore
	cancel context.CancelFunc
	done   chan struct{}
	err    error
}

func startLocalService(root string, lan moerise.DesktopLANConfig, persist func(moerise.DesktopLANConfig) error) (*localService, error) {
	moerise.ConfigureRuntime()
	core, err := moerise.OpenDesktopCore(root)
	if err != nil {
		return nil, err
	}
	api, err := moerise.NewHandler(core.App)
	if err != nil {
		core.Close()
		return nil, err
	}
	core.StartLAN(api, lan, persist)
	ctx, cancel := context.WithCancel(context.Background())
	context.AfterFunc(ctx, core.StopLAN)
	service := &localService{DesktopCore: core, cancel: cancel, done: make(chan struct{})}
	listener := &readyListener{Listener: core.Listener, ready: make(chan struct{})}
	server := &http.Server{
		Handler: core.WrapHandler(web.Handler("", api)), ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout: 30 * time.Second, WriteTimeout: 120 * time.Second, IdleTimeout: 60 * time.Second,
	}
	go func() {
		service.err = core.App.Serve(ctx, listener, server)
		cancel()
		core.Close()
		close(service.done)
	}()
	select {
	case <-listener.ready:
		return service, nil
	case <-service.done:
		cancel()
		return nil, errors.Join(errors.New("本机服务未能启动"), service.err)
	}
}

func (service *localService) stop() error {
	service.cancel()
	<-service.done
	return service.err
}

func (service *localService) running() bool {
	if service == nil {
		return false
	}
	select {
	case <-service.done:
		return false
	default:
		return true
	}
}

func (host *desktopHost) localLANConfig() moerise.DesktopLANConfig {
	host.settingsMu.Lock()
	defer host.settingsMu.Unlock()
	if host.savedSettings.LAN != nil {
		return *host.savedSettings.LAN
	}
	return moerise.DesktopLANConfig{}
}

func (host *desktopHost) saveLANConfig(config moerise.DesktopLANConfig) error {
	host.settingsMu.Lock()
	defer host.settingsMu.Unlock()
	next := host.savedSettings
	next.LAN = &config
	if err := desktop.SaveSettings(host.paths.DesktopConfig, next); err != nil {
		return err
	}
	host.savedSettings = next
	return nil
}
