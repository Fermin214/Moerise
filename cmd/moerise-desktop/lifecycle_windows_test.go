//go:build windows

package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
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
	"moerise/cmd/moerise-desktop/internal/desktop"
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
		fmt.Fprint(response, `<p id="anchor">Workspace</p><p id="auth" hidden>Sign in</p><script>window.__moeriseHasUnsavedChanges=()=>false</script>`)
	})
	mux.HandleFunc(attachmentPath, func(response http.ResponseWriter, _ *http.Request) {
		attachmentLoads.Add(1)
		response.Header().Set("Content-Type", "image/svg+xml")
		response.Header().Set("Cache-Control", "no-store")
		fmt.Fprint(response, `<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect width="20" height="20"/></svg>`)
	})
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	secure := httptest.NewTLSServer(mux)
	t.Cleanup(secure.Close)

	host := &desktopHost{page: startingPage}
	host.app = application.New(application.Options{
		Name: "Moerise WebView2 regression",
		Windows: application.WindowsOptions{
			DisableQuitOnLastWindowClosed: true,
			WebviewUserDataPath:           t.TempDir(),
			WndProcInterceptor:            host.windowMessage,
		},
		Assets:     application.AssetOptions{Handler: http.HandlerFunc(desktopPage), DisableLogging: true},
		ShouldQuit: host.shouldQuit,
		OnShutdown: host.shutdown,
	})
	host.window = host.app.Window.NewWithOptions(application.WebviewWindowOptions{
		URL: startingPage, Hidden: true, Frameless: true,
		Windows: application.WindowsWindow{WebView2CompositionHosting: true},
	})
	host.window.RegisterHook(events.Common.WindowClosing, host.mainWindowClosing)
	host.guard.lookup = func() webViewBinding { return wailsWebView(host.window) }
	host.guard.onMessage = func(source, raw string) { host.queueMessage(host.window, &host.guard, source, raw) }
	started := make(chan error, 1)
	host.window.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(*application.WindowEvent) {
		application.InvokeAsync(func() {
			if host.ready.Load() || host.closing.Load() {
				return
			}
			attached, err := host.guard.attach()
			if err != nil || attached {
				host.ready.Store(true)
				started <- err
			}
		})
	})
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	stopTimeout := context.AfterFunc(ctx, func() { application.InvokeAsync(host.app.Quit) })
	defer stopTimeout()
	result := make(chan error, 1)
	var trayPreview *attachmentPreview
	go func() {
		select {
		case err := <-started:
			if err == nil {
				err = verifyNativeMessageBridge(ctx, host, secure.URL, server.URL)
			}
			if err == nil {
				err = verifyNativeDesktop(ctx, host, server.URL+workspacePath, server.URL+attachmentPath, server.URL, &workspaceLoads, &attachmentLoads)
			}
			if err == nil {
				trayPreview = application.InvokeSyncWithResult(func() *attachmentPreview { return host.preview })
				err = chooseNativeClose(ctx, host, desktop.CloseToQuit)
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
	if err := ctx.Err(); err != nil {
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
		t.Fatal("desktop exit returned before closing both WebView2 windows")
	}
}

func postNativeMessage(host *desktopHost, message desktopMessage) error {
	raw, err := json.Marshal(message)
	if err != nil {
		return err
	}
	return application.InvokeSyncWithError(func() error {
		return host.guard.execJS(fmt.Sprintf(`window.chrome.webview.postMessage(%q)`, raw))
	})
}

func sendNativeDevTools(guard *guardedWebView, method, params string, done func(string, error)) error {
	return application.InvokeSyncWithError(func() error {
		chromium, ok := guard.binding.controller.(interface {
			CallDevTools(string, string, func(string, error)) error
		})
		if !ok || guard.current() == nil {
			return errors.New("WebView2 DevTools unavailable")
		}
		return chromium.CallDevTools(method, params, done)
	})
}

func readNativeDevTools(ctx context.Context, guard *guardedWebView, method, params string, result any) error {
	reply := make(chan error, 1)
	err := sendNativeDevTools(guard, method, params, func(raw string, err error) {
		if err == nil && result != nil {
			err = json.Unmarshal([]byte(raw), result)
		}
		reply <- err
	})
	if err == nil {
		select {
		case err = <-reply:
		case <-ctx.Done():
			err = ctx.Err()
		}
	}
	if err != nil {
		return fmt.Errorf("%s: %w", method, err)
	}
	return nil
}

type nativeDOMNode struct {
	BackendNodeID int
	NodeName      string
	Attributes    []string
	Children      []nativeDOMNode
	ShadowRoots   []nativeDOMNode
}

func (node nativeDOMNode) hasAttribute(name, value string) bool {
	for index := 0; index+1 < len(node.Attributes); index += 2 {
		if node.Attributes[index] == name && node.Attributes[index+1] == value {
			return true
		}
	}
	return false
}

func (node nativeDOMNode) find(match func(nativeDOMNode) bool) *nativeDOMNode {
	if match(node) {
		return &node
	}
	for _, children := range [][]nativeDOMNode{node.Children, node.ShadowRoots} {
		for _, child := range children {
			if found := child.find(match); found != nil {
				return found
			}
		}
	}
	return nil
}

func findNativeCloseButton(ctx context.Context, guard *guardedWebView, choice string) (int, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	tick := time.NewTicker(25 * time.Millisecond)
	defer tick.Stop()
	for {
		var document struct{ Root nativeDOMNode }
		if err := readNativeDevTools(ctx, guard, "DOM.getDocument", `{"depth":-1,"pierce":true}`, &document); err != nil {
			return 0, err
		}
		dialog := document.Root.find(func(node nativeDOMNode) bool {
			return node.NodeName == "DIALOG" && node.hasAttribute("aria-labelledby", "close-title") && node.hasAttribute("open", "")
		})
		if dialog != nil {
			button := dialog.find(func(node nativeDOMNode) bool {
				return node.NodeName == "BUTTON" && node.hasAttribute("value", choice)
			})
			if button != nil {
				return button.BackendNodeID, nil
			}
		}
		select {
		case <-tick.C:
		case <-ctx.Done():
			return 0, fmt.Errorf("open close dialog button %q: %w", choice, ctx.Err())
		}
	}
}

func clickNativeCloseButton(ctx context.Context, guard *guardedWebView, button int) error {
	var bounds struct {
		Model struct{ Border []float64 }
	}
	if err := readNativeDevTools(ctx, guard, "DOM.getBoxModel", fmt.Sprintf(`{"backendNodeId":%d}`, button), &bounds); err != nil {
		return err
	}
	border := bounds.Model.Border
	if len(border) != 8 {
		return errors.New("close dialog button has no rendered bounds")
	}
	click := func(event string, buttons int) string {
		return fmt.Sprintf(`{"type":%q,"x":%f,"y":%f,"button":"left","buttons":%d,"clickCount":1}`,
			event, (border[0]+border[4])/2, (border[1]+border[5])/2, buttons)
	}
	if err := readNativeDevTools(ctx, guard, "Input.dispatchMouseEvent", click("mousePressed", 1), nil); err != nil {
		return err
	}
	return sendNativeDevTools(guard, "Input.dispatchMouseEvent", click("mouseReleased", 0), func(string, error) {})
}

func chooseNativeClose(ctx context.Context, host *desktopHost, choice string) error {
	if err := application.InvokeSyncWithError(func() error {
		host.activate(false)
		if !w32.PostMessage(uintptr(host.window.NativeWindow()), w32.WM_CLOSE, 0, 0) {
			return errors.New("could not request native window close")
		}
		return nil
	}); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, "native close choice", func() bool { return host.closeRequest != "" }); err != nil {
		return err
	}
	button, err := findNativeCloseButton(ctx, &host.guard, choice)
	if err != nil {
		return err
	}
	if choice == desktop.CloseToQuit {
		requestID := application.InvokeSyncWithResult(func() string { return host.closeRequest })
		if err := postNativeMessage(host, desktopMessage{Action: "close-choice", RequestID: requestID + "-invalid", Choice: desktop.CloseToTray}); err != nil {
			return err
		}
		dark := application.InvokeSyncWithResult(func() bool { return host.dark == nil || !*host.dark })
		if err := postNativeMessage(host, desktopMessage{Action: "theme", Dark: &dark}); err != nil {
			return err
		}
		if err := waitNativeDesktop(ctx, "theme after rejected close choice", func() bool {
			return host.dark != nil && *host.dark == dark
		}); err != nil {
			return err
		}
		if !application.InvokeSyncWithResult(func() bool { return host.closeRequest == requestID && host.window.IsVisible() }) {
			return errors.New("incorrect close request ID was accepted")
		}
	}
	return clickNativeCloseButton(ctx, &host.guard, button)
}

func verifyNativeMessageBridge(ctx context.Context, host *desktopHost, secure, local string) error {
	probeTheme := func(target string) error {
		if err := waitNativeDesktop(ctx, "message source "+target, func() bool {
			return host.guard.current() != nil && host.guard.source() == target &&
				*host.guard.binding.recoveryURL == target
		}); err != nil {
			return err
		}
		dark := application.InvokeSyncWithResult(func() bool { return host.dark == nil || !*host.dark })
		if err := postNativeMessage(host, desktopMessage{Action: "theme", Dark: &dark}); err != nil {
			return err
		}
		return waitNativeDesktop(ctx, "theme dispatched at "+target, func() bool {
			return host.dark != nil && *host.dark == dark
		})
	}
	if err := probeTheme(desktop.ControlOrigin + startingPage); err != nil {
		return err
	}
	if err := chooseNativeClose(ctx, host, desktop.CloseToTray); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, "minimized to tray", func() bool {
		return !host.window.IsVisible() && host.closeRequest == ""
	}); err != nil {
		return err
	}
	if err := readNativeDevTools(ctx, &host.guard, "Security.setIgnoreCertificateErrors", `{"ignore":true}`, nil); err != nil {
		return err
	}
	for _, origin := range []string{secure, local} {
		target := origin + "/workspace"
		err := application.InvokeSyncWithError(func() error {
			host.page = ""
			host.settings.Mode, host.settings.RemoteOrigin = desktop.RemoteMode, origin
			return host.guard.navigate(origin+"/bootstrap", origin, false, false)
		})
		if err != nil {
			return err
		}
		if err := probeTheme(target); err != nil {
			return err
		}
		if origin == secure {
			if err := verifyNativeLeave(ctx, host, target, origin); err != nil {
				return err
			}
		}
	}
	return nil
}

func verifyNativeLeave(ctx context.Context, host *desktopHost, target, origin string) error {
	owner := application.InvokeSyncWithResult(func() w32.HWND { return w32.HWND(uintptr(host.window.NativeWindow())) })
	if err := application.InvokeSyncWithError(func() error {
		return host.guard.execJS(`window.__moeriseHasUnsavedChanges = () => true`)
	}); err != nil {
		return err
	}
	if err := postNativeMessage(host, desktopMessage{Action: "change-server"}); err != nil {
		return err
	}
	if err := cancelNativeLeaveDialog(ctx, owner); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, "cancelled leave check", func() bool {
		return !host.busy && host.page == "" && host.guard.source() == target
	}); err != nil {
		return err
	}

	if err := application.InvokeSyncWithError(func() error {
		return host.guard.execJS(`document.getElementById('auth').hidden = false`)
	}); err != nil {
		return err
	}
	leaveContext, cancel := context.WithTimeout(ctx, 1200*time.Millisecond)
	defer cancel()
	dirty := host.leave.NeedsConfirmation(leaveContext, origin, func(id string) {
		application.InvokeAsync(func() { runWindowScript(&host.guard, fmt.Sprintf(checkLeaveJS, id)) })
	})
	if dirty || leaveContext.Err() != nil {
		return errors.New("signed-out workspace did not return a clean leave response")
	}
	if err := postNativeMessage(host, desktopMessage{Action: "change-server"}); err != nil {
		return err
	}
	server := desktop.ControlOrigin + "/server?" + url.Values{"origin": {origin}}.Encode()
	return waitNativeDesktop(ctx, "signed-out server change", func() bool {
		return !host.busy && host.page == "/server" && host.guard.source() == server
	})
}

func cancelNativeLeaveDialog(ctx context.Context, owner w32.HWND) error {
	title := w32.MustStringToUTF16Ptr("更换服务器")
	tick := time.NewTicker(25 * time.Millisecond)
	defer tick.Stop()
	for {
		dialog := w32.FindWindowW(nil, title)
		if dialog != 0 && w32.GetWindow(dialog, w32.GW_OWNER) == owner && w32.IsWindowVisible(dialog) {
			w32.PostMessage(uintptr(dialog), w32.WM_CLOSE, 0, 0)
			return nil
		}
		select {
		case <-tick.C:
		case <-ctx.Done():
			return fmt.Errorf("dirty draft confirmation: %w", ctx.Err())
		}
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
	if err := waitNativeDesktop(ctx, "preview before desktop exit", func() bool {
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
