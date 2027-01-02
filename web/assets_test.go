package web

import (
	"bytes"
	"encoding/json"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestEmbeddedWebManifestAndIcons(t *testing.T) {
	handler := Handler("", http.NotFoundHandler())
	get := func(path string) *httptest.ResponseRecorder {
		t.Helper()
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, path, nil))
		if response.Code != http.StatusOK || !strings.Contains(response.Header().Get("Content-Security-Policy"), "manifest-src 'self'") {
			t.Fatalf("%s: status %d, headers %v", path, response.Code, response.Header())
		}
		return response
	}
	if !strings.Contains(get("/").Body.String(), `rel="manifest" href="/manifest.webmanifest"`) {
		t.Fatal("embedded page has no manifest link")
	}
	manifest := get("/manifest.webmanifest")
	var document struct {
		Display string
		Icons   []struct{ Src, Sizes, Type string }
	}
	if manifest.Header().Get("Content-Type") != "application/manifest+json; charset=utf-8" ||
		json.Unmarshal(manifest.Body.Bytes(), &document) != nil || document.Display != "standalone" || len(document.Icons) != 2 {
		t.Fatalf("invalid embedded manifest: %s", manifest.Body.String())
	}
	for _, icon := range document.Icons {
		response := get(icon.Src)
		image, err := png.DecodeConfig(bytes.NewReader(response.Body.Bytes()))
		want := map[string]int{"192x192": 192, "512x512": 512}[icon.Sizes]
		if err != nil || want == 0 || image.Width != want || image.Height != want ||
			response.Header().Get("Content-Type") != icon.Type || icon.Type != "image/png" {
			t.Fatalf("invalid embedded icon %s: %+v %v", icon.Src, image, err)
		}
	}
}

func TestStaticRoutesAndEncodings(t *testing.T) {
	dir := t.TempDir()
	for name, content := range map[string]string{
		"index.html": "<html>app</html>", "app.0123456789abcdefabcd.js": "plain",
		"app.0123456789abcdefabcd.js.br": "brotli", "app.0123456789abcdefabcd.js.gz": "gzip",
	} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
	}
	handler := Handler(dir, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTeapot)
	}))
	for _, path := range []string{"/", "/archived", "/review", "/walk", "/map", "/settings", "/notes/a-b_1"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
		if w.Code != 200 || w.Body.String() != "<html>app</html>" ||
			w.Header().Get("Cache-Control") != "no-cache" || !strings.Contains(w.Header().Get("Content-Security-Policy"), "connect-src 'self'") {
			t.Fatalf("%s: %d %v %s", path, w.Code, w.Header(), w.Body.String())
		}
	}
	{
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest("GET", "/oauth/authorize", nil))
		if w.Code != 200 || w.Body.String() != "<html>app</html>" ||
			w.Header().Get("Cache-Control") != "private, no-store" || w.Header().Get("ETag") != "" ||
			!strings.Contains(w.Header().Get("Content-Security-Policy"), "connect-src 'self'") {
			t.Fatalf("/oauth/authorize: %d %v %s", w.Code, w.Header(), w.Body.String())
		}
	}
	for _, path := range []string{"/api/ext/v1/notes", "/api/app/v1/session", "/mcp", "/hooks/feishu", "/health/ready", "/docs",
		"/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-authorization-server", "/oauth/token"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
		if w.Code != http.StatusTeapot || w.Header().Get("Content-Security-Policy") != "" {
			t.Fatalf("API boundary %s: %d", path, w.Code)
		}
	}
	for _, path := range []string{"/unknown", "/insights", "/notes/", "/notes/a/b", "/../index.html", "/%2e%2e/index.html", "/foo.js", "/.keep", "/src/app.js"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequest("GET", path, nil))
		if w.Code != 404 {
			t.Fatalf("Unknown path %s: %d", path, w.Code)
		}
	}
	for _, test := range []struct{ accept, encoding, body string }{
		{"br, gzip", "br", "brotli"}, {"br;q=0.5, gzip, identity;q=0", "gzip", "gzip"},
		{"BR, gzip;q=0", "br", "brotli"}, {"br;q=0, gzip;q=0", "", "plain"}, {"", "", "plain"},
	} {
		for _, method := range []string{"GET", "HEAD"} {
			r := httptest.NewRequest(method, "/app.0123456789abcdefabcd.js", nil)
			r.Header.Set("Accept-Encoding", test.accept)
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, r)
			if w.Code != 200 || w.Header().Get("Content-Encoding") != test.encoding ||
				w.Header().Get("Cache-Control") != "public, max-age=31536000, immutable" ||
				(method == "GET" && w.Body.String() != test.body) || (method == "HEAD" && w.Body.Len() != 0) {
				t.Fatalf("%s %+v: %d %v %s", method, test, w.Code, w.Header(), w.Body.String())
			}
		}
	}
	r := httptest.NewRequest("GET", "/app.0123456789abcdefabcd.js", nil)
	r.Header.Set("Accept-Encoding", "*;q=0")
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, r)
	if w.Code != 406 {
		t.Fatalf("Unacceptable encoding: %d", w.Code)
	}
}

func TestShellETagMatchesSelectedRepresentation(t *testing.T) {
	dir := t.TempDir()
	for name, body := range map[string]string{"index.html": "plain", "index.html.gz": "compressed", "sw.js": "worker"} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
	}
	handler := Handler(dir, http.NotFoundHandler())
	serve := func(path, encoding, tag string) *httptest.ResponseRecorder {
		request := httptest.NewRequest(http.MethodGet, path, nil)
		request.Header.Set("Accept-Encoding", encoding)
		request.Header.Set("If-None-Match", tag)
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, request)
		return response
	}
	for path, cache := range map[string]string{"/": "no-cache", "/sw.js": "private, no-store, no-cache, must-revalidate"} {
		first := serve(path, "", "")
		tag := first.Header().Get("ETag")
		if first.Code != 200 || first.Header().Get("Cache-Control") != cache || !strings.HasPrefix(tag, `"`) {
			t.Fatalf("%s: %d %v", path, first.Code, first.Header())
		}
		cached := serve(path, "", `"older", W/`+tag)
		if cached.Code != 304 || cached.Body.Len() != 0 || cached.Header().Get("ETag") != tag {
			t.Fatalf("%s: %d %v", path, cached.Code, cached.Header())
		}
	}
	plain := serve("/", "", "")
	compressed := serve("/", "gzip", plain.Header().Get("ETag"))
	if compressed.Code != 200 || compressed.Header().Get("ETag") == plain.Header().Get("ETag") || compressed.Body.String() != "compressed" {
		t.Fatalf("compressed: %d %v %s", compressed.Code, compressed.Header(), compressed.Body.String())
	}
}

func TestStaticHandlerPreservesStreamingAndRanges(t *testing.T) {
	release := make(chan struct{})
	server := httptest.NewServer(Handler("", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/stream" {
			w.Header().Set("Content-Type", "text/event-stream")
			_, _ = io.WriteString(w, "data: first\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-release:
			case <-r.Context().Done():
			}
			return
		}
		http.ServeContent(w, r, "attachment", time.Time{}, strings.NewReader("0123456789"))
	})))
	t.Cleanup(server.Close)
	t.Cleanup(func() { close(release) })
	client := &http.Client{Timeout: 2 * time.Second}
	r, _ := http.NewRequest("GET", server.URL+"/api/attachment", nil)
	r.Header.Set("Range", "bytes=2-4")
	response, err := client.Do(r)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(response.Body)
	response.Body.Close()
	if response.StatusCode != 206 || string(body) != "234" {
		t.Fatalf("Range: %d %s", response.StatusCode, body)
	}
	response, err = client.Get(server.URL + "/api/stream")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	body = make([]byte, len("data: first\n\n"))
	if _, err := io.ReadFull(response.Body, body); err != nil || string(body) != "data: first\n\n" {
		t.Fatalf("SSE: %q %v", body, err)
	}
}
