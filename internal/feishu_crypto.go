package moerise

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
)

func (s *FeishuService) eventJSON(request *http.Request) ([]byte, error) {
	body, err := io.ReadAll(io.LimitReader(request.Body, 1024*1024+1))
	if err != nil || len(body) > 1024*1024 {
		return nil, failure("INVALID_ARGUMENT", "Invalid Feishu event body", 422, false)
	}
	key := configured(s.Store.Settings.Channel.EncryptKey)
	if key == "" {
		return body, nil
	}
	invalidSignature := failure("UNAUTHENTICATED", "Invalid Feishu signature", 401, false)
	stamp, nonce := request.Header.Get("X-Lark-Request-Timestamp"), request.Header.Get("X-Lark-Request-Nonce")
	signature := request.Header.Get("X-Lark-Signature")
	signed := stamp != "" || nonce != "" || signature != ""
	if signed && (stamp == "" || nonce == "" || !hmac.Equal([]byte(signature), []byte(hashBytes([]byte(stamp+nonce+key+string(body)))))) {
		return nil, invalidSignature
	}
	plain, err := decryptFeishuEvent(body, key)
	if signed {
		return plain, err
	}
	var challenge feishuEvent
	token := configured(s.Store.Settings.Channel.VerificationToken)
	if err == nil && json.Unmarshal(plain, &challenge) == nil && challenge.Type == "url_verification" && challenge.Challenge != "" &&
		token != "" && hmac.Equal([]byte(challenge.Token), []byte(token)) {
		return plain, nil
	}
	return nil, invalidSignature
}

func decryptFeishuEvent(body []byte, key string) ([]byte, error) {
	var envelope struct {
		Encrypt string `json:"encrypt"`
	}
	if json.Unmarshal(body, &envelope) != nil || envelope.Encrypt == "" {
		return nil, failure("UNAUTHENTICATED", "Encrypted Feishu event required", 401, false)
	}
	data, err := base64.StdEncoding.DecodeString(envelope.Encrypt)
	if err != nil || len(data) < 2*aes.BlockSize || (len(data)-aes.BlockSize)%aes.BlockSize != 0 {
		return nil, failure("INVALID_ARGUMENT", "Invalid Feishu ciphertext", 422, false)
	}
	digest := sha256.Sum256([]byte(key))
	block, _ := aes.NewCipher(digest[:])
	plain := make([]byte, len(data)-aes.BlockSize)
	cipher.NewCBCDecrypter(block, data[:aes.BlockSize]).CryptBlocks(plain, data[aes.BlockSize:])
	padding := int(plain[len(plain)-1])
	valid := subtle.ConstantTimeLessOrEq(1, padding) & subtle.ConstantTimeLessOrEq(padding, aes.BlockSize)
	for offset := 1; offset <= aes.BlockSize; offset++ {
		match := subtle.ConstantTimeByteEq(plain[len(plain)-offset], byte(padding))
		valid &= match | (1 ^ subtle.ConstantTimeLessOrEq(offset, padding))
	}
	if valid != 1 {
		return nil, failure("INVALID_ARGUMENT", "Invalid Feishu padding", 422, false)
	}
	return plain[:len(plain)-padding], nil
}

func (s *FeishuService) queueIdentity(message, peer string) []byte {
	settings := s.Store.Settings
	return canonicalJSON([]string{settings.Memos.InstanceID, settings.Memos.User,
		configured(settings.Channel.AppID), peer, message})
}

func (s *FeishuService) seal(message, peer string, body []byte) ([]byte, error) {
	aead, err := newStateCipher(s.Store.Settings, "feishu-queue")
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	return aead.Seal(nonce, nonce, body, s.queueIdentity(message, peer)), nil
}

func (s *FeishuService) unseal(message, peer string, body []byte) ([]byte, error) {
	aead, err := newStateCipher(s.Store.Settings, "feishu-queue")
	if err != nil {
		return nil, err
	}
	if len(body) < aead.NonceSize()+aead.Overhead() {
		return nil, upstreamError("CHANNEL_QUEUE_KEY", "Cannot decrypt queued Feishu event")
	}
	data, err := aead.Open(nil, body[:aead.NonceSize()], body[aead.NonceSize():], s.queueIdentity(message, peer))
	if err != nil {
		return nil, upstreamError("CHANNEL_QUEUE_KEY", "Cannot decrypt queued Feishu event")
	}
	return data, nil
}
