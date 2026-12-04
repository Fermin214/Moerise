//go:build windows

package main

import (
	"syscall"
	"unsafe"

	"github.com/wailsapp/wails/v3/pkg/w32"
	"golang.org/x/sys/windows"
)

type coreWebView struct {
	Vtbl *coreWebViewVtbl
}

type coreWebViewVtbl struct {
	w32.IUnknownVtbl
	GetSettings               w32.ComProc
	GetSource                 w32.ComProc
	Navigate                  w32.ComProc
	_                         w32.ComProc
	AddNavigationStarting     w32.ComProc
	RemoveNavigationStarting  w32.ComProc
	AddContentLoading         w32.ComProc
	RemoveContentLoading      w32.ComProc
	_                         [4]w32.ComProc
	AddNavigationCompleted    w32.ComProc
	RemoveNavigationCompleted w32.ComProc
	_                         [4]w32.ComProc
	AddScriptDialogOpening    w32.ComProc
	RemoveScriptDialogOpening w32.ComProc
	_                         [6]w32.ComProc
	ExecuteScript             w32.ComProc
	_                         [2]w32.ComProc
	PostWebMessageAsJSON      w32.ComProc
	_                         w32.ComProc
	AddWebMessageReceived     w32.ComProc
	RemoveWebMessageReceived  w32.ComProc
	_                         [8]w32.ComProc
	AddNewWindowRequested     w32.ComProc
	RemoveNewWindowRequested  w32.ComProc
}

type webMessageArgs struct {
	Vtbl *webMessageVtbl
}

type webMessageVtbl struct {
	w32.IUnknownVtbl
	GetSource                w32.ComProc
	_                        w32.ComProc
	TryGetWebMessageAsString w32.ComProc
}

func webViewSetString(object unsafe.Pointer, setter w32.ComProc, value string) error {
	text, err := windows.UTF16PtrFromString(value)
	if err != nil {
		return err
	}
	result, _, _ := setter.Call(uintptr(object), uintptr(unsafe.Pointer(text)))
	if result != 0 {
		return syscall.Errno(result)
	}
	return nil
}

func (view *coreWebView) settings() (*webViewSettings, error) {
	var settings *webViewSettings
	result, _, _ := view.Vtbl.GetSettings.Call(uintptr(unsafe.Pointer(view)), uintptr(unsafe.Pointer(&settings)))
	if result != 0 {
		return nil, syscall.Errno(result)
	}
	return settings, nil
}

type webViewSettings struct {
	Vtbl *webViewSettingsVtbl
}

type webViewSettingsVtbl struct {
	w32.IUnknownVtbl
	_                                 [4]w32.ComProc
	GetAreDefaultScriptDialogsEnabled w32.ComProc
	PutAreDefaultScriptDialogsEnabled w32.ComProc
}

type navigationStartingArgs struct {
	Vtbl *navigationStartingVtbl
}

type navigationStartingVtbl struct {
	w32.IUnknownVtbl
	GetUri             w32.ComProc
	GetIsUserInitiated w32.ComProc
	GetIsRedirected    w32.ComProc
	_                  [2]w32.ComProc
	PutCancel          w32.ComProc
	GetNavigationID    w32.ComProc
}

type navigationCompletedArgs struct {
	Vtbl *navigationCompletedVtbl
}

type contentLoadingArgs struct {
	Vtbl *w32.IUnknownVtbl
}

type navigationCompletedVtbl struct {
	w32.IUnknownVtbl
	GetIsSuccess    w32.ComProc
	_               w32.ComProc
	GetNavigationID w32.ComProc
}

type newWindowRequestedArgs struct {
	Vtbl *newWindowRequestedVtbl
}

type newWindowRequestedVtbl struct {
	w32.IUnknownVtbl
	GetUri             w32.ComProc
	_                  [2]w32.ComProc
	PutHandled         w32.ComProc
	_                  w32.ComProc
	GetIsUserInitiated w32.ComProc
}

type scriptDialogOpeningArgs struct {
	Vtbl *scriptDialogOpeningVtbl
}

type scriptDialogOpeningVtbl struct {
	w32.IUnknownVtbl
	_       w32.ComProc
	GetKind w32.ComProc
	_       w32.ComProc
	Accept  w32.ComProc
}

const webViewBeforeUnloadDialog = 3

func webViewProperty[T int32 | uint64](object unsafe.Pointer, getter w32.ComProc) (T, error) {
	var value T
	result, _, _ := getter.Call(uintptr(object), uintptr(unsafe.Pointer(&value)))
	if result != 0 {
		return 0, syscall.Errno(result)
	}
	return value, nil
}
