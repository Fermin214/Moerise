package moerise

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type sessionAuthFixture struct {
	mu                    sync.Mutex
	server                *httptest.Server
	settings              Settings
	refreshes, signouts   int
	sequence              int
	cookies               map[string]string
	access                map[string]string
	userStatus, patStatus int
	refreshStatus         int
	signoutStatus         int
	userName              string
	refreshHook           func()
	signoutHook           func()
}

func newSessionAuthFixture(t *testing.T) *sessionAuthFixture {
	t.Helper()
	root := t.TempDir()
	settings := DefaultSettings()
	settings.Memos.InstanceID = "session-instance"
	settings.Memos.User, settings.Memos.Token = "users/owner", strings.Repeat("p", 40)
	settings.StateDir, settings.IndexDir = filepath.Join(root, "state"), filepath.Join(root, "index")
	settings.CursorSecret = strings.Repeat("c", 40)
	settings.AccessTokens = []AccessToken{{Name: "reader", Token: strings.Repeat("r", 40), Scopes: []string{"notes:read"}}}
	settings.Web = WebConfig{true, "https://notes.example.com", base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{31}, 32))}
	fixture := &sessionAuthFixture{cookies: map[string]string{}, access: map[string]string{}, settings: settings}
	fixture.server = httptest.NewServer(http.HandlerFunc(fixture.serve))
	fixture.settings.Memos.BaseURL = fixture.server.URL
	fixture.settings.Memos.PublicURL = fixture.server.URL
	t.Cleanup(fixture.server.Close)
	return fixture
}

func (f *sessionAuthFixture) serve(w http.ResponseWriter, request *http.Request) {
	f.mu.Lock()
	if request.URL.Path == memosAuthPath+"RefreshToken" && f.refreshHook != nil {
		hook := f.refreshHook
		f.mu.Unlock()
		hook()
		f.mu.Lock()
	}
	if request.URL.Path == memosAuthPath+"SignOut" && f.signoutHook != nil {
		hook := f.signoutHook
		f.mu.Unlock()
		hook()
		f.mu.Lock()
	}
	defer f.mu.Unlock()
	w.Header().Set("Content-Type", "application/json")
	token := strings.TrimPrefix(request.Header.Get("Authorization"), "Bearer ")
	switch request.URL.Path {
	case "/api/v1/instance/profile":
		_ = json.NewEncoder(w).Encode(map[string]string{"version": "0.31.0"})
	case "/api/v1/auth/me":
		name := f.access[token]
		status := f.userStatus
		if token == f.settings.Memos.Token {
			name, status = f.settings.Memos.User, f.patStatus
		} else if f.userName != "" {
			name = f.userName
		}
		if name == "" {
			status = http.StatusUnauthorized
		}
		if status != 0 {
			w.WriteHeader(status)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"user": map[string]string{
			"name": name, "displayName": "Owner", "state": "NORMAL",
		}})
	case memosAuthPath + "SignIn", memosAuthPath + "RefreshToken", memosAuthPath + "SignOut":
		if request.Method != http.MethodPost || request.Header.Get("Content-Type") != "application/json" ||
			request.Header.Get("Connect-Protocol-Version") != "1" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		name := ""
		if strings.HasSuffix(request.URL.Path, "SignIn") {
			var body struct {
				PasswordCredentials struct {
					Username string `json:"username"`
					Password string `json:"password"`
				} `json:"passwordCredentials"`
			}
			_ = json.NewDecoder(request.Body).Decode(&body)
			if body.PasswordCredentials.Password != "correct" {
				w.WriteHeader(http.StatusBadRequest)
				_, _ = w.Write([]byte(`{"code":"invalid_argument","message":"unmatched username and password"}`))
				return
			}
			name = "users/" + body.PasswordCredentials.Username
		} else {
			cookie, err := request.Cookie("memos_refresh")
			if err != nil || f.cookies[cookie.Value] == "" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			if strings.HasSuffix(request.URL.Path, "SignOut") {
				f.signouts++
				if f.signoutStatus != 0 {
					w.WriteHeader(f.signoutStatus)
					return
				}
				if f.access[token] == "" {
					w.WriteHeader(http.StatusUnauthorized)
					return
				}
				delete(f.cookies, cookie.Value)
				_, _ = w.Write([]byte("{}"))
				return
			}
			f.refreshes++
			if f.refreshStatus != 0 {
				w.WriteHeader(f.refreshStatus)
				return
			}
			name = f.cookies[cookie.Value]
			delete(f.cookies, cookie.Value)
		}
		f.sequence++
		refresh, access := fmt.Sprintf("refresh-secret-%d", f.sequence), fmt.Sprintf("access-secret-%d", f.sequence)
		f.cookies[refresh], f.access[access] = name, name
		http.SetCookie(w, &http.Cookie{Name: "memos_refresh", Value: refresh, Path: "/",
			Expires: time.Now().Add(24 * time.Hour), HttpOnly: true})
		expiryField := "expiresAt"
		if strings.HasSuffix(request.URL.Path, "SignIn") {
			expiryField = "accessTokenExpiresAt"
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"accessToken": access, expiryField: time.Now().Add(15 * time.Minute)})
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func TestWebOriginCanonicalization(t *testing.T) {
	for _, item := range []struct {
		input, want string
	}{
		{"https://NOTES.example.com:443/", "https://notes.example.com"},
		{"http://LOCALHOST:80", "http://localhost"},
		{"http://127.0.0.1:015300", "http://127.0.0.1:15300"},
		{"http://[0:0:0:0:0:0:0:1]:80", "http://[::1]"},
		{"https://[::ffff:127.0.0.1]:443", "https://[::ffff:7f00:1]"},
		{"https://xn--fsqu00a.example:8443", "https://xn--fsqu00a.example:8443"},
	} {
		got, err := canonicalWebOrigin(item.input)
		if err != nil || got != item.want {
			t.Errorf("%q: origin=%q want=%q err=%v", item.input, got, item.want, err)
		}
	}
	for _, input := range []string{
		"https://notes.example.com/path", "https://notes.example.com:",
		"http://notes.example.com", "https://notes.example.com:65536",
		"https://例子.example", "https://127.1", "https://0x7f000001",
		"https://[::1%25zone]", "https://notes.example.com/#",
	} {
		if got, err := canonicalWebOrigin(input); err == nil {
			t.Errorf("unmatchable origin accepted: %q -> %q", input, got)
		}
	}
}
