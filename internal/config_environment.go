package moerise

import (
	"fmt"
	"os"
	"slices"
	"strconv"
	"strings"
)

func (c NotificationConfig) Clocks() []string {
	clocks := slices.Clone(c.Times)
	slices.Sort(clocks)
	return clocks
}

func (s *Settings) loadEnvironment() error {
	s.Web.loadExtraOriginsEnvironment()
	fields := []struct {
		name   string
		target any
	}{
		{"INSTANCE_ID", &s.InstanceID},
		{"ATTACHMENT_QUOTA_BYTES", &s.AttachmentQuota},
		{"MAX_IMPORT_BYTES", &s.MaxImportBytes},
		{"MEMOS_INSTANCE_ID", &s.Memos.InstanceID},
		{"WEB_ENABLED", &s.Web.Enabled},
		{"TELEMETRY_FORWARDING", &s.TelemetryForwarding},
		{"PUBLIC_ORIGIN", &s.Web.PublicOrigin},
		{"STATE_ENCRYPTION_KEY", &s.Web.StateEncryptionKey},
		{"CURSOR_SECRET", &s.CursorSecret},
		{"TIMEZONE", &s.Timezone},
		{"STATE_DIR", &s.StateDir},
		{"INDEX_DIR", &s.IndexDir},
		{"REVIEW_COUNT", &s.Review.Count},
		{"REVIEW_MIN_AGE_HOURS", &s.Review.MinAgeHours},
		{"REVIEW_RECENT_DAYS", &s.Review.RecentDays},
		{"REVIEW_INCLUDE_ARCHIVED", &s.Review.IncludeArchived},
		{"NOTIFICATIONS_ENABLED", &s.Notifications.Enabled},
		{"NOTIFICATIONS_TIMES", &s.Notifications.Times},
		{"STARGAZING_ENABLED", &s.Stargazing.Enabled},
		{"CHANNEL_KIND", &s.Channel.Kind},
		{"QQ_APP_ID", &s.Channel.QQAppID},
		{"QQ_APP_SECRET", &s.Channel.QQAppSecret},
		{"FEISHU_MODE", &s.Channel.FeishuMode},
		{"FEISHU_WEBHOOK_IMAGES", &s.Channel.WebhookImages},
		{"FEISHU_WEBHOOK_APP_ID", &s.Channel.WebhookAppID},
		{"FEISHU_WEBHOOK_APP_SECRET", &s.Channel.WebhookAppSecret},
		{"FEISHU_APP_ID", &s.Channel.AppID},
		{"FEISHU_APP_SECRET", &s.Channel.AppSecret},
		{"FEISHU_VERIFICATION_TOKEN", &s.Channel.VerificationToken},
		{"FEISHU_ENCRYPT_KEY", &s.Channel.EncryptKey},
		{"FEISHU_USER_OPEN_ID", &s.Channel.UserOpenID},
		{"FEISHU_WEBHOOK_URL", &s.Channel.WebhookURL},
		{"FEISHU_WEBHOOK_SECRET", &s.Channel.WebhookSecret},
		{"TELEGRAM_BOT_TOKEN", &s.Channel.BotToken},
		{"TELEGRAM_CHAT_ID", &s.Channel.Destination},
	}
	for _, field := range fields {
		name := "MOERISE_" + field.name
		value, exists := os.LookupEnv(name)
		if !exists || value == "" {
			continue
		}
		var err error
		switch target := field.target.(type) {
		case *string:
			*target = value
		case **string:
			*target = &value
		case *bool:
			*target, err = strconv.ParseBool(value)
		case *int:
			*target, err = strconv.Atoi(value)
		case *int64:
			*target, err = strconv.ParseInt(value, 10, 64)
		case *[]string:
			*target = strings.Split(value, ",")
			for i := range *target {
				(*target)[i] = strings.TrimSpace((*target)[i])
			}
		}
		if err != nil {
			return fmt.Errorf("invalid environment variable %s", name)
		}
	}
	if token := os.Getenv("MOERISE_ACCESS_TOKEN"); token != "" {
		scopes := []string{"notes:read", "sync:read", "reviews:read"}
		s.AccessTokens = []AccessToken{{Name: "environment", Token: token, Scopes: scopes}}
	}
	return nil
}

func (c *WebConfig) loadExtraOriginsEnvironment() {
	if value := os.Getenv("MOERISE_EXTRA_ORIGINS"); value != "" {
		c.ExtraOrigins = strings.Split(value, ",")
		for index := range c.ExtraOrigins {
			c.ExtraOrigins[index] = strings.TrimSpace(c.ExtraOrigins[index])
		}
	}
}
