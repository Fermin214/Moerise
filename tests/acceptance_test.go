//go:build integration

package acceptance

import (
	"bytes"
	"crypto/rand"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	moerise "moerise/internal"
)

const memosImage = "neosmemo/memos:0.31.0@sha256:24c2707ddd8fbd2ceaa7a61ecab86a53cdcde640b24ce572b73da14b00b5785f"

type harness struct {
	t                                                                        *testing.T
	binary, root, config, base, memos, container, upstream, reader, operator string
	settings                                                                 moerise.Settings
	password                                                                 string
	process                                                                  *exec.Cmd
	log                                                                      *os.File
	client                                                                   *http.Client
}

func randomToken() string {
	var data [24]byte
	if _, err := rand.Read(data[:]); err != nil {
		panic(err)
	}
	return hex.EncodeToString(data[:])
}

func randomStateKey() string {
	var data [32]byte
	if _, err := rand.Read(data[:]); err != nil {
		panic(err)
	}
	return base64.StdEncoding.EncodeToString(data[:])
}

func docker(t *testing.T, args ...string) string {
	t.Helper()
	output, err := exec.Command("docker", args...).CombinedOutput()
	if err != nil {
		t.Fatalf("docker %s: %v: %s", args[0], err, output)
	}
	return strings.TrimSpace(string(output))
}

func wait(t *testing.T, label string, condition func() bool) {
	t.Helper()
	deadline := time.Now().Add(90 * time.Second)
	for time.Now().Before(deadline) {
		if condition() {
			return
		}
		time.Sleep(200 * time.Millisecond)
	}
	t.Fatal("timed out: " + label)
}

func (h *harness) request(base, path, method, token string, body any) (map[string]any, int, error) {
	return h.requestWithHeaders(base, path, method, token, body, nil)
}

func (h *harness) requestWithHeaders(base, path, method, token string, body any, headers map[string]string) (map[string]any, int, error) {
	var input io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return nil, 0, err
		}
		input = bytes.NewReader(data)
	}
	request, err := http.NewRequest(method, base+path, input)
	if err != nil {
		return nil, 0, err
	}
	request.Header.Set("Content-Type", "application/json")
	if token != "" {
		request.Header.Set("Authorization", "Bearer "+token)
	}
	for key, value := range headers {
		request.Header.Set(key, value)
	}
	response, err := h.client.Do(request)
	if err != nil {
		return nil, 0, err
	}
	defer response.Body.Close()
	var result map[string]any
	if err := json.NewDecoder(response.Body).Decode(&result); err != nil {
		return nil, response.StatusCode, err
	}
	return result, response.StatusCode, nil
}

func (h *harness) call(base, path, method, token string, body any, status int) map[string]any {
	h.t.Helper()
	result, code, err := h.request(base, path, method, token, body)
	if err != nil || code != status {
		h.t.Fatalf("%s %s: status=%d expected=%d error=%v response=%v", method, path, code, status, err, result)
	}
	return result
}

func (h *harness) start() {
	h.t.Helper()
	h.process = exec.Command(h.binary, "serve", "--config", h.config, "--host", "127.0.0.1", "--port", strings.Split(h.base, ":")[2])
	h.process.Stdout, h.process.Stderr = h.log, h.log
	if err := h.process.Start(); err != nil {
		h.t.Fatal(err)
	}
	wait(h.t, "service listener", func() bool {
		_, status, err := h.request(h.base, "/health/live", "GET", "", nil)
		return err == nil && status == 200
	})
}

func (h *harness) stop() {
	if h.process != nil {
		_ = h.process.Process.Kill()
		_ = h.process.Wait()
		h.process = nil
	}
}

func (h *harness) command(expectSuccess bool, args ...string) string {
	h.t.Helper()
	args = append(args, "--config", h.config)
	output, err := exec.Command(h.binary, args...).CombinedOutput()
	if expectSuccess && err != nil {
		h.t.Fatalf("moerise %s: %v %s", args[0], err, output)
	}
	if !expectSuccess && err == nil {
		h.t.Fatalf("moerise %s should have failed", args[0])
	}
	return string(output)
}

func (h *harness) ready() {
	h.t.Helper()
	wait(h.t, "ready", func() bool {
		_, status, err := h.request(h.base, "/health/ready", "GET", "", nil)
		return err == nil && status == 200
	})
}

func (h *harness) database(kind string) *sql.DB {
	h.t.Helper()
	directory := h.settings.StateDir
	if kind == "index" {
		directory = h.settings.IndexDir
	}
	db, err := sql.Open("sqlite", filepath.Join(directory, kind+".sqlite3"))
	if err != nil {
		h.t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	return db
}

func (h *harness) projection() map[string]map[string]any {
	h.t.Helper()
	db := h.database("index")
	defer db.Close()
	rows, err := db.Query("SELECT name,payload_json FROM memos")
	if err != nil {
		h.t.Fatal(err)
	}
	defer rows.Close()
	result := map[string]map[string]any{}
	for rows.Next() {
		var name, data string
		if err := rows.Scan(&name, &data); err != nil {
			h.t.Fatal(err)
		}
		var memo map[string]any
		if err := json.Unmarshal([]byte(data), &memo); err != nil {
			h.t.Fatal(err)
		}
		result[name] = memo
	}
	if err := rows.Err(); err != nil {
		h.t.Fatal(err)
	}
	return result
}

func (h *harness) allNotes(state string) []map[string]any {
	h.t.Helper()
	result := []map[string]any{}
	token := ""
	visited := map[string]bool{}
	for page := 0; page < 1000; page++ {
		path := "/api/ext/v1/notes?state=" + state + "&page_size=2"
		if state == "ARCHIVED" {
			path += "&include_archived=true"
		}
		if token != "" {
			path += "&page_token=" + token
		}
		response := h.call(h.base, path, "GET", h.reader, nil, 200)
		for _, memo := range response["notes"].([]any) {
			result = append(result, memo.(map[string]any))
		}
		token = response["next_page_token"].(string)
		if token == "" {
			return result
		}
		if visited[token] {
			h.t.Fatal("repeated cursor")
		}
		visited[token] = true
	}
	h.t.Fatal("pagination did not finish")
	return nil
}

func newHarness(t *testing.T, configure ...func(*harness)) *harness {
	t.Helper()
	h := newNativeHarness(t, "", configure...)
	h.start()
	h.ready()
	return h
}

func newNativeHarness(t *testing.T, binary string, configure ...func(*harness)) *harness {
	t.Helper()
	root := t.TempDir()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	base := "http://" + listener.Addr().String()
	listener.Close()
	logFile, err := os.Create(filepath.Join(root, "service.log"))
	if err != nil {
		t.Fatal(err)
	}
	h := &harness{t: t, root: root, base: base, password: randomToken(), reader: randomToken(), operator: randomToken(),
		config: filepath.Join(root, "config.json"), log: logFile,
		client: &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{Proxy: nil}}}
	baseline := binary != ""
	if !baseline {
		binary = buildHarnessBinary(t, filepath.Join(root, "moerise"))
	}
	h.binary = binary
	h.settings = moerise.DefaultSettings()
	if baseline {
		h.settings.AttachmentQuota = 2 << 30
		h.settings.MaxImportBytes = 512 << 20
	}
	h.settings.InstanceID = "acceptance-instance"
	h.settings.Memos.InstanceID, h.settings.Memos.User = h.settings.InstanceID, "users/acceptance-author"
	h.settings.StateDir, h.settings.IndexDir = filepath.Join(root, "state"), filepath.Join(root, "index")
	h.settings.AccessTokens = []moerise.AccessToken{
		{Name: "reader", Token: h.reader, Scopes: []string{"notes:read"}},
		{Name: "operator", Token: h.operator, Scopes: []string{"notes:read", "sync:read"}},
	}
	h.settings.CursorSecret = randomToken()
	h.settings.Web.StateEncryptionKey = randomStateKey()
	for _, apply := range configure {
		apply(h)
	}
	h.saveConfig(false)
	h.commandWithInput(true, h.password, "init-account", "--username", "acceptance-owner", "--password-stdin")
	t.Cleanup(func() {
		h.stop()
		h.log.Close()
		if t.Failed() {
			data, _ := os.ReadFile(filepath.Join(root, "service.log"))
			if len(data) > 6000 {
				data = data[len(data)-6000:]
			}
			t.Logf("service diagnostics:\n%s", data)
		}
	})
	return h
}

func newMemosMigrationHarness(t *testing.T, binary string, proxyURL func(string) string) *harness {
	t.Helper()
	root := t.TempDir()
	name := "moerise-acceptance-" + randomToken()[:12]
	memosListener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	memosAddress := memosListener.Addr().String()
	memosListener.Close()
	docker(t, "run", "-d", "--name", name, "--mount", "type=volume,target=/var/opt/memos", "-p", memosAddress+":5230", memosImage)
	t.Cleanup(func() { _ = exec.Command("docker", "rm", "-f", "-v", name).Run() })
	h := &harness{t: t, root: root, memos: "http://" + memosAddress, container: name, client: &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{Proxy: nil}}}
	wait(t, "Memos", func() bool {
		_, status, err := h.request(h.memos, "/api/v1/instance/profile", "GET", "", nil)
		return err == nil && status == 200
	})
	password := randomToken()
	h.password = password
	h.call(h.memos, "/api/v1/users", "POST", "", map[string]string{"username": "acceptance-owner", "password": password, "role": "ADMIN"}, 200)
	session := h.call(h.memos, "/api/v1/auth/signin", "POST", "", map[string]any{"passwordCredentials": map[string]string{"username": "acceptance-owner", "password": password}}, 200)
	user := session["user"].(map[string]any)["name"].(string)
	pat := h.call(h.memos, "/api/v1/"+user+"/personalAccessTokens", "POST", session["accessToken"].(string), map[string]any{"description": "Moerise acceptance", "expiresInDays": 0}, 200)["token"].(string)
	s := moerise.DefaultSettings()
	s.Memos.InstanceID, s.Memos.BaseURL, s.Memos.PublicURL = "acceptance-instance", h.memos, h.memos
	s.Memos.BaseURL = proxyURL(h.memos)
	s.Memos.User, s.Memos.Token, s.Memos.PageSize = user, pat, 2
	s.StateDir, s.IndexDir = filepath.Join(root, "state"), filepath.Join(root, "index")
	s.Sync.PollSeconds, s.Sync.FullSeconds = 60, 300
	s.Sync.PollSeconds, s.Sync.FullSeconds = 1, 5
	h.reader, h.operator = randomToken(), randomToken()
	s.AccessTokens = []moerise.AccessToken{{Name: "reader", Token: h.reader, Scopes: []string{"notes:read"}}, {Name: "operator", Token: h.operator, Scopes: []string{"notes:read", "sync:read"}}}
	s.CursorSecret = randomToken()
	h.settings, h.upstream = s, pat
	h.config = filepath.Join(root, "config.json")
	h.saveConfig(binary != "")
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	h.base = "http://" + listener.Addr().String()
	listener.Close()
	h.binary = binary
	h.log, err = os.Create(filepath.Join(root, "service.log"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		h.stop()
		h.log.Close()
		if t.Failed() {
			data, _ := os.ReadFile(filepath.Join(root, "service.log"))
			if len(data) > 6000 {
				data = data[len(data)-6000:]
			}
			t.Logf("service diagnostics:\n%s", data)
		}
	})
	h.command(true, "check-config")
	h.start()
	h.ready()
	return h
}

func (h *harness) saveConfig(baseline bool) {
	h.t.Helper()
	data, err := json.Marshal(h.settings)
	if err != nil {
		h.t.Fatal(err)
	}
	if baseline {
		var config map[string]json.RawMessage
		if err := json.Unmarshal(data, &config); err != nil {
			h.t.Fatal(err)
		}
		for _, key := range []string{"instance_id", "attachment_quota_bytes", "max_import_bytes"} {
			delete(config, key)
		}
		data, err = json.Marshal(config)
		if err != nil {
			h.t.Fatal(err)
		}
	}
	if err := os.WriteFile(h.config, data, 0600); err != nil {
		h.t.Fatal(err)
	}
}

func buildHarnessBinary(t *testing.T, output string) string {
	t.Helper()
	goTool := filepath.Join(runtime.GOROOT(), "bin", "go")
	if runtime.GOOS == "windows" {
		goTool += ".exe"
	}
	build := exec.Command(goTool, "build", "-o", output, ".")
	build.Dir = ".."
	if output, err := build.CombinedOutput(); err != nil {
		t.Fatalf("build: %v %s", err, output)
	}
	return output
}

func TestNativeStorageAcceptance(t *testing.T) {
	h := newHarness(t)
	reader := h.reader
	h.call(h.base, "/api/ext/v1/notes", "GET", "", nil, 401)
	h.call(h.base, "/api/ext/v1/sync", "GET", reader, nil, 403)
	h.call(h.base, "/api/ext/v1/sync", "POST", h.operator, map[string]string{"mode": "full"}, 403)
	c := managedClient(t, h)
	names := []string{}
	for index := range 7 {
		c.key = fmt.Sprintf("native-%d", index)
		body := map[string]any{"content": fmt.Sprintf("本地验收 %d #测试", index)}
		if index == 0 {
			body["attachments"] = []map[string]string{{"filename": "restore.txt", "type": "text/plain", "content": "YXR0YWNobWVudA=="}}
		}
		note := c.call("POST", "/api/app/v1/notes", body, 201)
		names = append(names, note["name"].(string))
	}
	if len(h.allNotes("NORMAL")) != len(names) {
		t.Fatal("signed pagination missed local notes")
	}
	first := h.call(h.base, "/api/ext/v1/notes?page_size=1", "GET", reader, nil, 200)
	cursor := first["next_page_token"].(string)
	h.call(h.base, "/api/ext/v1/notes?state=ARCHIVED&include_archived=true&page_token="+cursor, "GET", reader, nil, 422)
	h.call(h.base, "/api/ext/v1/notes?page_token="+cursor+"x", "GET", reader, nil, 422)
	h.updateNote(names[0], "native-archive", "ARCHIVED", nil)
	h.updateNote(names[1], "native-edit", "", new("edited"))
	h.deleteNote(names[2])
	if len(h.allNotes("ARCHIVED")) != 1 || len(h.allNotes("NORMAL")) != 5 {
		t.Fatal("projection did not reflect the writes")
	}
	snapshot := filepath.Join(h.root, "native-backup")
	h.stop()
	h.command(true, "backup", "--output", snapshot)
	state := filepath.Join(h.settings.StateDir, "state.sqlite3")
	damaged := map[string]string{"": "damaged SQLite database", "-wal": "unrecovered WAL"}
	for suffix, data := range damaged {
		if err := os.WriteFile(state+suffix, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	safety := filepath.Join(h.root, "native-safety")
	if result := h.command(false, "restore", "--source", snapshot, "--safety-backup", safety); !strings.Contains(result, "--confirm-unreadable-state") {
		t.Fatalf("restore did not request explicit confirmation: %s", result)
	}
	if _, err := os.Stat(safety); !os.IsNotExist(err) {
		t.Fatalf("unconfirmed restore wrote a safety backup: %v", err)
	}
	h.command(true, "restore", "--source", snapshot, "--safety-backup", safety, "--confirm-unreadable-state")
	for suffix, data := range damaged {
		saved, err := os.ReadFile(filepath.Join(safety, "state.sqlite3"+suffix))
		if err != nil || string(saved) != data {
			t.Fatalf("damaged file %q was not kept in safety backup: %v", suffix, err)
		}
	}
	dir := filepath.Join(h.settings.StateDir, "attachments")
	files, err := os.ReadDir(dir)
	if err != nil || len(files) != 1 {
		t.Fatalf("expected a restored attachment: %v %v", files, err)
	}
	attachment := files[0].Name()
	if err := os.Remove(filepath.Join(dir, attachment)); err != nil {
		t.Fatal(err)
	}
	h.command(true, "rollback", "--backup", snapshot, "--safety-backup", filepath.Join(h.root, "missing-attachment-safety"))
	file, err := os.ReadFile(filepath.Join(dir, attachment))
	if err != nil || string(file) != "attachment" {
		t.Fatalf("restore did not replace the missing attachment: %v", err)
	}
	h.start()
	h.ready()
	c.call("GET", "/api/app/v1/session", nil, 401)
	c.call("POST", "/api/app/v1/session", map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
	deleted := c.call("GET", "/api/app/v1/trash", nil, 200)["notes"].([]any)
	if len(deleted) != 1 || deleted[0].(map[string]any)["name"] != names[2] {
		t.Fatal("native backup lost the trash")
	}
}
