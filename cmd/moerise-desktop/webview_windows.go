//go:build windows

package main

import (
	"encoding/json"
	"errors"
	"log/slog"
	"reflect"
	"strings"
	"syscall"
	"unsafe"

	"github.com/wailsapp/go-webview2/pkg/combridge"
	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/w32"
	"golang.org/x/sys/windows"

	"moerise/cmd/moerise-desktop/internal/desktop"
)

type webViewEvent[Args any] interface {
	invoke(*coreWebView, *Args) uintptr
}

type webViewCallback[Args any] func(*coreWebView, *Args) uintptr

func (callback webViewCallback[Args]) invoke(view *coreWebView, args *Args) uintptr {
	return callback(view, args)
}

func registerWebViewEvent[Args any](iid string) {
	combridge.RegisterVTable[combridge.IUnknown, webViewEvent[Args]](iid,
		func(self uintptr, sender *coreWebView, args *Args) uintptr {
			return combridge.Resolve[webViewEvent[Args]](self).invoke(sender, args)
		})
}

func init() {
	registerWebViewEvent[navigationStartingArgs]("{9ADBE429-F36D-432B-9DDC-F8881FBD76E3}")
	registerWebViewEvent[contentLoadingArgs]("{364471E7-F2BE-4910-BDBA-D72077D51C4B}")
	registerWebViewEvent[navigationCompletedArgs]("{D33A35BF-1C49-4F98-93AB-006E0533FE1C}")
	registerWebViewEvent[newWindowRequestedArgs]("{D4C185FE-C81C-4989-97AF-2D3FA7AB5651}")
	registerWebViewEvent[scriptDialogOpeningArgs]("{EF381BF9-AFA8-4E37-91C4-8AC48524BDFB}")
	registerWebViewEvent[downloadStartingArgs]("{EFEDC989-C396-41CA-83F7-07F845A55724}")
	registerWebViewEvent[webMessageArgs]("{57213F19-00E6-49FA-8E07-898EA01ECBD2}")
}

type webViewSubscription struct {
	remove w32.ComProc
	token  uint64
}

func bindWebViewEvent[Args any](guard *guardedWebView, add, remove w32.ComProc, callback webViewCallback[Args]) error {
	view := guard.current()
	if view == nil {
		return errWebViewUnavailable
	}
	subscription, err := subscribeWebView(unsafe.Pointer(view), add, remove, callback)
	if err == nil {
		guard.subscriptions = append(guard.subscriptions, subscription)
	}
	return err
}

func subscribeWebView[Args any](view unsafe.Pointer, add, remove w32.ComProc, callback webViewCallback[Args]) (webViewSubscription, error) {
	event := combridge.New[webViewEvent[Args]](callback)
	defer event.Close()
	var token uint64
	result, _, _ := add.Call(uintptr(view), event.Ref(), uintptr(unsafe.Pointer(&token)))
	if result != 0 {
		return webViewSubscription{}, syscall.Errno(result)
	}
	return webViewSubscription{remove: remove, token: token}, nil
}

func (event webViewSubscription) unsubscribe(view unsafe.Pointer) {
	if unsafe.Sizeof(uintptr(0)) == 4 {
		_, _, _ = event.remove.Call(uintptr(view), uintptr(event.token), uintptr(event.token>>32))
		return
	}
	_, _, _ = event.remove.Call(uintptr(view), uintptr(event.token))
}

func webViewString(object unsafe.Pointer, getter w32.ComProc) (string, error) {
	var text *uint16
	result, _, _ := getter.Call(uintptr(object), uintptr(unsafe.Pointer(&text)))
	if result != 0 {
		return "", syscall.Errno(result)
	}
	defer windows.CoTaskMemFree(unsafe.Pointer(text))
	return windows.UTF16PtrToString(text), nil
}

func webViewFlag(object unsafe.Pointer, setter w32.ComProc, enabled bool) error {
	var value uintptr
	if enabled {
		value = 1
	}
	result, _, _ := setter.Call(uintptr(object), value)
	if result != 0 {
		return syscall.Errno(result)
	}
	return nil
}

type chromiumController interface {
	IsReady() bool
	Close()
}

type webViewBinding struct {
	controller  chromiumController
	view        *coreWebView
	recoveryURL *string
}

func wailsWebView(window *application.WebviewWindow) webViewBinding {
	implementation := reflect.ValueOf(window).Elem().FieldByName("impl")
	if implementation.Kind() != reflect.Interface || implementation.IsNil() {
		return webViewBinding{}
	}
	nativeWindow := implementation.Elem()
	if nativeWindow.Kind() != reflect.Pointer || nativeWindow.IsNil() {
		return webViewBinding{}
	}
	native := nativeWindow.Elem()
	chromium := native.FieldByName("chromium")
	if chromium.Kind() != reflect.Pointer || chromium.IsNil() {
		return webViewBinding{}
	}
	recoveryURL := native.FieldByName("lastNavigatedURL")
	if !recoveryURL.IsValid() || recoveryURL.Type() != reflect.TypeFor[string]() || !recoveryURL.CanAddr() {
		return webViewBinding{}
	}
	view := chromium.Elem().FieldByName("webview")
	if view.Kind() != reflect.Pointer ||
		view.Type().Elem().PkgPath() != "github.com/wailsapp/wails/v3/internal/webview2/pkg/edge" ||
		view.Type().Elem().Name() != "ICoreWebView2" {
		return webViewBinding{}
	}
	controller, ok := reflect.NewAt(chromium.Type().Elem(), chromium.UnsafePointer()).Interface().(chromiumController)
	if !ok {
		return webViewBinding{}
	}
	binding := webViewBinding{controller: controller, recoveryURL: (*string)(recoveryURL.Addr().UnsafePointer())}
	if controller.IsReady() {
		binding.view = (*coreWebView)(view.UnsafePointer())
	}
	return binding
}

var errWebViewUnavailable = errors.New("WebView2 尚未就绪")

type guardedWebView struct {
	lookup          func() webViewBinding
	chrome          windowChromeState
	binding         webViewBinding
	subscriptions   []webViewSubscription
	unbindDownloads func(bool)
	closed          bool
	previewOnly     bool
	origin          string
	target          string
	navigationID    uint64
	navigating      bool
	generation      uint64
	quiet           bool
	firstRemote     desktop.FirstRemoteNavigation
	onOffline       func()
	onDocument      func()
	onLoaded        func()
	onPopup         func(string)
	onMessage       func(string, desktopMessage)
}

func (guard *guardedWebView) current() *coreWebView {
	if guard.closed || guard.binding.view == nil || guard.binding != guard.lookup() {
		return nil
	}
	return guard.binding.view
}

func (guard *guardedWebView) attach() (bool, error) {
	if guard.closed {
		return false, nil
	}
	binding := guard.lookup()
	if binding.controller == nil {
		return false, errors.New("无法连接 Wails WebView2 导航接口")
	}
	if binding.view == nil || guard.binding == binding {
		return false, nil
	}
	guard.detach()
	guard.binding = binding
	guard.target, guard.quiet, guard.navigating = "", false, false
	guard.generation++
	table := binding.view.Vtbl
	if err := errors.Join(
		bindWebViewEvent(guard, table.AddNavigationStarting, table.RemoveNavigationStarting, guard.starting),
		bindWebViewEvent(guard, table.AddContentLoading, table.RemoveContentLoading, guard.contentLoading),
		bindWebViewEvent(guard, table.AddNavigationCompleted, table.RemoveNavigationCompleted, guard.completed),
		bindWebViewEvent(guard, table.AddNewWindowRequested, table.RemoveNewWindowRequested, guard.popup),
		bindWebViewEvent(guard, table.AddScriptDialogOpening, table.RemoveScriptDialogOpening, guard.scriptDialog),
		bindWebViewEvent(guard, table.AddWebMessageReceived, table.RemoveWebMessageReceived, guard.messageReceived),
	); err != nil {
		guard.detach()
		return false, err
	}
	guard.bindDownloads(binding.view)
	if table.GetSettings != 0 {
		if err := setBuiltInErrorPages(binding.view, false); err != nil {
			slog.Warn("关闭 WebView2 默认错误页", "error", err)
		}
	}
	return true, nil
}

func (guard *guardedWebView) bindDownloads(view *coreWebView) {
	downloads := view.downloads()
	if downloads == nil {
		return
	}
	pointer := unsafe.Pointer(downloads)
	table := downloads.Vtbl
	subscription, err := subscribeWebView(pointer, table.AddDownloadStarting, table.RemoveDownloadStarting,
		func(_ *coreWebView, args *downloadStartingArgs) uintptr {
			if guard.current() == view && webViewFlag(unsafe.Pointer(args), args.Vtbl.PutHandled, true) == nil && !guard.previewOnly {
				_ = guard.execJS(`window.dispatchEvent(new Event('moerisedownloadstart'));`)
			}
			return 0
		})
	if err != nil {
		_ = table.CallRelease(pointer)
		return
	}
	guard.unbindDownloads = func(attached bool) {
		if attached {
			subscription.unsubscribe(pointer)
		}
		_ = table.CallRelease(pointer)
	}
}

func (guard *guardedWebView) messageReceived(view *coreWebView, args *webMessageArgs) uintptr {
	if guard.current() != view || guard.onMessage == nil {
		return 0
	}
	source, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetSource)
	if err != nil {
		return 0
	}
	raw, err := webViewString(unsafe.Pointer(args), args.Vtbl.TryGetWebMessageAsString)
	var message desktopMessage
	if err == nil && len(raw) <= 4096 && json.Unmarshal([]byte(raw), &message) == nil && guard.checkMessageSource(source, message) {
		guard.onMessage(source, message)
	}
	return 0
}

func (guard *guardedWebView) checkMessageSource(source string, message desktopMessage) bool {
	if desktop.SameWebDocument(source, guard.source()) {
		return true
	}
	guard.acknowledgeWindowAction(source, message)
	return false
}

func (guard *guardedWebView) onStartingPage() bool {
	page, origin := desktop.WebURL(guard.source())
	return origin == desktop.ControlOrigin && page.Path == startingPage
}

func (guard *guardedWebView) acknowledgeWindowAction(source string, message desktopMessage) {
	waitsForPaint := message.Action == "window-close" || message.Action == "window-minimize" ||
		message.Action == "close-choice" && message.Choice == desktop.CloseToTray
	if !waitsForPaint || message.WindowActionID == "" {
		return
	}
	_, origin := desktop.WebURL(source)
	if (origin == desktop.ControlOrigin || origin == guard.origin) && desktop.SameOrigin(guard.source(), origin) {
		id, _ := json.Marshal(message.WindowActionID)
		runWindowScript(guard, `window.__moeriseWindowActionHandled?.(`+string(id)+`)`)
	}
}

func (guard *guardedWebView) detach() {
	binding, subscriptions := guard.binding, guard.subscriptions
	guard.binding, guard.subscriptions = webViewBinding{}, nil
	if guard.unbindDownloads != nil {
		guard.unbindDownloads(guard.lookup() == binding)
		guard.unbindDownloads = nil
	}
	for _, event := range subscriptions {
		if guard.lookup() != binding {
			return
		}
		event.unsubscribe(unsafe.Pointer(binding.view))
	}
}

func (guard *guardedWebView) beginClose() {
	if guard.closed {
		return
	}
	guard.closed = true
	guard.detach()
}

func (guard *guardedWebView) releaseController() {
	if guard.lookup == nil {
		return
	}
	binding := guard.lookup()
	guard.lookup = nil
	if controller := binding.controller; controller != nil {
		controller.Close()
	}
}

func setBrowserDialogs(view *coreWebView, enabled bool) error {
	settings, err := view.settings()
	if err != nil {
		return err
	}
	defer settings.Vtbl.CallRelease(unsafe.Pointer(settings))
	return webViewFlag(unsafe.Pointer(settings), settings.Vtbl.PutAreDefaultScriptDialogsEnabled, enabled)
}

func setBuiltInErrorPages(view *coreWebView, enabled bool) error {
	settings, err := view.settings()
	if err != nil {
		return err
	}
	defer settings.Vtbl.CallRelease(unsafe.Pointer(settings))
	if settings.Vtbl.PutIsBuiltInErrorPageEnabled == 0 {
		return nil
	}
	return webViewFlag(unsafe.Pointer(settings), settings.Vtbl.PutIsBuiltInErrorPageEnabled, enabled)
}

func (guard *guardedWebView) navigate(target, origin string, remote, quiet bool) error {
	view := guard.current()
	if view == nil {
		return errWebViewUnavailable
	}
	if strings.Contains(target, "#") && desktop.SameDocumentFragment(guard.source(), target) {
		return guard.navigateView(target)
	}
	if quiet != guard.quiet {
		if err := setBrowserDialogs(view, !quiet); err != nil {
			return err
		}
		if guard.current() != view {
			return errWebViewUnavailable
		}
	}
	guard.generation++
	guard.target, guard.origin, guard.quiet, guard.navigating = target, origin, quiet, false
	guard.firstRemote = desktop.NewFirstRemoteNavigation(remote)
	if err := guard.navigateView(target); err != nil {
		guard.target, guard.quiet = "", false
		guard.firstRemote = desktop.FirstRemoteNavigation{}
		if quiet && guard.current() == view {
			return errors.Join(err, setBrowserDialogs(view, true))
		}
		return err
	}
	return nil
}

func (guard *guardedWebView) navigateView(target string) error {
	view := guard.current()
	if view == nil {
		return errWebViewUnavailable
	}
	binding := guard.binding
	recoveryURL := binding.recoveryURL
	previous := *recoveryURL
	*recoveryURL = target
	if err := webViewSetString(unsafe.Pointer(view), view.Vtbl.Navigate, target); err != nil {
		if guard.binding == binding && guard.current() == view && *recoveryURL == target {
			*recoveryURL = previous
		}
		return err
	}
	return nil
}

func (guard *guardedWebView) starting(view *coreWebView, args *navigationStartingArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	uri, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetUri)
	if err != nil {
		_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutCancel, true)
		return 0
	}
	id, idErr := webViewProperty[uint64](unsafe.Pointer(args), args.Vtbl.GetNavigationID)
	if guard.target != "" && uri == guard.target {
		guard.target, guard.navigationID, guard.navigating = "", id, idErr == nil
		if guard.navigating {
			guard.firstRemote.Begin(id)
		}
		return 0
	}
	if guard.origin == "" && uri == *guard.binding.recoveryURL && desktop.SameOrigin(uri, desktop.ControlOrigin) {
		return 0
	}
	switch desktop.NavigationPolicy(uri, guard.origin) {
	case desktop.KeepNavigation:
		if !guard.previewOnly || desktop.AttachmentPreviewURL(uri, guard.origin) {
			return 0
		}
	case desktop.OpenExternal:
		user, _ := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetIsUserInitiated)
		redirect, _ := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetIsRedirected)
		if user != 0 && redirect == 0 {
			go func() { _ = openShell(uri, "") }()
		}
	}
	_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutCancel, true)
	return 0
}

func (guard *guardedWebView) contentLoading(view *coreWebView, _ *contentLoadingArgs) uintptr {
	if guard.onDocument != nil && guard.current() == view {
		guard.onDocument()
	}
	return 0
}

func (guard *guardedWebView) completed(view *coreWebView, args *navigationCompletedArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	id, idErr := webViewProperty[uint64](unsafe.Pointer(args), args.Vtbl.GetNavigationID)
	if idErr == nil && guard.navigating && id == guard.navigationID {
		guard.navigating = false
		if guard.quiet && guard.current() == view {
			_ = setBrowserDialogs(view, true)
			guard.quiet = false
		}
	}
	isSuccess, _ := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetIsSuccess)
	success := isSuccess != 0
	if success {
		source := guard.source()
		if guard.current() == view && desktop.SameOrigin(source, guard.origin) &&
			(!guard.previewOnly || desktop.AttachmentPreviewURL(source, guard.origin)) {
			*guard.binding.recoveryURL = source
		}
	}
	if idErr == nil {
		if failed, elapsed := guard.firstRemote.FailedWithDuration(id, success); failed {
			var status int32 = -1
			if args.Vtbl.GetWebErrorStatus != 0 {
				if value, err := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetWebErrorStatus); err == nil {
					status = value
				}
			}
			slog.Warn("首个远程导航失败", "navigation_id", id, "elapsed_ms", elapsed.Milliseconds(), "web_error_status", status)
			if guard.onOffline != nil {
				guard.onOffline()
			}
			return 0
		}
	}
	if success && guard.onLoaded != nil {
		guard.onLoaded()
	}
	return 0
}

func (guard *guardedWebView) popup(view *coreWebView, args *newWindowRequestedArgs) uintptr {
	_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutHandled, true)
	if guard.current() != view {
		return 0
	}
	uri, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetUri)
	user, _ := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetIsUserInitiated)
	if err != nil || user == 0 {
		return 0
	}
	switch desktop.NavigationPolicy(uri, guard.origin) {
	case desktop.KeepNavigation:
		if guard.onPopup != nil {
			guard.onPopup(uri)
		}
	case desktop.OpenExternal:
		go func() { _ = openShell(uri, "") }()
	}
	return 0
}

func (guard *guardedWebView) scriptDialog(view *coreWebView, args *scriptDialogOpeningArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	kind, _ := webViewProperty[int32](unsafe.Pointer(args), args.Vtbl.GetKind)
	if guard.quiet && kind == webViewBeforeUnloadDialog {
		_, _, _ = args.Vtbl.Accept.Call(uintptr(unsafe.Pointer(args)))
	}
	return 0
}

func (guard *guardedWebView) source() string {
	view := guard.current()
	if view == nil {
		return ""
	}
	source, _ := webViewString(unsafe.Pointer(view), view.Vtbl.GetSource)
	return source
}

func (guard *guardedWebView) execJS(script string) error {
	view := guard.current()
	if view == nil {
		return errWebViewUnavailable
	}
	text, err := windows.UTF16PtrFromString(script)
	if err != nil {
		return err
	}
	result, _, _ := view.Vtbl.ExecuteScript.Call(uintptr(unsafe.Pointer(view)), uintptr(unsafe.Pointer(text)), 0)
	if result != 0 {
		return syscall.Errno(result)
	}
	return nil
}
