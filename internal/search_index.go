package moerise

import (
	"context"
	"database/sql"
	"encoding/hex"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// Han bigrams retain local word order; unigrams provide a separate one-character path.
func searchTerms(text string, document bool) []string {
	terms := []string{}
	runes := []rune(strings.ToLower(text))
	for start := 0; start < len(runes); {
		end := start + 1
		if unicode.Is(unicode.Han, runes[start]) {
			for end < len(runes) && unicode.Is(unicode.Han, runes[end]) {
				end++
			}
			for i := start; i < end; i++ {
				if document || end-start == 1 {
					terms = append(terms, string(runes[i]))
				}
				if i+1 < end {
					terms = append(terms, string(runes[i:i+2]))
				}
			}
		} else if unicode.IsLetter(runes[start]) || unicode.IsDigit(runes[start]) {
			for end < len(runes) && !unicode.Is(unicode.Han, runes[end]) &&
				(unicode.IsLetter(runes[end]) || unicode.IsDigit(runes[end])) {
				end++
			}
			terms = append(terms, string(runes[start:end]))
		}
		start = end
	}
	// Hex keeps the FTS tokenizer from splitting or normalizing our own tokens.
	for i, term := range terms {
		terms[i] = "t" + hex.EncodeToString([]byte(term))
	}
	return terms
}

func replaceSearchMemo(tx *sql.Tx, settings Settings, memo Memo) error {
	args := []any{settings.Memos.InstanceID, settings.Memos.User, memo.Name}
	if _, err := tx.Exec("DELETE FROM search_notes WHERE instance_id = ? AND user_name = ? AND name = ?", args...); err != nil {
		return err
	}
	if memo.Creator != settings.Memos.User {
		return nil
	}
	if _, err := tx.Exec("INSERT INTO search_notes VALUES (?, ?, ?, ?)", append(args, memo.SourceHash)...); err != nil {
		return err
	}
	chunks := ChunkText(memo.Content)
	for i, chunk := range chunks {
		terms := searchTerms(chunk.Content, true)
		// Index a Han bigram crossing a split on both sides without moving source offsets.
		for _, boundary := range []int{i - 1, i} {
			if boundary < 0 || boundary+1 >= len(chunks) || chunks[boundary].ByteEnd != chunks[boundary+1].ByteStart {
				continue
			}
			left, _ := utf8.DecodeLastRuneInString(chunks[boundary].Content)
			right, _ := utf8.DecodeRuneInString(chunks[boundary+1].Content)
			if unicode.Is(unicode.Han, left) && unicode.Is(unicode.Han, right) {
				terms = append(terms, searchTerms(string([]rune{left, right}), false)...)
			}
		}
		if _, err := tx.Exec(`INSERT INTO search_chunks
			(instance_id, user_name, name, ordinal, byte_start, byte_end, line_start, line_end, content, tokens)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`, settings.Memos.InstanceID, settings.Memos.User,
			memo.Name, chunk.Ordinal, chunk.ByteStart, chunk.ByteEnd, chunk.LineStart, chunk.LineEnd,
			chunk.Content, strings.Join(terms, " ")); err != nil {
			return err
		}
	}
	return nil
}

type searchCandidate struct {
	name, sourceHash string
	chunk            TextChunk
	score            float64
	signals          []string
}

const searchCandidates = 100

func searchFilter(settings Settings, request SearchRequest) (string, []any) {
	where := "m.instance_id = ? AND m.user_name = ?"
	args := []any{settings.Memos.InstanceID, settings.Memos.User}
	if request.State != "ALL" {
		where += " AND m.state = ?"
		args = append(args, request.State)
	}
	for _, tag := range request.Tags {
		where += " AND EXISTS (SELECT 1 FROM memo_tags mt WHERE mt.instance_id = m.instance_id AND mt.user_name = m.user_name AND mt.memo_name = m.name AND mt.tag = ?)"
		args = append(args, tag)
	}
	for _, bound := range []struct {
		value *time.Time
		op    string
	}{{request.createdFrom, ">="}, {request.createdUntil, "<"}} {
		if bound.value == nil {
			continue
		}
		where += " AND (julianday(substr(m.create_time, 1, 19)), " +
			"CAST(substr(m.create_time, 21, 6) AS INTEGER)) " + bound.op + " (julianday(?), ?)"
		args = append(args, bound.value.UTC().Truncate(time.Second).Format(time.RFC3339),
			(bound.value.Nanosecond()+999)/1000)
	}
	return where, args
}

func (s *Store) lexicalCandidates(ctx context.Context, request SearchRequest, tags bool) ([]searchCandidate, error) {
	return s.lexicalCandidatesWithLimit(ctx, request, tags, 100)
}

func searchKeywordSpec(request SearchRequest) ([]string, []string) {
	terms := searchTerms(request.Query, false)
	slices.Sort(terms)
	terms = slices.Compact(terms)
	words := slices.Compact(strings.Fields(strings.ToLower(request.Query)))
	conditions := make([]string, 0, len(words))
	for _, word := range words {
		word = strings.TrimPrefix(word, "#")
		if word != "" {
			conditions = append(conditions, word)
		}
	}
	return terms, conditions
}

func (s *Store) lexicalCandidatesWithLimit(ctx context.Context, request SearchRequest, tags bool, limit int) ([]searchCandidate, error) {
	return s.noteLexicalCandidates(ctx, request, tags, limit, "")
}

func (s *Store) noteLexicalCandidates(ctx context.Context, request SearchRequest, tags bool, limit int, name string) ([]searchCandidate, error) {
	where, args := searchFilter(s.Settings, request)
	if name != "" {
		where += " AND m.name = ?"
		args = append(args, name)
	}
	terms, tagWords := searchKeywordSpec(request)
	from, order := "", ""
	if tags {
		conditions := make([]string, 0, len(tagWords))
		for _, word := range tagWords {
			conditions = append(conditions, "instr(lower(mt.tag), ?) > 0")
			args = append(args, word)
		}
		if len(conditions) == 0 {
			return nil, nil
		}
		where += " AND EXISTS (SELECT 1 FROM memo_tags mt WHERE mt.instance_id = m.instance_id AND mt.user_name = m.user_name AND mt.memo_name = m.name AND (" + strings.Join(conditions, " OR ") + "))"
		order = "m.name, c.ordinal"
	} else {
		if len(terms) == 0 {
			return nil, nil
		}
		from = " JOIN search_fts ON search_fts.rowid = c.id"
		where += " AND search_fts MATCH ?"
		args = append(args, `"`+strings.Join(terms, `" OR "`)+`"`)
		order = "bm25(search_fts), m.name, c.ordinal"
	}
	return s.rankedSearchCandidatesLimit(ctx, from, where, order, args, limit)
}

func (s *Store) searchKeywordNotesPage(ctx context.Context, request SearchRequest, limit, offset int) ([]clientSearchSource, error) {
	matched, err := s.directMatchedNotes(ctx, request)
	if err != nil {
		return nil, err
	}
	if offset < 0 {
		offset = 0
	}
	if offset >= len(matched) {
		return []clientSearchSource{}, nil
	}
	end := len(matched)
	if limit >= 0 && offset+limit < end {
		end = offset + limit
	}
	slice := matched[offset:end]
	sources := make([]clientSearchSource, len(slice))
	for i, item := range slice {
		sources[i] = clientSearchSource{Name: item.name, Hash: item.sourceHash}
	}
	return sources, nil
}

func (s *Store) rankedSearchCandidates(ctx context.Context, from, where, order string, args []any) ([]searchCandidate, error) {
	return s.rankedSearchCandidatesLimit(ctx, from, where, order, args, 100)
}

func (s *Store) rankedSearchCandidatesLimit(ctx context.Context, from, where, order string, args []any, limit int) ([]searchCandidate, error) {
	args = append(args, limit)
	rows, err := s.indexReader().QueryContext(ctx, `SELECT c.name, m.source_hash, c.ordinal,
		c.byte_start, c.byte_end, c.line_start, c.line_end, c.content
		FROM search_chunks c JOIN memos m USING (instance_id, user_name, name)`+from+
		" WHERE "+where+" ORDER BY "+order+" LIMIT ?", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := []searchCandidate{}
	for rows.Next() {
		var item searchCandidate
		if err := rows.Scan(&item.name, &item.sourceHash, &item.chunk.Ordinal, &item.chunk.ByteStart,
			&item.chunk.ByteEnd, &item.chunk.LineStart, &item.chunk.LineEnd, &item.chunk.Content); err != nil {
			return nil, err
		}
		result = append(result, item)
	}
	return result, rows.Err()
}
