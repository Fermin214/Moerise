//go:build windows

package main

import (
	"embed"
	"fmt"
	"io/fs"
	"log/slog"
	"net/http"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/w32"
)

//go:embed ui/* resources/Moerise.ico
var desktopAssets embed.FS

//go:embed ui/chrome.js
var windowChromeJS string

const startingPage = "/starting"

const startupPaper = `<!doctype html><meta charset="utf-8"><style>
html{background:#F7F6F2;color-scheme:light dark}
@media(prefers-color-scheme:dark){html{background:#161614}}
</style>`

const firstFrameJS = `(() => {
	function ready() {
		const app = document.getElementById('app');
		const auth = document.getElementById('auth');
		if (app?.hidden && (!auth || auth.hidden || auth.getAttribute('aria-busy') === 'true')) return;
		observer.disconnect();
		(app && !app.hidden ? app : auth || document.body).getBoundingClientRect();
		window.chrome.webview.postMessage(JSON.stringify({action:'first-frame'}));
	}
	const observer = new MutationObserver(ready);
	observer.observe(document.documentElement, {subtree:true, attributes:true, attributeFilter:['hidden','aria-busy']});
	ready();
})()`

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
	case "/window-chrome.js":
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		if r.Method == http.MethodGet {
			_, _ = fmt.Fprintf(w, "%s(false, false);", windowChromeJS)
		}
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

func mountWindowChrome(window *application.WebviewWindow, guard *guardedWebView, remote bool) string {
	guard.chrome.maximized = window.IsMaximised()
	return fmt.Sprintf("%s(%t, %t);", windowChromeJS, remote, guard.chrome.maximized)
}

type windowChromeState struct {
	maximized bool
	pending   bool
}

func (state *windowChromeState) resize(size uintptr, enqueue func()) {
	if size != w32.SIZE_MAXIMIZED && size != w32.SIZE_RESTORED {
		return
	}
	maximized := size == w32.SIZE_MAXIMIZED
	if state.maximized == maximized {
		return
	}
	state.maximized = maximized
	if !state.pending {
		state.pending = true
		enqueue()
	}
}

func (state *windowChromeState) flush(sync func(bool)) {
	state.pending = false
	sync(state.maximized)
}

func runWindowScript(guard *guardedWebView, script string) {
	if err := guard.execJS(script); err != nil {
		slog.Warn("执行 Windows 窗口脚本", "error", err)
	}
}
