package moerise

import (
	"context"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"
)

func TestAppSharesServicesAndClosesOnce(t *testing.T) {
	settings := testSettings(t)
	settings.Channel.Kind = "feishu-app"
	settings.Web.StateEncryptionKey = nativeTestSettings(t).Web.StateEncryptionKey
	appID := "app-test"
	settings.Channel.AppID = &appID
	settings.Channel.AppSecret = new("application-secret")
	app := openTestApp(t, settings)
	api, err := NewAPI(app)
	if err != nil {
		t.Fatal(err)
	}
	if api.App != app || app.Feishu == nil ||
		app.Feishu.Records != app.Records ||
		app.Feishu.Notifications != app.Notifications ||
		app.Notes.Store != app.Store {
		t.Fatal("entry points do not share the application services")
	}
	var order []int
	app.closers = append(app.closers, func() { order = append(order, 1) }, func() { order = append(order, 2) })
	app.Close()
	app.Close()
	if !slices.Equal(order, []int{2, 1}) {
		t.Fatalf("resource close order: %v", order)
	}
}

func TestAppListenerFailureStopsWorkers(t *testing.T) {
	settings := testSettings(t)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	app := openTestApp(t, settings)
	done := make(chan error, 1)
	go func() { done <- app.Run(context.Background(), &http.Server{Addr: listener.Addr().String()}) }()
	select {
	case err := <-done:
		if err == nil {
			t.Fatalf("failed listener left a worker alive: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("failed listener did not stop the application")
	}
}

func TestAppConstructionFailureReleasesWriter(t *testing.T) {
	settings := testSettings(t)
	if err := os.WriteFile(settings.IndexDir, []byte("not a directory"), 0600); err != nil {
		t.Fatal(err)
	}
	if app, err := OpenApp(settings); err == nil {
		app.Close()
		t.Fatal("database construction unexpectedly succeeded")
	}
	lock, err := AcquireWriter(settings.StateDir)
	if err != nil {
		t.Fatalf("failed construction retained writer lock: %v", err)
	}
	_ = lock.Close()
}

func TestAppOrphanCleanupFollowsListenerAndStopsWithContext(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	directory := app.Store.attachmentDirectory()
	if err := os.MkdirAll(directory, 0700); err != nil {
		t.Fatal(err)
	}
	orphan := filepath.Join(directory, ".partial-orphan")
	if err := os.WriteFile(orphan, []byte("old"), 0600); err != nil {
		t.Fatal(err)
	}
	app.Store.noteMu.Lock()
	unlock := sync.OnceFunc(app.Store.noteMu.Unlock)
	t.Cleanup(unlock)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	done := make(chan error, 1)
	go func() {
		done <- app.Serve(ctx, listener, &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusNoContent)
		})})
	}()
	client := &http.Client{Timeout: 3 * time.Second}
	response, err := client.Get("http://" + listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if response.StatusCode != http.StatusNoContent {
		t.Fatalf("listener status: %d", response.StatusCode)
	}
	cancel()
	for deadline := time.Now().Add(3 * time.Second); ; {
		conn, err := net.DialTimeout("tcp", listener.Addr().String(), 100*time.Millisecond)
		if err != nil {
			break
		}
		_ = conn.Close()
		if time.Now().After(deadline) {
			t.Fatal("listener did not stop")
		}
		time.Sleep(time.Millisecond)
	}
	unlock()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("shutdown did not join cleanup")
	}
	if _, err := os.Stat(orphan); err != nil {
		t.Fatalf("canceled cleanup removed an attachment: %v", err)
	}
}
