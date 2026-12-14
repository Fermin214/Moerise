//go:build windows

package main

import (
	"encoding/json"
	"errors"
	"reflect"
	"testing"
	"unsafe"

	"github.com/wailsapp/wails/v3/pkg/w32"
	"golang.org/x/sys/windows"
	"moerise/cmd/moerise-desktop/internal/desktop"
)

type testChromiumController struct {
	closed  bool
	onClose func()
}

func (controller *testChromiumController) IsReady() bool { return !controller.closed }

func (controller *testChromiumController) Close() {
	controller.closed = true
	if controller.onClose != nil {
		controller.onClose()
	}
}

func TestWindowActionReceiptForChangedWebMessageSource(t *testing.T) {
	const origin = "https://notes.example"
	const workspace = origin + "/workspace"
	duplicate := windows.NewLazySystemDLL("shlwapi.dll").NewProc("SHStrDupW")
	if err := duplicate.Find(); err != nil {
		t.Fatal(err)
	}
	stringGetter := func(value *string) w32.ComProc {
		return w32.NewComProc(func(_ uintptr, output **uint16) uintptr {
			text, _ := windows.UTF16PtrFromString(*value)
			result, _, _ := duplicate.Call(uintptr(unsafe.Pointer(text)), uintptr(unsafe.Pointer(output)))
			return result
		})
	}
	var source, current, raw string
	var scripts []string
	view := &coreWebView{Vtbl: &coreWebViewVtbl{
		GetSource: stringGetter(&current),
		ExecuteScript: w32.NewComProc(func(_ uintptr, script *uint16, _ uintptr) uintptr {
			scripts = append(scripts, windows.UTF16PtrToString(script))
			return 0
		}),
	}}
	binding := webViewBinding{controller: &testChromiumController{}, view: view}
	guard := guardedWebView{lookup: func() webViewBinding { return binding }, binding: binding, origin: origin}
	args := &webMessageArgs{Vtbl: &webMessageVtbl{GetSource: stringGetter(&source), TryGetWebMessageAsString: stringGetter(&raw)}}
	for _, tc := range []struct {
		name, source, current, afterQueue, action, choice string
		acknowledged                                      bool
	}{
		{name: "query changed before receipt", source: workspace, current: workspace + "?q=new", action: "window-close", acknowledged: true},
		{name: "path changed after queuing", source: workspace, current: workspace, afterQueue: origin + "/archived", action: "window-minimize", acknowledged: true},
		{name: "close-to-tray choice", source: desktop.ControlOrigin + "/choose", current: desktop.ControlOrigin + "/choose?x=1", action: "close-choice", choice: desktop.CloseToTray, acknowledged: true},
		{name: "different origin", source: "https://old.example/workspace", current: workspace, action: "window-close"},
		{name: "foreign origin", source: "https://other.example/workspace", current: "https://other.example/other", action: "window-close"},
		{name: "other action", source: workspace, current: workspace + "?q=new", action: "desktop-open-data-dir"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			source, current, scripts = tc.source, tc.current, nil
			message := desktopMessage{Action: tc.action, Choice: tc.choice, WindowActionID: "request"}
			body, _ := json.Marshal(message)
			raw = string(body)
			queued := false
			guard.onMessage = func(receivedSource string, received desktopMessage) {
				queued = true
				if tc.afterQueue != "" {
					current = tc.afterQueue
					if guard.checkMessageSource(receivedSource, received) {
						t.Error("accepted a queued action from the previous address")
					}
				}
			}
			guard.messageReceived(view, args)
			if queued != (tc.afterQueue != "") {
				t.Errorf("queued = %t", queued)
			}
			var wantScripts []string
			if tc.acknowledged {
				wantScripts = []string{`window.__moeriseWindowActionHandled?.("request")`}
			}
			if !reflect.DeepEqual(scripts, wantScripts) {
				t.Errorf("scripts = %q, want %q", scripts, wantScripts)
			}
		})
	}
}

func TestGuardWaitsForReplacementController(t *testing.T) {
	var navigations, sourceReads int
	view := &coreWebView{Vtbl: &coreWebViewVtbl{
		Navigate:  w32.NewComProc(func(_, _ uintptr) uintptr { navigations++; return 0 }),
		GetSource: w32.NewComProc(func(_, _ uintptr) uintptr { sourceReads++; return 0x80004005 }),
	}}
	first := &testChromiumController{}
	replacement := &testChromiumController{}
	recoveryURL := "http://wails.localhost/starting"
	active := webViewBinding{controller: first, view: view, recoveryURL: &recoveryURL}
	guard := guardedWebView{lookup: func() webViewBinding { return active }, binding: active}
	const origin = "https://notes.example"

	guard.source()
	if err := guard.navigate(origin, origin, false, false); err != nil {
		t.Fatal(err)
	}
	if recoveryURL != origin {
		t.Fatalf("Wails recovery URL = %q, want %q", recoveryURL, origin)
	}
	for _, binding := range []webViewBinding{
		{controller: replacement, recoveryURL: &recoveryURL},
		{controller: replacement, view: view, recoveryURL: &recoveryURL},
	} {
		active = binding
		if source := guard.source(); source != "" {
			t.Errorf("source from an unbound controller = %q", source)
		}
		if err := guard.navigate(origin, origin, false, false); !errors.Is(err, errWebViewUnavailable) {
			t.Errorf("navigate during rebinding: %v", err)
		}
	}
	if navigations != 1 || sourceReads != 1 {
		t.Fatalf("unbound controller received COM calls: navigations=%d source reads=%d", navigations, sourceReads)
	}
}

func TestGuardUnsubscribesBeforeClosing(t *testing.T) {
	var registered uint64
	var removed []uint64
	add := w32.NewComProc(func(_, _ uintptr, token *uint64) uintptr {
		registered++
		*token = registered
		return 0
	})
	remove := w32.NewComProc(func(_, token uintptr) uintptr {
		removed = append(removed, uint64(token))
		return 0
	})
	view := &coreWebView{Vtbl: &coreWebViewVtbl{
		AddNavigationStarting: add, RemoveNavigationStarting: remove,
		AddContentLoading: add, RemoveContentLoading: remove,
		AddNavigationCompleted: add, RemoveNavigationCompleted: remove,
		AddNewWindowRequested: add, RemoveNewWindowRequested: remove,
		AddScriptDialogOpening: add, RemoveScriptDialogOpening: remove,
		AddWebMessageReceived: add, RemoveWebMessageReceived: remove,
	}}
	var closeCount, removedAtClose int
	controller := &testChromiumController{onClose: func() {
		closeCount++
		removedAtClose = len(removed)
	}}
	guard := guardedWebView{lookup: func() webViewBinding {
		return webViewBinding{controller: controller, view: view}
	}}
	if attached, err := guard.attach(); !attached || err != nil {
		t.Fatalf("attach = %t, %v", attached, err)
	}
	expected := []uint64{1, 2, 3, 4, 5, 6}
	guard.beginClose()
	guard.beginClose()
	if controller.closed || guard.current() != nil || !reflect.DeepEqual(removed, expected) {
		t.Fatalf("controller unavailable to Wails during window close: closed = %t, removed = %v", controller.closed, removed)
	}
	guard.releaseController()
	guard.releaseController()
	if closeCount != 1 || guard.current() != nil || removedAtClose != len(expected) || !reflect.DeepEqual(removed, expected) {
		t.Fatalf("close count = %d, tokens removed = %v, removed before close = %d", closeCount, removed, removedAtClose)
	}
}

func TestGuardDisablesBuiltInErrorPageAndReportsWebErrorStatus(t *testing.T) {
	var builtInErrorPageCalls []uintptr
	var settingsReleased int
	settings := &webViewSettings{Vtbl: &webViewSettingsVtbl{
		IUnknownVtbl: w32.IUnknownVtbl{
			Release: w32.NewComProc(func(_ uintptr) uintptr {
				settingsReleased++
				return 0
			}),
		},
		PutIsBuiltInErrorPageEnabled: w32.NewComProc(func(_ uintptr, enabled uintptr) uintptr {
			builtInErrorPageCalls = append(builtInErrorPageCalls, enabled)
			return 0
		}),
	}}
	var registered uint64
	add := w32.NewComProc(func(_, _ uintptr, token *uint64) uintptr {
		registered++
		*token = registered
		return 0
	})
	remove := w32.NewComProc(func(_, _ uintptr) uintptr { return 0 })
	view := &coreWebView{Vtbl: &coreWebViewVtbl{
		GetSettings: w32.NewComProc(func(_ uintptr, out **webViewSettings) uintptr {
			*out = settings
			return 0
		}),
		AddNavigationStarting: add, RemoveNavigationStarting: remove,
		AddContentLoading: add, RemoveContentLoading: remove,
		AddNavigationCompleted: add, RemoveNavigationCompleted: remove,
		AddNewWindowRequested: add, RemoveNewWindowRequested: remove,
		AddScriptDialogOpening: add, RemoveScriptDialogOpening: remove,
		AddWebMessageReceived: add, RemoveWebMessageReceived: remove,
	}}
	controller := &testChromiumController{}
	binding := webViewBinding{controller: controller, view: view}
	offlineCount := 0
	guard := guardedWebView{
		lookup:    func() webViewBinding { return binding },
		onOffline: func() { offlineCount++ },
	}
	if attached, err := guard.attach(); !attached || err != nil {
		t.Fatalf("attach = %t, %v", attached, err)
	}
	if !reflect.DeepEqual(builtInErrorPageCalls, []uintptr{0}) || settingsReleased != 1 {
		t.Fatalf("builtInErrorPageCalls = %v, settingsReleased = %d", builtInErrorPageCalls, settingsReleased)
	}

	guard.firstRemote = desktop.NewFirstRemoteNavigation(true)
	guard.firstRemote.Begin(42)
	var statusReads int
	args := &navigationCompletedArgs{Vtbl: &navigationCompletedVtbl{
		GetIsSuccess: w32.NewComProc(func(_ uintptr, out *int32) uintptr {
			*out = 0
			return 0
		}),
		GetWebErrorStatus: w32.NewComProc(func(_ uintptr, out *int32) uintptr {
			statusReads++
			*out = 14
			return 0
		}),
		GetNavigationID: w32.NewComProc(func(_ uintptr, out *uint64) uintptr {
			*out = 42
			return 0
		}),
	}}
	guard.completed(view, args)
	if statusReads != 1 || offlineCount != 1 {
		t.Fatalf("statusReads = %d, offlineCount = %d", statusReads, offlineCount)
	}
}
