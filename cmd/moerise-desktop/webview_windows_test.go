//go:build windows

package main

import (
	"errors"
	"reflect"
	"testing"

	wv "github.com/wailsapp/go-webview2/pkg/webview2"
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

func TestGuardWaitsForReplacementController(t *testing.T) {
	var navigations, sourceReads int
	view := &wv.ICoreWebView2{Vtbl: &wv.ICoreWebView2Vtbl{
		Navigate:  wv.NewComProc(func(_, _ uintptr) uintptr { navigations++; return 0 }),
		GetSource: wv.NewComProc(func(_, _ uintptr) uintptr { sourceReads++; return 0x80004005 }),
	}}
	first := &testChromiumController{}
	replacement := &testChromiumController{}
	active := webViewBinding{controller: first, view: view}
	guard := guardedWebView{lookup: func() webViewBinding { return active }, binding: active}
	const origin = "https://notes.example"

	guard.source()
	if err := guard.navigate(origin, origin, false, false); err != nil {
		t.Fatal(err)
	}
	for _, binding := range []webViewBinding{{controller: replacement}, {controller: replacement, view: view}} {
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
	add := wv.NewComProc(func(_, _ uintptr, token *uint64) uintptr {
		registered++
		*token = registered
		return 0
	})
	remove := wv.NewComProc(func(_, token uintptr) uintptr {
		removed = append(removed, uint64(token))
		return 0
	})
	view := &wv.ICoreWebView2{Vtbl: &wv.ICoreWebView2Vtbl{
		AddNavigationStarting: add, RemoveNavigationStarting: remove,
		AddNavigationCompleted: add, RemoveNavigationCompleted: remove,
		AddNewWindowRequested: add, RemoveNewWindowRequested: remove,
		AddScriptDialogOpening: add, RemoveScriptDialogOpening: remove,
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
	guard.close()
	guard.close()
	if closeCount != 1 || guard.current() != nil || removedAtClose != 4 || !reflect.DeepEqual(removed, []uint64{1, 2, 3, 4}) {
		t.Fatalf("close count = %d, tokens removed = %v, removed before close = %d", closeCount, removed, removedAtClose)
	}
}
