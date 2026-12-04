//go:build windows

package main

import (
	"embed"
	"fmt"
	"io/fs"
	"log/slog"
	"net/http"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
)

//go:embed ui/* resources/Moerise.ico
var desktopAssets embed.FS

//go:embed ui/chrome.js
var windowChromeJS string

const startingPage = "/starting"

func desktopPage(w http.ResponseWriter, r *http.Request) {
	if r.Host != "wails.localhost" || (r.Method != http.MethodGet && r.Method != http.MethodHead) {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; frame-ancestors 'none'; form-action 'none'; base-uri 'none'")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	switch r.URL.Path {
	case startingPage, "/choose", "/server", "/offline", "/preview":
		http.ServeFileFS(w, r, desktopAssets, "ui/desktop.html")
	case "/desktop.css", "/desktop.js":
		http.ServeFileFS(w, r, desktopAssets, "ui"+r.URL.Path)
	case "/Moerise.ico":
		http.ServeFileFS(w, r, desktopAssets, "resources/Moerise.ico")
	default:
		http.NotFound(w, r)
	}
}

func desktopIcon() []byte {
	icon, _ := fs.ReadFile(desktopAssets, "resources/Moerise.ico")
	return icon
}

const focusComposerJS = `(() => {
	if (typeof window.__moeriseFocusComposer === 'function') window.__moeriseFocusComposer();
	else document.querySelector('#composer-editor .cm-content')?.focus();
})()`

const checkLeaveJS = `(() => {
	const requestId = %q;
	const auth = document.getElementById('auth');
	const dirty = (!auth || auth.hidden) && window.__moeriseHasUnsavedChanges?.() === true;
	window.chrome.webview.postMessage(JSON.stringify({ action: 'leave', requestId, dirty }));
})()`

func chromeScript(window *application.WebviewWindow, remote bool) string {
	return fmt.Sprintf("%s(%t, %t);", windowChromeJS, remote, window.IsMaximised())
}

func watchWindowBounds(window *application.WebviewWindow, guard *guardedWebView) {
	for _, event := range []events.WindowEventType{events.Windows.WindowMaximise, events.Windows.WindowUnMaximise, events.Windows.WindowRestore} {
		window.OnWindowEvent(event, func(*application.WindowEvent) {
			application.InvokeAsync(func() {
				if guard.current() != nil {
					runWindowScript(guard, fmt.Sprintf(`window.__moeriseWindowMaximized?.(%t)`, window.IsMaximised()))
				}
			})
		})
	}
}

func runWindowScript(guard *guardedWebView, script string) {
	if err := guard.execJS(script); err != nil {
		slog.Warn("执行 Windows 窗口脚本", "error", err)
	}
}
