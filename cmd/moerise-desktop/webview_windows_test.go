//go:build windows

package main

import (
	"errors"
	"reflect"
	"testing"

	"github.com/wailsapp/wails/v3/pkg/w32"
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
