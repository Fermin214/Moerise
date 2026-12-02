package moerise

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"testing"
)

func TestFeishuEncryptedCallbackAuthenticatesBeforeDecrypting(t *testing.T) {
	settings := feishuSettings(t)
	settings.Channel.EncryptKey = stringPointer("test-encryption-key")
	service := &FeishuService{Store: &Store{Settings: settings}}
	key := configured(settings.Channel.EncryptKey)
	plain := testFeishuEvent(settings, "om_callback", "ou_owner", "note")
	event := encryptedFeishuEvent(settings, plain)
	challenge, err := json.Marshal(map[string]string{"type": "url_verification",
		"token": configured(settings.Channel.VerificationToken), "challenge": "setup"})
	if err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256([]byte(key))
	block, err := aes.NewCipher(digest[:])
	if err != nil {
		t.Fatal(err)
	}
	data := make([]byte, 2*aes.BlockSize)
	cipher.NewCBCEncrypter(block, data[:aes.BlockSize]).CryptBlocks(data[aes.BlockSize:], make([]byte, aes.BlockSize))
	badPadding, err := json.Marshal(map[string]string{"encrypt": base64.StdEncoding.EncodeToString(data)})
	if err != nil {
		t.Fatal(err)
	}
	denied := ServiceError{Code: "UNAUTHENTICATED", Message: "Invalid Feishu signature", Status: 401}
	for _, test := range []struct {
		name, signature string
		body, expected  []byte
		failure         ServiceError
	}{
		{name: "invalid signature", signature: "wrong", body: badPadding, failure: denied},
		{name: "signed event", signature: "valid", body: event, expected: plain},
		{name: "signed malformed event", signature: "valid", body: badPadding,
			failure: ServiceError{Code: "INVALID_ARGUMENT", Message: "Invalid Feishu padding", Status: 422}},
		{name: "unsigned challenge", body: encryptedFeishuEvent(settings, challenge), expected: challenge},
		{name: "challenge with incomplete signature", signature: "missing", body: encryptedFeishuEvent(settings, challenge), failure: denied},
		{name: "unsigned invalid envelope", body: []byte(`{}`), failure: denied},
		{name: "unsigned invalid ciphertext", body: []byte(`{"encrypt":"!"}`), failure: denied},
		{name: "unsigned invalid padding", body: badPadding, failure: denied},
		{name: "unsigned invalid JSON", body: encryptedFeishuEvent(settings, []byte(`{`)), failure: denied},
		{name: "unsigned event", body: event, failure: denied},
		{name: "unsigned invalid token", body: encryptedFeishuEvent(settings,
			[]byte(`{"type":"url_verification","challenge":"setup","token":"wrong"}`)), failure: denied},
	} {
		t.Run(test.name, func(t *testing.T) {
			request := httptest.NewRequest("POST", "/hooks/feishu", bytes.NewReader(test.body))
			if test.signature != "" {
				const stamp, nonce = "123", "test-nonce"
				request.Header.Set("X-Lark-Request-Timestamp", stamp)
				request.Header.Set("X-Lark-Request-Nonce", nonce)
				switch test.signature {
				case "valid":
					request.Header.Set("X-Lark-Signature", hashBytes([]byte(stamp+nonce+key+string(test.body))))
				case "wrong":
					request.Header.Set("X-Lark-Signature", hashBytes([]byte("invalid signature")))
				}
			}
			got, err := service.eventJSON(request)
			if test.failure.Status != 0 {
				var serviceErr *ServiceError
				if !errors.As(err, &serviceErr) || *serviceErr != test.failure || got != nil {
					t.Fatalf("eventJSON error = %+v, want %+v", serviceErr, test.failure)
				}
			} else if err != nil || !bytes.Equal(got, test.expected) {
				t.Fatalf("eventJSON = %q, %v", got, err)
			}
		})
	}
}

// Callback replay tests do not cover queue identity binding or credential rotation.
func TestFeishuQueueEncryptionBindsIdentityAndSurvivesAppSecretRotation(t *testing.T) {
	settings := feishuSettings(t)
	service := &FeishuService{Store: &Store{Settings: settings}}
	const message = "om_queue"
	body := []byte("原样保存的正文 #标签")
	peer := configured(settings.Channel.UserOpenID)
	sealed, err := service.seal(message, peer, body)
	if err != nil {
		t.Fatal(err)
	}
	service.Store.Settings.Channel.AppSecret = stringPointer("rotated-application-secret")
	plain, err := service.unseal(message, peer, sealed)
	if err != nil || !bytes.Equal(plain, body) {
		t.Fatalf("application secret rotation changed the queue: %v", err)
	}
	for _, binding := range []string{"instance", "user", "app", "sender", "message", "key", "ciphertext", "truncated"} {
		t.Run(binding, func(t *testing.T) {
			other := &FeishuService{Store: &Store{Settings: service.Store.Settings}}
			id, ciphertext := message, bytes.Clone(sealed)
			switch binding {
			case "instance":
				other.Store.Settings.Memos.InstanceID = "other-instance"
			case "user":
				other.Store.Settings.Memos.User = "users/other"
			case "app":
				other.Store.Settings.Channel.AppID = stringPointer("cli_other")
			case "sender":
				other.Store.Settings.Channel.UserOpenID = stringPointer("ou_other")
			case "message":
				id = "om_other"
			case "key":
				other.Store.Settings.Web.StateEncryptionKey = base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{32}, 32))
			case "ciphertext":
				ciphertext[len(ciphertext)-1] ^= 1
			case "truncated":
				ciphertext = ciphertext[:3]
			}
			if _, err := other.unseal(id, configured(other.Store.Settings.Channel.UserOpenID), ciphertext); errorCode(err) != "CHANNEL_QUEUE_KEY" {
				t.Fatalf("queue accepted a different %s: %v", binding, err)
			}
		})
	}
	service.Store.Settings.Web.StateEncryptionKey = ""
	if _, err := service.seal(message, peer, body); err == nil {
		t.Fatal("queue accepted a missing state encryption key")
	}
}
