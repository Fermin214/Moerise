//go:build windows

package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"runtime"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
	"unsafe"

	"github.com/wailsapp/go-webview2/webviewloader"
	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"github.com/wailsapp/wails/v3/pkg/w32"
	"golang.org/x/sys/windows"
)

func TestNativeDesktopLifecycle(t *testing.T) {
	if os.Getenv("MOERISE_TEST_WEBVIEW2") != "1" {
		t.Skip("requires an interactive Windows desktop with WebView2")
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if err := windows.CoInitializeEx(0, windows.COINIT_APARTMENTTHREADED); err != nil && !errors.Is(err, syscall.Errno(windows.S_FALSE)) {
		t.Fatal(err)
	}
	defer windows.CoUninitialize()
	if version, err := webviewloader.GetAvailableCoreWebView2BrowserVersionString(""); err != nil || version == "" {
		t.Fatalf("WebView2 Runtime = %q, %v", version, err)
	}

	var workspaceLoads, attachmentLoads atomic.Int32
	const workspacePath = "/workspace"
	const attachmentPath = "/api/app/v1/notes/note_1/attachments/picture-1/content"
	mux := http.NewServeMux()
	mux.HandleFunc("/bootstrap", func(response http.ResponseWriter, request *http.Request) {
		http.Redirect(response, request, workspacePath, http.StatusSeeOther)
	})
	mux.HandleFunc(workspacePath, func(response http.ResponseWriter, _ *http.Request) {
		workspaceLoads.Add(1)
		response.Header().Set("Content-Type", "text/html")
		response.Header().Set("Cache-Control", "no-store")
		fmt.Fprint(response, `<p id="anchor">Workspace</p><script>window.__moeriseHasUnsavedChanges=()=>false</script>`)
	})
	mux.HandleFunc(attachmentPath, func(response http.ResponseWriter, _ *http.Request) {
		attachmentLoads.Add(1)
		response.Header().Set("Content-Type", "image/svg+xml")
		response.Header().Set("Cache-Control", "no-store")
		fmt.Fprint(response, `<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect width="20" height="20"/></svg>`)
	})
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)

	host := &desktopHost{}
	host.app = application.New(application.Options{
		Name: "Moerise WebView2 regression",
		Windows: application.WindowsOptions{
			DisableQuitOnLastWindowClosed: true,
			WebviewUserDataPath:           t.TempDir(),
			WndProcInterceptor:            host.windowMessage,
		},
		Assets:            application.AssetOptions{Handler: http.HandlerFunc(desktopPage), DisableLogging: true},
		ShouldQuit:        host.shouldQuit,
		OnShutdown:        host.shutdown,
		RawMessageHandler: host.receiveMessage,
	})
	host.window = host.app.Window.NewWithOptions(application.WebviewWindowOptions{URL: startingPage, Hidden: true})
	host.window.RegisterHook(events.Common.WindowClosing, host.mainWindowClosing)
	host.guard.lookup = func() webViewBinding { return wailsWebView(host.window) }
	started := make(chan error, 1)
	host.window.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(*application.WindowEvent) {
		application.InvokeAsync(func() {
			if host.ready.Load() || host.closing.Load() {
				return
			}
			attached, err := host.guard.attach()
			if err != nil || attached {
				host.ready.Store(true)
				if err == nil {
					err = host.guard.navigate(server.URL+"/bootstrap", server.URL, false, false)
				}
				started <- err
			}
		})
	})
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	result := make(chan error, 1)
	var trayPreview *attachmentPreview
	go func() {
		select {
		case err := <-started:
			if err == nil {
				err = verifyNativeDesktop(ctx, host, server.URL+workspacePath, server.URL+attachmentPath, server.URL, &workspaceLoads, &attachmentLoads)
			}
			if err == nil {
				application.InvokeSync(func() {
					trayPreview = host.preview
					host.quitFromTray()
				})
			}
			result <- err
			if err != nil {
				application.InvokeAsync(host.app.Quit)
			}
		case <-ctx.Done():
			result <- ctx.Err()
			application.InvokeAsync(host.app.Quit)
		}
	}()
	if err := host.app.Run(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-result:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if host.guard.lookup != nil || host.preview != nil || trayPreview == nil || trayPreview.guard.lookup != nil || len(host.closingViews) != 0 {
		t.Fatal("tray exit returned before closing both WebView2 windows")
	}
}

func verifyNativeDesktop(ctx context.Context, host *desktopHost, workspace, attachment, origin string, workspaceLoads, attachmentLoads *atomic.Int32) error {
	if err := waitNativeDesktop(ctx, "workspace redirect", func() bool {
		return host.guard.source() == workspace && *host.guard.binding.recoveryURL == workspace
	}); err != nil {
		return err
	}
	if err := verifyRendererRecovery(ctx, &host.guard, workspace, workspaceLoads); err != nil {
		return err
	}

	anchor := workspace + "#anchor"
	application.InvokeSync(func() { host.queuePopup(anchor) })
	if err := waitNativeDesktop(ctx, "same-document link", func() bool {
		return host.guard.source() == anchor
	}); err != nil {
		return err
	}
	if err := application.InvokeSyncWithError(func() error {
		view := host.guard.current()
		settings, err := view.settings()
		if err != nil {
			return err
		}
		defer settings.Vtbl.CallRelease(unsafe.Pointer(settings))
		enabled, err := webViewProperty[int32](unsafe.Pointer(settings), settings.Vtbl.GetAreDefaultScriptDialogsEnabled)
		if err != nil || enabled == 0 || host.guard.quiet {
			return fmt.Errorf("dialogs after anchor: enabled=%t, quiet=%t, error=%v", enabled != 0, host.guard.quiet, err)
		}
		return nil
	}); err != nil {
		return err
	}

	preview := application.InvokeSyncWithResult(func() *attachmentPreview {
		host.openPreview(attachment, origin)
		return host.preview
	})
	if err := waitNativeDesktop(ctx, "attachment preview", func() bool { return preview.guard.source() == attachment }); err != nil {
		return err
	}
	if err := verifyRendererRecovery(ctx, &preview.guard, attachment, attachmentLoads); err != nil {
		return err
	}
	application.InvokeSync(func() {
		w32.SendMessage(uintptr(preview.window.NativeWindow()), w32.WM_CLOSE, 0, 0)
	})
	if err := waitNativeDesktop(ctx, "preview native close", func() bool {
		return host.preview == nil && preview.guard.lookup == nil
	}); err != nil {
		return err
	}
	application.InvokeSync(func() { host.openPreview(attachment, origin) })
	if err := waitNativeDesktop(ctx, "preview before tray exit", func() bool {
		return host.preview != nil && host.preview.guard.source() == attachment && host.guard.current() != nil
	}); err != nil {
		return err
	}
	return nil
}

func verifyRendererRecovery(ctx context.Context, guard *guardedWebView, target string, loads *atomic.Int32) error {
	previousLoads := loads.Load()
	var binding webViewBinding
	loaded := false
	if err := application.InvokeSyncWithError(func() error {
		binding = guard.binding
		chromium, ok := binding.controller.(interface {
			CallDevTools(string, string, func(string, error)) error
		})
		if !ok || guard.current() == nil {
			return errors.New("WebView2 renderer is unavailable")
		}
		onLoaded := guard.onLoaded
		guard.onLoaded = func() {
			loaded = true
			guard.onLoaded = onLoaded
			if onLoaded != nil {
				onLoaded()
			}
		}
		return chromium.CallDevTools("Page.crash", "{}", func(string, error) {})
	}); err != nil {
		return err
	}
	return waitNativeDesktop(ctx, "renderer recovery at "+target, func() bool {
		return loaded && loads.Load() > previousLoads && guard.binding == binding && guard.source() == target
	})
}

func waitNativeDesktop(ctx context.Context, action string, done func() bool) error {
	tick := time.NewTicker(25 * time.Millisecond)
	defer tick.Stop()
	for !application.InvokeSyncWithResult(done) {
		select {
		case <-tick.C:
		case <-ctx.Done():
			return fmt.Errorf("%s: %w", action, ctx.Err())
		}
	}
	return nil
}
