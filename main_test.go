package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	moerise "moerise/internal"
)

func TestServeRecoversInterruptedRestoreBeforeReadingBinding(t *testing.T) {
	const runCLI = "MOERISE_TEST_RESTORE_SERVE"
	if os.Getenv(runCLI) == "1" {
		os.Args = append(os.Args[:1], os.Args[slices.Index(os.Args, "--")+1:]...)
		main()
		return
	}
	root := t.TempDir()
	settings := moerise.DefaultSettings()
	settings.StateDir = filepath.Join(root, "state")
	settings.IndexDir = filepath.Join(root, "index")
	settings.InstanceID = "restore-cli"
	settings.CursorSecret = strings.Repeat("c", 32)
	config := filepath.Join(root, "config.json")
	write := func(path string, data []byte) {
		t.Helper()
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	read := func(path string) []byte {
		t.Helper()
		data, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	body, err := json.Marshal(map[string]string{
		"state_dir": settings.StateDir, "index_dir": settings.IndexDir,
		"instance_id": settings.InstanceID, "cursor_secret": settings.CursorSecret,
	})
	if err != nil {
		t.Fatal(err)
	}
	write(config, body)
	app, err := moerise.OpenApp(settings)
	if err != nil {
		t.Fatal(err)
	}
	app.Close()
	state := filepath.Join(settings.StateDir, "state.sqlite3")
	staging := filepath.Join(settings.StateDir, ".restore-wal")
	if err := os.Mkdir(staging, 0700); err != nil {
		t.Fatal(err)
	}
	write(filepath.Join(staging, "state.sqlite3"), read(state))
	walSource := filepath.Join(root, "wal-source.sqlite3")
	write(walSource, read(state))
	db, err := sql.Open("sqlite", walSource)
	if err != nil {
		t.Fatal(err)
	}
	db.SetMaxOpenConns(1)
	defer db.Close()
	for _, query := range []string{
		"PRAGMA journal_mode=DELETE",
		"UPDATE bindings SET instance_id='checkpoint-only'",
		"PRAGMA journal_mode=WAL",
		"PRAGMA wal_autocheckpoint=0",
		"UPDATE bindings SET instance_id='restore-cli'",
	} {
		if _, err := db.ExecContext(t.Context(), query); err != nil {
			t.Fatal(err)
		}
	}
	write(state, read(walSource))
	wal := read(walSource + "-wal")
	if len(wal) <= 32 {
		t.Fatal("fixture has no committed WAL frames")
	}
	write(filepath.Join(staging, "replaced-wal"), wal)
	attachments := filepath.Join(settings.StateDir, "attachments")
	if err := os.MkdirAll(attachments, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(attachments, filepath.Join(staging, "replaced-attachments")); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(attachments, 0700); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(settings.StateDir, ".restore-pending.json")
	write(marker, []byte(`{"staging":".restore-wal","had_old_attachments":true}`))
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	port := fmt.Sprint(listener.Addr().(*net.TCPAddr).Port)
	cmd := exec.CommandContext(t.Context(), os.Args[0], "-test.run=^TestServeRecoversInterruptedRestoreBeforeReadingBinding$",
		"--", "serve", "--config", config, "--host", "127.0.0.1", "--port", port)
	cmd.Env = append(os.Environ(), runCLI+"=1")
	output, err := cmd.CombinedOutput()
	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() != 1 || !strings.Contains(string(output), "listen tcp "+listener.Addr().String()) {
		t.Fatalf("serve did not reach the HTTP listener: %s (%v)", output, err)
	}
	for _, path := range []string{marker, staging} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Fatalf("restore left %s: %v", path, err)
		}
	}
	loaded, err := moerise.LoadSettings(config)
	if err != nil || loaded.Memos.InstanceID != settings.InstanceID {
		t.Fatalf("binding after recovery = %q, %v", loaded.Memos.InstanceID, err)
	}
}

func TestCheckEmbeddingCommand(t *testing.T) {
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/services/embeddings/text-embedding/text-embedding" {
			t.Error("model check contacted Memos")
			w.WriteHeader(500)
			return
		}
		requests.Add(1)
		var request struct {
			Input struct {
				Texts []string `json:"texts"`
			} `json:"input"`
		}
		if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
			t.Error(err)
		}
		items := []any{}
		for i := range request.Input.Texts {
			vector := make([]float32, 1024)
			vector[0] = 1
			items = append(items, map[string]any{"text_index": i, "embedding": vector})
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"output": map[string]any{"embeddings": items},
			"usage": map[string]any{"total_tokens": len(items) * 7}})
	}))
	defer server.Close()
	root := t.TempDir()
	settings := moerise.DefaultSettings()
	settings.Memos.InstanceID, settings.Memos.User = "check-instance", "users/owner"
	settings.Memos.BaseURL, settings.Memos.PublicURL, settings.Memos.Token = server.URL, server.URL, strings.Repeat("m", 32)
	settings.AccessTokens = []moerise.AccessToken{{Name: "reader", Token: strings.Repeat("r", 32), Scopes: []string{"notes:read"}}}
	settings.CursorSecret = strings.Repeat("c", 32)
	settings.StateDir, settings.IndexDir = filepath.Join(root, "state"), filepath.Join(root, "index")
	base, key := server.URL+"/api/v1", "model-test-credential"
	settings.Embedding.Enabled, settings.Embedding.BaseURL, settings.Embedding.APIKey = true, &base, &key
	config := filepath.Join(root, "config.json")
	writeConfig := func(value any) {
		t.Helper()
		body, err := json.Marshal(value)
		if err != nil || os.WriteFile(config, body, 0600) != nil {
			t.Fatal("cannot write command configuration")
		}
	}
	invoke := func(command string) (string, error) {
		t.Helper()
		read, write, err := os.Pipe()
		if err != nil {
			t.Fatal(err)
		}
		previous := os.Stdout
		os.Stdout = write
		defer func() { os.Stdout = previous }()
		err = run([]string{command, "--config", config})
		_ = write.Close()
		output, readErr := io.ReadAll(read)
		_ = read.Close()
		if readErr != nil {
			t.Fatal(readErr)
		}
		return string(output), err
	}
	writeConfig(settings)
	output, err := invoke("check-embedding")
	var result moerise.EmbeddingCheck
	if err != nil || json.Unmarshal([]byte(output), &result) != nil || result.Status != "ok" ||
		result.Model != "qwen3.7-text-embedding" || result.Dimensions != 1024 || result.DocumentVectors != 2 ||
		result.QueryVectors != 1 || result.TotalTokens != 21 || requests.Load() != 2 {
		t.Fatalf("model check failed: %s, %v", output, err)
	}
	if strings.Contains(output, key) || strings.Contains(output, "embedding\":") || strings.Contains(output, "basil") {
		t.Fatal("model check printed credentials, texts or vectors")
	}
	for _, path := range []string{settings.StateDir, settings.IndexDir} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Fatal("model check opened product or index storage")
		}
	}
	settings.Embedding.Enabled = false
	writeConfig(settings)
	if _, err := invoke("check-config"); err != nil {
		t.Fatalf("disabled model config stopped basic commands: %v", err)
	}
	if _, err := invoke("check-embedding"); err == nil || !strings.Contains(err.Error(), "EMBEDDING_DISABLED") || requests.Load() != 2 {
		t.Fatalf("disabled embedding made a model request: %v", err)
	}
}
