//go:build integration

package acceptance

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
)

type clientHarness struct {
	h      *harness
	cookie *http.Cookie
	csrf   string
	key    string
}

func (c *clientHarness) call(method, path string, body any, status int) map[string]any {
	c.h.t.Helper()
	var input io.Reader
	if body != nil {
		data, _ := json.Marshal(body)
		input = bytes.NewReader(data)
	}
	request, _ := http.NewRequest(method, c.h.base+path, input)
	request.Header.Set("Content-Type", "application/json")
	if method != http.MethodGet {
		request.Header.Set("Origin", c.h.settings.Web.PublicOrigin)
		request.Header.Set("X-CSRF-Token", c.csrf)
	}
	if c.cookie != nil {
		request.AddCookie(c.cookie)
	}
	if (path == "/api/app/v1/notes" && method == http.MethodPost) || method == http.MethodPatch {
		key := c.key
		if key == "" {
			key = "client-acceptance-original"
		}
		request.Header.Set("Idempotency-Key", key)
	}
	response, err := c.h.client.Do(request)
	if err != nil {
		c.h.t.Fatal(err)
	}
	defer response.Body.Close()
	data, err := io.ReadAll(response.Body)
	if err != nil || response.StatusCode != status {
		c.h.t.Fatalf("%s %s: %d want %d, error=%v body=%s", method, path, response.StatusCode, status, err, data)
	}
	if response.Header.Get("Cache-Control") != "no-store" || response.Header.Get("WWW-Authenticate") != "" {
		c.h.t.Fatalf("client response headers: %v", response.Header)
	}
	for _, cookie := range response.Cookies() {
		if strings.Contains(cookie.Name, "moerise") && cookie.MaxAge >= 0 {
			if !cookie.HttpOnly || cookie.SameSite != http.SameSiteLaxMode || cookie.Path != "/" {
				c.h.t.Fatalf("invalid browser cookie: %v", cookie)
			}
			c.cookie = cookie
		}
	}
	if status == http.StatusNoContent {
		return nil
	}
	var result map[string]any
	if err := json.Unmarshal(data, &result); err != nil {
		c.h.t.Fatal(err)
	}
	if csrf, ok := result["csrf_token"].(string); ok {
		c.csrf = csrf
	}
	if (c.h.upstream != "" && strings.Contains(string(data), c.h.upstream)) || strings.Contains(string(data), "memos_refresh") ||
		strings.Contains(string(data), "accessToken") {
		c.h.t.Fatal("upstream credentials leaked to the client")
	}
	return result
}

func (c *clientHarness) all() []map[string]any {
	c.h.t.Helper()
	token := ""
	result := []map[string]any{}
	seen := map[string]bool{}
	for range 30 {
		page := c.call("GET", "/api/app/v1/notes?page_size=2&order=created_desc&page_token="+url.QueryEscape(token), nil, 200)
		for _, item := range page["notes"].([]any) {
			note := item.(map[string]any)
			name := note["name"].(string)
			if seen[name] || note["creator"] != c.h.settings.Memos.User || note["state"] != "NORMAL" {
				c.h.t.Fatalf("invalid live page: %v", note)
			}
			seen[name] = true
			result = append(result, note)
		}
		token = page["next_page_token"].(string)
		if token == "" {
			return result
		}
	}
	c.h.t.Fatal("live pagination did not terminate")
	return nil
}
