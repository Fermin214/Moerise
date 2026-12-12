package moerise

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"time"
	_ "time/tzdata"
	"unicode"
	"unicode/utf8"
)

func validModelName(value string) bool {
	return strings.TrimSpace(value) != "" && utf8.ValidString(value) &&
		len(value) <= 200 && !strings.ContainsFunc(value, unicode.IsControl)
}

const Version = "0.6.2"

type MemosConfig struct {
	InstanceID     string  `json:"instance_id"`
	BaseURL        string  `json:"base_url"`
	PublicURL      string  `json:"public_url"`
	User           string  `json:"user"`
	Token          string  `json:"token"`
	TimeoutSeconds float64 `json:"timeout_seconds"`
	PageSize       int     `json:"page_size"`
	MaxPages       int     `json:"max_pages"`
}

type WebConfig struct {
	Enabled            bool     `json:"enabled"`
	PublicOrigin       string   `json:"public_origin"`
	StateEncryptionKey string   `json:"state_encryption_key"`
	ExtraOrigins       []string `json:"extra_origins,omitempty"`
}

type AccessToken struct {
	Name   string   `json:"name"`
	Token  string   `json:"token"`
	Scopes []string `json:"scopes"`
}

type SyncConfig struct {
	PollSeconds    int `json:"poll_seconds"`
	FullSeconds    int `json:"full_seconds"`
	OverlapSeconds int `json:"overlap_seconds"`
	RetrySeconds   int `json:"retry_seconds"`
	LeaseSeconds   int `json:"lease_seconds"`
}

type ReviewConfig struct {
	Count           int  `json:"count"`
	MinAgeHours     int  `json:"min_age_hours"`
	RecentDays      int  `json:"recent_days"`
	IncludeArchived bool `json:"include_archived"`
}

type NotificationConfig struct {
	Enabled bool     `json:"enabled"`
	Times   []string `json:"times"`
}

type EmbeddingConfig struct {
	Enabled          bool    `json:"enabled"`
	Provider         string  `json:"provider"`
	Protocol         string  `json:"protocol"`
	BaseURL          *string `json:"base_url"`
	APIKey           *string `json:"api_key"`
	Model            *string `json:"model"`
	Dimensions       int     `json:"dimensions"`
	SendDimensions   bool    `json:"send_dimensions"`
	BatchSize        int     `json:"batch_size"`
	TimeoutSeconds   float64 `json:"timeout_seconds"`
	MaxConcurrency   int     `json:"max_concurrency"`
	MaxRetries       int     `json:"max_retries"`
	QueryInstruction *string `json:"query_instruction"`
}

type StargazingConfig struct {
	Enabled bool `json:"enabled"`
}

type ChannelConfig struct {
	Kind              string  `json:"kind"`
	QQAppID           *string `json:"qq_app_id"`
	QQAppSecret       *string `json:"qq_app_secret"`
	FeishuMode        string  `json:"feishu_mode"`
	WebhookImages     bool    `json:"webhook_images"`
	WebhookAppID      *string `json:"webhook_app_id"`
	WebhookAppSecret  *string `json:"webhook_app_secret"`
	AppID             *string `json:"app_id"`
	AppSecret         *string `json:"app_secret"`
	VerificationToken *string `json:"verification_token"`
	EncryptKey        *string `json:"encrypt_key"`
	UserOpenID        *string `json:"user_open_id"`
	Destination       *string `json:"destination"`
	WebhookURL        *string `json:"webhook_url"`
	WebhookSecret     *string `json:"webhook_secret"`
	BotToken          *string `json:"bot_token"`
}

func configured(value *string) string {
	if value == nil {
		return ""
	}
	return strings.TrimSpace(*value)
}

type Settings struct {
	Memos               MemosConfig        `json:"memos"`
	InstanceID          string             `json:"instance_id"`
	AttachmentQuota     int64              `json:"attachment_quota_bytes"`
	MaxImportBytes      int64              `json:"max_import_bytes"`
	Web                 WebConfig          `json:"web"`
	TelemetryForwarding bool               `json:"telemetry_forwarding"`
	AccessTokens        []AccessToken      `json:"access_tokens"`
	CursorSecret        string             `json:"cursor_secret"`
	Timezone            string             `json:"timezone"`
	StateDir            string             `json:"state_dir"`
	IndexDir            string             `json:"index_dir"`
	Sync                SyncConfig         `json:"sync"`
	Review              ReviewConfig       `json:"review"`
	Notifications       NotificationConfig `json:"notifications"`
	Embedding           EmbeddingConfig    `json:"embedding"`
	Stargazing          StargazingConfig   `json:"stargazing"`
	Channel             ChannelConfig      `json:"channel"`

	daily                *dailySettings
	notificationChannels map[string]ChannelConfig
	productExtras        map[string]json.RawMessage
}

func DefaultSettings() Settings {
	embeddingModel := "qwen3.7-text-embedding"
	return Settings{
		Memos:               MemosConfig{TimeoutSeconds: 10, PageSize: 0, MaxPages: 10000},
		TelemetryForwarding: true,
		Timezone:            "Asia/Hong_Kong", StateDir: "/data/state", IndexDir: "/data/index",
		Sync:          SyncConfig{60, 21600, 300, 5, 300},
		Review:        ReviewConfig{Count: 3, MinAgeHours: 72, RecentDays: 7},
		Notifications: NotificationConfig{Times: []string{"09:00"}},
		Embedding: EmbeddingConfig{Provider: "bailian", Protocol: "dashscope", Model: &embeddingModel,
			Dimensions: 1024, BatchSize: 20, TimeoutSeconds: 30, MaxConcurrency: 2, MaxRetries: 2},
		Stargazing: StargazingConfig{Enabled: true},
		Channel:    ChannelConfig{Kind: "none"},
	}
}

func strictJSON(reader io.Reader, target any) error {
	return decodeJSON(reader, target, false)
}

func tolerantJSON(reader io.Reader, target any) error {
	return decodeJSON(reader, target, true)
}

func decodeJSON(reader io.Reader, target any, allowUnknown bool) error {
	data, err := io.ReadAll(reader)
	if err != nil {
		return err
	}
	var raw any
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	if err := rejectNull(raw, reflect.TypeOf(target).Elem()); err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	if !allowUnknown {
		decoder.DisallowUnknownFields()
	}
	decoder.UseNumber()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return errors.New("expected one JSON value")
	}
	return nil
}

func rejectNull(value any, kind reflect.Type) error {
	if value == nil {
		if kind.Kind() == reflect.Pointer {
			return nil
		}
		return errors.New("null is not allowed for this field")
	}
	if kind.Kind() == reflect.Struct {
		if object, ok := value.(map[string]any); ok {
			for i := range kind.NumField() {
				field := kind.Field(i)
				if child, exists := object[strings.Split(field.Tag.Get("json"), ",")[0]]; exists {
					if err := rejectNull(child, field.Type); err != nil {
						return err
					}
				}
			}
		}
	}
	if kind.Kind() == reflect.Slice {
		if kind.Elem().Kind() == reflect.Uint8 {
			if _, ok := value.(string); !ok {
				return errors.New("binary content must be a base64 string")
			}
		}
		if list, ok := value.([]any); ok {
			for _, child := range list {
				if err := rejectNull(child, kind.Elem()); err != nil {
					return err
				}
			}
		}
	}
	return nil
}

func LoadSettings(path string) (Settings, error) {
	return loadSettings(path, true)
}

func LoadInspectionSettings(path string) (Settings, error) {
	return loadSettings(path, false)
}

func loadSettings(path string, persistKeys bool) (Settings, error) {
	settings, err := LoadDeploymentSettings(path)
	if err != nil {
		return settings, err
	}
	if err := settings.loadBinding(); err != nil {
		return settings, err
	}
	if err := settings.resolveInstanceKeys(persistKeys); err != nil {
		return settings, err
	}
	settings, err = loadPersistedProduct(settings)
	if err != nil {
		return settings, err
	}
	return settings, settings.Validate()
}

func LoadDeploymentSettings(path string) (Settings, error) {
	settings := DefaultSettings()
	content, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return settings, errors.New("cannot read the configuration file")
	}
	if len(content) != 0 {
		if err := decodeDeploymentSettings(content, &settings); err != nil {
			return settings, errors.New("invalid configuration structure")
		}
	}
	if err := settings.loadEnvironment(); err != nil {
		return settings, err
	}
	return settings, nil
}

func decodeDeploymentSettings(content []byte, settings *Settings) error {
	body, err := filterDeploymentObject(content, func(key string, raw json.RawMessage) (json.RawMessage, error) {
		if strings.EqualFold(key, "llm") || strings.EqualFold(key, "insights") {
			return nil, nil
		}
		if !strings.EqualFold(key, "stargazing") {
			return raw, nil
		}
		return filterDeploymentObject(raw, func(name string, value json.RawMessage) (json.RawMessage, error) {
			if strings.EqualFold(name, "llm_naming") {
				return nil, nil
			}
			return value, nil
		})
	})
	if err != nil {
		return err
	}
	return strictJSON(bytes.NewReader(body), settings)
}

func filterDeploymentObject(data json.RawMessage, filter func(string, json.RawMessage) (json.RawMessage, error)) (json.RawMessage, error) {
	if !json.Valid(data) {
		return nil, errors.New("expected one JSON value")
	}
	if bytes.TrimSpace(data)[0] != '{' {
		return data, nil
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	_, _ = decoder.Token()
	body := bytes.NewBufferString("{")
	for decoder.More() {
		token, err := decoder.Token()
		if err != nil {
			return nil, err
		}
		var raw json.RawMessage
		if err := decoder.Decode(&raw); err != nil {
			return nil, err
		}
		key := token.(string)
		value, err := filter(key, raw)
		if err != nil {
			return nil, err
		}
		if value == nil {
			continue
		}
		if body.Len() > 1 {
			body.WriteByte(',')
		}
		name, _ := json.Marshal(key)
		body.Write(name)
		body.WriteByte(':')
		body.Write(value)
	}
	body.WriteByte('}')
	return body.Bytes(), nil
}

var instancePattern = regexp.MustCompile(`^[a-zA-Z0-9_-]{8,128}$`)
var userPattern = regexp.MustCompile(`^users/[a-zA-Z0-9_-]+$`)
var memoPattern = regexp.MustCompile(`^memos/[a-zA-Z0-9_-]+$`)
var uuidPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
var telegramTokenPattern = regexp.MustCompile(`^[1-9][0-9]{0,18}:[a-zA-Z0-9_-]{20,256}$`)

func validTelegramToken(value string) bool {
	if !telegramTokenPattern.MatchString(value) {
		return false
	}
	bot, _, _ := strings.Cut(value, ":")
	_, err := strconv.ParseInt(bot, 10, 64)
	return err == nil
}

func validTelegramChat(value string) bool {
	id, err := strconv.ParseInt(value, 10, 64)
	return err == nil && id != 0 && strconv.FormatInt(id, 10) == value
}

func validOrigin(value string) bool {
	parsed, err := url.Parse(value)
	return err == nil && (parsed.Scheme == "http" || parsed.Scheme == "https") &&
		parsed.Hostname() != "" && parsed.User == nil && parsed.RawQuery == "" &&
		!parsed.ForceQuery && parsed.Fragment == "" && strings.Trim(parsed.Path, "/") == ""
}

func (s *Settings) Validate() error {
	bad := func(field string) error { return fmt.Errorf("invalid configuration at %s", field) }
	if s.Channel.FeishuMode == "" {
		s.Channel.FeishuMode = "websocket"
	}
	if err := s.Web.validate(); err != nil {
		return err
	}
	if s.Channel.Kind == "feishu-app" || configured(s.Channel.AppSecret) != "" || configured(s.Channel.QQAppSecret) != "" || s.Web.StateEncryptionKey != "" {
		if _, err := stateEncryptionKey(s.Web.StateEncryptionKey); err != nil {
			return err
		}
	}
	if (s.InstanceID != "" && !instancePattern.MatchString(s.InstanceID)) ||
		(s.Memos.InstanceID != "" && !instancePattern.MatchString(s.Memos.InstanceID)) {
		return bad("instance_id")
	}
	if s.AttachmentQuota < 0 || s.MaxImportBytes < 0 || s.AttachmentQuota == math.MaxInt64 || s.MaxImportBytes == math.MaxInt64 {
		return bad("attachment_quota_bytes or max_import_bytes")
	}
	if len(s.CursorSecret) < 32 {
		return bad("access credentials")
	}
	names, tokens := map[string]bool{}, map[string]bool{}
	for _, access := range s.AccessTokens {
		if access.Name == "" || len(access.Name) > 80 || len(access.Token) < 32 ||
			names[access.Name] || tokens[access.Token] || access.Token == s.Memos.Token ||
			len(access.Scopes) == 0 {
			return bad("access_tokens")
		}
		for _, scope := range access.Scopes {
			if !slices.Contains(accessScopes, scope) {
				return bad("access_tokens.scopes")
			}
		}
		names[access.Name], tokens[access.Token] = true, true
	}
	if s.Web.StateEncryptionKey != "" && (s.Web.StateEncryptionKey == s.CursorSecret ||
		s.Web.StateEncryptionKey == s.Memos.Token || tokens[s.Web.StateEncryptionKey]) {
		return bad("web.state_encryption_key must be independent")
	}
	if _, err := time.LoadLocation(s.Timezone); err != nil || s.Timezone == "" {
		return bad("timezone")
	}
	state, err := filepath.Abs(s.StateDir)
	if err != nil || s.StateDir == "" {
		return bad("state_dir")
	}
	index, err := filepath.Abs(s.IndexDir)
	same := state == index || (runtime.GOOS == "windows" && strings.EqualFold(state, index))
	if stateInfo, statErr := os.Stat(state); statErr == nil {
		if indexInfo, statErr := os.Stat(index); statErr == nil && os.SameFile(stateInfo, indexInfo) {
			same = true
		}
	}
	if err != nil || s.IndexDir == "" || same {
		return bad("index_dir")
	}
	if s.Sync.PollSeconds < 1 || s.Sync.PollSeconds > 86400 ||
		s.Sync.FullSeconds < 5 || s.Sync.FullSeconds > 604800 ||
		s.Sync.OverlapSeconds < 1 || s.Sync.OverlapSeconds > 86400 ||
		s.Sync.RetrySeconds < 1 || s.Sync.RetrySeconds > 3600 ||
		s.Sync.LeaseSeconds < 10 || s.Sync.LeaseSeconds > 3600 {
		return bad("sync")
	}
	if !slices.Contains([]string{"none", "feishu-app", "feishu-webhook", "telegram", "qq"}, s.Channel.Kind) {
		return bad("channel.kind")
	}
	channel := s.Channel
	if channel.Kind == "none" && s.Notifications.Enabled {
		return bad("notifications require a messaging channel")
	}
	token, chat := configured(channel.BotToken), configured(channel.Destination)
	if token != "" && !validTelegramToken(token) || channel.Destination != nil && !validTelegramChat(chat) ||
		s.Notifications.Enabled && channel.Kind == "telegram" && (token == "" || chat == "" && s.Web.StateEncryptionKey == "") {
		return bad("channel Telegram bot token or chat ID")
	}
	if channel.FeishuMode != "websocket" && channel.FeishuMode != "callback" {
		return bad("channel.feishu_mode")
	}
	appEnabled := configured(channel.AppID) != "" && configured(channel.AppSecret) != ""
	if secret := configured(channel.AppSecret); secret != "" && (configured(channel.AppID) == "" || len(secret) < 16) {
		return bad("channel application credentials")
	}
	if owner := configured(channel.UserOpenID); owner != "" && !strings.HasPrefix(owner, "ou_") {
		return bad("channel.user_open_id")
	}
	if appEnabled && channel.FeishuMode == "callback" && len(configured(channel.VerificationToken)) < 16 {
		return bad("channel.verification_token")
	}
	if configured(channel.QQAppSecret) != "" && configured(channel.QQAppID) == "" ||
		s.Notifications.Enabled && channel.Kind == "qq" && !channel.botEnabled("qq") {
		return bad("channel QQ credentials")
	}
	if channel.WebhookImages && (configured(channel.WebhookAppID) == "" || len(configured(channel.WebhookAppSecret)) < 16) {
		return bad("channel Webhook image upload credentials")
	}
	if s.Review.Count < 1 || s.Review.Count > 20 || s.Review.MinAgeHours < 0 ||
		s.Review.MinAgeHours > 87600 || s.Review.RecentDays < 0 || s.Review.RecentDays > 3650 {
		return bad("review")
	}
	if len(s.Notifications.Times) == 0 || len(s.Notifications.Times) > 24 {
		return bad("notifications.times")
	}
	clocks := map[string]bool{}
	for _, clock := range s.Notifications.Clocks() {
		if len(clock) != 5 {
			return bad("notifications.times")
		}
		if _, err := time.Parse("15:04", clock); err != nil || clocks[clock] {
			return bad("notifications.times")
		}
		clocks[clock] = true
	}
	if s.Notifications.Enabled && channel.Kind == "feishu-app" && !appEnabled {
		return bad("notifications require channel application credentials")
	}
	if s.Notifications.Enabled && channel.Kind == "feishu-webhook" && configured(channel.WebhookURL) == "" {
		return bad("notifications require channel.webhook_url")
	}
	if address := configured(channel.WebhookURL); address != "" {
		webhook, err := url.Parse(address)
		if err != nil || webhook.Host == "" || (webhook.Scheme != "http" && webhook.Scheme != "https") ||
			webhook.User != nil || webhook.Fragment != "" {
			return bad("channel.webhook_url")
		}
	}
	return s.Embedding.Validate()
}

func sameURLOrigin(a, b *url.URL) bool {
	port := func(u *url.URL) string {
		if value := u.Port(); value != "" {
			return value
		}
		switch strings.ToLower(u.Scheme) {
		case "http":
			return "80"
		case "https":
			return "443"
		}
		return ""
	}
	return strings.EqualFold(a.Scheme, b.Scheme) && strings.EqualFold(a.Hostname(), b.Hostname()) && port(a) == port(b)
}
