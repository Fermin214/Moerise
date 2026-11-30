//go:build integration

package acceptance

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	moerise "moerise/internal"
)

func TestUpgradeV040RollbackAcceptance(t *testing.T) {
	baseline := os.Getenv("MOERISE_V040_BINARY")
	if baseline == "" {
		t.Fatal("MOERISE_V040_BINARY must point to the released v0.4.0 binary")
	}
	baseline, err := filepath.Abs(baseline)
	if err != nil {
		t.Fatal(err)
	}
	if version, err := exec.Command(baseline, "version").Output(); err != nil || strings.TrimSpace(string(version)) != "0.4.0" {
		t.Fatalf("invalid v0.4.0 binary: %q %v", version, err)
	}
	var interrupt, uploads atomic.Int32
	var patched atomic.Bool
	h := newMemosMigrationHarness(t, baseline, func(upstream string) string {
		target, err := url.Parse(upstream)
		if err != nil {
			t.Fatal(err)
		}
		proxy := httputil.NewSingleHostReverseProxy(target)
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
			switch interrupt.Load() {
			case 1:
				if request.Method == http.MethodPost && request.URL.Path == "/api/v1/attachments" && uploads.Add(1) == 2 {
					http.Error(w, "upload interrupted", http.StatusServiceUnavailable)
					return
				}
			case 2:
				if request.Method == http.MethodPatch && strings.HasPrefix(request.URL.Path, "/api/v1/memos/") {
					applied := httptest.NewRecorder()
					proxy.ServeHTTP(applied, request)
					if applied.Code == 200 {
						patched.Store(true)
						http.Error(w, "response interrupted", http.StatusServiceUnavailable)
					} else {
						w.WriteHeader(applied.Code)
						_, _ = w.Write(applied.Body.Bytes())
					}
					return
				}
			}
			proxy.ServeHTTP(w, request)
		}))
		t.Cleanup(server.Close)
		return server.URL
	})
	h.stop()
	h.settings.Web = moerise.WebConfig{Enabled: true, PublicOrigin: h.base, StateEncryptionKey: randomStateKey()}
	h.saveConfig(true)
	h.start()
	old := &clientHarness{h: h}
	before := old.call(http.MethodPost, "/api/app/v1/session",
		map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
	note := old.call(http.MethodPost, "/api/app/v1/notes", map[string]any{"content": "升级保留 #中文",
		"attachments": []map[string]string{{"filename": "升级.txt", "type": "text/plain", "content": "bm90ZQ=="}}}, 201)
	legacyOrigin := "https://legacy-notes.example"
	attachmentName := note["attachments"].([]any)[0].(map[string]any)["name"].(string)
	legacyLink := legacyOrigin + "/file/" + attachmentName + "/" + url.PathEscape("升级.txt")
	old.key = "migration-legacy-link"
	note = old.call(http.MethodPatch, clientNotePath(note), map[string]any{
		"content": "升级保留 #中文\n\n[附件](" + legacyLink + ")", "source_hash": note["source_hash"],
	}, 200)
	archived := &clientHarness{h: h, cookie: old.cookie, csrf: old.csrf, key: "archive-upgrade"}
	second := archived.call(http.MethodPost, "/api/app/v1/notes", map[string]string{"content": "归档正文"}, 201)
	archived.key = "archive-change"
	archived.call(http.MethodPatch, "/api/app/v1/notes/"+strings.TrimPrefix(second["name"].(string), "memos/"),
		map[string]any{"state": "ARCHIVED", "source_hash": second["source_hash"]}, 200)
	partial := &clientHarness{h: h, cookie: old.cookie, csrf: old.csrf, key: "partial-create-upgrade"}
	partialCreate := map[string]any{"content": "待发笔记", "attachments": []map[string]string{
		{"filename": "first.txt", "type": "text/plain", "content": "Zmlyc3Q="},
		{"filename": "second.txt", "type": "text/plain", "content": "c2Vjb25k"},
	}}
	interrupt.Store(1)
	if failed := partial.call(http.MethodPost, "/api/app/v1/notes", partialCreate, 503); failed["error"].(map[string]any)["code"] != "WRITE_OUTCOME_UNKNOWN" {
		t.Fatalf("unexpected partial create: %v", failed)
	}
	interrupt.Store(0)
	partial.key = "partial-edit-target"
	editTarget := partial.call(http.MethodPost, "/api/app/v1/notes", map[string]any{"content": "旧正文", "attachments": []map[string]string{
		{"filename": "old.txt", "type": "text/plain", "content": "b2xk"},
	}}, 201)
	editPath := "/api/app/v1/notes/" + strings.TrimPrefix(editTarget["name"].(string), "memos/")
	removed := editTarget["attachments"].([]any)[0].(map[string]any)["name"]
	partialEdit := map[string]any{"content": "已应用的新正文 #待发", "source_hash": editTarget["source_hash"],
		"attachments":        []map[string]string{{"filename": "edited.txt", "type": "text/plain", "content": "bmV3"}},
		"remove_attachments": []any{removed},
	}
	partial.key = "partial-edit-upgrade"
	interrupt.Store(2)
	editFailure := partial.call(http.MethodPatch, editPath, partialEdit, 503)
	interrupt.Store(0)
	oldEdit := h.call(h.memos, "/api/v1/"+editTarget["name"].(string), http.MethodGet, h.upstream, nil, 200)
	if !patched.Load() || oldEdit["content"] != partialEdit["content"] || len(oldEdit["attachments"].([]any)) != 2 {
		t.Fatalf("fixture did not interrupt an applied edit before removal: error=%v patched=%t memo=%v", editFailure, patched.Load(), oldEdit)
	}
	ledger := h.database("state")
	var partialName, firstName, secondName string
	if err := ledger.QueryRow(`SELECT memo_name FROM note_writes WHERE idempotency_key='partial-create-upgrade' AND status='unknown'`).Scan(&partialName); err != nil {
		t.Fatal(err)
	}
	if err := ledger.QueryRow(`SELECT
		max(CASE WHEN position=0 THEN attachment_name END),
		max(CASE WHEN position=1 THEN attachment_name END)
		FROM attachment_writes WHERE idempotency_key='partial-create-upgrade'`).Scan(&firstName, &secondName); err != nil {
		t.Fatal(err)
	}
	ledger.Close()
	h.stop()

	h.binary = buildHarnessBinary(t, filepath.Join(h.root, "native-moerise"))
	t.Setenv("MOERISE_SETUP_TOKEN", randomToken())
	h.start()
	old.call(http.MethodGet, "/api/app/v1/notes", nil, 503)
	h.call(h.base, "/health/ready", http.MethodGet, "", nil, 503)
	claim := &clientHarness{h: h}
	claim.call(http.MethodPost, "/api/app/v1/setup", map[string]string{"username": "NewOwner", "password": h.password}, 403)
	claim.call(http.MethodPost, "/api/app/v1/setup", map[string]string{
		"setup_token": os.Getenv("MOERISE_SETUP_TOKEN"), "username": "NewOwner", "password": h.password,
	}, 204)
	claim.call(http.MethodPost, "/api/app/v1/setup", nil, 404)
	h.stop()
	h.commandWithInput(false, h.upstream, "migrate-memos", "--url", "http://127.0.0.1:1", "--token-stdin")
	target, err := url.Parse(h.memos)
	if err != nil {
		t.Fatal(err)
	}
	for _, broken := range []string{"last-page", "attachment"} {
		proxy := httputil.NewSingleHostReverseProxy(target)
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
			if broken == "attachment" && strings.HasPrefix(request.URL.Path, "/file/attachments/") {
				http.NotFound(w, request)
				return
			}
			if broken == "last-page" && request.URL.Path == "/api/v1/memos" {
				if request.URL.Query().Get("pageToken") != "" {
					http.Error(w, "page unavailable", http.StatusServiceUnavailable)
					return
				}
				page := httptest.NewRecorder()
				proxy.ServeHTTP(page, request)
				var data map[string]any
				if page.Code != 200 || json.NewDecoder(page.Body).Decode(&data) != nil {
					http.Error(w, "fixture page unavailable", http.StatusServiceUnavailable)
					return
				}
				data["nextPageToken"] = "interrupt-last-page"
				w.Header().Set("Content-Type", "application/json")
				_ = json.NewEncoder(w).Encode(data)
				return
			}
			proxy.ServeHTTP(w, request)
		}))
		h.commandWithInput(false, h.upstream, "migrate-memos", "--url", server.URL, "--token-stdin")
		server.Close()
		db := h.database("state")
		var mode string
		var imported int
		if err := db.QueryRow(`SELECT mode,(SELECT count(*) FROM notes) FROM instance_state`).Scan(&mode, &imported); err != nil ||
			mode != "migrating_from_memos" || imported != 0 {
			t.Fatalf("%s published partial migration: %s %d %v", broken, mode, imported, err)
		}
		db.Close()
	}
	h.commandWithInput(true, h.upstream, "migrate-memos", "--url", h.memos, "--public-url", legacyOrigin, "--token-stdin")
	h.start()
	h.ready()
	old.call(http.MethodGet, "/api/app/v1/session", nil, 401)
	after := claim.call(http.MethodPost, "/api/app/v1/session", map[string]string{"username": "newowner", "password": h.password}, 200)
	if before["instance_id"] != after["instance_id"] ||
		before["user"].(map[string]any)["name"] != after["user"].(map[string]any)["name"] {
		t.Fatal("upgraded login did not preserve the Android account key")
	}
	name := "/api/app/v1/notes/" + strings.TrimPrefix(note["name"].(string), "memos/")
	migrated := claim.call(http.MethodGet, name, nil, 200)
	if migrated["source_hash"] != note["source_hash"] || migrated["content"] != note["content"] {
		t.Fatal("migration changed the note body or weak-network source hash")
	}
	if notes := h.allNotes("ARCHIVED"); len(notes) != 1 || notes[0]["name"] != second["name"] {
		t.Fatalf("archived notes not migrated: %v", notes)
	}
	file := migrated["attachments"].([]any)[0].(map[string]any)
	download, err := http.NewRequest(http.MethodGet, h.base+file["content_url"].(string), nil)
	if err != nil {
		t.Fatal(err)
	}
	download.AddCookie(claim.cookie)
	response, err := h.client.Do(download)
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	if response.StatusCode != 200 || response.ContentLength != 4 {
		t.Fatalf("migrated attachment: %d, %d bytes", response.StatusCode, response.ContentLength)
	}
	assertMigratedExport(t, claim, legacyLink, attachmentName)
	partialPath := "/api/app/v1/notes/" + strings.TrimPrefix(partialName, "memos/")
	if staged := claim.call(http.MethodGet, partialPath, nil, 200); len(staged["attachments"].([]any)) != 1 {
		t.Fatalf("fixture did not migrate a partially uploaded note: %v", staged)
	}
	claim.key = "partial-create-upgrade"
	for range 2 {
		created := claim.call(http.MethodPost, "/api/app/v1/notes", partialCreate, 200)
		receipts := created["attachment_receipts"].([]any)
		if created["name"] != partialName || len(created["attachments"].([]any)) != 2 || len(receipts) != 2 ||
			receipts[0].(map[string]any)["name"] != firstName || receipts[1].(map[string]any)["name"] != secondName {
			t.Fatalf("same-key creation changed the reserved resources: %v", created)
		}
	}
	claim.key = "partial-edit-upgrade"
	for range 2 {
		edited := claim.call(http.MethodPatch, editPath, partialEdit, 200)
		files, receipts := edited["attachments"].([]any), edited["attachment_receipts"].([]any)
		if edited["content"] != partialEdit["content"] || len(files) != 1 || len(receipts) != 1 ||
			files[0].(map[string]any)["name"] == removed ||
			files[0].(map[string]any)["name"] != receipts[0].(map[string]any)["name"] {
			t.Fatalf("same-key edit did not finish the pending removal: %v", edited)
		}
	}
	h.stop()
	safety := filepath.Join(h.root, "native-safety")
	result := h.command(true, "rollback", "--safety-backup", safety)
	if !strings.Contains(result, "switch binary/image back to 0.4.0") {
		t.Fatalf("rollback missed v0.4.0 target: %s", result)
	}
	h.binary = baseline
	h.start()
	h.ready()
	old.call(http.MethodPost, "/api/app/v1/session", map[string]string{"username": "acceptance-owner", "password": h.password}, 200)
	old.call(http.MethodGet, name, nil, 200)
}

func assertMigratedExport(t *testing.T, client *clientHarness, legacyLink, attachment string) {
	t.Helper()
	request, err := http.NewRequest(http.MethodGet, client.h.base+"/api/app/v1/export", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.AddCookie(client.cookie)
	response, err := client.h.client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	data, err := io.ReadAll(response.Body)
	if err != nil || response.StatusCode != 200 {
		t.Fatalf("exporting migrated notes: %d %v", response.StatusCode, err)
	}
	archive, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		t.Fatal(err)
	}
	var body, member string
	for _, entry := range archive.File {
		if strings.HasSuffix(entry.Name, ".md") {
			raw, err := archive.Open(entry.Name)
			if err != nil {
				t.Fatal(err)
			}
			content, err := io.ReadAll(raw)
			raw.Close()
			if err != nil {
				t.Fatal(err)
			}
			if bytes.Contains(content, []byte("升级保留")) {
				body = string(content)
			}
		}
		if strings.HasPrefix(entry.Name, "attachments/"+strings.TrimPrefix(attachment, "attachments/")+"-") {
			member = entry.Name
		}
	}
	if member == "" || strings.Contains(body, legacyLink) || !strings.Contains(body, "[附件](../../"+(&url.URL{Path: member}).EscapedPath()+")") {
		t.Fatalf("export did not link the archived attachment: %q %q", body, member)
	}
}

func (h *harness) commandWithInput(expectSuccess bool, input string, args ...string) {
	h.t.Helper()
	command := exec.Command(h.binary, append(args, "--config", h.config)...)
	command.Stdin = strings.NewReader(input + "\n")
	data, err := command.CombinedOutput()
	if (err == nil) != expectSuccess {
		h.t.Fatalf("moerise %s: %v %s", args[0], err, data)
	}
}
