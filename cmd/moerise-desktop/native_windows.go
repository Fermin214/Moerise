//go:build windows

package main

import (
	"errors"
	"fmt"
	"syscall"
	"unsafe"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/w32"
	"golang.org/x/sys/windows"
)

const desktopWindowClass = "MoeriseDesktopWindow"

var (
	user32                   = windows.NewLazySystemDLL("user32.dll")
	messageBox               = user32.NewProc("MessageBoxW")
	allowSetForegroundWindow = user32.NewProc("AllowSetForegroundWindow")
	dwmSetWindowAttribute    = windows.NewLazySystemDLL("dwmapi.dll").NewProc("DwmSetWindowAttribute")
	shellExecute             = windows.NewLazySystemDLL("shell32.dll").NewProc("ShellExecuteW")
)

func nativeError(owner uintptr, message string) {
	messageBox.Call(owner, uintptr(unsafe.Pointer(windows.StringToUTF16Ptr(message))),
		uintptr(unsafe.Pointer(windows.StringToUTF16Ptr("Moerise"))), 0x10)
}

func showWebViewError(err error) {
	nativeError(0, "无法启动 Microsoft Edge WebView2。\n请安装或修复微软官方 Evergreen WebView2 Runtime 后重新打开 Moerise。\n\n"+
		"https://developer.microsoft.com/microsoft-edge/webview2/#download-section\n\n"+err.Error())
}

type singleInstance struct {
	mutex windows.Handle
	wake  windows.Handle
}

func acquireInstance() (*singleInstance, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	name := `Local\MoeriseDesktop-` + user.User.Sid.String()
	wake, err := windows.CreateEvent(nil, 0, 0, windows.StringToUTF16Ptr(name+"-wake"))
	if err != nil && !errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		return nil, err
	}
	mutex, err := windows.CreateMutex(nil, false, windows.StringToUTF16Ptr(name))
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		defer windows.CloseHandle(mutex)
		defer windows.CloseHandle(wake)
		if hwnd := w32.FindWindowW(windows.StringToUTF16Ptr(desktopWindowClass), windows.StringToUTF16Ptr("Moerise")); hwnd != 0 {
			var pid uint32
			_, _ = windows.GetWindowThreadProcessId(windows.HWND(hwnd), &pid)
			if pid != 0 {
				allowSetForegroundWindow.Call(uintptr(pid))
			}
		}
		return nil, windows.SetEvent(wake)
	}
	if err != nil {
		_ = windows.CloseHandle(wake)
		return nil, err
	}
	return &singleInstance{mutex: mutex, wake: wake}, nil
}

func (instance *singleInstance) close() {
	_ = windows.CloseHandle(instance.wake)
	_ = windows.CloseHandle(instance.mutex)
}

func (instance *singleInstance) watch(stop windows.Handle, wake func()) {
	for {
		result, err := windows.WaitForMultipleObjects([]windows.Handle{stop, instance.wake}, false, windows.INFINITE)
		if err != nil || result != windows.WAIT_OBJECT_0+1 {
			return
		}
		wake()
	}
}

func openShell(target, arguments string) error {
	targetPtr, err := windows.UTF16PtrFromString(target)
	if err != nil {
		return err
	}
	argsPtr, err := windows.UTF16PtrFromString(arguments)
	if err != nil {
		return err
	}
	result, _, _ := shellExecute.Call(0, 0, uintptr(unsafe.Pointer(targetPtr)), uintptr(unsafe.Pointer(argsPtr)), 0, 1)
	if result <= 32 {
		return fmt.Errorf("无法打开目标（Windows 错误 %d）", result)
	}
	return nil
}

func activeScreen(app *application.App) *application.Screen {
	if foreground := w32.GetForegroundWindow(); foreground != 0 {
		if bounds := w32.GetWindowRect(foreground); bounds != nil && bounds.Right > bounds.Left && bounds.Bottom > bounds.Top {
			center := application.Point{X: int(bounds.Left+bounds.Right) / 2, Y: int(bounds.Top+bounds.Bottom) / 2}
			return app.Screen.ScreenNearestPhysicalPoint(center)
		}
	}
	x, y, ok := w32.GetCursorPos()
	if !ok {
		return nil
	}
	return app.Screen.ScreenNearestPhysicalPoint(application.Point{X: x, Y: y})
}

func positionOnScreen(window *application.WebviewWindow, screen *application.Screen) {
	if screen == nil {
		return
	}
	bounds := window.PhysicalBounds()
	center := application.Point{X: bounds.X + bounds.Width/2, Y: bounds.Y + bounds.Height/2}
	if screen.PhysicalBounds.Contains(center) {
		return
	}
	maximised := window.IsMaximised()
	if maximised {
		window.UnMaximise()
		bounds = window.PhysicalBounds()
	}
	work := screen.PhysicalWorkArea
	bounds.Width = min(bounds.Width, work.Width)
	bounds.Height = min(bounds.Height, work.Height)
	bounds.X = work.X + (work.Width-bounds.Width)/2
	bounds.Y = work.Y + (work.Height-bounds.Height)/2
	window.SetPhysicalBounds(bounds)
	if maximised {
		window.Maximise()
	}
}

func setTitleTheme(window *application.WebviewWindow, dark bool) {
	var enabled int32
	if dark {
		enabled = 1
	}
	window.SetBackgroundColour(windowPaper(dark))
	hwnd := uintptr(window.NativeWindow())
	if hwnd != 0 {
		dwmSetWindowAttribute.Call(hwnd, 20, uintptr(unsafe.Pointer(&enabled)), unsafe.Sizeof(enabled))
	}
}

func windowPaper(dark bool) application.RGBA {
	if dark {
		return application.NewRGB(22, 22, 20)
	}
	return application.NewRGB(247, 246, 242)
}

func startWindowDrag(window *application.WebviewWindow) {
	hwnd := uintptr(window.NativeWindow())
	if x, y, ok := w32.GetCursorPos(); hwnd != 0 && ok && w32.GetAsyncKeyState(w32.VK_LBUTTON)&0x8000 != 0 {
		w32.ReleaseCapture()
		w32.PostMessage(hwnd, w32.WM_NCLBUTTONDOWN, w32.HTCAPTION, uintptr(uint16(x))|uintptr(uint16(y))<<16)
	}
}

func setWindowIcon(window *application.WebviewWindow) {
	hwnd := w32.HWND(uintptr(window.NativeWindow()))
	icon, _, _ := user32.NewProc("LoadIconW").Call(uintptr(w32.GetModuleHandle("")), 2)
	if icon != 0 {
		w32.SendMessage(hwnd, w32.WM_SETICON, w32.ICON_BIG, icon)
		w32.SendMessage(hwnd, w32.WM_SETICON, w32.ICON_SMALL, icon)
	}
}

func openDataDir(root string) error {
	return openShell("explorer.exe", syscall.EscapeArg(root))
}
