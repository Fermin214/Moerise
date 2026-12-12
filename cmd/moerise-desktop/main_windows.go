//go:build windows

package main

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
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

const captureShortcut = "Ctrl+Alt+M"
const desktopWebMessage = 0x8000 + 0x4d
const desktopBoundsMessage = desktopWebMessage + 1

type desktopHost struct {
	root                 string
	paths                moerise.DesktopPaths
	app                  *application.App
	window               *application.WebviewWindow
	guard                guardedWebView
	preview              *attachmentPreview
	settings             desktop.Settings
	settingsMu           sync.Mutex
	savedSettings        desktop.Settings
	windowPlacement      desktop.WindowPlacement
	windowPlacementReady bool
	page                 string
	returnPage           string
	leave                desktop.LeaveCheck
	busy                 bool
	applying             bool
	sourceReady          func()
	hotkey               *application.MenuItem
	closeMenu            map[string]*application.MenuItem
	closeRequest         string
	webMessages          []func()
	browser              *application.MenuItem
	shortcut             bool
	dark                 *bool
	closing              atomic.Bool
	quitPending          bool
	closingViews         map[uintptr]*guardedWebView
	ready                atomic.Bool
	startup              sync.Once
	coreMu               sync.Mutex
	core                 *localService
	initialSource        <-chan startupSource
	firstFrameTimer      *time.Timer
	shown                bool
	executable           string
	updateMenu           *application.MenuItem
	updateClient         *http.Client
	update               desktopUpdateState
	release              *desktop.UpdateRelease
	updateCancel         context.CancelFunc
	updateDone           chan struct{}
	stagedUpdate         string
	pendingUpdate        *pendingDesktopUpdate
}

type attachmentPreview struct {
	window *application.WebviewWindow
	guard  guardedWebView
}

type startupSource struct {
	target, origin string
	err            error
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "--apply-update" {
		os.Exit(runUpdateHelper(os.Args[2:]))
	}
	instance, err := acquireInstance()
	if err != nil {
		nativeError(0, "无法启动 Moerise。\n\n"+err.Error())
		os.Exit(1)
	}
	if instance == nil {
		return
	}
	gate, err := acquireUpdateGate(false)
	if gate != 0 {
		_ = windows.CloseHandle(gate)
	}
	if err != nil || gate == 0 {
		instance.close()
		if err != nil {
			nativeError(0, err.Error())
			os.Exit(1)
		}
		return
	}
	var update *pendingDesktopUpdate
	err = runDesktop(instance, &update)
	instance.close()
	if update != nil {
		launchErr := update.launch()
		_ = windows.CloseHandle(update.gate)
		if launchErr != nil {
			nativeError(0, "无法启动更新。\n\n"+launchErr.Error())
			if restartErr := restartDesktop(update.target); restartErr != nil {
				nativeError(0, restartErr.Error())
			}
			os.Exit(1)
		}
	}
	if err != nil {
		os.Exit(1)
	}
}

func runDesktop(instance *singleInstance, update **pendingDesktopUpdate) error {
	version, err := webviewloader.GetAvailableCoreWebView2BrowserVersionString("")
	if err == nil && version == "" {
		err = errors.New("未找到 WebView2 Runtime")
	}
	if err != nil {
		showWebViewError(err)
		return err
	}
	root, err := moerise.DesktopDataDir()
	if err != nil {
		nativeError(0, err.Error())
		return err
	}
	paths, err := moerise.DesktopDataPaths(root)
	if err != nil {
		nativeError(0, err.Error())
		return err
	}
	settings, err := desktop.LoadSettings(paths.DesktopConfig)
	if err != nil {
		nativeError(0, fmt.Sprintf("无法读取 desktop.json：%v", err))
		return err
	}
	executable, err := os.Executable()
	if err != nil {
		nativeError(0, err.Error())
		return err
	}
	stop, err := windows.CreateEvent(nil, 1, 0, nil)
	if err != nil {
		nativeError(0, err.Error())
		return err
	}
	defer windows.CloseHandle(stop)
	host := &desktopHost{root: root, paths: paths, page: startingPage, settings: settings, savedSettings: settings, executable: executable,
		updateClient: desktopUpdateClient(), update: desktopUpdateState{Status: "idle", ReleaseURL: desktop.ReleasePage}}
	if settings.Mode == desktop.LocalMode {
		prepared := make(chan startupSource, 1)
		host.initialSource = prepared
		go func() {
			target, origin, err := host.prepareSource(settings, settings, false)
			prepared <- startupSource{target, origin, err}
		}()
	}
	desktop.CleanupUpdateArtifacts(filepath.Dir(executable), paths.Updates)
	host.app = application.New(application.Options{
		Name: "Moerise",
		Windows: application.WindowsOptions{
			WndClass: desktopWindowClass, WndProcInterceptor: host.windowMessage,
			DisableQuitOnLastWindowClosed: true, WebviewUserDataPath: paths.WebView,
		},
		Assets:     application.AssetOptions{Handler: http.HandlerFunc(desktopPage), DisableLogging: true},
		ShouldQuit: host.shouldQuit,
		OnShutdown: host.shutdown,
		ErrorHandler: func(err error) {
			var fatal *application.FatalError
			if errors.As(err, &fatal) {
				host.shutdown()
				if !host.ready.Load() {
					showWebViewError(err)
				} else {
					nativeError(0, err.Error())
				}
				return
			}
			slog.Error("Windows desktop", "error", err)
		},
	})
	host.window = host.app.Window.NewWithOptions(application.WebviewWindowOptions{
		Name: "main", Title: "Moerise", HTML: startupPaper,
		Width: desktop.DefaultWidth, Height: desktop.DefaultHeight, MinWidth: desktop.MinWidth, MinHeight: desktop.MinHeight,
		Hidden:           true,
		Frameless:        true,
		BackgroundColour: windowPaper(w32.IsSystemCurrentlyDarkMode()),
		Permissions:      map[application.PermissionType]application.Permission{application.PermissionClipboardRead: application.PermissionDefault},
		Windows:          application.WindowsWindow{Theme: application.SystemDefault, WebView2CompositionHosting: true},
	})
	host.guard.lookup = func() webViewBinding { return wailsWebView(host.window) }
	host.guard.onMessage = func(source string, message desktopMessage) {
		host.queueMessage(host.window, &host.guard, source, message)
	}
	host.window.RegisterHook(events.Common.WindowClosing, host.mainWindowClosing)
	host.window.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(*application.WindowEvent) {
		application.InvokeAsync(host.webViewReady)
	})
	host.guard.onOffline = func() {
		generation := host.guard.generation
		go application.InvokeAsync(func() {
			if !host.closing.Load() && host.page == "" && host.guard.generation == generation && host.guard.current() != nil {
				host.showPage("/offline", false)
			}
		})
	}
	host.bindChrome()
	host.guard.onPopup = host.queuePopup
	host.setupTray()
	watching := make(chan struct{})
	go func() {
		defer close(watching)
		instance.watch(stop, func() {
			application.InvokeAsync(func() { host.activate(false) })
		})
	}()
	defer func() {
		_ = windows.SetEvent(stop)
		<-watching
		host.shutdown()
		if host.updateDone != nil {
			<-host.updateDone
		}
		*update = host.pendingUpdate
	}()
	deadline := time.AfterFunc(30*time.Second, func() {
		timedOut := false
		host.startup.Do(func() {
			timedOut = host.closing.CompareAndSwap(false, true)
		})
		if timedOut {
			showWebViewError(errors.New("WebView2 初始化超时"))
			os.Exit(1)
		}
	})
	defer deadline.Stop()
	if err := host.app.Run(); err != nil {
		showWebViewError(err)
		return err
	}
	return nil
}

func (host *desktopHost) bindChrome() {
	host.guard.onDocument = func() { host.closeRequest = "" }
	host.guard.onLoaded = host.mountChrome
}

func (host *desktopHost) mountChrome() {
	generation := host.guard.generation
	go application.InvokeAsync(func() {
		if !host.closing.Load() && host.guard.generation == generation && host.guard.current() != nil {
			workspace := host.page == "" && host.guard.origin != ""
			script := mountWindowChrome(host.window, &host.guard, workspace && host.settings.Mode == desktop.RemoteMode)
			if workspace {
				script += host.desktopStateScript()
			}
			if !host.shown {
				script += firstFrameJS
			}
			runWindowScript(&host.guard, script)
		}
	})
}

func (host *desktopHost) webViewReady() {
	if host.closing.Load() {
		return
	}
	attached, err := host.guard.attach()
	if err != nil {
		host.report(err)
		host.app.Quit()
		return
	}
	if !attached {
		return
	}
	setWindowIcon(host.window)
	if host.ready.Load() {
		if host.initialSource != nil {
			return
		}
		if host.applying {
			host.finishSource()
			return
		}
		host.busy = false
		if host.page != "" {
			host.showPage(host.page, false)
		} else {
			host.applySource(host.settings, false, false, false)
		}
		return
	}
	host.startup.Do(func() { host.ready.Store(true) })
	if !host.ready.Load() {
		return
	}
	host.restoreWindow()
	host.updateCloseMenu()
	if !host.settings.DisableHotkey {
		if err := host.setShortcut(true); err != nil {
			host.report(fmt.Errorf("无法启用 %s：%w", captureShortcut, err))
		}
	}
	host.hotkey.SetChecked(host.shortcut)
	switch host.settings.Mode {
	case desktop.RemoteMode:
		origin := host.settings.RemoteOrigin
		host.openSource(origin+"/", origin, true, false)
	case desktop.LocalMode:
		prepared := host.initialSource
		host.busy = true
		go func() {
			result := <-prepared
			application.InvokeAsync(func() {
				host.initialSource = nil
				host.busy = false
				if host.closing.Load() {
					return
				}
				if result.err != nil {
					host.showPage("/choose", false)
					host.report(result.err)
					return
				}
				host.openSource(result.target, result.origin, false, false)
			})
		}()
	default:
		host.showPage("/choose", false)
	}
}

func (host *desktopHost) openSource(target, origin string, remote, confirmed bool) {
	host.closePreview()
	host.browser.SetEnabled(true)
	host.page = ""
	if err := host.guard.navigate(target, origin, remote, confirmed); err != nil {
		if remote {
			host.showPage("/offline", false)
		} else {
			if !host.shown {
				host.showPage("/choose", false)
			}
			host.report(err)
		}
		return
	}
	host.awaitFirstFrame()
}

func (host *desktopHost) awaitFirstFrame() {
	if host.shown || host.firstFrameTimer != nil {
		return
	}
	host.firstFrameTimer = time.AfterFunc(600*time.Millisecond, func() {
		application.InvokeAsync(host.revealWindow)
	})
}

func (host *desktopHost) setupTray() {
	menu := application.NewMenu()
	add := func(menu *application.Menu, title string, action func()) *application.MenuItem {
		return menu.Add(title).OnClick(func(*application.Context) { application.InvokeAsync(action) })
	}
	add(menu, "打开 Moerise", func() { host.activate(false) })
	switchSource := menu.AddSubmenu("切换使用方式")
	add(switchSource, "本机使用", host.useLocal)
	add(switchSource, "连接服务器", host.chooseServer)
	closeMenu := menu.AddSubmenu("关闭窗口时")
	host.closeMenu = make(map[string]*application.MenuItem)
	for _, choice := range []struct{ action, label string }{
		{"", "每次询问"}, {desktop.CloseToTray, "最小化到托盘"}, {desktop.CloseToQuit, "直接退出"},
	} {
		host.closeMenu[choice.action] = closeMenu.AddRadio(choice.label, choice.action == "").OnClick(func(*application.Context) {
			application.InvokeAsync(func() { host.saveCloseAction(choice.action) })
		})
	}
	host.browser = add(menu, "在浏览器中打开", host.openBrowser)
	host.browser.SetEnabled(false)
	add(menu, "打开数据目录", host.openDataDirectory)
	host.hotkey = menu.AddCheckbox("启用 Ctrl+Alt+M 快捷键", true).OnClick(func(*application.Context) {
		application.InvokeAsync(host.toggleShortcut)
	})
	host.updateMenu = add(menu, "检查更新", host.trayUpdate)
	menu.AddSeparator()
	add(menu, "退出 Moerise", host.quitFromTray)
	wake := func() { application.InvokeAsync(func() { host.activate(false) }) }
	tray := host.app.SystemTray.New().SetIcon(desktopIcon()).SetMenu(menu).OnClick(wake).OnDoubleClick(wake)
	tray.SetTooltip("Moerise")
}

func (host *desktopHost) activate(capture bool) {
	if !host.shown || !host.ready.Load() || host.closing.Load() || host.guard.current() == nil || host.window.NativeWindow() == nil {
		return
	}
	var screen *application.Screen
	if capture {
		screen = activeScreen(host.app)
	}
	if host.window.IsMinimised() {
		host.window.Restore()
	}
	positionOnScreen(host.window, screen)
	host.window.Show()
	host.window.Focus()
	if capture && host.page == "" && !host.busy && host.guard.current() != nil {
		runWindowScript(&host.guard, focusComposerJS)
	}
}

func (host *desktopHost) setShortcut(enabled bool) error {
	if host.shortcut == enabled {
		return nil
	}
	if enabled {
		if err := host.app.GlobalShortcut.Register(captureShortcut, func() {
			application.InvokeAsync(func() { host.activate(true) })
		}); err != nil {
			return err
		}
	} else if err := host.app.GlobalShortcut.Unregister(captureShortcut); err != nil {
		return err
	}
	host.shortcut = enabled
	return nil
}

func (host *desktopHost) toggleShortcut() {
	host.saveShortcut(!host.shortcut)
}

func (host *desktopHost) saveShortcut(enabled bool) {
	defer host.publishDesktopState()
	if host.ready.Load() && !host.busy && !host.closing.Load() && enabled != host.shortcut {
		next := host.settings
		next.DisableHotkey = !enabled
		if err := host.setShortcut(enabled); err != nil {
			host.report(err)
		} else if err := host.savePreferences(next); err != nil {
			host.report(errors.Join(err, host.setShortcut(!host.settings.DisableHotkey)))
		} else {
			host.settings = next
		}
	}
	host.hotkey.SetChecked(host.shortcut)
}

func (host *desktopHost) openDataDirectory() {
	if err := openDataDir(host.root); err != nil {
		host.report(err)
	}
}

func (host *desktopHost) publishDesktopState() {
	if host.page != "" || host.guard.origin == "" || host.closing.Load() || host.guard.current() == nil {
		return
	}
	runWindowScript(&host.guard, host.desktopStateScript())
}

func (host *desktopHost) desktopStateScript() string {
	state, _ := json.Marshal(struct {
		Mode            desktop.SourceMode `json:"mode"`
		RemoteOrigin    string             `json:"remoteOrigin"`
		CloseAction     string             `json:"closeAction"`
		ShortcutEnabled bool               `json:"shortcutEnabled"`
		Version         string             `json:"version"`
		Update          desktopUpdateState `json:"update"`
	}{host.settings.Mode, host.settings.RemoteOrigin, host.settings.CloseAction, host.shortcut, moerise.Version, host.update})
	return fmt.Sprintf(`window.__moeriseDesktopState?.(%s);`, state)
}

func (host *desktopHost) report(err error) {
	owner := uintptr(host.window.NativeWindow())
	nativeError(owner, err.Error())
}

func (host *desktopHost) showPage(path string, confirmed bool) {
	query := url.Values{}
	if (path == "/server" || path == "/choose" || path == "/offline") && host.settings.RemoteOrigin != "" {
		query.Set("origin", host.settings.RemoteOrigin)
	}
	target := (&url.URL{Scheme: "http", Host: "wails.localhost", Path: path, RawQuery: query.Encode()}).String()
	if err := host.guard.navigate(target, "", false, confirmed); err != nil {
		host.report(err)
		return
	}
	host.page = path
	host.awaitFirstFrame()
}

func (host *desktopHost) chooseServer() {
	if host.page == "/server" {
		host.activate(false)
		return
	}
	host.withLeaveCheck("切换使用方式", func() {
		host.returnPage = host.page
		host.showPage("/server", host.page == "")
		host.activate(false)
	})
}

func (host *desktopHost) useLocal() {
	if host.page == "" && host.settings.Mode == desktop.LocalMode {
		host.activate(false)
		return
	}
	host.withLeaveCheck("切换使用方式", func() {
		next := host.settings
		next.Mode = desktop.LocalMode
		host.applySource(next, true, host.page == "", false)
		host.activate(false)
	})
}

func (host *desktopHost) withLeaveCheck(action string, proceed func()) {
	if !host.ready.Load() || host.busy || host.closing.Load() || host.guard.current() == nil {
		return
	}
	if host.page != "" {
		proceed()
		return
	}
	host.busy = true
	origin := host.guard.origin
	binding := host.guard.binding
	canLeave := func() bool {
		return !host.closing.Load() && host.guard.binding == binding && host.guard.current() != nil
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 1200*time.Millisecond)
		defer cancel()
		confirm := host.leave.NeedsConfirmation(ctx, origin, func(id string) {
			application.InvokeAsync(func() {
				if canLeave() {
					runWindowScript(&host.guard, fmt.Sprintf(checkLeaveJS, id))
				}
			})
		})
		application.InvokeAsync(func() {
			if !canLeave() {
				return
			}
			accepted := !confirm
			if confirm {
				host.activate(false)
				dialog := host.app.Dialog.Question().AttachToWindow(host.window).SetTitle(action)
				dialog.SetMessage("当前有未保存的草稿、附件或正在提交的修改。")
				dialog.AddButton("继续编辑").SetAsDefault().SetAsCancel()
				dialog.AddButton(action).OnClick(func() { accepted = true })
				dialog.Show()
			}
			if !canLeave() {
				return
			}
			host.busy = false
			if accepted {
				proceed()
			}
		})
	}()
}

func (host *desktopHost) applySource(next desktop.Settings, persist, confirmed, firstRemote bool) {
	host.busy = true
	host.applying = true
	host.window.SetEnabled(false)
	previous := host.settings
	go func() {
		target, origin, err := host.prepareSource(previous, next, persist)
		application.InvokeAsync(func() {
			if host.closing.Load() {
				return
			}
			host.sourceReady = func() {
				if err != nil {
					if host.page == startingPage {
						host.showPage("/choose", false)
					}
					host.report(err)
					return
				}
				host.settings = next
				host.openSource(target, origin, firstRemote, confirmed)
			}
			host.finishSource()
		})
	}()
}

func (host *desktopHost) finishSource() {
	if host.sourceReady == nil || host.guard.current() == nil {
		return
	}
	finish := host.sourceReady
	host.sourceReady = nil
	host.applying, host.busy = false, false
	host.window.SetEnabled(true)
	finish()
}

func (host *desktopHost) prepareSource(previous, next desktop.Settings, persist bool) (string, string, error) {
	host.coreMu.Lock()
	defer host.coreMu.Unlock()
	if host.closing.Load() {
		return "", "", context.Canceled
	}
	if persist {
		if err := host.savePreferences(next); err != nil {
			return "", "", err
		}
	}
	if next.Mode == desktop.RemoteMode {
		host.drainCore()
		return next.RemoteOrigin + "/", next.RemoteOrigin, nil
	}
	if !host.core.running() {
		service, err := startLocalService(host.root, host.localLANConfig(), host.saveLANConfig)
		if err != nil {
			if persist {
				err = errors.Join(err, host.savePreferences(previous))
			}
			return "", "", fmt.Errorf("无法启动本机模式：%w", err)
		}
		host.core = service
	}
	target, err := host.core.BootstrapURL()
	return target, host.core.Origin, err
}

func (host *desktopHost) openBrowser() {
	if host.busy || host.closing.Load() || host.settings.Mode == "" {
		return
	}
	if host.settings.Mode == desktop.RemoteMode {
		if err := openShell(host.settings.RemoteOrigin, ""); err != nil {
			host.report(err)
		}
		return
	}
	host.coreMu.Lock()
	core := host.core
	host.coreMu.Unlock()
	if !core.running() {
		host.report(errors.New("本机服务尚未就绪"))
		return
	}
	target, err := core.BootstrapURL()
	if err == nil {
		err = openShell(target, "")
	}
	if err != nil {
		host.report(err)
	}
}

func (host *desktopHost) drainCore() {
	if host.core != nil {
		if err := host.core.stop(); err != nil {
			slog.Error("停止 Moerise 本机服务", "error", err)
		}
		host.core = nil
	}
}

func (host *desktopHost) shutdown() {
	host.closing.Store(true)
	if host.firstFrameTimer != nil {
		host.firstFrameTimer.Stop()
	}
	if host.updateCancel != nil {
		host.updateCancel()
	}
	host.coreMu.Lock()
	defer host.coreMu.Unlock()
	host.drainCore()
}

func (host *desktopHost) quitFromTray() {
	if host.initialSource != nil {
		host.app.Quit()
		return
	}
	host.withLeaveCheck("退出 Moerise", host.app.Quit)
}

func (host *desktopHost) shouldQuit() bool {
	if !host.quitPending {
		host.quitPending = true
		host.closing.Store(true)
		host.flushWindowGeometry()
		host.closePreview()
		host.beginWindowClose(host.window, &host.guard)
		host.window.Close()
	}
	return len(host.closingViews) == 0
}

func (host *desktopHost) mainWindowClosing(event *application.WindowEvent) {
	if !host.closing.Load() {
		event.Cancel()
		application.InvokeAsync(func() { host.requestClose(false) })
	}
}

func (host *desktopHost) updateCloseMenu() {
	for action, item := range host.closeMenu {
		item.SetChecked(action == host.settings.CloseAction)
	}
}

func (host *desktopHost) saveCloseAction(action string) {
	defer host.publishDesktopState()
	defer host.updateCloseMenu()
	if !host.ready.Load() || host.busy || host.closing.Load() || action == host.settings.CloseAction {
		return
	}
	next := host.settings
	next.CloseAction = action
	if err := host.savePreferences(next); err != nil {
		host.report(err)
		return
	}
	host.settings = next
}

func (host *desktopHost) requestClose(painted bool) {
	if !host.ready.Load() || host.busy || host.closing.Load() || host.guard.current() == nil {
		return
	}
	switch host.settings.CloseAction {
	case desktop.CloseToTray:
		if painted {
			host.hideWindow()
		} else {
			script := mountWindowChrome(host.window, &host.guard, host.page == "" && host.settings.Mode == desktop.RemoteMode)
			runWindowScript(&host.guard, script+`window.__moeriseCloseAfterPaint?.()`)
		}
	case desktop.CloseToQuit:
		host.quitFromTray()
	default:
		host.activate(false)
		if host.closeRequest == "" {
			host.closeRequest = rand.Text()
		}
		script := mountWindowChrome(host.window, &host.guard, host.page == "" && host.settings.Mode == desktop.RemoteMode)
		runWindowScript(&host.guard, script+fmt.Sprintf(`window.__moeriseChooseClose?.(%q)`, host.closeRequest))
	}
}

func (host *desktopHost) beginWindowClose(window *application.WebviewWindow, guard *guardedWebView) {
	if hwnd := uintptr(window.NativeWindow()); hwnd != 0 {
		if host.closingViews == nil {
			host.closingViews = make(map[uintptr]*guardedWebView)
		}
		host.closingViews[hwnd] = guard
	}
	guard.beginClose()
}

func (host *desktopHost) windowMessage(hwnd uintptr, msg uint32, wParam, _ uintptr) (uintptr, bool) {
	mainWindow := host.window != nil && hwnd == uintptr(host.window.NativeWindow())
	switch msg {
	case w32.WM_WINDOWPOSCHANGED:
		if mainWindow && !host.closing.Load() && host.recordWindow(hwnd) {
			w32.SetTimer(w32.HWND(hwnd), windowGeometryTimer, 400, 0)
		}
		return 0, false
	case w32.WM_TIMER:
		if mainWindow && wParam == windowGeometryTimer {
			host.flushWindowGeometry()
			return 0, true
		}
		return 0, false
	case w32.WM_SIZE, desktopBoundsMessage:
		var guard *guardedWebView
		if mainWindow {
			guard = &host.guard
		} else if host.preview != nil && hwnd == uintptr(host.preview.window.NativeWindow()) {
			guard = &host.preview.guard
		}
		if guard == nil || guard.closed {
			return 0, false
		}
		if msg == w32.WM_SIZE {
			guard.chrome.resize(wParam, func() { w32.PostMessage(hwnd, desktopBoundsMessage, 0, 0) })
			return 0, false
		}
		guard.chrome.flush(func(maximized bool) {
			if guard.current() != nil {
				runWindowScript(guard, fmt.Sprintf(`window.__moeriseWindowMaximized?.(%t)`, maximized))
			}
		})
		return 0, true
	case desktopWebMessage:
		pending := host.webMessages
		host.webMessages = nil
		for _, run := range pending {
			run()
		}
		return 0, true
	case w32.WM_NCDESTROY:
		if guard := host.closingViews[hwnd]; guard != nil {
			guard.releaseController()
			delete(host.closingViews, hwnd)
			if host.quitPending && len(host.closingViews) == 0 {
				go application.InvokeAsync(host.app.Quit)
			}
		}
		return 0, false
	case w32.WM_QUERYENDSESSION:
		return 1, true
	case w32.WM_ENDSESSION:
		if wParam != 0 && !host.closing.Swap(true) {
			host.flushWindowGeometry()
			host.shutdown()
			go application.InvokeAsync(host.app.Quit)
		}
		return 0, true
	default:
		return 0, false
	}
}

type desktopMessage struct {
	Action          string  `json:"action"`
	Origin          string  `json:"origin"`
	RequestID       string  `json:"requestId"`
	WindowActionID  string  `json:"windowActionId"`
	Dirty           *bool   `json:"dirty"`
	Dark            *bool   `json:"dark"`
	Choice          string  `json:"choice"`
	Remember        bool    `json:"remember"`
	CloseAction     *string `json:"closeAction"`
	ShortcutEnabled *bool   `json:"shortcutEnabled"`
}

func (host *desktopHost) queueMessage(window *application.WebviewWindow, guard *guardedWebView, source string, message desktopMessage) {
	hwnd := uintptr(window.NativeWindow())
	if hwnd == 0 {
		return
	}
	generation, binding := guard.generation, guard.binding
	host.webMessages = append(host.webMessages, func() {
		if host.closing.Load() || guard.generation != generation || guard.binding != binding ||
			!guard.checkMessageSource(source, message) {
			return
		}
		defer guard.acknowledgeWindowAction(source, message)
		parsed, origin := desktop.WebURL(source)
		control := origin == desktop.ControlOrigin && window == host.window && parsed.Path == host.page
		workspace := origin == guard.origin && origin != desktop.ControlOrigin
		if !control && !workspace {
			return
		}
		if message.Action == "first-frame" && window == host.window {
			host.revealWindow()
			return
		}
		if message.Action == "theme" {
			if message.Dark != nil {
				setTitleTheme(window, *message.Dark)
				if window == host.window {
					host.dark = message.Dark
					if host.preview != nil {
						runWindowScript(&host.preview.guard, fmt.Sprintf(`window.__moerisePreviewTheme?.(%t)`, *message.Dark))
					}
				}
			}
			return
		}
		if message.Action == "leave" && workspace && window == host.window && message.Dirty != nil {
			host.leave.Receive(message.RequestID, origin, *message.Dirty)
		} else if window != host.window || !host.busy {
			host.windowAction(window, message, workspace)
		}
		if window == host.window && workspace && host.page == "" &&
			(!host.busy || message.Action == "desktop-close-action" || message.Action == "desktop-shortcut") {
			host.workspaceAction(message)
		}
		if control && !host.busy {
			host.controlAction(message)
		}
	})
	w32.PostMessage(hwnd, desktopWebMessage, 0, 0)
}

func (host *desktopHost) windowAction(window *application.WebviewWindow, message desktopMessage, workspace bool) {
	switch message.Action {
	case "window-minimize":
		window.Minimise()
	case "window-maximize":
		window.ToggleMaximise()
	case "window-drag":
		startWindowDrag(window)
	case "window-close":
		if window == host.window {
			host.requestClose(true)
		} else if host.preview != nil && window == host.preview.window {
			host.closePreview()
		}
	case "close-choice":
		if window != host.window || message.RequestID == "" || message.RequestID != host.closeRequest {
			return
		}
		host.closeRequest = ""
		if message.Choice != desktop.CloseToTray && message.Choice != desktop.CloseToQuit {
			return
		}
		if message.Remember {
			host.saveCloseAction(message.Choice)
		}
		if message.Choice == desktop.CloseToTray {
			host.hideWindow()
		} else {
			host.quitFromTray()
		}
	case "change-server":
		if window == host.window && workspace && host.page == "" && host.settings.Mode == desktop.RemoteMode {
			host.withLeaveCheck("更换服务器", func() {
				host.returnPage = "/choose"
				host.showPage("/server", true)
			})
		}
	}
}

func (host *desktopHost) workspaceAction(message desktopMessage) {
	switch message.Action {
	case "desktop-use-local":
		host.useLocal()
	case "desktop-choose-server":
		host.chooseServer()
	case "desktop-close-action":
		if message.CloseAction != nil {
			switch *message.CloseAction {
			case "", desktop.CloseToTray, desktop.CloseToQuit:
				host.saveCloseAction(*message.CloseAction)
			}
		}
	case "desktop-shortcut":
		if message.ShortcutEnabled != nil {
			host.saveShortcut(*message.ShortcutEnabled)
		}
	case "desktop-open-data-dir":
		host.openDataDirectory()
	case "desktop-check-update":
		host.checkUpdate(false)
	case "desktop-install-update":
		host.installUpdate(false)
	case "desktop-cancel-update":
		host.cancelUpdate()
	case "desktop-open-release":
		host.openReleasePage()
	}
}

func (host *desktopHost) controlAction(message desktopMessage) {
	switch message.Action {
	case "local":
		if host.page == "/choose" || host.page == "/offline" {
			host.useLocal()
		}
	case "server":
		if host.page == "/offline" {
			host.chooseServer()
		}
	case "connect":
		if host.page == "/server" || host.page == "/choose" {
			origin, err := desktop.ValidateRemoteOrigin(message.Origin)
			if err != nil {
				if view := host.guard.current(); view != nil {
					payload, _ := json.Marshal(map[string]string{"type": "server-address-error", "message": err.Error()})
					_ = webViewSetString(unsafe.Pointer(view), view.Vtbl.PostWebMessageAsJSON, string(payload))
				}
				return
			}
			next := host.settings
			next.Mode, next.RemoteOrigin = desktop.RemoteMode, origin
			host.applySource(next, true, false, true)
		}
	case "retry":
		if host.page == "/offline" {
			host.applySource(host.settings, false, false, true)
		}
	case "back":
		if host.page == "/server" {
			if host.returnPage != "" {
				host.showPage(host.returnPage, false)
			} else {
				host.applySource(host.settings, false, false, host.settings.Mode == desktop.RemoteMode)
			}
		}
	}
}

func (host *desktopHost) closePreview() {
	preview := host.preview
	if preview == nil {
		return
	}
	host.preview = nil
	host.beginWindowClose(preview.window, &preview.guard)
	preview.window.Close()
}

func (host *desktopHost) queuePopup(target string) {
	origin, generation := host.guard.origin, host.guard.generation
	go application.InvokeAsync(func() {
		if host.closing.Load() || host.busy || host.guard.generation != generation || host.guard.current() == nil {
			return
		}
		if desktop.AttachmentPreviewURL(target, origin) {
			host.openPreview(target, origin)
			return
		}
		if strings.Contains(target, "#") && desktop.SameDocumentFragment(host.guard.source(), target) {
			if err := host.guard.navigateView(target); err != nil {
				host.report(err)
			}
			return
		}
		host.withLeaveCheck("打开链接", func() {
			if host.guard.generation == generation {
				if err := host.guard.navigate(target, origin, false, true); err != nil {
					host.report(err)
				}
			}
		})
	})
}

func (host *desktopHost) openPreview(target, origin string) {
	host.closePreview()
	window := application.NewWindow(application.WebviewWindowOptions{
		Name: "preview", Title: "Moerise · 预览", URL: "/preview", Width: 880, Height: 680, Hidden: true,
		Frameless: true, BackgroundColour: windowPaper(w32.IsSystemCurrentlyDarkMode()),
		Permissions: map[application.PermissionType]application.Permission{application.PermissionClipboardRead: application.PermissionDefault},
		Windows:     application.WindowsWindow{Theme: application.SystemDefault, WebView2CompositionHosting: true},
	})
	preview := &attachmentPreview{window: window}
	preview.guard.lookup = func() webViewBinding { return wailsWebView(window) }
	preview.guard.previewOnly = true
	preview.guard.onLoaded = func() {
		go application.InvokeAsync(func() {
			if host.preview == preview && !host.closing.Load() && preview.guard.current() != nil {
				script := mountWindowChrome(window, &preview.guard, false)
				if host.dark != nil {
					script += fmt.Sprintf(`window.__moerisePreviewTheme?.(%t)`, *host.dark)
				}
				runWindowScript(&preview.guard, script)
			}
		})
	}
	preview.guard.onMessage = func(source string, message desktopMessage) {
		host.queueMessage(window, &preview.guard, source, message)
	}
	host.preview = preview
	window.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(*application.WindowEvent) {
		application.InvokeAsync(func() {
			if host.preview != preview || host.closing.Load() {
				return
			}
			attached, err := preview.guard.attach()
			if err == nil && !attached {
				return
			}
			if err == nil {
				err = preview.guard.navigate(target, origin, false, false)
			}
			if err != nil {
				host.closePreview()
				host.report(err)
				return
			}
			setWindowIcon(window)
			window.Show()
		})
	})
	window.RegisterHook(events.Common.WindowClosing, func(*application.WindowEvent) {
		application.InvokeSync(func() {
			host.beginWindowClose(window, &preview.guard)
			if host.preview == preview {
				host.preview = nil
			}
		})
	})
	host.app.Window.Add(window)
	window.Run()
}
