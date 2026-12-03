//go:build windows

package main

import (
	"errors"
	"reflect"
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

func bindWebViewEvent[Args any](view *wv.ICoreWebView2, proc wv.ComProc, callback webViewCallback[Args]) error {
	event := combridge.New[webViewEvent[Args]](callback)
	defer event.Close()
	var token wv.EventRegistrationToken
	result, _, _ := proc.Call(uintptr(unsafe.Pointer(view)), event.Ref(), uintptr(unsafe.Pointer(&token)))
	if result != 0 {
		return syscall.Errno(result)
	}
	return nil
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

func wailsWebView(window *application.WebviewWindow) (*wv.ICoreWebView2, error) {
	implementation := reflect.ValueOf(window).Elem().FieldByName("impl")
	if implementation.Kind() == reflect.Interface && !implementation.IsNil() {
		nativeWindow := implementation.Elem()
		if nativeWindow.Kind() == reflect.Pointer && !nativeWindow.IsNil() {
			chromium := nativeWindow.Elem().FieldByName("chromium")
			if chromium.Kind() == reflect.Pointer && !chromium.IsNil() {
				view := chromium.Elem().FieldByName("webview")
				if view.Kind() == reflect.Pointer && !view.IsNil() &&
					view.Type().Elem().PkgPath() == "github.com/wailsapp/wails/v3/internal/webview2/pkg/edge" &&
					view.Type().Elem().Name() == "ICoreWebView2" {
					return (*wv.ICoreWebView2)(view.UnsafePointer()), nil
				}
			}
		}
	}
	return nil, errors.New("无法连接 Wails WebView2 导航接口")
}

type guardedWebView struct {
	view         *wv.ICoreWebView2
	origin       string
	target       string
	navigationID uint64
	navigating   bool
	generation   uint64
	quiet        bool
	firstRemote  desktop.FirstRemoteNavigation
	onOffline    func()
	onLoaded     func()
	onPreview    func(string)
}

func (guard *guardedWebView) attach(view *wv.ICoreWebView2) error {
	table := view.Vtbl
	if err := errors.Join(
		bindWebViewEvent(view, table.AddNavigationStarting, guard.starting),
		bindWebViewEvent(view, table.AddNavigationCompleted, guard.completed),
		bindWebViewEvent(view, table.AddNewWindowRequested, guard.popup),
		bindWebViewEvent(view, table.AddScriptDialogOpening, guard.scriptDialog),
	); err != nil {
		return err
	}
	guard.view = view
	return nil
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
	if quiet != guard.quiet {
		if err := setBrowserDialogs(guard.view, !quiet); err != nil {
			return err
		}
	}
	guard.generation++
	guard.target, guard.origin, guard.quiet, guard.navigating = target, origin, quiet, false
	guard.firstRemote = desktop.NewFirstRemoteNavigation(remote)
	if err := guard.view.Navigate(target); err != nil {
		guard.target, guard.quiet = "", false
		guard.firstRemote = desktop.FirstRemoteNavigation{}
		if quiet {
			return errors.Join(err, setBrowserDialogs(guard.view, true))
		}
		return err
	}
	return nil
}

func (guard *guardedWebView) starting(_ *wv.ICoreWebView2, args *wv.ICoreWebView2NavigationStartingEventArgs) uintptr {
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
	switch desktop.NavigationPolicy(uri, guard.origin) {
	case desktop.KeepNavigation:
		return 0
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
	id, idErr := args.GetNavigationId()
	if idErr == nil && guard.navigating && id == guard.navigationID {
		guard.navigating = false
		if guard.quiet {
			_ = setBrowserDialogs(view, true)
			guard.quiet = false
		}
	}
	success, _ := args.GetIsSuccess()
	if idErr == nil && guard.firstRemote.Failed(id, success) && guard.onOffline != nil {
		guard.onOffline()
	} else if success && guard.onLoaded != nil {
		guard.onLoaded()
	}
	return 0
}

func (guard *guardedWebView) popup(_ *wv.ICoreWebView2, args *wv.ICoreWebView2NewWindowRequestedEventArgs) uintptr {
	_ = webViewFlag(unsafe.Pointer(args), args.Vtbl.PutHandled, true)
	uri, err := webViewString(unsafe.Pointer(args), args.Vtbl.GetUri)
	user, _ := args.GetIsUserInitiated()
	if err != nil || !user {
		return 0
	}
	switch desktop.NavigationPolicy(uri, guard.origin) {
	case desktop.KeepNavigation:
		if guard.onPreview != nil {
			guard.onPreview(uri)
		}
	case desktop.OpenExternal:
		go func() { _ = openShell(uri, "") }()
	}
	return 0
}

func (guard *guardedWebView) scriptDialog(_ *wv.ICoreWebView2, args *wv.ICoreWebView2ScriptDialogOpeningEventArgs) uintptr {
	kind, _ := args.GetKind()
	if guard.quiet && kind == wv.COREWEBVIEW2_SCRIPT_DIALOG_KIND_BEFOREUNLOAD {
		_ = args.Accept()
	}
	return 0
}

func (guard *guardedWebView) source() string {
	if guard.view == nil {
		return ""
	}
	source, _ := webViewString(unsafe.Pointer(guard.view), guard.view.Vtbl.GetSource)
	return source
}
