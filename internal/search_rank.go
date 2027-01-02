package moerise

import (
	"cmp"
	"context"
	"encoding/json"
	"math"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

type directSearchQuery struct {
	norm   string
	tag    string
	tokens []string
}

type directRankKey struct {
	matched bool
	tier    int // 1: exact title, 2: title contains, 3: exact tag or body contains, 4: multi-token AND
	sub1    int
	sub2    int
	tagHit  bool
	bodyHit bool
}

type directRankedNote struct {
	name       string
	sourceHash string
	createTime string
	content    string
	tags       []string
	rank       directRankKey
	instant    int64
	nanos      int
}

func normalizeSearchText(input string) string {
	lower := strings.ToLower(input)
	var b strings.Builder
	b.Grow(len(lower))
	inSpace := true
	for _, r := range lower {
		if unicode.IsSpace(r) {
			if !inSpace {
				b.WriteByte(' ')
				inSpace = true
			}
			continue
		}
		b.WriteRune(r)
		inSpace = false
	}
	return strings.TrimRight(b.String(), " ")
}

func extractSearchTitleLine(content string) string {
	rest := content
	for len(rest) > 0 {
		var line string
		if idx := strings.IndexAny(rest, "\r\n"); idx >= 0 {
			line = rest[:idx]
			if rest[idx] == '\r' && idx+1 < len(rest) && rest[idx+1] == '\n' {
				rest = rest[idx+2:]
			} else {
				rest = rest[idx+1:]
			}
		} else {
			line = rest
			rest = ""
		}
		trimmed := strings.TrimLeftFunc(line, unicode.IsSpace)
		if trimmed == "" {
			continue
		}
		hashes := 0
		for hashes < len(trimmed) && hashes < 6 && trimmed[hashes] == '#' {
			hashes++
		}
		if hashes > 0 && hashes < len(trimmed) && (trimmed[hashes] == ' ' || trimmed[hashes] == '\t') {
			trimmed = trimmed[hashes+1:]
		}
		normalized := normalizeSearchText(trimmed)
		if normalized != "" {
			return normalized
		}
	}
	return ""
}

func prepareDirectSearchQuery(raw string) directSearchQuery {
	norm := normalizeSearchText(raw)
	if norm == "" {
		return directSearchQuery{}
	}
	rawTokens := strings.Split(norm, " ")
	tokens := make([]string, 0, len(rawTokens))
	seen := make(map[string]struct{}, len(rawTokens))
	for _, tok := range rawTokens {
		if tok == "" {
			continue
		}
		if _, ok := seen[tok]; ok {
			continue
		}
		seen[tok] = struct{}{}
		tokens = append(tokens, tok)
	}
	return directSearchQuery{
		norm:   norm,
		tag:    strings.TrimPrefix(norm, "#"),
		tokens: tokens,
	}
}

func runeIndexOf(haystack, needle string) int {
	if needle == "" {
		return -1
	}
	idx := strings.Index(haystack, needle)
	if idx < 0 {
		return -1
	}
	return utf8.RuneCountInString(haystack[:idx])
}

func scoreDirectNote(query directSearchQuery, content string, tags []string) directRankKey {
	if query.norm == "" {
		return directRankKey{}
	}
	titleLine := extractSearchTitleLine(content)
	bodyNorm := normalizeSearchText(content)
	tagsNorm := make([]string, 0, len(tags))
	for _, tag := range tags {
		n := strings.TrimPrefix(normalizeSearchText(tag), "#")
		if n != "" {
			tagsNorm = append(tagsNorm, n)
		}
	}
	exactTag := query.tag != "" && slices.Contains(tagsNorm, query.tag)
	bodyPos := runeIndexOf(bodyNorm, query.norm)

	// Tier 1: exact title match
	if titleLine != "" && titleLine == query.norm {
		return directRankKey{matched: true, tier: 1, tagHit: exactTag, bodyHit: true}
	}
	// Tier 2: title contains full query
	if titlePos := runeIndexOf(titleLine, query.norm); titlePos >= 0 {
		return directRankKey{
			matched: true,
			tier:    2,
			sub1:    titlePos,
			sub2:    utf8.RuneCountInString(titleLine),
			tagHit:  exactTag,
			bodyHit: true,
		}
	}
	// Tier 3: exact tag match or body contains full query
	if exactTag || bodyPos >= 0 {
		sub1 := 1
		if exactTag {
			sub1 = 0
		}
		sub2 := 1 << 30
		if bodyPos >= 0 {
			sub2 = bodyPos
		}
		return directRankKey{
			matched: true,
			tier:    3,
			sub1:    sub1,
			sub2:    sub2,
			tagHit:  exactTag,
			bodyHit: bodyPos >= 0,
		}
	}
	// Tier 4: multi-token strict AND match (only when >= 2 space-separated tokens)
	if len(query.tokens) >= 2 {
		titleHits := 0
		firstPos := 1 << 30
		anyTag := false
		anyBody := false
		for _, tok := range query.tokens {
			tTag := strings.TrimPrefix(tok, "#")
			bPos := runeIndexOf(bodyNorm, tok)
			tMatch := false
			if tTag != "" {
				for _, tag := range tagsNorm {
					if strings.Contains(tag, tTag) {
						tMatch = true
						break
					}
				}
			}
			if bPos < 0 && !tMatch {
				return directRankKey{}
			}
			if bPos >= 0 {
				anyBody = true
				if bPos < firstPos {
					firstPos = bPos
				}
			}
			if tMatch {
				anyTag = true
			}
			if runeIndexOf(titleLine, tok) >= 0 {
				titleHits++
			}
		}
		return directRankKey{
			matched: true,
			tier:    4,
			sub1:    -titleHits,
			sub2:    firstPos,
			tagHit:  anyTag,
			bodyHit: anyBody,
		}
	}
	return directRankKey{}
}

func parseSearchTimeOrder(value string) (int64, int) {
	parsed, err := time.Parse(time.RFC3339Nano, value)
	if err != nil {
		return 0, 0
	}
	return parsed.Unix(), parsed.Nanosecond()
}

func compareDirectRankedNotes(a, b directRankedNote) int {
	if c := cmp.Compare(a.rank.tier, b.rank.tier); c != 0 {
		return c
	}
	if c := cmp.Compare(a.rank.sub1, b.rank.sub1); c != 0 {
		return c
	}
	if c := cmp.Compare(a.rank.sub2, b.rank.sub2); c != 0 {
		return c
	}
	if c := cmp.Compare(b.instant, a.instant); c != 0 {
		return c
	}
	if c := cmp.Compare(b.nanos, a.nanos); c != 0 {
		return c
	}
	return strings.Compare(b.name, a.name)
}

func (s *Store) directMatchedNotes(ctx context.Context, request SearchRequest) ([]directRankedNote, error) {
	query := prepareDirectSearchQuery(request.Query)
	if query.norm == "" {
		return nil, nil
	}
	where, args := searchFilter(s.Settings, request)
	rows, err := s.indexReader().QueryContext(ctx, `SELECT m.name, m.source_hash, m.create_time, m.payload_json
		FROM memos m WHERE `+where, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	matched := []directRankedNote{}
	for rows.Next() {
		var name, hash, created string
		var payload []byte
		if err := rows.Scan(&name, &hash, &created, &payload); err != nil {
			return nil, err
		}
		var memo Memo
		if err := json.Unmarshal(payload, &memo); err != nil {
			return nil, err
		}
		if memo.Creator != "" && memo.Creator != s.Settings.Memos.User {
			continue
		}
		rank := scoreDirectNote(query, memo.Content, memo.Tags)
		if !rank.matched {
			continue
		}
		sec, nsec := parseSearchTimeOrder(created)
		matched = append(matched, directRankedNote{
			name:       name,
			sourceHash: hash,
			createTime: created,
			content:    memo.Content,
			tags:       memo.Tags,
			rank:       rank,
			instant:    sec,
			nanos:      nsec,
		})
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	slices.SortFunc(matched, compareDirectRankedNotes)
	return matched, nil
}

func directMatchEvidenceChunks(note directRankedNote, query directSearchQuery) []searchCandidate {
	chunks := ChunkText(note.content)
	if len(chunks) == 0 {
		return nil
	}
	out := make([]searchCandidate, 0, min(3, len(chunks)))
	for _, chunk := range chunks {
		cNorm := normalizeSearchText(chunk.Content)
		matchedBody := false
		if query.norm != "" && strings.Contains(cNorm, query.norm) {
			matchedBody = true
		} else if len(query.tokens) >= 2 {
			for _, tok := range query.tokens {
				if strings.Contains(cNorm, tok) {
					matchedBody = true
					break
				}
			}
		}
		if !matchedBody {
			continue
		}
		signals := []string{"keyword"}
		if note.rank.tagHit && len(out) == 0 {
			signals = append(signals, "tag")
		}
		out = append(out, searchCandidate{
			name:       note.name,
			sourceHash: note.sourceHash,
			chunk:      chunk,
			signals:    signals,
		})
		if len(out) >= 3 {
			break
		}
	}
	if len(out) == 0 {
		signals := []string{}
		if note.rank.tagHit {
			signals = append(signals, "tag")
		} else if note.rank.bodyHit {
			signals = append(signals, "keyword")
		}
		out = append(out, searchCandidate{
			name:       note.name,
			sourceHash: note.sourceHash,
			chunk:      chunks[0],
			signals:    signals,
		})
	}
	return out
}

func directTierBaseScore(tier int) float64 {
	switch tier {
	case 1:
		return 100.0
	case 2:
		return 80.0
	case 3:
		return 60.0
	case 4:
		return 40.0
	default:
		return 0.0
	}
}

func clampUnit(v float64) float64 {
	if math.IsNaN(v) || v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}

func fuseQuerySearch(query directSearchQuery, direct []directRankedNote, semantic []searchCandidate) []searchCandidate {
	if len(direct) == 0 {
		// Invariant: with zero direct matches, hybrid preserves pure semantic order exactly.
		out := make([]searchCandidate, 0, len(semantic))
		for _, item := range semantic {
			copyItem := item
			copyItem.signals = []string{"semantic"}
			out = append(out, copyItem)
		}
		return out
	}

	type noteEntry struct {
		name       string
		sourceHash string
		score      float64
		directIdx  int
		semIdx     int
		chunks     []searchCandidate
	}

	byNote := make(map[string]*noteEntry, len(direct)+len(semantic))
	order := make([]*noteEntry, 0, len(direct)+len(semantic))

	addChunk := func(entry *noteEntry, cand searchCandidate) {
		for i := range entry.chunks {
			if entry.chunks[i].chunk.Ordinal == cand.chunk.Ordinal {
				for _, sig := range cand.signals {
					if !slices.Contains(entry.chunks[i].signals, sig) {
						entry.chunks[i].signals = append(entry.chunks[i].signals, sig)
					}
				}
				return
			}
		}
		entry.chunks = append(entry.chunks, cand)
	}

	for rank, note := range direct {
		score := directTierBaseScore(note.rank.tier) + 1.0/float64(10+rank)
		entry := &noteEntry{
			name:       note.name,
			sourceHash: note.sourceHash,
			score:      score,
			directIdx:  rank,
			semIdx:     1 << 30,
		}
		for _, chunk := range directMatchEvidenceChunks(note, query) {
			addChunk(entry, chunk)
		}
		byNote[note.name] = entry
		order = append(order, entry)
	}

	// Best semantic chunk per note (note-level aggregation so multi-chunk long notes cannot double-count).
	semRank := 0
	seenSem := make(map[string]bool, len(semantic))
	for _, cand := range semantic {
		candCopy := cand
		candCopy.signals = []string{"semantic"}
		entry, exists := byNote[cand.name]
		if !seenSem[cand.name] {
			seenSem[cand.name] = true
			sim := clampUnit(cand.score)
			if exists {
				if entry.sourceHash == cand.sourceHash {
					entry.semIdx = semRank
					// Bounded semantic similarity boost (<= 1.5): breaks ties by semantic relevance without crossing hard tiers or inverting equal-similarity direct order.
					entry.score += 1.5 * sim
				}
			} else {
				entry = &noteEntry{
					name:       cand.name,
					sourceHash: cand.sourceHash,
					score:      sim,
					directIdx:  1 << 30,
					semIdx:     semRank,
				}
				byNote[cand.name] = entry
				order = append(order, entry)
			}
			semRank++
		}
		if entry != nil && entry.sourceHash == cand.sourceHash {
			addChunk(entry, candCopy)
		}
	}

	slices.SortFunc(order, func(a, b *noteEntry) int {
		if a.score != b.score {
			if a.score > b.score {
				return -1
			}
			return 1
		}
		if c := cmp.Compare(a.directIdx, b.directIdx); c != 0 {
			return c
		}
		if c := cmp.Compare(a.semIdx, b.semIdx); c != 0 {
			return c
		}
		return strings.Compare(a.name, b.name)
	})

	result := make([]searchCandidate, 0, len(order)*2)
	for _, entry := range order {
		for _, ch := range entry.chunks {
			ch.score = entry.score
			result = append(result, ch)
		}
	}
	return result
}
