package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"time"
)

type Source interface {
	Identity(context.Context) (string, error)
	Get(context.Context, string) (*Memo, error)
}

func normalizeMemo(raw map[string]any) (Memo, error) {
	protocol := func() (Memo, error) {
		return Memo{}, upstreamError("UPSTREAM_PROTOCOL", "Memos returned an invalid memo")
	}
	if raw == nil {
		return protocol()
	}
	if _, ok := raw["state"]; !ok {
		raw["state"] = "NORMAL"
	}
	if _, ok := raw["visibility"]; !ok {
		raw["visibility"] = "PRIVATE"
	}
	var upstream struct {
		Name        string           `json:"name"`
		Creator     string           `json:"creator"`
		Content     string           `json:"content"`
		State       string           `json:"state"`
		Visibility  string           `json:"visibility"`
		CreateTime  string           `json:"createTime"`
		UpdateTime  string           `json:"updateTime"`
		Tags        []string         `json:"tags"`
		Attachments []map[string]any `json:"attachments"`
		Relations   []map[string]any `json:"relations"`
		Pinned      bool             `json:"pinned"`
	}
	data, err := json.Marshal(raw)
	if err != nil {
		return protocol()
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	if err := decoder.Decode(&upstream); err != nil {
		return protocol()
	}
	created, err := time.Parse(time.RFC3339Nano, upstream.CreateTime)
	if err != nil {
		return protocol()
	}
	updated, err := time.Parse(time.RFC3339Nano, upstream.UpdateTime)
	if err != nil || !memoPattern.MatchString(upstream.Name) || !userPattern.MatchString(upstream.Creator) ||
		(upstream.State != "NORMAL" && upstream.State != "ARCHIVED") {
		return protocol()
	}
	if upstream.Tags == nil {
		upstream.Tags = []string{}
	}
	if upstream.Attachments == nil {
		upstream.Attachments = []map[string]any{}
	}
	if upstream.Relations == nil {
		upstream.Relations = []map[string]any{}
	}
	memo := Memo{Name: upstream.Name, Creator: upstream.Creator, Content: upstream.Content,
		State: upstream.State, Visibility: upstream.Visibility,
		CreateTime: created.UTC().Format(nativeTimeLayout), UpdateTime: updated.UTC().Format(nativeTimeLayout),
		Tags: upstream.Tags, Attachments: upstream.Attachments, Relations: upstream.Relations,
		Pinned: upstream.Pinned, ContentHash: hashBytes([]byte(upstream.Content))}
	payload := map[string]any{
		"name": memo.Name, "creator": memo.Creator, "content": memo.Content, "state": memo.State,
		"visibility": memo.Visibility, "create_time": memo.CreateTime, "update_time": memo.UpdateTime,
		"tags": memo.Tags, "attachments": memo.Attachments, "relations": memo.Relations, "pinned": memo.Pinned,
	}
	memo.SourceHash = hashBytes(canonicalJSON(payload))
	return memo, nil
}

func canonicalJSON(value any) []byte {
	data, _ := json.Marshal(value)
	var normalized any
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	_ = decoder.Decode(&normalized)
	var render func(any) string
	render = func(v any) string {
		switch item := v.(type) {
		case map[string]any:
			keys := make([]string, 0, len(item))
			for key := range item {
				keys = append(keys, key)
			}
			sort.Strings(keys)
			parts := []string{}
			for _, key := range keys {
				parts = append(parts, render(key)+": "+render(item[key]))
			}
			return "{" + strings.Join(parts, ", ") + "}"
		case []any:
			parts := []string{}
			for _, child := range item {
				parts = append(parts, render(child))
			}
			return "[" + strings.Join(parts, ", ") + "]"
		case string:
			var buffer strings.Builder
			buffer.WriteByte('"')
			for _, character := range item {
				switch character {
				case '"', '\\':
					buffer.WriteByte('\\')
					buffer.WriteRune(character)
				case '\b':
					buffer.WriteString(`\b`)
				case '\f':
					buffer.WriteString(`\f`)
				case '\n':
					buffer.WriteString(`\n`)
				case '\r':
					buffer.WriteString(`\r`)
				case '\t':
					buffer.WriteString(`\t`)
				default:
					if character < 0x20 {
						fmt.Fprintf(&buffer, `\u%04x`, character)
					} else {
						buffer.WriteRune(character)
					}
				}
			}
			buffer.WriteByte('"')
			return buffer.String()
		default:
			encoded, _ := json.Marshal(item)
			return string(encoded)
		}
	}
	return []byte(render(normalized))
}
