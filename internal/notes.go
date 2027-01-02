package moerise

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

type NoteService struct {
	Settings Settings
	Store    *Store
	Source   Source
}

func NewNoteService(settings Settings, store *Store, source Source) *NoteService {
	return &NoteService{Settings: settings, Store: store, Source: source}
}

func (s *NoteService) Verify(ctx context.Context) error {
	if source, ok := s.Source.(nativeSource); ok {
		return source.store.requireReady(ctx)
	}
	version, err := s.Source.Identity(ctx)
	if err != nil {
		if healthErr := s.Store.SourceHealthContext(ctx, false, errorCode(err), ""); healthErr != nil {
			return healthErr
		}
		return err
	}
	return s.Store.SourceHealthContext(ctx, true, "", version)
}

func (s *NoteService) fresh(ctx context.Context, name string) (*Memo, error) {
	if source, ok := s.Source.(nativeSource); ok {
		return source.Get(ctx, name)
	}
	memo, err := s.Source.Get(ctx, name)
	if err != nil {
		if cause := context.Cause(ctx); cause != nil {
			return nil, cause
		}
		if healthErr := s.Store.SourceHealthContext(ctx, false, errorCode(err), ""); healthErr != nil {
			return nil, healthErr
		}
		return nil, err
	}
	if memo != nil && (memo.Creator != s.Settings.Memos.User || memo.Name != name) {
		memo = nil
	}
	if err := s.Store.RefreshContext(ctx, name, memo); err != nil {
		return nil, err
	}
	return memo, nil
}

func (s *NoteService) Get(ctx context.Context, name string) (Note, error) {
	if !memoPattern.MatchString(name) {
		return Note{}, failure("INVALID_RESOURCE", "Invalid memo resource name", 422, false)
	}
	if err := s.Verify(ctx); err != nil {
		return Note{}, err
	}
	memo, err := s.fresh(ctx, name)
	if err != nil {
		return Note{}, err
	}
	if memo == nil {
		return Note{}, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	}
	if err := s.Verify(ctx); err != nil {
		return Note{}, err
	}
	return memo.Note(s.Settings), nil
}

func (s *NoteService) GetLocal(ctx context.Context, name string) (Note, error) {
	memo, err := s.Store.GetMemoLocal(ctx, name)
	if err != nil {
		return Note{}, err
	}
	if memo == nil {
		return Note{}, failure("SOURCE_NOT_FOUND", "Memo is unavailable", 404, false)
	}
	return memo.Note(s.Settings), nil
}

func (s *NoteService) SyncNotes(ctx context.Context, cursor string, limit int) (SyncNotesResponse, error) {
	return s.Store.SyncNotes(ctx, s, cursor, limit)
}

func machineNoteState(state string, includeArchived bool) (string, error) {
	if state == "" {
		if includeArchived {
			return "ALL", nil
		}
		return "NORMAL", nil
	}
	if state == "NORMAL" || (includeArchived && (state == "ARCHIVED" || state == "ALL")) {
		return state, nil
	}
	return "", failure("INVALID_ARGUMENT", "Archived notes require include_archived=true", 422, false)
}

func machineListNoteState(state string, includeArchived bool) (string, error) {
	return machineNoteState(state, includeArchived || state == "ARCHIVED")
}

func parseNoteList(query url.Values, live bool) (NoteList, error) {
	args := NoteList{State: "NORMAL", PageSize: 20}
	if live {
		args.Order = "created_desc"
	}
	for key, values := range query {
		if live && key == "tag" && len(values) > 0 {
			continue
		}
		if len(values) != 1 || (key != "state" && key != "page_size" && key != "page_token" && (live || key != "include_archived") &&
			!(live && (key == "order" || key == "query" || key == "date"))) {
			return args, failure("INVALID_ARGUMENT", "Invalid list parameters", 422, false)
		}
	}
	if query.Get("state") != "" {
		args.State = query.Get("state")
	}
	if !live {
		archived, err := includeArchivedQuery(query)
		if err != nil {
			return args, err
		}
		args.State, err = machineNoteState(query.Get("state"), archived)
		if err != nil {
			return args, err
		}
	}
	if query.Has("page_size") {
		var err error
		args.PageSize, err = strconv.Atoi(query.Get("page_size"))
		if err != nil {
			return args, failure("INVALID_ARGUMENT", "Invalid page size", 422, false)
		}
	}
	args.PageToken = query.Get("page_token")
	if query.Has("order") {
		args.Order = query.Get("order")
	}
	if args.PageSize < 1 || args.PageSize > 100 || len(args.PageToken) > 4096 ||
		(live && (args.Order != "created_desc" || (args.State != "NORMAL" && args.State != "ARCHIVED"))) {
		return args, failure("INVALID_ARGUMENT", "Invalid list parameters", 422, false)
	}
	if live {
		args.Query, args.Tags, args.Date = query.Get("query"), query["tag"], query.Get("date")
		return normalizeLiveList(args)
	}
	return args, nil
}

func includeArchivedQuery(query url.Values) (bool, error) {
	switch query.Get("include_archived") {
	case "true":
		return true, nil
	case "false":
		return false, nil
	case "":
		if !query.Has("include_archived") {
			return false, nil
		}
	}
	return false, failure("INVALID_ARGUMENT", "include_archived must be true or false", 422, false)
}

func normalizeLiveList(args NoteList) (NoteList, error) {
	bad := failure("INVALID_ARGUMENT", "Invalid list parameters", 422, false)
	if args.State == "" {
		args.State = "NORMAL"
	}
	if args.Order == "" {
		args.Order = "created_desc"
	}
	if args.PageSize == 0 {
		args.PageSize = 20
	}
	if args.PageSize < 1 || args.PageSize > 100 || args.Order != "created_desc" ||
		(args.State != "NORMAL" && args.State != "ARCHIVED") || len(args.PageToken) > 4096 ||
		!utf8.ValidString(args.Query) || len(args.Query) > 1024 || utf8.RuneCountInString(args.Query) > 256 ||
		len(args.Tags) > 20 {
		return args, bad
	}
	args.Query = strings.TrimSpace(args.Query)
	args.Tags = slices.Clone(args.Tags)
	for _, tag := range args.Tags {
		if tag == "" || !utf8.ValidString(tag) || len(tag) > 400 || utf8.RuneCountInString(tag) > 100 {
			return args, bad
		}
	}
	slices.Sort(args.Tags)
	args.Tags = slices.Compact(args.Tags)
	if len(args.Tags) == 0 {
		args.Tags = nil
	}
	if args.Date != "" {
		date, err := time.Parse(time.DateOnly, args.Date)
		if err != nil || date.Year() < 1 || date.Format(time.DateOnly) != args.Date {
			return args, bad
		}
	}
	return args, nil
}

func (s *NoteService) cursorContext() []string {
	generation, _ := s.Store.Generation()
	return []string{s.Settings.Memos.InstanceID, s.Settings.Memos.User, generation}
}

func (s *NoteService) encodeCursor(state string, after []string) string {
	return s.signCursor([]any{1, s.cursorContext(), state, after})
}

func (s *NoteService) signCursor(value any) string {
	raw, _ := json.Marshal(value)
	sign := hmac.New(sha256.New, []byte(s.Settings.CursorSecret))
	sign.Write(raw)
	return base64.RawURLEncoding.EncodeToString(append(sign.Sum(nil), raw...))
}

func (s *NoteService) readCursor(token string, target any) error {
	return s.readCursorLimit(token, target, 4096)
}

func (s *NoteService) readCursorLimit(token string, target any, limit int) error {
	invalid := failure("INVALID_PAGE_TOKEN", "Page token is invalid or expired", 422, false)
	if len(token) > limit {
		return invalid
	}
	data, err := base64.RawURLEncoding.Strict().DecodeString(token)
	if err != nil || len(data) < sha256.Size {
		return invalid
	}
	sign := hmac.New(sha256.New, []byte(s.Settings.CursorSecret))
	sign.Write(data[sha256.Size:])
	if !hmac.Equal(data[:sha256.Size], sign.Sum(nil)) || json.Unmarshal(data[sha256.Size:], target) != nil {
		return invalid
	}
	return nil
}

func (s *NoteService) decodeCursor(token, state string) ([]string, error) {
	invalid := failure("INVALID_PAGE_TOKEN", "Page token is invalid or expired", 422, false)
	var parts []json.RawMessage
	if s.readCursor(token, &parts) != nil || len(parts) != 4 {
		return nil, invalid
	}
	var version int
	var context, after []string
	var boundState string
	if json.Unmarshal(parts[0], &version) != nil || json.Unmarshal(parts[1], &context) != nil ||
		json.Unmarshal(parts[2], &boundState) != nil || json.Unmarshal(parts[3], &after) != nil ||
		version != 1 || !slices.Equal(context, s.cursorContext()) || boundState != state || len(after) != 2 {
		return nil, invalid
	}
	if _, err := time.Parse(time.RFC3339Nano, after[0]); err != nil {
		return nil, invalid
	}
	return after, nil
}

func (s *NoteService) ListIndexed(ctx context.Context, args NoteList) (NotePage, error) {
	result := NotePage{Notes: []Note{}}
	if args.State == "" {
		args.State = "NORMAL"
	}
	if args.PageSize == 0 {
		args.PageSize = 20
	}
	if args.PageSize < 1 || args.PageSize > 100 || !slices.Contains([]string{"NORMAL", "ARCHIVED", "ALL"}, args.State) {
		return result, failure("INVALID_ARGUMENT", "Invalid list parameters", 422, false)
	}
	var cursor []string
	var err error
	if args.PageToken != "" {
		cursor, err = s.decodeCursor(args.PageToken, args.State)
		if err != nil {
			return result, err
		}
	}
	if err := s.Verify(ctx); err != nil {
		return result, err
	}
	rows, err := s.Store.Page(args.State, args.PageSize+1, cursor)
	if err != nil {
		return result, err
	}
	var consumed []string
	for _, memo := range rows[:min(args.PageSize, len(rows))] {
		consumed = []string{memo.UpdateTime, memo.Name}
		fresh, err := s.fresh(ctx, memo.Name)
		if err != nil {
			return NotePage{}, err
		}
		if fresh != nil && (fresh.State == args.State || (args.State == "ALL" && (fresh.State == "NORMAL" || fresh.State == "ARCHIVED"))) {
			result.Notes = append(result.Notes, fresh.Note(s.Settings))
		}
	}
	if len(rows) > args.PageSize && consumed != nil {
		result.NextPageToken = s.encodeCursor(args.State, consumed)
	}
	if err := s.Verify(ctx); err != nil {
		return NotePage{}, err
	}
	return result, nil
}

type mcpListNote struct {
	InstanceID      string            `json:"instance_id,omitempty"`
	Name            string            `json:"name"`
	Creator         string            `json:"creator,omitempty"`
	State           string            `json:"state"`
	Pinned          bool              `json:"pinned"`
	Visibility      string            `json:"visibility,omitempty"`
	Content         *string           `json:"content,omitempty"`
	Preview         *string           `json:"preview,omitempty"`
	ContentLength   *int              `json:"content_length,omitempty"`
	Truncated       *bool             `json:"truncated,omitempty"`
	Tags            []string          `json:"tags"`
	Attachments     *[]map[string]any `json:"attachments,omitempty"`
	AttachmentCount *int              `json:"attachment_count,omitempty"`
	CreateTime      string            `json:"create_time"`
	UpdateTime      string            `json:"update_time"`
	SourceHash      string            `json:"source_hash"`
	Revision        int64             `json:"revision,omitempty"`
	URL             string            `json:"url,omitempty"`
}

type mcpListPage struct {
	Notes         []mcpListNote `json:"notes"`
	NextPageToken string        `json:"next_page_token"`
}

func fullMCPNote(note Note) mcpListNote {
	content := note.Content
	attachments := note.Attachments
	if attachments == nil {
		attachments = []map[string]any{}
	}
	tags := note.Tags
	if tags == nil {
		tags = []string{}
	}
	return mcpListNote{
		InstanceID:  note.InstanceID,
		Name:        note.Name,
		Creator:     note.Creator,
		State:       note.State,
		Pinned:      note.Pinned,
		Visibility:  note.Visibility,
		Content:     &content,
		Tags:        tags,
		Attachments: &attachments,
		CreateTime:  note.CreateTime,
		UpdateTime:  note.UpdateTime,
		SourceHash:  note.SourceHash,
		Revision:    note.Revision,
		URL:         note.URL,
	}
}

func compactMCPPreview(content string) (string, int, bool) {
	total := utf8.RuneCountInString(content)
	trimmed := strings.TrimSpace(content)
	var out strings.Builder
	blank := false
	for _, line := range strings.Split(trimmed, "\n") {
		if strings.TrimSpace(line) == "" {
			if blank {
				continue
			}
			blank = true
		} else {
			blank = false
		}
		if out.Len() > 0 {
			out.WriteByte('\n')
		}
		out.WriteString(strings.TrimRight(line, " \t\r"))
	}
	clean := out.String()
	const maxRunes = 160
	runes := []rune(clean)
	if len(runes) > maxRunes {
		return string(runes[:maxRunes]), total, true
	}
	return clean, total, false
}

func compactMCPNote(memo Memo, attachmentCount int) mcpListNote {
	preview, length, truncated := compactMCPPreview(memo.Content)
	tags := memo.Tags
	if tags == nil {
		tags = []string{}
	}
	return mcpListNote{
		Name:            memo.Name,
		State:           memo.State,
		Pinned:          memo.Pinned,
		Preview:         &preview,
		ContentLength:   &length,
		Truncated:       &truncated,
		Tags:            tags,
		AttachmentCount: &attachmentCount,
		CreateTime:      memo.CreateTime,
		UpdateTime:      memo.UpdateTime,
		SourceHash:      memo.SourceHash,
		Revision:        memo.Revision,
	}
}

func (s *NoteService) ListMCPTags(ctx context.Context, args listTagsArgs) (MCPTagSummary, error) {
	state, err := machineListNoteState(args.State, args.IncludeArchived)
	if err != nil {
		return MCPTagSummary{}, err
	}
	limit := 200
	if args.Limit != nil {
		if *args.Limit < 1 || *args.Limit > 1000 {
			return MCPTagSummary{}, failure("INVALID_ARGUMENT", "Invalid tag limit", 422, false)
		}
		limit = *args.Limit
	}
	if err := s.Verify(ctx); err != nil {
		return MCPTagSummary{}, err
	}
	result, err := s.Store.TagSummary(ctx, state, limit)
	if err != nil {
		return MCPTagSummary{}, err
	}
	if err := s.Verify(ctx); err != nil {
		return MCPTagSummary{}, err
	}
	return result, nil
}

func parseMCPDateBound(value string) (*time.Time, error) {
	if value == "" {
		return nil, nil
	}
	day, err := time.Parse(time.DateOnly, value)
	if err != nil || day.Year() < 1 || day.Format(time.DateOnly) != value {
		return nil, failure("INVALID_ARGUMENT", "Invalid date filter; expected YYYY-MM-DD UTC", 422, false)
	}
	utc := day.UTC()
	return &utc, nil
}

func normalizeMCPFilterTags(input []string) ([]string, error) {
	if len(input) > 20 {
		return nil, failure("INVALID_ARGUMENT", "Invalid tag filter", 422, false)
	}
	tags := slices.Clone(input)
	for _, tag := range tags {
		if tag == "" || !utf8.ValidString(tag) || len(tag) > 400 || utf8.RuneCountInString(tag) > 100 {
			return nil, failure("INVALID_ARGUMENT", "Invalid tag filter", 422, false)
		}
	}
	slices.Sort(tags)
	tags = slices.Compact(tags)
	if len(tags) == 0 {
		return nil, nil
	}
	return tags, nil
}

func hasEffectiveTag(tags []string) bool {
	for _, tag := range tags {
		if tag != "" {
			return true
		}
	}
	return false
}

func matchesMCPFilter(memo Memo, state string, filter MCPListFilter) bool {
	if state == "ALL" {
		if memo.State != "NORMAL" && memo.State != "ARCHIVED" {
			return false
		}
	} else if memo.State != state {
		return false
	}
	if filter.Untagged && hasEffectiveTag(memo.Tags) {
		return false
	}
	for _, tag := range filter.Tags {
		if !slices.Contains(memo.Tags, tag) {
			return false
		}
	}
	if filter.CreatedFrom != nil || filter.CreatedUntil != nil {
		created, err := time.Parse(time.RFC3339Nano, memo.CreateTime)
		if err != nil {
			return false
		}
		if filter.CreatedFrom != nil && created.Before(*filter.CreatedFrom) {
			return false
		}
		if filter.CreatedUntil != nil && !created.Before(*filter.CreatedUntil) {
			return false
		}
	}
	return true
}

func (s *NoteService) encodeMCPCursorV2(state, binding, view string, after []string) string {
	return s.signCursor([]any{2, s.cursorContext(), state, binding, view, after})
}

func (s *NoteService) decodeMCPCursorV2(token, state, binding, view string) ([]string, error) {
	invalid := failure("INVALID_PAGE_TOKEN", "Page token is invalid or expired", 422, false)
	var parts []json.RawMessage
	if s.readCursor(token, &parts) != nil || len(parts) != 6 {
		return nil, invalid
	}
	var version int
	var context, after []string
	var boundState, boundFilter, boundView string
	if json.Unmarshal(parts[0], &version) != nil || json.Unmarshal(parts[1], &context) != nil ||
		json.Unmarshal(parts[2], &boundState) != nil || json.Unmarshal(parts[3], &boundFilter) != nil ||
		json.Unmarshal(parts[4], &boundView) != nil || json.Unmarshal(parts[5], &after) != nil ||
		version != 2 || !slices.Equal(context, s.cursorContext()) || boundState != state ||
		boundFilter != binding || boundView != view || len(after) != 2 {
		return nil, invalid
	}
	if _, err := time.Parse(time.RFC3339Nano, after[0]); err != nil {
		return nil, invalid
	}
	return after, nil
}

func (s *NoteService) ListMCP(ctx context.Context, args listMemosArgs) (mcpListPage, error) {
	result := mcpListPage{Notes: []mcpListNote{}}
	state, err := machineListNoteState(args.State, args.IncludeArchived)
	if err != nil {
		return result, err
	}
	pageSize := 20
	if args.PageSize != nil {
		if *args.PageSize < 1 || *args.PageSize > 100 {
			return result, failure("INVALID_ARGUMENT", "Invalid page size", 422, false)
		}
		pageSize = *args.PageSize
	}
	view := args.View
	if view == "" {
		view = "full"
	}
	if view != "full" && view != "compact" {
		return result, failure("INVALID_ARGUMENT", "view must be full or compact", 422, false)
	}
	tags, err := normalizeMCPFilterTags(args.Tags)
	if err != nil {
		return result, err
	}
	if args.Untagged && len(tags) > 0 {
		return result, failure("INVALID_ARGUMENT", "untagged cannot be combined with tags", 422, false)
	}
	from, err := parseMCPDateBound(args.From)
	if err != nil {
		return result, err
	}
	until, err := parseMCPDateBound(args.Until)
	if err != nil {
		return result, err
	}
	if from != nil && until != nil && !from.Before(*until) {
		return result, failure("INVALID_ARGUMENT", "from must be before until", 422, false)
	}
	filter := MCPListFilter{Tags: tags, Untagged: args.Untagged, CreatedFrom: from, CreatedUntil: until}
	filtered := len(tags) > 0 || args.Untagged || from != nil || until != nil
	useV1Cursor := !filtered && view == "full"
	native, isNative := s.Source.(nativeSource)
	if useV1Cursor && !isNative {
		page, err := s.ListIndexed(ctx, NoteList{State: state, PageSize: pageSize, PageToken: args.PageToken})
		if err != nil {
			return result, err
		}
		result.NextPageToken = page.NextPageToken
		for _, note := range page.Notes {
			result.Notes = append(result.Notes, fullMCPNote(note))
		}
		return result, nil
	}
	binding := hashBytes(canonicalJSON([]any{tags, args.Untagged, args.From, args.Until}))
	var cursor []string
	if args.PageToken != "" {
		if useV1Cursor {
			cursor, err = s.decodeCursor(args.PageToken, state)
		} else {
			cursor, err = s.decodeMCPCursorV2(args.PageToken, state, binding, view)
		}
		if err != nil {
			return result, err
		}
	}
	if err := s.Verify(ctx); err != nil {
		return result, err
	}
	compact := view == "compact"
	const maxRounds = 8
	var lastConsumed []string
	hasMore := false
	for round := 0; round < maxRounds && len(result.Notes) < pageSize; round++ {
		need := pageSize - len(result.Notes)
		candidates, revBefore, err := s.Store.PageKeysFiltered(ctx, state, filter, need+1, cursor)
		if err != nil {
			return mcpListPage{}, err
		}
		hasExtra := len(candidates) > need
		batch := candidates[:min(need, len(candidates))]
		if len(batch) == 0 {
			hasMore = false
			break
		}
		var nativeRows map[string]nativeCompactRow
		if isNative {
			names := make([]string, len(batch))
			for i, item := range batch {
				names[i] = item.Name
			}
			nativeRows, err = native.store.readNativeNotesByNames(ctx, names, compact)
			if err != nil {
				return mcpListPage{}, err
			}
			if revAfter, err := s.Store.projectionRevision(ctx); err == nil && revAfter != revBefore && round == 0 && len(result.Notes) == 0 {
				continue
			}
		}
		roundHasMore := hasExtra
		for index, cand := range batch {
			lastConsumed = []string{cand.UpdateTime, cand.Name}
			var fresh *Memo
			attachCount := 0
			if isNative {
				if row, ok := nativeRows[cand.Name]; ok {
					memo := row.Note.memo()
					fresh = &memo
					attachCount = row.AttachmentCount
				}
			} else {
				fresh, err = s.fresh(ctx, cand.Name)
				if err != nil {
					return mcpListPage{}, err
				}
				if fresh != nil {
					attachCount = len(fresh.Attachments)
				}
			}
			if fresh == nil || !matchesMCPFilter(*fresh, state, filter) {
				continue
			}
			if compact {
				result.Notes = append(result.Notes, compactMCPNote(*fresh, attachCount))
			} else {
				result.Notes = append(result.Notes, fullMCPNote(fresh.Note(s.Settings)))
			}
			if len(result.Notes) == pageSize {
				roundHasMore = index < len(batch)-1 || hasExtra
				break
			}
		}
		hasMore = roundHasMore
		if len(result.Notes) < pageSize && hasExtra {
			cursor = lastConsumed
			continue
		}
		break
	}
	if len(result.Notes) == 0 && hasMore {
		return mcpListPage{}, failure("SOURCE_CHANGED", "Notes changed while scanning this page; retry", 503, true)
	}
	if hasMore && lastConsumed != nil {
		if useV1Cursor {
			result.NextPageToken = s.encodeCursor(state, lastConsumed)
		} else {
			result.NextPageToken = s.encodeMCPCursorV2(state, binding, view, lastConsumed)
		}
	}
	if err := s.Verify(ctx); err != nil {
		return mcpListPage{}, err
	}
	return result, nil
}
