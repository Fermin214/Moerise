package moerise

import (
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestNativeListFiltersAndCursorSurviveIndexRebuild(t *testing.T) {
	settings := testSettings(t)
	settings.Timezone = "UTC"
	app := openTestApp(t, settings)
	for _, id := range []string{"a", "b", "c", "excluded", "archived"} {
		raw := rawMemo(id, "关键词")
		raw["tags"] = []string{"topic/child"}
		if id == "excluded" {
			raw["tags"] = []string{"topic"}
		}
		if id == "archived" {
			raw["state"] = "ARCHIVED"
		}
		writeTestNote(t, app.Store, raw)
	}
	args := NoteList{Query: "关键词", Tags: []string{"topic/child"}, Date: "2020-01-01", PageSize: 2}
	first, err := app.Notes.ListLocal(t.Context(), args)
	if err != nil || first.NextPageToken == "" || len(first.Notes) != 2 || first.Notes[0].Name != "memos/c" || first.Notes[1].Name != "memos/b" {
		t.Fatalf("first filtered page: %+v %v", first, err)
	}
	args.PageToken = first.NextPageToken
	changed := args
	changed.Tags = []string{"topic"}
	if _, err := app.Notes.ListLocal(t.Context(), changed); errorCode(err) != "INVALID_PAGE_TOKEN" {
		t.Fatalf("cursor accepted changed filters: %v", err)
	}
	app.Close()
	if err := os.Remove(filepath.Join(settings.IndexDir, "index.sqlite3")); err != nil {
		t.Fatal(err)
	}
	app = openTestApp(t, settings)
	last, err := app.Notes.ListLocal(t.Context(), args)
	if err != nil || last.NextPageToken != "" || len(last.Notes) != 1 || last.Notes[0].Name != "memos/a" {
		t.Fatalf("cursor after index rebuild: %+v %v", last, err)
	}
	tags, err := app.Notes.TagsLocal(t.Context(), "NORMAL")
	if err != nil || len(tags) != 2 {
		t.Fatalf("normal tags: %+v %v", tags, err)
	}
	calendar, err := app.Notes.CalendarLocal(t.Context(), "NORMAL", "2020-01")
	if err != nil || len(calendar) != 1 || calendar[0].Count != 4 {
		t.Fatalf("normal calendar: %+v %v", calendar, err)
	}
}

func TestParseLiveNoteFilters(t *testing.T) {
	args, err := parseNoteList(url.Values{
		"query": {"  关键词  "}, "tag": {"b", "a/子", "b"}, "date": {"2024-02-29"},
	}, true)
	if err != nil || args.Query != "关键词" || !reflect.DeepEqual(args.Tags, []string{"a/子", "b"}) ||
		args.State != "NORMAL" || args.Order != "created_desc" || args.PageSize != 20 || args.Date != "2024-02-29" {
		t.Fatalf("filters: %+v %v", args, err)
	}
	for _, query := range []url.Values{
		{"query": {"one", "two"}}, {"date": {"2024-02-29", "2024-02-29"}},
		{"state": {"NORMAL", "NORMAL"}}, {"page_size": {"1", "2"}}, {"unknown": {"x"}},
		{"tag": {}}, {"tag": {""}},
		{"tag": {strings.Repeat("a", 101)}}, {"tag": slices.Repeat([]string{"a"}, 21)},
		{"query": {string([]byte{0xff})}}, {"tag": {string([]byte{0xff})}},
		{"query": {strings.Repeat("文", 257)}}, {"query": {strings.Repeat(" ", 1025)}},
		{"date": {"2023-02-29"}}, {"date": {"2024-2-29"}}, {"date": {"2024-02-30"}},
		{"date": {"2024-02-29T00:00:00Z"}}, {"date": {"0000-01-01"}},
	} {
		if _, err := parseNoteList(query, true); errorCode(err) != "INVALID_ARGUMENT" {
			t.Errorf("accepted invalid filters %q: %v", query, err)
		}
	}
	for _, query := range []url.Values{
		{"query": {""}}, {"query": {strings.Repeat("文", 256)}},
		{"tag": {"标签/子", "Other"}}, {"date": {""}},
		{"tag": {"C++", "R&D", "e\u0301", "👩‍💻", "#tag", "tag/", "a b"}},
		{"tag": {strings.Repeat("😀", 100)}},
	} {
		if _, err := parseNoteList(query, true); err != nil {
			t.Errorf("rejected valid filters %q: %v", query, err)
		}
		if _, err := parseNoteList(query, false); errorCode(err) != "INVALID_ARGUMENT" {
			t.Errorf("indexed endpoint accepted new filters %q: %v", query, err)
		}
	}
}

func TestNotesFilterDSTAndExactSemantics(t *testing.T) {
	service := openTestApp(t, nativeTestSettings(t)).Notes
	service.Settings.Timezone = "America/New_York"
	for date, hours := range map[string]int{"2026-03-08": 23, "2026-11-01": 25} {
		filter, err := service.liveFilter(NoteList{Date: date})
		if err != nil || filter.CreatedUntil.Sub(filter.CreatedFrom) != time.Duration(hours)*time.Hour {
			t.Fatalf("DST bounds for %s: %+v %v", date, filter, err)
		}
	}
	for _, tc := range []struct {
		zone, date, from, until string
	}{
		{"America/Sao_Paulo", "2018-11-04", "2018-11-04T03:00:00Z", "2018-11-05T02:00:00Z"},
		{"Pacific/Apia", "2011-12-30", "2011-12-30T10:00:00Z", "2011-12-30T10:00:00Z"},
	} {
		service.Settings.Timezone = tc.zone
		filter, err := service.liveFilter(NoteList{Date: tc.date})
		if err != nil || filter.CreatedFrom.Format(time.RFC3339) != tc.from || filter.CreatedUntil.Format(time.RFC3339) != tc.until {
			t.Fatalf("local date bounds for %+v: %+v %v", tc, filter, err)
		}
	}
	filter := LiveFilter{Query: "Ä_%\\'", Tags: []string{"Work"}}
	memo := Memo{Content: "ä_%\\'", Tags: []string{"Work/Child"}}
	if filter.matches(&memo) {
		t.Fatal("tag prefix matched an exact tag")
	}
	memo.Tags = []string{"Work"}
	if !filter.matches(&memo) {
		t.Fatal("literal Unicode keyword failed")
	}
	memo.Content = "äxx\\'"
	if filter.matches(&memo) {
		t.Fatal("keyword LIKE metacharacters became wildcards")
	}
}
