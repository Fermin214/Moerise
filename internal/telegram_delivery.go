package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"
)

// TelegramDelivery sends scheduled reviews through the Telegram Bot API.
type TelegramDelivery struct {
	Store   *Store
	Reviews *ReviewService
	config  ChannelConfig
	http    *http.Client
	baseURL string
}

func newTelegramDelivery(config ChannelConfig, store *Store, reviews *ReviewService) NotificationTransport {
	if configured(config.BotToken) == "" || configured(config.Destination) == "" {
		return nil
	}
	return &TelegramDelivery{Store: store, Reviews: reviews, config: config, baseURL: "https://api.telegram.org",
		http: &http.Client{Timeout: 15 * time.Second, Transport: http.DefaultTransport.(*http.Transport).Clone(),
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
}

func (s *TelegramDelivery) Send(ctx context.Context, item Notification) (string, error) {
	if item.Kind != "review" || item.BatchID == nil {
		return "", failure("INVALID_ARGUMENT", "Telegram only supports review notifications", 422, false)
	}
	return s.reviewDelivery().sendReviewPart(ctx, item)
}

func (s *TelegramDelivery) reviewDelivery() *reviewDelivery {
	return &reviewDelivery{Store: s.Store, Reviews: s.Reviews, platform: s}
}

func (s *TelegramDelivery) reviewTitle() string      { return "Daily review" }
func (s *TelegramDelivery) reviewDatePrefix() string { return "Created on " }
func (s *TelegramDelivery) reviewImages() bool       { return true }

// Count UTF-16 units so astral characters also fit Telegram's text limit.
func (s *TelegramDelivery) reviewTextEnd(content string) (int, error) {
	end, units := len(content), 0
	for offset, r := range content {
		units += utf16.RuneLen(r)
		if units > 4096 {
			end = offset
			break
		}
	}
	if end < len(content) {
		if newline := strings.LastIndexByte(content[:end], '\n'); newline >= end/2 {
			end = newline + 1
		}
	}
	return end, nil
}

type telegramMessage struct {
	ID   int64 `json:"message_id"`
	Chat struct {
		ID   int64  `json:"id"`
		Type string `json:"type"`
	} `json:"chat"`
	From struct {
		ID    int64 `json:"id"`
		IsBot bool  `json:"is_bot"`
	} `json:"from"`
	Document struct {
		FileID string `json:"file_id"`
	} `json:"document"`
}

func (s *TelegramDelivery) request(ctx context.Context, method, contentType string, body io.Reader) (telegramMessage, error) {
	bot, _, _ := strings.Cut(configured(s.config.BotToken), ":")
	rateKey := hashBytes(canonicalJSON([]string{"telegram", bot}))
	if s.Store != nil {
		if remaining := s.Store.providerDelay(rateKey); remaining > 0 {
			return telegramMessage{}, &notificationRetryError{error: upstreamError("CHANNEL_RATE_LIMITED", "Telegram rate limit reached"), after: remaining}
		}
	}
	unknown := upstreamError("SEND_OUTCOME_UNKNOWN", "Telegram send outcome is unknown")
	var result struct {
		OK         *bool           `json:"ok"`
		Result     telegramMessage `json:"result"`
		ErrorCode  int             `json:"error_code"`
		Parameters struct {
			RetryAfter int64 `json:"retry_after"`
		} `json:"parameters"`
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost,
		s.baseURL+"/bot"+configured(s.config.BotToken)+"/"+method, body)
	if err != nil {
		return result.Result, failure("CHANNEL_PROTOCOL", "Invalid Telegram request", 422, false)
	}
	request.Header.Set("Content-Type", contentType)
	client := s.http
	if file, ok := body.(multipartStream); ok {
		request.ContentLength = file.size
		client = attachmentHTTPClient(client)
	}
	response, err := client.Do(request)
	if err != nil {
		// HTTP errors include the credential-bearing URL; never propagate them.
		return result.Result, unknown
	}
	defer response.Body.Close()
	if response.StatusCode >= 500 || response.StatusCode >= 300 && response.StatusCode < 400 {
		return result.Result, unknown
	}
	if method == "sendDocument" && response.StatusCode == http.StatusRequestEntityTooLarge {
		return result.Result, failure("CHANNEL_IMAGE_SIZE", "File exceeds the Telegram limit", 422, false)
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, 1<<20+1))
	valid := err == nil && len(data) <= 1<<20 && json.Unmarshal(data, &result) == nil && result.OK != nil
	if valid && !*result.OK && result.ErrorCode >= 400 && result.ErrorCode < 500 {
		rejected := upstreamError("CHANNEL_REJECTED", "Telegram rejected the notification; check the bot token, chat ID and bot permissions")
		if result.ErrorCode == 429 {
			after := result.Parameters.RetryAfter
			if after <= 0 || after > 1<<31-1 {
				after = 60
			}
			if s.Store != nil {
				s.Store.deferProvider(rateKey, time.Duration(after)*time.Second)
			}
			return result.Result, &notificationRetryError{
				error: upstreamError("CHANNEL_RATE_LIMITED", "Telegram rate limit reached"), after: time.Duration(after) * time.Second}
		}
		return result.Result, rejected
	}
	if response.StatusCode >= 400 && response.StatusCode < 500 && response.StatusCode != 429 {
		return result.Result, upstreamError("CHANNEL_REJECTED", "Telegram rejected the notification")
	}
	chat, _ := strconv.ParseInt(configured(s.config.Destination), 10, 64)
	botID, _ := strconv.ParseInt(bot, 10, 64)
	fromBot := result.Result.From.IsBot && result.Result.From.ID == botID
	channelPost := result.Result.Chat.Type == "channel" && result.Result.From.ID == 0
	if !valid || !*result.OK || response.StatusCode != http.StatusOK || result.Result.ID <= 0 ||
		result.Result.Chat.ID != chat || !fromBot && !channelPost ||
		method == "sendDocument" && result.Result.Document.FileID == "" {
		return result.Result, unknown
	}
	return result.Result, nil
}

func (s *TelegramDelivery) receipt(message telegramMessage) string {
	return "telegram:" + configured(s.config.Destination) + ":" + strconv.FormatInt(message.ID, 10)
}

func telegramTextHasContent(text string) bool {
	// TDLib also treats invisible formatting and braille blank characters as empty.
	for _, r := range text {
		if unicode.IsSpace(r) || r <= 0x20 || r >= 0x2000 && r <= 0x200F ||
			r >= 0x2028 && r <= 0x202F || r >= 0xE0000 && r <= 0xE007F {
			continue
		}
		switch r {
		case 0x030A, 0x0333, 0x033F, 0x180E, 0x2800, 0xFEFF, 0xFFFC:
			continue
		}
		return true
	}
	return false
}

func (s *TelegramDelivery) sendReviewText(ctx context.Context, _ Notification, text string) (string, error) {
	if !telegramTextHasContent(text) {
		// Telegram rejects whitespace-only messages; a text file preserves this part verbatim.
		var body bytes.Buffer
		writer := multipart.NewWriter(&body)
		if err := writer.WriteField("chat_id", configured(s.config.Destination)); err != nil {
			return "", err
		}
		file, err := writer.CreateFormFile("document", "note-part.txt")
		if err != nil {
			return "", err
		}
		if _, err := io.WriteString(file, text); err != nil {
			return "", err
		}
		if err := writer.Close(); err != nil {
			return "", err
		}
		message, err := s.request(ctx, "sendDocument", writer.FormDataContentType(), &body)
		if err != nil {
			return "", err
		}
		return s.receipt(message), nil
	}
	body, _ := json.Marshal(map[string]any{"chat_id": configured(s.config.Destination), "text": text,
		"link_preview_options": map[string]bool{"is_disabled": true}})
	message, err := s.request(ctx, "sendMessage", "application/json", bytes.NewReader(body))
	if err != nil {
		return "", err
	}
	return s.receipt(message), nil
}

func (s *TelegramDelivery) downloadImage(ctx context.Context, part reviewDeliveryPart, note Note) (AttachmentStream, error) {
	for _, attachment := range note.Attachments {
		if attachment["name"] != part.Attachment {
			continue
		}
		source, ok := s.Reviews.Source.(attachmentStreamSource)
		if !ok {
			return AttachmentStream{}, upstreamError("UPSTREAM_PROTOCOL", "Source cannot download images")
		}
		image, err := source.DownloadAttachment(ctx, attachment)
		if err != nil {
			return AttachmentStream{}, err
		}
		if image.Size <= 0 || image.Size > 50_000_000 {
			image.Content.Close()
			return AttachmentStream{}, failure("CHANNEL_IMAGE_SIZE", "File exceeds the Telegram limit or is empty", 422, false)
		}
		return image, nil
	}
	return AttachmentStream{}, failure("SOURCE_NOT_FOUND", "Review image is unavailable", 404, false)
}

func (s *TelegramDelivery) reviewImageKey(ctx context.Context, _ string, part reviewDeliveryPart, note Note) (string, error) {
	if part.ImageKey != "" {
		return part.ImageKey, nil
	}
	// Telegram uploads send immediately. Check availability before the title without sending.
	image, err := s.downloadImage(ctx, part, note)
	if err != nil {
		return "", err
	}
	return part.Attachment, image.Content.Close()
}

func (s *TelegramDelivery) sendReviewImage(ctx context.Context, item Notification, part reviewDeliveryPart, note Note) (string, error) {
	var message telegramMessage
	var err error
	if part.ImageKey != "" {
		var body bytes.Buffer
		writer := multipart.NewWriter(&body)
		if err := errors.Join(writer.WriteField("chat_id", configured(s.config.Destination)),
			writer.WriteField("document", part.ImageKey), writer.Close()); err != nil {
			return "", err
		}
		message, err = s.request(ctx, "sendDocument", writer.FormDataContentType(), &body)
	} else {
		image, openErr := s.downloadImage(ctx, part, note)
		if openErr != nil {
			return "", openErr
		}
		defer image.Content.Close()
		body, bodyErr := attachmentMultipart("chat_id", configured(s.config.Destination), "document", image)
		if bodyErr != nil {
			return "", bodyErr
		}
		message, err = s.request(ctx, "sendDocument", body.contentType, body)
	}
	if err != nil {
		return "", err
	}
	if _, err := s.Store.state.Exec(`UPDATE delivery_logs SET image_key=? WHERE id=?`,
		message.Document.FileID, item.ID); err != nil {
		return "", err
	}
	return s.receipt(message), nil
}
