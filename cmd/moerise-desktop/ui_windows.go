//go:build windows

package main

import (
	"embed"
	"io/fs"
	"net/http"
)

//go:embed ui/* resources/Moerise.ico
var desktopAssets embed.FS

const startingPage = "/starting"

func desktopPage(w http.ResponseWriter, r *http.Request) {
	if r.Host != "wails.localhost" || (r.Method != http.MethodGet && r.Method != http.MethodHead) {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; frame-ancestors 'none'; form-action 'none'; base-uri 'none'")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	switch r.URL.Path {
	case startingPage, "/choose", "/server", "/offline", "/preview":
		http.ServeFileFS(w, r, desktopAssets, "ui/desktop.html")
	case "/desktop.css", "/desktop.js":
		http.ServeFileFS(w, r, desktopAssets, "ui"+r.URL.Path)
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
	let dirty;
	try {
		if (typeof window.__moeriseHasUnsavedChanges === 'function') {
			dirty = Boolean(window.__moeriseHasUnsavedChanges());
		} else {
			const event = new Event('beforeunload', { cancelable: true });
			dirty = !window.dispatchEvent(event) || event.defaultPrevented;
		}
	} catch {
		dirty = true;
	}
	window.chrome.webview.postMessage(JSON.stringify({ action: 'leave', requestId, dirty }));
})()`

const titleThemeJS = `(() => {
	if (window.__moeriseTitleTheme) return;
	window.__moeriseTitleTheme = true;
	const scheme = matchMedia('(prefers-color-scheme: dark)');
	const root = document.documentElement;
	const publish = () => {
		const theme = root.dataset.theme;
		const dark = theme === 'dark' || (theme !== 'light' && scheme.matches);
		window.chrome.webview.postMessage(JSON.stringify({ action: 'theme', dark }));
	};
	new MutationObserver(publish).observe(root, { attributes: true, attributeFilter: ['data-theme'] });
	scheme.addEventListener('change', publish);
	publish();
})()`
