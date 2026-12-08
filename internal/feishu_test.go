package moerise

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func stringPointer(value string) *string { return &value }

func feishuSettings(t *testing.T) Settings {
	t.Helper()
	settings := testSettings(t)
	settings.Web.StateEncryptionKey = base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{9}, 32))
	settings.Channel.Kind = "feishu-app"
	settings.Channel.FeishuMode = "callback"
	settings.Channel.AppID = stringPointer("cli_test_app")
	settings.Channel.AppSecret = stringPointer(strings.Repeat("s", 32))
	settings.Channel.VerificationToken = stringPointer(strings.Repeat("v", 32))
	settings.Channel.UserOpenID = stringPointer("ou_owner")
	if err := settings.Validate(); err != nil {
		t.Fatal(err)
	}
	return settings
}

func testFeishuEvent(settings Settings, id, sender, text string) []byte {
	body := map[string]any{
		"header": map[string]string{"event_id": "event_" + id, "event_type": "im.message.receive_v1",
			"app_id": configured(settings.Channel.AppID), "token": configured(settings.Channel.VerificationToken)},
		"event": map[string]any{
			"sender":  map[string]any{"sender_type": "user", "sender_id": map[string]string{"open_id": sender}},
			"message": map[string]string{"message_id": id, "chat_type": "p2p", "message_type": "text", "content": string(canonicalJSON(map[string]string{"text": text}))},
		},
	}
	result, _ := json.Marshal(body)
	return result
}

func encryptedFeishuEvent(settings Settings, plain []byte) []byte {
	key := sha256.Sum256([]byte(configured(settings.Channel.EncryptKey)))
	block, _ := aes.NewCipher(key[:])
	padding := aes.BlockSize - len(plain)%aes.BlockSize
	padded := append(bytes.Clone(plain), bytes.Repeat([]byte{byte(padding)}, padding)...)
	data := make([]byte, aes.BlockSize+len(padded))
	copy(data, "0123456789abcdef")
	cipher.NewCBCEncrypter(block, data[:aes.BlockSize]).CryptBlocks(data[aes.BlockSize:], padded)
	body, _ := json.Marshal(map[string]string{"encrypt": base64.StdEncoding.EncodeToString(data)})
	return body
}

func TestFeishuCallbackAuthenticationAndEncryptedQueue(t *testing.T) {
	settings := feishuSettings(t)
	settings.Channel.EncryptKey = stringPointer("test-encryption-key")
	app := openTestApp(t, settings)
	store, service := app.Store, app.Feishu
	call := func(body []byte, sign bool) error {
		t.Helper()
		request := httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(body))
		if sign {
			request.Header.Set("X-Lark-Request-Timestamp", "1792972800")
			request.Header.Set("X-Lark-Request-Nonce", "nonce")
			request.Header.Set("X-Lark-Signature", hashBytes(append([]byte("1792972800nonce"+configured(settings.Channel.EncryptKey)), body...)))
		}
		_, _, err := service.Receive(request)
		return err
	}
	plain := testFeishuEvent(settings, "om_private", "ou_owner", "private incoming text")
	encrypted := encryptedFeishuEvent(settings, plain)
	if errorCode(call(plain, false)) != "UNAUTHENTICATED" || errorCode(call(encrypted, false)) != "UNAUTHENTICATED" {
		t.Fatal("unsigned or unencrypted events bypassed verification")
	}
	if state := store.botStatuses()["feishu-app"].State; state != "awaiting_verification" {
		t.Fatalf("callback state before verification: %s", state)
	}
	if err := call(encrypted, true); err != nil {
		t.Fatal(err)
	}
	if state := store.botStatuses()["feishu-app"].State; state != "connected" {
		t.Fatalf("callback state after an accepted event: %s", state)
	}
	if err := call(encrypted, true); err != nil {
		t.Fatal("duplicate event was not acknowledged")
	}
	foreign := encryptedFeishuEvent(settings, testFeishuEvent(settings, "om_foreign", "ou_other", "查看 memos/private"))
	if err := call(foreign, true); err != nil {
		t.Fatal(err)
	}
	for _, boundary := range []string{"group", "bot", "app"} {
		var event feishuEvent
		_ = json.Unmarshal(testFeishuEvent(settings, "om_"+boundary, "ou_owner", "private"), &event)
		switch boundary {
		case "group":
			event.Event.Message.Chat = "group"
		case "bot":
			event.Event.Sender.Type = "app"
		case "app":
			event.Header.AppID = "cli_other"
		}
		body, _ := json.Marshal(event)
		err := call(encryptedFeishuEvent(settings, body), true)
		if boundary == "app" && errorCode(err) != "UNAUTHENTICATED" || boundary != "app" && err != nil {
			t.Fatalf("%s boundary: %v", boundary, err)
		}
	}
	changed := encryptedFeishuEvent(settings, testFeishuEvent(settings, "om_private", "ou_owner", "changed text"))
	if errorCode(call(changed, true)) != "IDEMPOTENCY_CONFLICT" {
		t.Fatal("changed content reused the same message identifier")
	}
	var count int
	if err := store.state.QueryRow("SELECT COUNT(*) FROM bot_inbox").Scan(&count); err != nil || count != 1 {
		t.Fatal("duplicate or foreign event entered the queue")
	}
	var sealed []byte
	var writeKey string
	if err := store.state.QueryRow("SELECT body,write_key FROM bot_inbox").Scan(&sealed, &writeKey); err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(sealed, []byte("private incoming text")) {
		t.Fatal("incoming private content was stored unencrypted")
	}
	aead, err := newStateCipher(store.Settings, "bot_inbox")
	if err != nil {
		t.Fatal(err)
	}
	data, err := aead.Open(nil, sealed[:aead.NonceSize()], sealed[aead.NonceSize():], []byte(writeKey))
	if err != nil || !bytes.Contains(data, []byte("private incoming text")) {
		t.Fatal("queued body not recoverable")
	}
	if _, err := aead.Open(nil, sealed[:aead.NonceSize()], sealed[aead.NonceSize():], []byte("other")); err == nil {
		t.Fatal("body not bound to write key")
	}
	challenge, _ := json.Marshal(map[string]string{"type": "url_verification", "token": configured(settings.Channel.VerificationToken), "challenge": "setup"})
	if err := call(encryptedFeishuEvent(settings, challenge), false); err != nil {
		t.Fatalf("encrypted URL verification requires its token, not a message signature: %v", err)
	}
}

func TestFeishuCallbackVerificationAfterConfigurationChanges(t *testing.T) {
	settings := feishuSettings(t)
	app := openTestApp(t, settings)
	store := app.Store
	state := func(want string) {
		t.Helper()
		if got := store.botStatuses()["feishu-app"].State; got != want {
			t.Fatalf("Feishu state %s, want %s", got, want)
		}
	}
	challenge := func(token string) error {
		data := canonicalJSON(map[string]string{"type": "url_verification", "challenge": "challenge", "token": token})
		_, _, err := app.Feishu.Receive(httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(data)))
		return err
	}
	update := func(patch SettingsUpdate) {
		t.Helper()
		if _, err := app.UpdateSettings(t.Context(), patch); err != nil {
			t.Fatal(err)
		}
	}
	state("awaiting_verification")
	old := configured(settings.Channel.VerificationToken)
	if err := challenge(old); err != nil {
		t.Fatal(err)
	}
	state("connected")
	fresh := strings.Repeat("n", 32)
	update(SettingsUpdate{Version: store.productVersion, Secrets: map[string]SecretUpdate{"verification_token": {Action: "replace", Value: &fresh}}})
	if errorCode(challenge(old)) != "UNAUTHENTICATED" {
		t.Fatal("old token verified the new callback")
	}
	state("awaiting_verification")
	if err := challenge(fresh); err != nil {
		t.Fatal(err)
	}
	state("connected")
	update(settingsChange(store.productVersion, `{"channel":{"feishu_mode":"websocket"}}`))
	socket := store.socketConfig()
	state("connecting")
	store.setBotStatus("feishu-app", socket.id, "connected", "", "")
	update(settingsChange(store.productVersion, `{"channel":{"feishu_mode":"callback"}}`))
	state("awaiting_verification")
	update(settingsChange(store.productVersion, `{"channel":{"feishu_mode":"websocket"}}`))
	if socket == store.socketConfig() {
		t.Fatal("a previous socket can update the new connection state")
	}
	state("connecting")
}

func TestFeishuClientTokenResourcesAndReplyUncertainty(t *testing.T) {
	settings := feishuSettings(t)
	tokenCalls, replies := 0, 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/auth/v3/tenant_access_token/internal":
			tokenCalls++
			writeJSON(w, 200, map[string]any{"code": 0, "tenant_access_token": "tenant-token", "expire": 7200})
		case "/im/v1/messages/om_file/resources/file_key":
			if r.Header.Get("Authorization") != "Bearer tenant-token" || r.URL.Query().Get("type") != "file" {
				t.Error("invalid authenticated Feishu resource request")
			}
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			_, _ = io.WriteString(w, "file bytes")
		case "/im/v1/messages/om_file/reply":
			replies++
			var body map[string]string
			_ = json.NewDecoder(r.Body).Decode(&body)
			if body["uuid"] != "stable-uuid" || body["msg_type"] != "text" || body["content"] != `{"text":"saved"}` {
				t.Error("reply lost its stable deduplication UUID")
			}
			if replies == 1 {
				writeJSON(w, 200, map[string]any{"code": 0, "data": map[string]string{"message_id": "om_receipt"}})
			} else {
				_, _ = io.WriteString(w, `{"code":0,"data":{}}`)
			}
		case "/im/v1/messages":
			var body map[string]string
			_ = json.NewDecoder(r.Body).Decode(&body)
			if r.Method != "POST" || r.Header.Get("Authorization") != "Bearer tenant-token" ||
				r.URL.Query().Get("receive_id_type") != "open_id" || body["receive_id"] != "ou_owner" ||
				body["uuid"] != "push-uuid" || body["msg_type"] != "text" || body["content"] != `{"text":"daily review"}` {
				t.Error("proactive message lost its destination, credentials or UUID")
			}
			writeJSON(w, 200, map[string]any{"code": 0, "data": map[string]string{"message_id": "om_push"}})
		case "/im/v1/messages/om_push":
			if r.Method != "GET" || r.Header.Get("Authorization") != "Bearer tenant-token" {
				t.Error("receipt lookup was not authenticated")
			}
			writeJSON(w, 200, map[string]any{"code": 0, "data": map[string]any{"items": []any{map[string]any{
				"message_id": "om_push", "sender": map[string]string{"id": "cli_test_app", "id_type": "app_id", "sender_type": "app"},
				"body": map[string]string{"content": `{"text":"daily review"}`},
			}}}})
		default:
			t.Errorf("unexpected Feishu request %s", r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	client := NewFeishuClient(settings.Channel)
	client.baseURL = server.URL
	file, err := client.Download(context.Background(), "om_file", "file_key", "file", "notes.txt")
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(file.Content)
	file.Content.Close()
	if err != nil || file.Type != "text/plain" || string(data) != "file bytes" {
		t.Fatalf("file download: %+v %v", file, err)
	}
	receipt, err := client.Reply(context.Background(), "om_file", "stable-uuid", "saved")
	if err != nil || receipt != "om_receipt" {
		t.Fatal("reply did not save its platform receipt")
	}
	if _, err := client.Reply(context.Background(), "om_file", "stable-uuid", "saved"); errorCode(err) != "SEND_OUTCOME_UNKNOWN" {
		t.Fatal("missing receipt was not treated as unknown")
	}
	if receipt, err := client.SendText(context.Background(), "ou_owner", "push-uuid", "daily review"); err != nil || receipt != "om_push" {
		t.Fatalf("proactive send: receipt=%s err=%v", receipt, err)
	}
	if message, err := client.GetMessage(context.Background(), "om_push"); err != nil ||
		message.SenderID != "cli_test_app" || message.SenderIDType != "app_id" ||
		message.SenderType != "app" || message.Text != "daily review" || message.Deleted {
		t.Fatalf("receipt lookup: %+v %v", message, err)
	}
	if tokenCalls != 1 {
		t.Fatal("tenant token was not reused")
	}
}

type unknownFeishuReply struct{ calls int }

func (p *unknownFeishuReply) Reply(context.Context, string, string, string) (string, error) {
	p.calls++
	return "", upstreamError("SEND_OUTCOME_UNKNOWN", "response lost")
}

func (p *unknownFeishuReply) Download(context.Context, string, string, string, string) (AttachmentStream, error) {
	return AttachmentStream{}, failure("INVALID_ARGUMENT", "unexpected download", 422, false)
}

func (p *unknownFeishuReply) SendText(context.Context, string, string, string) (string, error) {
	return "", failure("INVALID_ARGUMENT", "unexpected proactive send", 422, false)
}

func (p *unknownFeishuReply) GetMessage(context.Context, string) (FeishuSentMessage, error) {
	return FeishuSentMessage{}, failure("INVALID_ARGUMENT", "unexpected receipt lookup", 422, false)
}

func TestUnknownFeishuReplyIsHeldWithoutRepeatingBusiness(t *testing.T) {
	settings := feishuSettings(t)
	app := openTestApp(t, settings)
	store, service := app.Store, app.Feishu
	platform := &unknownFeishuReply{}
	service.Client = platform
	body := testFeishuEvent(settings, "om_help", "ou_owner", "帮助")
	var event feishuEvent
	_ = json.Unmarshal(body, &event)
	event.Event.Message.Type = "sticker"
	body, _ = json.Marshal(event)
	request := httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(body))
	if _, _, err := service.Receive(request); err != nil {
		t.Fatal(err)
	}
	if progress, err := processFeishuMessage(context.Background(), service); err != nil || !progress {
		t.Fatalf("event processing: progress=%v err=%v", progress, err)
	}
	if progress, err := processFeishuMessage(context.Background(), service); err != nil || !progress {
		t.Fatalf("queued reply delivery: progress=%v err=%v", progress, err)
	}
	if _, err := store.state.Exec("UPDATE bot_inbox SET available_at=0"); err != nil {
		t.Fatal(err)
	}
	if progress, err := processFeishuMessage(context.Background(), service); err != nil || progress || platform.calls != 1 {
		t.Fatal("unknown reply was sent again")
	}
	var status string
	var payload []byte
	if err := store.state.QueryRow("SELECT phase,body FROM bot_inbox").
		Scan(&status, &payload); err != nil || status != "failed" || len(payload) != 0 {
		t.Fatal("unknown reply or removal of processed private content was not durable")
	}
}

func TestFeishuLegacyReplyFollowsOriginalApplicationAndPeer(t *testing.T) {
	settings := feishuSettings(t)
	settings.Channel.FeishuMode = ""
	settings.Channel.WebhookURL = stringPointer("https://example.invalid/legacy-webhook")
	legacyKey := notificationChannelKey(settings.Channel)
	payload, err := encryptProduct(settings, 1)
	if err != nil {
		t.Fatal(err)
	}
	upgraded, err := decryptProduct(settings, 1, payload)
	if err != nil {
		t.Fatal(err)
	}
	store := testStore(t, upgraded)
	old := store.Settings.notificationChannels[legacyKey]
	if old.WebhookURL != nil || configured(old.UserOpenID) != "ou_owner" || old.Kind != "feishu-app" {
		t.Fatalf("invalid preserved destination")
	}
	item := Notification{Kind: "reply", channelKey: legacyKey}
	queue := NewNotificationService(store, nil, nil)
	queue.channelTransport = func(channel ChannelConfig) (NotificationTransport, func()) {
		if configured(channel.AppID) != "cli_test_app" || configured(channel.UserOpenID) != "ou_owner" {
			t.Fatal("redirected private reply")
		}
		return &FeishuDelivery{}, func() {}
	}
	store.Settings.Channel.Kind = "none"
	if _, _, err := queue.transportFor(item); err != nil {
		t.Fatalf("legacy reply cannot use original private chat: %v", err)
	}
	for _, field := range []string{"app", "peer"} {
		changed := upgraded.Channel
		if field == "app" {
			changed.AppID = stringPointer("cli_replacement")
		} else {
			changed.UserOpenID = stringPointer("ou_replacement")
		}
		store.Settings.Channel = changed
		if _, _, err := queue.transportFor(item); errorCode(err) != "CHANNEL_BINDING_CHANGED" {
			t.Fatalf("reused reply after %s changed: %v", field, err)
		}
	}
}

func TestFeishuPrivateTextRecordsVerbatim(t *testing.T) {
	settings := feishuSettings(t)
	settings.Web.PublicOrigin = "https://notes.example.com"
	app := openTestApp(t, settings)
	store, service := app.Store, app.Feishu
	platform := &capturePlatform{messages: map[string]FeishuSentMessage{}}
	service.Client = platform
	for i, text := range []string{
		"  \t普通文字 #标签\n\n第二段\r\n末尾空白 \t\n",
		"记录 #原文 正文",
		"查看 memos/private", "搜索 #标签 正文", "相关 memos/private",
		"洞察 memos/private", "问答 今天想什么 #标签", "历程 想法变化",
		"漫步 memos/private", "继续这个话题 memos/private", "换个角度 memos/private", "随机跳转",
		"回顾", "换一组", "打开 batch memos/private", "略过 batch memos/private", "帮助", strings.Repeat("长笔记", 60_000),
	} {
		id := fmt.Sprintf("om_text_%d", i)
		body := testFeishuEvent(settings, id, "ou_owner", text)
		for range 2 {
			if _, _, err := service.Receive(httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(body))); err != nil {
				t.Fatal(err)
			}
		}
		if progress, err := processFeishuMessage(context.Background(), service); err != nil || !progress {
			t.Fatalf("record %q: progress=%t err=%v", text, progress, err)
		}
		deliverFeishuReply(t, service)
		var name string
		if err := store.state.QueryRow("SELECT resource_name FROM bot_inbox WHERE message_id = ?", id).Scan(&name); err != nil {
			t.Fatal(err)
		}
		saved, err := store.readNativeNote(t.Context(), name)
		var count int
		if err != nil || saved == nil || saved.Content != text ||
			store.state.QueryRow("SELECT count(*) FROM notes").Scan(&count) != nil || count != i+1 {
			t.Fatalf("text changed or duplicated: got=%+v want=%q count=%d err=%v", saved, text, count, err)
		}
		if platform.texts[i] != "已保存\n"+name {
			t.Fatalf("unexpected recording feedback: %q", platform.texts[i])
		}
		if _, _, err := service.Receive(httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(body))); err != nil {
			t.Fatal(err)
		}
		if progress, err := processFeishuMessage(context.Background(), service); err != nil || progress {
			t.Fatalf("completed event repeated: %t %v", progress, err)
		}
	}
	var batches int
	if err := store.state.QueryRow("SELECT COUNT(*) FROM review_batches").Scan(&batches); err != nil {
		t.Fatal(err)
	}
	if batches != 0 {
		t.Fatal("recorded text triggered AI or review selection")
	}
	for _, text := range []string{"", " \t\r\n"} {
		_, _, err := service.execute(context.Background(), feishuMessage{ID: "om_invalid", Type: "text",
			Content: string(canonicalJSON(map[string]string{"text": text}))}, time.Now())
		if errorCode(err) != "INVALID_ARGUMENT" {
			t.Fatalf("invalid text accepted: %v", err)
		}
	}
}

type recordAttachmentPlatform struct {
	unknownFeishuReply
	file CreateAttachment
}

func (p *recordAttachmentPlatform) Download(context.Context, string, string, string, string) (AttachmentStream, error) {
	return AttachmentStream{p.file.Filename, p.file.Type, int64(len(p.file.Content)), io.NopCloser(bytes.NewReader(p.file.Content))}, nil
}

func TestFeishuAttachmentVerbatimAndRecovery(t *testing.T) {
	for _, kind := range []string{"file", "image"} {
		t.Run(kind, func(t *testing.T) {
			settings := feishuSettings(t)
			app := openTestApp(t, settings)
			file := CreateAttachment{"file.bin", "application/octet-stream", bytes.Repeat([]byte("original bytes"), 1<<20)}
			if kind == "image" {
				file.Type = "image/png"
			}
			message := feishuMessage{ID: "om_file", Type: kind,
				Content: string(canonicalJSON(map[string]string{"file_key": "file_key", "image_key": "image_key", "file_name": file.Filename}))}
			var name string
			for attempt := range 2 {
				app.Feishu.Client = &recordAttachmentPlatform{file: file}
				result, resource, err := app.Feishu.execute(t.Context(), message, time.Now())
				if err != nil || result != "saved" || resource == "" || attempt == 1 && resource != name {
					t.Fatalf("attachment record: name=%q kind=%s err=%v", resource, result, err)
				}
				name = resource
				if attempt == 0 {
					app.Close()
					app = openTestApp(t, settings)
				}
			}
			note, err := app.Store.readNativeNote(t.Context(), name)
			if err != nil || note == nil || note.Content != "" || len(note.Files) != 1 {
				t.Fatalf("replayed attachment note: %+v %v", note, err)
			}
			actual, err := (nativeSource{app.Store}).DownloadAttachment(t.Context(), note.memo().Attachments[0])
			if err != nil {
				t.Fatal(err)
			}
			data, err := io.ReadAll(actual.Content)
			actual.Content.Close()
			if err != nil || !bytes.Equal(data, file.Content) || actual.Type != file.Type || actual.Filename != file.Filename {
				t.Fatalf("attachment changed on replay: %+v %v", actual, err)
			}
		})
	}
}

type capturePlatform struct {
	unknownFeishuReply
	texts    []string
	messages map[string]FeishuSentMessage
}

func (p *capturePlatform) Reply(_ context.Context, parent, uuid, text string) (string, error) {
	p.calls++
	p.texts = append(p.texts, text)
	receipt := fmt.Sprintf("om_reply_%d", p.calls)
	p.messages[receipt] = FeishuSentMessage{ID: receipt, ParentID: parent, Text: text,
		SenderType: "app", SenderIDType: "app_id", SenderID: "cli_test_app"}
	return receipt, nil
}
func (p *capturePlatform) GetMessage(_ context.Context, receipt string) (FeishuSentMessage, error) {
	return p.messages[receipt], nil
}
func deliverFeishuReply(t *testing.T, service *FeishuService) {
	t.Helper()
	progress, err := service.Notifications.Deliver(context.Background())
	if !progress && err == nil {
		progress, err = processFeishuMessage(context.Background(), service)
	}
	if err != nil || !progress {
		t.Fatalf("delivery: %v %v", progress, err)
	}
}
