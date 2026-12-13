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
	"path/filepath"
	"runtime"
	"strings"
	"sync"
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
	moerise "moerise/internal"
)

func TestNativeDesktopLifecycle(t *testing.T) {
	if os.Getenv("MOERISE_TEST_WEBVIEW2") != "1" {
		t.Skip("requires an interactive Windows desktop with WebView2")
	}
	const normalShortcut = "MOERISE_TEST_NORMAL_SHORTCUT"
	if os.Getenv(normalShortcut) != "1" {
		t.Setenv(normalShortcut, "1")
		runNativeDesktopFromNormalShortcut(t)
		return
	}
	var startup windows.StartupInfo
	if err := windows.GetStartupInfo(&startup); err != nil {
		t.Fatal(err)
	}
	if startup.Flags&windows.STARTF_USESHOWWINDOW == 0 || startup.ShowWindow != windows.SW_SHOWNORMAL {
		t.Fatal("missing normal window shortcut startup parameters")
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
	mux.HandleFunc("/held-remote", func(_ http.ResponseWriter, request *http.Request) {
		<-request.Context().Done()
	})
	mux.HandleFunc(workspacePath, func(response http.ResponseWriter, _ *http.Request) {
		workspaceLoads.Add(1)
		response.Header().Set("Content-Type", "text/html")
		response.Header().Set("Cache-Control", "no-store")
		fmt.Fprint(response, `<div id="app"><p id="anchor">Workspace</p></div><section id="auth" class="memos-auth" hidden><form id="login-form">Sign in</form></section><script>window.__moeriseHasUnsavedChanges=()=>false</script>`)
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

	controlPage, err := desktopAssets.ReadFile("ui/desktop.html")
	if err != nil {
		t.Fatal(err)
	}
	holdLoad := make(chan struct{})
	releaseLoad := sync.OnceFunc(func() { close(holdLoad) })
	t.Cleanup(releaseLoad)
	defer releaseLoad()
	assets := http.HandlerFunc(func(response http.ResponseWriter, request *http.Request) {
		switch request.URL.RequestURI() {
		case startingPage + "?hold=1":
			response.Header().Set("Content-Type", "text/html; charset=utf-8")
			fmt.Fprint(response, strings.Replace(string(controlPage), "/desktop.js", "/held-desktop.js", 1))
		case "/held-desktop.js":
			select {
			case <-holdLoad:
				http.ServeFileFS(response, request, desktopAssets, "ui/desktop.js")
			case <-request.Context().Done():
			}
		default:
			desktopPage(response, request)
		}
	})

	paths, err := moerise.DesktopDataPaths(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	placement := desktop.WindowPlacement{Bounds: desktop.WindowBounds{Width: 640, Height: 480}, Maximized: true}
	if err := desktop.SaveSettings(paths.DesktopConfig, desktop.Settings{
		Mode: desktop.LocalMode, DisableHotkey: true, Window: placement.Geometry(),
	}); err != nil {
		t.Fatal(err)
	}
	settings, err := desktop.LoadSettings(paths.DesktopConfig)
	if err != nil {
		t.Fatal(err)
	}
	initialSource := make(chan startupSource, 1)
	workspace := server.URL + workspacePath
	releaseSource := sync.OnceFunc(func() {
		initialSource <- startupSource{target: workspace, origin: server.URL}
	})
	t.Cleanup(releaseSource)
	firstFrameTimer := time.NewTimer(time.Hour)
	t.Cleanup(func() { firstFrameTimer.Stop() })
	host := &desktopHost{paths: paths, page: startingPage, settings: settings, savedSettings: settings,
		initialSource: initialSource, firstFrameTimer: firstFrameTimer}
	host.app = application.New(application.Options{
		Name: "Moerise WebView2 regression",
		Windows: application.WindowsOptions{
			DisableQuitOnLastWindowClosed: true,
			WebviewUserDataPath:           paths.WebView,
			WndProcInterceptor:            host.windowMessage,
		},
		Assets:     application.AssetOptions{Handler: assets, DisableLogging: true},
		ShouldQuit: host.shouldQuit,
		OnShutdown: host.shutdown,
	})
	host.window = host.app.Window.NewWithOptions(application.WebviewWindowOptions{
		URL: startingPage, Hidden: true, Frameless: true,
		Windows: application.WindowsWindow{WebView2CompositionHosting: true},
	})
	menu := application.NewMenu()
	host.hotkey = menu.AddCheckbox("Ctrl+Alt+M", false)
	host.browser = menu.Add("在浏览器中打开")
	host.window.RegisterHook(events.Common.WindowClosing, host.mainWindowClosing)
	host.guard.lookup = func() webViewBinding { return wailsWebView(host.window) }
	host.guard.onMessage = func(source string, message desktopMessage) {
		host.queueMessage(host.window, &host.guard, source, message)
	}
	host.bindChrome()
	started := make(chan struct{})
	host.window.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(*application.WindowEvent) {
		application.InvokeAsync(func() {
			wasReady := host.ready.Load()
			host.webViewReady()
			if !wasReady && host.ready.Load() {
				close(started)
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
		defer releaseSource()
		select {
		case <-started:
			err := application.InvokeSyncWithError(func() error {
				host.chooseServer()
				if host.page != startingPage {
					return errors.New("server chooser interrupted pending local startup")
				}
				if host.window.IsVisible() {
					return errors.New("window appeared before its first frame")
				}
				return nil
			})
			if err == nil {
				application.InvokeSync(host.revealWindow)
				err = chooseNativeClose(ctx, host, desktop.CloseToTray, true)
			}
			if err == nil {
				err = waitNativeDesktop(ctx, "remembered close during local startup", func() bool {
					return !host.window.IsVisible() && host.closeRequest == ""
				})
			}
			if err == nil {
				saved, loadErr := desktop.LoadSettings(paths.DesktopConfig)
				if loadErr != nil {
					err = loadErr
				} else if saved.CloseAction != desktop.CloseToTray {
					err = errors.New("close choice was not saved during local startup")
				}
				application.InvokeSync(func() {
					host.saveCloseAction("")
					host.activate(false)
				})
			}
			releaseSource()
			if err == nil {
				frame, cancelFrame := context.WithTimeout(ctx, 5*time.Second)
				err = waitNativeDesktop(frame, "first local workspace frame", func() bool {
					return host.guard.source() == workspace && host.shown && !host.busy
				})
				cancelFrame()
			}
			if err == nil {
				err = verifyNativeWindowPlacement(ctx, host)
			}
			if err == nil {
				err = verifyControlPageChrome(ctx, host)
			}
			if err == nil {
				err = verifyNativeMessageBridge(ctx, host, secure.URL, server.URL, releaseLoad)
			}
			if err == nil {
				err = verifyNativeDesktop(ctx, host, workspace, server.URL+attachmentPath, server.URL, &workspaceLoads, &attachmentLoads)
			}
			if err == nil {
				trayPreview = application.InvokeSyncWithResult(func() *attachmentPreview { return host.preview })
				err = chooseNativeClose(ctx, host, desktop.CloseToQuit, false)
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

func runNativeDesktopFromNormalShortcut(t *testing.T) {
	t.Helper()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	command, err := windows.UTF16PtrFromString(windows.ComposeCommandLine([]string{
		executable, "-test.run=^TestNativeDesktopLifecycle$", "-test.v", "-test.timeout=75s",
	}))
	if err != nil {
		t.Fatal(err)
	}
	logPath := filepath.Join(t.TempDir(), "desktop.log")
	name, err := windows.UTF16PtrFromString(logPath)
	if err != nil {
		t.Fatal(err)
	}
	attributes := windows.SecurityAttributes{InheritHandle: 1}
	attributes.Length = uint32(unsafe.Sizeof(attributes))
	log, err := windows.CreateFile(name, windows.GENERIC_READ|windows.GENERIC_WRITE, windows.FILE_SHARE_READ, &attributes, windows.CREATE_NEW, windows.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer windows.CloseHandle(log)
	startup := windows.StartupInfo{
		Flags: windows.STARTF_USESHOWWINDOW | windows.STARTF_USESTDHANDLES, ShowWindow: windows.SW_SHOWNORMAL,
		StdInput: log, StdOutput: log, StdErr: log,
	}
	startup.Cb = uint32(unsafe.Sizeof(startup))
	var process windows.ProcessInformation
	if err := windows.CreateProcess(nil, command, nil, nil, true, 0, nil, nil, &startup, &process); err != nil {
		t.Fatal(err)
	}
	windows.CloseHandle(process.Thread)
	defer windows.CloseHandle(process.Process)
	if result, err := windows.WaitForSingleObject(process.Process, 80_000); err != nil || result != windows.WAIT_OBJECT_0 {
		_ = windows.TerminateProcess(process.Process, 1)
		_, _ = windows.WaitForSingleObject(process.Process, 2000)
		t.Fatalf("waiting for normal window startup: result=%d, err=%v", result, err)
	}
	var exitCode uint32
	if err := windows.GetExitCodeProcess(process.Process, &exitCode); err != nil || exitCode != 0 {
		data, _ := os.ReadFile(logPath)
		t.Fatalf("normal window startup: exit=%d, err=%v\n%s", exitCode, err, data)
	}
}

func verifyNativeWindowPlacement(ctx context.Context, host *desktopHost) error {
	expected, err := application.InvokeSyncWithResultAndError(func() (desktop.WindowBounds, error) {
		if !host.window.IsVisible() || !host.window.IsMaximised() {
			return desktop.WindowBounds{}, errors.New("normal startup did not restore the saved maximized state")
		}
		return host.windowPlacement.Bounds, nil
	})
	if err != nil {
		return err
	}
	button, err := findNativeNode(ctx, &host.guard, "restore window button", func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("aria-label", "还原")
	})
	if err != nil {
		return err
	}
	if err := clickNativeButton(ctx, &host.guard, button); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, "restore normal window", func() bool { return !host.window.IsMaximised() }); err != nil {
		return err
	}
	bounds := application.InvokeSyncWithResult(host.window.Bounds)
	if bounds.Width != expected.Width || bounds.Height != expected.Height {
		return fmt.Errorf("restored normal size = %dx%d, want %dx%d", bounds.Width, bounds.Height, expected.Width, expected.Height)
	}
	return nil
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

func findNativeNode(ctx context.Context, guard *guardedWebView, description string, match func(nativeDOMNode) bool) (int, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	tick := time.NewTicker(25 * time.Millisecond)
	defer tick.Stop()
	for {
		var document struct{ Root nativeDOMNode }
		if err := readNativeDevTools(ctx, guard, "DOM.getDocument", `{"depth":-1,"pierce":true}`, &document); err != nil {
			return 0, err
		}
		if node := document.Root.find(match); node != nil {
			return node.BackendNodeID, nil
		}
		select {
		case <-tick.C:
		case <-ctx.Done():
			return 0, fmt.Errorf("find %s: %w", description, ctx.Err())
		}
	}
}

func nativeButtonBounds(ctx context.Context, guard *guardedWebView, button int) ([]float64, error) {
	var bounds struct {
		Model struct{ Border []float64 }
	}
	if err := readNativeDevTools(ctx, guard, "DOM.getBoxModel", fmt.Sprintf(`{"backendNodeId":%d}`, button), &bounds); err != nil {
		return nil, err
	}
	border := bounds.Model.Border
	if len(border) != 8 {
		return nil, errors.New("button has no rendered bounds")
	}
	return border, nil
}

func clickNativeButton(ctx context.Context, guard *guardedWebView, button int) error {
	border, err := nativeButtonBounds(ctx, guard, button)
	if err != nil {
		return err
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

func chooseNativeClose(ctx context.Context, host *desktopHost, choice string, remember bool) error {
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
	if remember {
		checkbox, err := findNativeNode(ctx, &host.guard, "remember close choice", func(node nativeDOMNode) bool {
			return node.NodeName == "INPUT" && node.hasAttribute("type", "checkbox")
		})
		if err != nil {
			return err
		}
		if err := clickNativeButton(ctx, &host.guard, checkbox); err != nil {
			return err
		}
	}
	button, err := findNativeNode(ctx, &host.guard, "close button "+choice, func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("value", choice)
	})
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
	return clickNativeButton(ctx, &host.guard, button)
}

func verifyControlPageChrome(ctx context.Context, host *desktopHost) error {
	for _, page := range []string{"/choose", "/offline", startingPage} {
		application.InvokeSync(func() { host.showPage(page, false) })
		if err := waitNativeDesktop(ctx, page, func() bool {
			return host.guard.source() == desktop.ControlOrigin+page
		}); err != nil {
			return err
		}
		for _, label := range []string{"最小化", "最大化", "关闭"} {
			button, err := findNativeNode(ctx, &host.guard, page+" "+label, func(node nativeDOMNode) bool {
				return node.NodeName == "BUTTON" && node.hasAttribute("aria-label", label)
			})
			if err != nil {
				return err
			}
			bounds, err := nativeButtonBounds(ctx, &host.guard, button)
			if err != nil {
				return err
			}
			if bounds[2]-bounds[0] != 46 || bounds[5]-bounds[1] != 32 {
				return fmt.Errorf("%s %s bounds = %v", page, label, bounds)
			}
		}
	}
	return nil
}

func verifyCloseWhileLoading(ctx context.Context, host *desktopHost, releaseLoad func()) error {
	target := desktop.ControlOrigin + startingPage + "?hold=1"
	if err := application.InvokeSyncWithError(func() error {
		host.activate(false)
		return host.guard.navigate(target, "", false, false)
	}); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, target, func() bool { return host.guard.source() == target }); err != nil {
		return err
	}
	button, err := findNativeNode(ctx, &host.guard, "window close while loading", func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("aria-label", "关闭")
	})
	if err != nil {
		return err
	}
	if err := clickNativeButton(ctx, &host.guard, button); err != nil {
		return err
	}
	tray, err := findNativeNode(ctx, &host.guard, "tray choice while loading", func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("value", desktop.CloseToTray)
	})
	if err != nil {
		return err
	}
	requestID := application.InvokeSyncWithResult(func() string {
		if !host.guard.navigating {
			return ""
		}
		return host.closeRequest
	})
	if requestID == "" {
		return errors.New("close dialog did not open before navigation completed")
	}
	if err := readNativeDevTools(ctx, &host.guard, "Runtime.evaluate", `{"expression":"window.closeTestMounted = new Promise(resolve => { const update = window.__moeriseWindowMaximized; window.__moeriseWindowMaximized = value => { update(value); resolve(true); }; })"}`, nil); err != nil {
		return err
	}
	releaseLoad()
	if err := waitNativeDesktop(ctx, "navigation completed after close dialog", func() bool { return !host.guard.navigating }); err != nil {
		return err
	}
	var mount struct {
		Result struct{ Value bool }
	}
	if err := readNativeDevTools(ctx, &host.guard, "Runtime.evaluate", `{"expression":"window.closeTestMounted","awaitPromise":true}`, &mount); err != nil {
		return err
	}
	if !mount.Result.Value {
		return errors.New("window chrome was not mounted after navigation completed")
	}
	if !application.InvokeSyncWithResult(func() bool { return host.closeRequest == requestID }) {
		return errors.New("navigation completion discarded the pending close request")
	}
	if err := clickNativeButton(ctx, &host.guard, tray); err != nil {
		return err
	}
	return waitNativeDesktop(ctx, "minimized to tray after first-frame close", func() bool {
		return !host.window.IsVisible() && host.closeRequest == ""
	})
}

func verifyNativeMessageBridge(ctx context.Context, host *desktopHost, secure, local string, releaseLoad func()) error {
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
	if err := verifyCloseWhileLoading(ctx, host, releaseLoad); err != nil {
		return err
	}
	application.InvokeSync(func() {
		host.activate(false)
		host.openSource(local+"/held-remote", local, true, false)
	})
	if err := waitNativeDesktop(ctx, "remote navigation from starting page", func() bool {
		return host.page == "" && host.guard.navigating && host.guard.onStartingPage()
	}); err != nil {
		return err
	}
	if err := chooseNativeClose(ctx, host, desktop.CloseToTray, false); err != nil {
		return err
	}
	if err := waitNativeDesktop(ctx, "closed while waiting for remote server", func() bool {
		return !host.window.IsVisible() && host.guard.navigating
	}); err != nil {
		return err
	}
	application.InvokeSync(func() { host.activate(false) })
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
	if _, err := findNativeNode(ctx, &host.guard, "workspace chrome", func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("aria-label", "关闭")
	}); err != nil {
		return err
	}
	owner := application.InvokeSyncWithResult(func() w32.HWND { return w32.HWND(uintptr(host.window.NativeWindow())) })
	if err := application.InvokeSyncWithError(func() error {
		host.hotkey = application.NewMenu().AddCheckbox("Ctrl+Alt+M", false)
		return host.guard.execJS(`(() => {
			const publish = window.__moeriseDesktopState;
			window.preferenceReplies = new Promise(resolve => {
				const replies = [];
				window.__moeriseDesktopState = state => {
					publish(state);
					replies.push([state.closeAction, state.shortcutEnabled]);
					if (replies.length === 2) {
						window.__moeriseDesktopState = publish;
						resolve(JSON.stringify(replies));
					}
				};
			});
			window.__moeriseHasUnsavedChanges = () => {
				window.__moeriseDesktop.setCloseAction('tray');
				window.__moeriseDesktop.setShortcut(true);
				return true;
			};
		})()`)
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
	var replies struct {
		Result struct{ Value string }
	}
	if err := readNativeDevTools(ctx, &host.guard, "Runtime.evaluate",
		`{"expression":"window.preferenceReplies","awaitPromise":true}`, &replies); err != nil {
		return err
	}
	if replies.Result.Value != `[["",false],["",false]]` {
		return fmt.Errorf("busy workspace preference replies = %s", replies.Result.Value)
	}

	if err := application.InvokeSyncWithError(func() error {
		return host.guard.execJS(`document.getElementById('app').hidden = true; document.getElementById('auth').hidden = false`)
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
	application.InvokeSync(func() { host.activate(false) })
	button, err := findNativeNode(ctx, &host.guard, "server return", func(node nativeDOMNode) bool {
		return node.NodeName == "BUTTON" && node.hasAttribute("id", "desktop-change-server")
	})
	if err != nil {
		return err
	}
	if err := clickNativeButton(ctx, &host.guard, button); err != nil {
		return err
	}
	server := desktop.ControlOrigin + "/server?" + url.Values{"origin": {origin}}.Encode()
	if err := waitNativeDesktop(ctx, "signed-out server change", func() bool {
		return !host.busy && host.page == "/server" && host.guard.source() == server
	}); err != nil {
		return err
	}
	var prefill struct {
		Result struct{ Value string }
	}
	if err := readNativeDevTools(ctx, &host.guard, "Runtime.evaluate",
		`{"expression":"(async () => { if (document.readyState !== 'complete') await new Promise(resolve => addEventListener('load', resolve, { once: true })); return document.getElementById('origin').value; })()","awaitPromise":true,"returnByValue":true}`, &prefill); err != nil {
		return err
	}
	if prefill.Result.Value != origin {
		return fmt.Errorf("prefilled server address = %q, want %q", prefill.Result.Value, origin)
	}
	return nil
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
	style := application.InvokeSyncWithResult(func() int32 {
		return w32.GetWindowLong(w32.HWND(preview.window.NativeWindow()), w32.GWL_STYLE)
	})
	if style&w32.WS_CAPTION != w32.WS_CAPTION {
		return errors.New("attachment preview has no native title bar")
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
