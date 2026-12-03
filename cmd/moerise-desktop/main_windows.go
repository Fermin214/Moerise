//go:build windows

package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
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

type desktopHost struct {
	root         string
	paths        moerise.DesktopPaths
	app          *application.App
	window       *application.WebviewWindow
	guard        guardedWebView
	preview      *attachmentPreview
	settings     desktop.Settings
	page         string
	returnPage   string
	leave        desktop.LeaveCheck
	busy         bool
	applying     bool
	sourceReady  func()
	hotkey       *application.MenuItem
	browser      *application.MenuItem
	shortcut     bool
	closing      atomic.Bool
	quitPending  bool
	closingViews map[uintptr]*guardedWebView
	ready        atomic.Bool
	startup      sync.Once
	coreMu       sync.Mutex
	core         *localService
}

type attachmentPreview struct {
	window *application.WebviewWindow
	guard  guardedWebView
}

func main() {
	instance, err := acquireInstance()
	if err != nil {
		nativeError(0, "无法启动 Moerise。\n\n"+err.Error())
		os.Exit(1)
	}
	if instance == nil {
		return
	}
	err = runDesktop(instance)
	instance.close()
	if err != nil {
		os.Exit(1)
	}
}

func runDesktop(instance *singleInstance) error {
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
	stop, err := windows.CreateEvent(nil, 1, 0, nil)
	if err != nil {
		nativeError(0, err.Error())
		return err
	}
	defer windows.CloseHandle(stop)
	host := &desktopHost{root: root, paths: paths, page: startingPage}
	host.app = application.New(application.Options{
		Name: "Moerise",
		Windows: application.WindowsOptions{
			WndClass: desktopWindowClass, WndProcInterceptor: host.windowMessage,
			DisableQuitOnLastWindowClosed: true, WebviewUserDataPath: paths.WebView,
		},
		Assets:            application.AssetOptions{Handler: http.HandlerFunc(desktopPage), DisableLogging: true},
		RawMessageHandler: host.receiveMessage,
		ShouldQuit:        host.shouldQuit,
		OnShutdown:        host.shutdown,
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
		Name: "main", Title: "Moerise", URL: startingPage,
		Width: 1100, Height: 780, MinWidth: 560, MinHeight: 420,
		BackgroundColour: application.NewRGB(247, 246, 242),
		Permissions:      map[application.PermissionType]application.Permission{application.PermissionClipboardRead: application.PermissionDefault},
		Windows:          application.WindowsWindow{Theme: application.SystemDefault},
	})
	host.guard.lookup = func() webViewBinding { return wailsWebView(host.window) }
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
	host.guard.onLoaded = func() {
		generation := host.guard.generation
		go application.InvokeAsync(func() {
			if !host.closing.Load() && host.guard.generation == generation && host.guard.current() != nil {
				host.window.ExecJS(titleThemeJS)
			}
		})
	}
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
	settings, err := desktop.LoadSettings(host.paths.DesktopConfig)
	if err != nil {
		host.report(fmt.Errorf("无法读取 desktop.json：%w", err))
		host.app.Quit()
		return
	}
	host.settings = settings
	if !settings.DisableHotkey {
		if err := host.setShortcut(true); err != nil {
			host.report(fmt.Errorf("无法启用 %s：%w", captureShortcut, err))
		}
	}
	host.hotkey.SetChecked(host.shortcut)
	if settings.Mode == "" {
		host.showPage("/choose", false)
	} else {
		host.applySource(settings, false, false, settings.Mode == desktop.RemoteMode)
	}
}

func (host *desktopHost) setupTray() {
	menu := application.NewMenu()
	add := func(menu *application.Menu, title string, action func()) *application.MenuItem {
		return menu.Add(title).OnClick(func(*application.Context) { application.InvokeAsync(action) })
	}
	add(menu, "打开 Moerise", func() { host.activate(false) })
	switchSource := menu.AddSubmenu("切换资料源")
	add(switchSource, "本机模式", host.useLocal)
	add(switchSource, "连接已有服务器", host.chooseServer)
	host.browser = add(menu, "在浏览器中打开", host.openBrowser)
	host.browser.SetEnabled(false)
	add(menu, "打开数据目录", func() {
		if err := openDataDir(host.root); err != nil {
			host.report(err)
		}
	})
	host.hotkey = menu.AddCheckbox("启用 Ctrl+Alt+M 快捷键", true).OnClick(func(*application.Context) {
		application.InvokeAsync(host.toggleShortcut)
	})
	menu.AddSeparator()
	add(menu, "退出 Moerise", host.quitFromTray)
	wake := func() { application.InvokeAsync(func() { host.activate(false) }) }
	tray := host.app.SystemTray.New().SetIcon(desktopIcon()).SetMenu(menu).OnClick(wake).OnDoubleClick(wake)
	tray.SetTooltip("Moerise")
}

func (host *desktopHost) activate(capture bool) {
	if !host.ready.Load() || host.closing.Load() || host.guard.current() == nil || host.window.NativeWindow() == nil {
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
		host.window.ExecJS(focusComposerJS)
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
	next := host.settings
	if host.ready.Load() && !host.busy && !host.closing.Load() {
		next.DisableHotkey = host.shortcut
		if err := host.setShortcut(!next.DisableHotkey); err != nil {
			host.report(err)
		} else if err := desktop.SaveSettings(host.paths.DesktopConfig, next); err != nil {
			host.report(errors.Join(err, host.setShortcut(!host.settings.DisableHotkey)))
		} else {
			host.settings = next
		}
	}
	host.hotkey.SetChecked(host.shortcut)
}

func (host *desktopHost) report(err error) {
	owner := uintptr(host.window.NativeWindow())
	nativeError(owner, err.Error())
}

func (host *desktopHost) showPage(path string, confirmed bool) {
	query := url.Values{}
	if path == "/server" && host.settings.RemoteOrigin != "" {
		query.Set("origin", host.settings.RemoteOrigin)
	}
	target := (&url.URL{Scheme: "http", Host: "wails.localhost", Path: path, RawQuery: query.Encode()}).String()
	if err := host.guard.navigate(target, "", false, confirmed); err != nil {
		host.report(err)
		return
	}
	host.page = path
}

func (host *desktopHost) chooseServer() {
	if host.page == "/server" {
		host.activate(false)
		return
	}
	host.withLeaveCheck("切换资料源", func() {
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
	host.withLeaveCheck("切换资料源", func() {
		next := desktop.Settings{Mode: desktop.LocalMode, DisableHotkey: host.settings.DisableHotkey}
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
					host.window.ExecJS(fmt.Sprintf(checkLeaveJS, id))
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
				dialog.SetMessage("可能有未保存的草稿、附件或正在提交的修改。")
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
				host.closePreview()
				host.settings = next
				host.browser.SetEnabled(true)
				host.page = ""
				if err := host.guard.navigate(target, origin, firstRemote, confirmed); err != nil {
					if next.Mode == desktop.RemoteMode && firstRemote {
						host.showPage("/offline", false)
					} else {
						host.report(err)
					}
				}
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
		if err := desktop.SaveSettings(host.paths.DesktopConfig, next); err != nil {
			return "", "", err
		}
	}
	if next.Mode == desktop.RemoteMode {
		host.drainCore()
		return next.RemoteOrigin + "/", next.RemoteOrigin, nil
	}
	if !host.core.running() {
		service, err := startLocalService(host.root)
		if err != nil {
			if persist {
				err = errors.Join(err, desktop.SaveSettings(host.paths.DesktopConfig, previous))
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
	host.coreMu.Lock()
	defer host.coreMu.Unlock()
	host.drainCore()
}

func (host *desktopHost) quitFromTray() {
	host.withLeaveCheck("退出 Moerise", host.app.Quit)
}

func (host *desktopHost) shouldQuit() bool {
	if !host.quitPending {
		host.quitPending = true
		host.shutdown()
		host.closePreview()
		host.beginWindowClose(host.window, &host.guard)
		host.window.Close()
	}
	return len(host.closingViews) == 0
}

func (host *desktopHost) mainWindowClosing(event *application.WindowEvent) {
	if !host.closing.Load() {
		event.Cancel()
		host.window.Hide()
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
	switch msg {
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
			host.shutdown()
			go application.InvokeAsync(host.app.Quit)
		}
		return 0, true
	default:
		return 0, false
	}
}

type desktopMessage struct {
	Action    string `json:"action"`
	Origin    string `json:"origin"`
	RequestID string `json:"requestId"`
	Dirty     *bool  `json:"dirty"`
	Dark      *bool  `json:"dark"`
}

func (host *desktopHost) receiveMessage(window application.Window, raw string, source *application.OriginInfo) {
	if source == nil || source.Origin == "" || source.Origin != source.TopOrigin || len(raw) > 4096 {
		return
	}
	var message desktopMessage
	if json.Unmarshal([]byte(raw), &message) != nil {
		return
	}
	application.InvokeAsync(func() {
		if host.closing.Load() || window != host.window {
			return
		}
		current := host.guard.source()
		if current != source.TopOrigin || host.guard.current() == nil {
			return
		}
		if message.Action == "leave" && message.Dirty != nil && desktop.SameOrigin(current, host.guard.origin) {
			host.leave.Receive(message.RequestID, host.guard.origin, *message.Dirty)
			return
		}
		if message.Action == "theme" && message.Dark != nil {
			if desktop.SameOrigin(current, desktop.ControlOrigin) || desktop.SameOrigin(current, host.guard.origin) {
				setTitleTheme(host.window, *message.Dark)
			}
			return
		}
		parsed, origin := desktop.WebURL(current)
		if !host.busy && origin == desktop.ControlOrigin && parsed.Path == host.page {
			host.controlAction(message)
		}
	})
}

func (host *desktopHost) controlAction(message desktopMessage) {
	switch message.Action {
	case "local":
		if host.page == "/choose" || host.page == "/offline" {
			host.useLocal()
		}
	case "server":
		if host.page == "/choose" || host.page == "/offline" {
			host.chooseServer()
		}
	case "connect":
		if host.page == "/server" {
			origin, err := desktop.ValidateRemoteOrigin(message.Origin)
			if err != nil {
				if view := host.guard.current(); view != nil {
					payload, _ := json.Marshal(map[string]string{"type": "server-address-error", "message": err.Error()})
					_ = webViewSetString(unsafe.Pointer(view), view.Vtbl.PostWebMessageAsJSON, string(payload))
				}
				return
			}
			next := desktop.Settings{Mode: desktop.RemoteMode, RemoteOrigin: origin, DisableHotkey: host.settings.DisableHotkey}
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
		Permissions: map[application.PermissionType]application.Permission{application.PermissionClipboardRead: application.PermissionDefault},
		Windows:     application.WindowsWindow{Theme: application.SystemDefault},
	})
	preview := &attachmentPreview{window: window}
	preview.guard.lookup = func() webViewBinding { return wailsWebView(window) }
	preview.guard.previewOnly = true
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
