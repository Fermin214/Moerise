//go:build windows

package main

import (
	"errors"
	"reflect"
	"strings"
	"syscall"
	"unsafe"

	"github.com/wailsapp/go-webview2/pkg/combridge"
	wv "github.com/wailsapp/go-webview2/pkg/webview2"
	"github.com/wailsapp/wails/v3/pkg/application"
	"golang.org/x/sys/windows"

	"moerise/cmd/moerise-desktop/internal/desktop"
)

type webViewEvent[Args any] interface {
	invoke(*wv.ICoreWebView2, *Args) uintptr
}

type webViewCallback[Args any] func(*wv.ICoreWebView2, *Args) uintptr

func (callback webViewCallback[Args]) invoke(view *wv.ICoreWebView2, args *Args) uintptr {
	return callback(view, args)
}

func registerWebViewEvent[Args any](iid string) {
	combridge.RegisterVTable[combridge.IUnknown, webViewEvent[Args]](iid,
		func(self uintptr, sender *wv.ICoreWebView2, args *Args) uintptr {
			return combridge.Resolve[webViewEvent[Args]](self).invoke(sender, args)
		})
}

func init() {
	registerWebViewEvent[wv.ICoreWebView2NavigationStartingEventArgs]("{9ADBE429-F36D-432B-9DDC-F8881FBD76E3}")
	registerWebViewEvent[wv.ICoreWebView2NavigationCompletedEventArgs]("{D33A35BF-1C49-4F98-93AB-006E0533FE1C}")
	registerWebViewEvent[wv.ICoreWebView2NewWindowRequestedEventArgs]("{D4C185FE-C81C-4989-97AF-2D3FA7AB5651}")
	registerWebViewEvent[wv.ICoreWebView2ScriptDialogOpeningEventArgs]("{EF381BF9-AFA8-4E37-91C4-8AC48524BDFB}")
}

type webViewSubscription struct {
	remove wv.ComProc
	token  uint64
}

func bindWebViewEvent[Args any](guard *guardedWebView, add, remove wv.ComProc, callback webViewCallback[Args]) error {
	view := guard.current()
	if view == nil {
		return errWebViewUnavailable
	}
	event := combridge.New[webViewEvent[Args]](callback)
	defer event.Close()
	var token uint64
	result, _, _ := add.Call(uintptr(unsafe.Pointer(view)), event.Ref(), uintptr(unsafe.Pointer(&token)))
	if result != 0 {
		return syscall.Errno(result)
	}
	guard.subscriptions = append(guard.subscriptions, webViewSubscription{remove: remove, token: token})
	return nil
}

func (event webViewSubscription) unsubscribe(view *wv.ICoreWebView2) {
	if unsafe.Sizeof(uintptr(0)) == 4 {
		_, _, _ = event.remove.Call(uintptr(unsafe.Pointer(view)), uintptr(event.token), uintptr(event.token>>32))
		return
	}
	_, _, _ = event.remove.Call(uintptr(unsafe.Pointer(view)), uintptr(event.token))
}

func webViewString(object unsafe.Pointer, getter wv.ComProc) (string, error) {
	var text *uint16
	result, _, _ := getter.Call(uintptr(object), uintptr(unsafe.Pointer(&text)))
	if result != 0 {
		return "", syscall.Errno(result)
	}
	defer windows.CoTaskMemFree(unsafe.Pointer(text))
	return windows.UTF16PtrToString(text), nil
}

func webViewFlag(object unsafe.Pointer, setter wv.ComProc, enabled bool) error {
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
	view        *wv.ICoreWebView2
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
		binding.view = (*wv.ICoreWebView2)(view.UnsafePointer())
	}
	return binding
}

var errWebViewUnavailable = errors.New("WebView2 尚未就绪")

type guardedWebView struct {
	lookup        func() webViewBinding
	binding       webViewBinding
	subscriptions []webViewSubscription
	closed        bool
	previewOnly   bool
	origin        string
	target        string
	navigationID  uint64
	navigating    bool
	generation    uint64
	quiet         bool
	firstRemote   desktop.FirstRemoteNavigation
	onOffline     func()
	onLoaded      func()
	onPopup       func(string)
}

func (guard *guardedWebView) current() *wv.ICoreWebView2 {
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
		bindWebViewEvent(guard, table.AddNavigationCompleted, table.RemoveNavigationCompleted, guard.completed),
		bindWebViewEvent(guard, table.AddNewWindowRequested, table.RemoveNewWindowRequested, guard.popup),
		bindWebViewEvent(guard, table.AddScriptDialogOpening, table.RemoveScriptDialogOpening, guard.scriptDialog),
	); err != nil {
		guard.detach()
		return false, err
	}
	return true, nil
}

func (guard *guardedWebView) detach() {
	binding, subscriptions := guard.binding, guard.subscriptions
	guard.binding, guard.subscriptions = webViewBinding{}, nil
	for _, event := range subscriptions {
		if guard.lookup() != binding {
			return
		}
		event.unsubscribe(binding.view)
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

func setBrowserDialogs(view *wv.ICoreWebView2, enabled bool) error {
	settings, err := view.GetSettings()
	if err != nil {
		return err
	}
	defer settings.Vtbl.CallRelease(unsafe.Pointer(settings))
	return webViewFlag(unsafe.Pointer(settings), settings.Vtbl.PutAreDefaultScriptDialogsEnabled, enabled)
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
	if err := view.Navigate(target); err != nil {
		if guard.binding == binding && guard.current() == view && *recoveryURL == target {
			*recoveryURL = previous
		}
		return err
	}
	return nil
}

func (guard *guardedWebView) starting(view *wv.ICoreWebView2, args *wv.ICoreWebView2NavigationStartingEventArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	uri, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetUri)
	if err != nil {
		_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutCancel, true)
		return 0
	}
	id, idErr := args.GetNavigationId()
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
		user, _ := args.GetIsUserInitiated()
		redirect, _ := args.GetIsRedirected()
		if user && !redirect {
			go func() { _ = openShell(uri, "") }()
		}
	}
	_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutCancel, true)
	return 0
}

func (guard *guardedWebView) completed(view *wv.ICoreWebView2, args *wv.ICoreWebView2NavigationCompletedEventArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	id, idErr := args.GetNavigationId()
	if idErr == nil && guard.navigating && id == guard.navigationID {
		guard.navigating = false
		if guard.quiet && guard.current() == view {
			_ = setBrowserDialogs(view, true)
			guard.quiet = false
		}
	}
	success, _ := args.GetIsSuccess()
	if success {
		source := guard.source()
		if guard.current() == view && desktop.SameOrigin(source, guard.origin) &&
			(!guard.previewOnly || desktop.AttachmentPreviewURL(source, guard.origin)) {
			*guard.binding.recoveryURL = source
		}
	}
	if idErr == nil && guard.firstRemote.Failed(id, success) && guard.onOffline != nil {
		guard.onOffline()
	} else if success && guard.onLoaded != nil {
		guard.onLoaded()
	}
	return 0
}

func (guard *guardedWebView) popup(view *wv.ICoreWebView2, args *wv.ICoreWebView2NewWindowRequestedEventArgs) uintptr {
	_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutHandled, true)
	if guard.current() != view {
		return 0
	}
	uri, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetUri)
	user, _ := args.GetIsUserInitiated()
	if err != nil || !user {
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

func (guard *guardedWebView) scriptDialog(view *wv.ICoreWebView2, args *wv.ICoreWebView2ScriptDialogOpeningEventArgs) uintptr {
	if guard.current() != view {
		return 0
	}
	kind, _ := args.GetKind()
	if guard.quiet && kind == wv.COREWEBVIEW2_SCRIPT_DIALOG_KIND_BEFOREUNLOAD {
		_ = args.Accept()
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
