package moerise

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/binary"
	"encoding/json"
	"math"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

func (r *SearchRequest) UnmarshalJSON(data []byte) error {
	type wire SearchRequest
	body := wire{Limit: 10}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&body); err != nil {
		return err
	}
	if body.Limit < 1 || body.Limit > 20 {
		return failure("INVALID_ARGUMENT", "Search limit must be between 1 and 20", 422, false)
	}
	*r = SearchRequest(body)
	return nil
}

type searchVector struct {
	candidate  searchCandidate
	state      string
	tags       []string
	createTime string
	vector     []float32
	norm       float64
}

type searchMatrix struct {
	id       string
	revision int64
	entries  []searchVector
}

type SearchService struct {
	Store    *Store
	Source   Source
	Provider EmbeddingProvider
	mu       sync.Mutex
	matrix   *searchMatrix
}

func NewSearchService(store *Store, source Source, provider EmbeddingProvider) *SearchService {
	return &SearchService{Store: store, Source: source, Provider: provider}
}

func normalizeSearch(request SearchRequest) (SearchRequest, error) {
	bad := failure("INVALID_ARGUMENT", "Invalid search parameters", 422, false)
	request.Query = strings.TrimSpace(request.Query)
	if request.Query == "" || !utf8.ValidString(request.Query) || len(request.Query) > 1024 ||
		utf8.RuneCountInString(request.Query) > 256 {
		return request, bad
	}
	if request.Mode == "" {
		request.Mode = "hybrid"
	}
	if !slices.Contains([]string{"keyword", "semantic", "hybrid"}, request.Mode) {
		return request, bad
	}
	return normalizeSearchOptions(request)
}

func normalizeSearchOptions(request SearchRequest) (SearchRequest, error) {
	bad := failure("INVALID_ARGUMENT", "Invalid search parameters", 422, false)
	if len(request.Tags) > 20 {
		return request, bad
	}
	if request.Limit == 0 {
		request.Limit = 10
	}
	if request.State == "" {
		request.State = "NORMAL"
	}
	if request.Limit < 1 || request.Limit > 20 ||
		!slices.Contains([]string{"NORMAL", "ARCHIVED", "ALL"}, request.State) {
		return request, bad
	}
	request.Tags = slices.Clone(request.Tags)
	for _, tag := range request.Tags {
		if !utf8.ValidString(tag) || utf8.RuneCountInString(tag) > 100 || !tagPattern.MatchString(tag) {
			return request, bad
		}
	}
	slices.Sort(request.Tags)
	request.Tags = slices.Compact(request.Tags)
	return request, nil
}

func vectorNorm(vector []float32) float64 {
	norm := float64(0)
	for _, value := range vector {
		if math.IsNaN(float64(value)) || math.IsInf(float64(value), 0) {
			return 0
		}
		norm += float64(value) * float64(value)
	}
	return math.Sqrt(norm)
}

// Cache one published matrix. Configuration and projection checks also run on cache hits.
func (s *SearchService) vectors(ctx context.Context) (*searchMatrix, error) {
	for !s.mu.TryLock() {
		if err := runtimePause(ctx, 10*time.Millisecond); err != nil {
			return nil, err
		}
	}
	defer s.mu.Unlock()
	tx, err := s.Store.indexReader().BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var id string
	var published, projected int64
	err = tx.QueryRowContext(ctx, `SELECT g.id, g.projection_revision, p.revision
		FROM vector_generations g JOIN projection_meta p USING (instance_id)
		WHERE g.instance_id = ? AND g.user_name = ? AND g.status = 'active'
		AND g.space_hash = ?`,
		s.Store.Settings.Memos.InstanceID, s.Store.Settings.Memos.User,
		embeddingSpace(s.Store.Settings.Embedding)).Scan(&id, &published, &projected)
	if err != nil {
		s.matrix = nil
		return nil, err
	}
	if s.matrix == nil || s.matrix.id != id || s.matrix.revision != published {
		s.matrix, err = s.loadVectors(ctx, tx, id, published)
		if err != nil {
			return nil, err
		}
	}
	if published != projected {
		entries, err := currentSearchVectors(ctx, tx, s.matrix)
		if err != nil {
			return nil, err
		}
		return &searchMatrix{id: id, revision: published, entries: entries}, nil
	}
	return s.matrix, nil
}

func (s *SearchService) loadVectors(ctx context.Context, tx *sql.Tx, id string, revision int64) (*searchMatrix, error) {
	matrix := &searchMatrix{id: id, revision: revision}
	rows, err := tx.QueryContext(ctx, `SELECT c.name, n.source_hash, c.ordinal,
		c.byte_start, c.byte_end, c.line_start, c.line_end, c.content, c.vector, m.payload_json
		FROM vector_chunks c JOIN vector_notes n USING (generation_id, name)
		JOIN vector_generations g ON g.id = c.generation_id
		LEFT JOIN memos m ON m.instance_id = g.instance_id AND m.user_name = g.user_name AND m.name = c.name
			AND m.source_hash = n.source_hash
		WHERE c.generation_id = ? ORDER BY c.name, c.ordinal`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var entry searchVector
		var data, payload []byte
		item := &entry.candidate
		if err := rows.Scan(&item.name, &item.sourceHash, &item.chunk.Ordinal, &item.chunk.ByteStart,
			&item.chunk.ByteEnd, &item.chunk.LineStart, &item.chunk.LineEnd, &item.chunk.Content, &data, &payload); err != nil {
			return nil, err
		}
		if payload != nil {
			memo, err := decodeMemo(payload)
			if err != nil {
				return nil, err
			}
			if memo.Creator != s.Store.Settings.Memos.User {
				continue
			}
			entry.state, entry.tags, entry.createTime = memo.State, memo.Tags, memo.CreateTime
		}
		if len(data) != 4*s.Store.Settings.Embedding.Dimensions {
			return nil, failure("EMBEDDING_PROTOCOL", "Invalid stored search vector", 503, false)
		}
		entry.vector = make([]float32, len(data)/4)
		for i := range entry.vector {
			entry.vector[i] = math.Float32frombits(binary.LittleEndian.Uint32(data[i*4:]))
		}
		entry.norm = vectorNorm(entry.vector)
		if entry.norm == 0 {
			return nil, failure("EMBEDDING_PROTOCOL", "Invalid stored search vector", 503, false)
		}
		matrix.entries = append(matrix.entries, entry)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return matrix, nil
}

func currentSearchVectors(ctx context.Context, tx *sql.Tx, matrix *searchMatrix) ([]searchVector, error) {
	rows, err := tx.QueryContext(ctx, `SELECT n.name, m.state, m.create_time, json_extract(m.payload_json,'$.tags')
		FROM vector_notes n JOIN vector_generations g ON g.id = n.generation_id
		JOIN memos m ON m.instance_id = g.instance_id AND m.user_name = g.user_name AND m.name = n.name
			AND m.source_hash = n.source_hash
		WHERE n.generation_id = ?`, matrix.id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type metadata struct {
		state, created string
		tags           []string
	}
	current := map[string]metadata{}
	for rows.Next() {
		var name string
		var tags []byte
		var item metadata
		if err := rows.Scan(&name, &item.state, &item.created, &tags); err != nil {
			return nil, err
		}
		if tags != nil {
			if err := json.Unmarshal(tags, &item.tags); err != nil {
				return nil, err
			}
		}
		current[name] = item
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	entries := make([]searchVector, 0, len(matrix.entries))
	for _, entry := range matrix.entries {
		if item, ok := current[entry.candidate.name]; ok {
			entry.state, entry.tags, entry.createTime = item.state, item.tags, item.created
			entries = append(entries, entry)
		}
	}
	return entries, nil
}

func searchAccepts(request SearchRequest, state string, tags []string) bool {
	if request.State != "ALL" && request.State != state {
		return false
	}
	for _, tag := range request.Tags {
		if !slices.Contains(tags, tag) {
			return false
		}
	}
	return true
}

func searchDateAccepts(request SearchRequest, createTime string) bool {
	if request.createdFrom == nil && request.createdUntil == nil {
		return true
	}
	created, err := time.Parse(time.RFC3339Nano, createTime)
	return err == nil && (request.createdFrom == nil || !created.Before(*request.createdFrom)) &&
		(request.createdUntil == nil || created.Before(*request.createdUntil))
}

func (s *SearchService) semanticCandidates(ctx context.Context, request SearchRequest) ([]searchCandidate, SearchSemantic, error) {
	matrix, query, status, err := s.semanticQuery(ctx, request.Query)
	if err != nil || !status.Used {
		return nil, status, err
	}
	// 每个分片至少约一百万维乘加，小集合沿用串行扫描。
	workers := min(4, processCPUs(), len(matrix.entries)*len(query)/(1024*1024))
	candidates, err := rankSemanticVectors(ctx, request, matrix.entries, query, workers)
	return candidates, status, err
}

func (s *SearchService) semanticQuery(ctx context.Context, query string) (*searchMatrix, []float32, SearchSemantic, error) {
	unused := func(reason string) (*searchMatrix, []float32, SearchSemantic, error) {
		return nil, nil, SearchSemantic{Reason: reason}, nil
	}
	if !s.Store.Settings.Embedding.Enabled {
		return unused("EMBEDDING_DISABLED")
	}
	matrix, err := s.vectors(ctx)
	if err == sql.ErrNoRows {
		return unused("INDEX_NOT_READY")
	}
	if err != nil {
		if ctx.Err() != nil {
			return nil, nil, SearchSemantic{}, ctx.Err()
		}
		return nil, nil, SearchSemantic{}, err
	}
	if s.Provider == nil {
		return unused("EMBEDDING_UNAVAILABLE")
	}
	generation := s.Store.embedding
	result, err := s.Store.embed(ctx, s.Provider, []string{query}, EmbeddingQuery)
	if ctx.Err() != nil {
		return nil, nil, SearchSemantic{}, ctx.Err()
	}
	if !s.Store.Settings.Embedding.Enabled {
		return unused("EMBEDDING_DISABLED")
	}
	if generation != s.Store.embedding {
		return unused("INDEX_NOT_READY")
	}
	if err != nil {
		return unused(errorCode(err))
	}
	if len(result.Vectors) != 1 || len(result.Vectors[0]) != s.Store.Settings.Embedding.Dimensions ||
		vectorNorm(result.Vectors[0]) == 0 {
		return unused("EMBEDDING_PROTOCOL")
	}
	// The projection may change while the query model is running.
	matrix, err = s.vectors(ctx)
	if err == sql.ErrNoRows {
		return unused("INDEX_NOT_READY")
	}
	if err != nil {
		return nil, nil, SearchSemantic{}, err
	}
	return matrix, result.Vectors[0], SearchSemantic{Used: true}, nil
}

func rankSemanticVectors(ctx context.Context, request SearchRequest, entries []searchVector, query []float32, workers int) ([]searchCandidate, error) {
	norm := vectorNorm(query)
	scan := func(entries []searchVector) []searchCandidate {
		candidates := make([]searchCandidate, 0, searchCandidates+1)
		var batch [4]*searchVector
		count := 0
		keep := func(entry *searchVector, dot float64) {
			if similarity := dot / (norm * entry.norm); similarity > 0 {
				item := entry.candidate
				item.score = similarity
				candidates = keepSearchCandidate(candidates, item)
			}
		}
		for i := range entries {
			if i%256 == 0 && ctx.Err() != nil {
				return nil
			}
			entry := &entries[i]
			if !searchAccepts(request, entry.state, entry.tags) || !searchDateAccepts(request, entry.createTime) {
				continue
			}
			batch[count] = entry
			count++
			if count == len(batch) {
				dots := semanticBatchDots(batch, query)
				for j, dot := range dots {
					keep(batch[j], dot)
				}
				count = 0
			}
		}
		for _, entry := range batch[:count] {
			dot := float64(0)
			for j, value := range entry.vector {
				dot += float64(value) * float64(query[j])
			}
			keep(entry, dot)
		}
		return candidates
	}
	workers = max(1, min(workers, len(entries)))
	if workers == 1 {
		candidates := scan(entries)
		return candidates, ctx.Err()
	}
	parts := make([][]searchCandidate, workers)
	var group sync.WaitGroup
	for worker := range workers {
		group.Go(func() {
			parts[worker] = scan(entries[len(entries)*worker/workers : len(entries)*(worker+1)/workers])
		})
	}
	group.Wait()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	candidates := make([]searchCandidate, 0, searchCandidates+1)
	for _, part := range parts {
		for _, item := range part {
			candidates = keepSearchCandidate(candidates, item)
		}
	}
	return candidates, nil
}

// 交错四个独立点积，每个向量仍按原维度顺序累加。
func semanticBatchDots(entries [4]*searchVector, query []float32) [4]float64 {
	a, b, c, d := entries[0].vector, entries[1].vector, entries[2].vector, entries[3].vector
	a, b, c, d = a[:len(query)], b[:len(query)], c[:len(query)], d[:len(query)]
	var da, db, dc, dd float64
	for i, value := range query {
		q := float64(value)
		da += float64(a[i]) * q
		db += float64(b[i]) * q
		dc += float64(c[i]) * q
		dd += float64(d[i]) * q
	}
	return [4]float64{da, db, dc, dd}
}

func compareSearchCandidates(a, b searchCandidate) int {
	if a.score != b.score {
		if a.score > b.score {
			return -1
		}
		return 1
	}
	if order := strings.Compare(a.name, b.name); order != 0 {
		return order
	}
	return a.chunk.Ordinal - b.chunk.Ordinal
}

func sortSearchCandidates(items []searchCandidate) {
	slices.SortFunc(items, compareSearchCandidates)
}

// 只维护语义检索的前 100 个片段；漫步仍使用全部合格候选。
func keepSearchCandidate(items []searchCandidate, item searchCandidate) []searchCandidate {
	if len(items) == searchCandidates && compareSearchCandidates(item, items[len(items)-1]) >= 0 {
		return items
	}
	position, _ := slices.BinarySearchFunc(items, item, compareSearchCandidates)
	items = append(items, searchCandidate{})
	copy(items[position+1:], items[position:])
	items[position] = item
	return items[:min(len(items), searchCandidates)]
}

func fuseSearch(lists ...[]searchCandidate) []searchCandidate {
	type key struct {
		name    string
		ordinal int
	}
	merged := map[key]*searchCandidate{}
	for channel, list := range lists {
		for rank, item := range list {
			id := key{item.name, item.chunk.Ordinal}
			if merged[id] == nil {
				copy := item
				copy.score, copy.signals = 0, []string{}
				merged[id] = &copy
			}
			merged[id].score += 1 / float64(60+rank+1)
			merged[id].signals = append(merged[id].signals, []string{"keyword", "tag", "semantic"}[channel])
		}
	}
	result := make([]searchCandidate, 0, len(merged))
	for _, item := range merged {
		result = append(result, *item)
	}
	sortSearchCandidates(result)
	return result
}

func (s *SearchService) verify(ctx context.Context) error {
	return NewNoteService(s.Store.Settings, s.Store, s.Source).Verify(ctx)
}

func (s *SearchService) Search(ctx context.Context, request SearchRequest) (SearchResponse, error) {
	request, err := normalizeSearch(request)
	response := SearchResponse{Query: request.Query, Mode: request.Mode, Results: []SearchHit{}}
	if err != nil {
		return response, err
	}
	if err := s.verify(ctx); err != nil {
		return response, err
	}
	candidates, mode, semantic, err := s.rankedCandidates(ctx, request)
	if err != nil {
		return SearchResponse{}, err
	}
	response.Mode, response.Semantic = mode, semantic
	response.Results, err = s.loadSearchHits(ctx, request, candidates, "", false)
	if err != nil {
		return SearchResponse{}, err
	}
	if err := s.verify(ctx); err != nil {
		return SearchResponse{}, err
	}
	return response, nil
}

func (s *SearchService) rankedCandidates(ctx context.Context, request SearchRequest) ([]searchCandidate, string, SearchSemantic, error) {
	return s.rankedCandidatesLimit(ctx, request, 100)
}

func (s *SearchService) rankedCandidatesLimit(ctx context.Context, request SearchRequest, limit int) ([]searchCandidate, string, SearchSemantic, error) {
	mode := request.Mode
	semanticState := SearchSemantic{Reason: "KEYWORD_MODE"}
	var direct []directRankedNote
	var semantic []searchCandidate
	var err error
	query := prepareDirectSearchQuery(request.Query)
	if request.Mode != "semantic" {
		direct, err = s.Store.directMatchedNotes(ctx, request)
		if err != nil {
			return nil, mode, semanticState, err
		}
		if request.Mode == "keyword" && limit > 0 && len(direct) > limit {
			direct = direct[:limit]
		}
	}
	if request.Mode != "keyword" {
		semantic, semanticState, err = s.semanticCandidates(ctx, request)
		if err != nil {
			return nil, mode, semanticState, err
		}
		if !semanticState.Used {
			if request.Mode == "semantic" {
				reason := semanticState.Reason
				return nil, mode, semanticState, failure(reason, "Semantic search unavailable: "+reason, 503, reason != "EMBEDDING_DISABLED")
			}
			mode = "keyword"
			if limit > 0 && len(direct) > limit {
				direct = direct[:limit]
			}
		}
	}
	fused := fuseQuerySearch(query, direct, semantic)
	if limit > 0 {
		capLimit := limit
		if mode == "hybrid" {
			capLimit = 3 * limit
		}
		if len(fused) > capLimit {
			fused = fused[:capLimit]
		}
	}
	return fused, mode, semanticState, nil
}

func (s *SearchService) liveSearchMemo(ctx context.Context, name string) (*Memo, error) {
	return NewNoteService(s.Store.Settings, s.Store, s.Source).fresh(ctx, name)
}

func (s *SearchService) loadSearchHits(ctx context.Context, request SearchRequest, candidates []searchCandidate,
	exclude string, deduplicate bool) ([]SearchHit, error) {
	results := []SearchHit{}
	checked, positions := map[string]bool{}, map[string]int{}
	for _, item := range candidates {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if item.name == exclude {
			continue
		}
		if !checked[item.name] {
			checked[item.name] = true
			if len(results) >= request.Limit {
				continue
			}
			fresh, err := s.liveSearchMemo(ctx, item.name)
			if err != nil {
				return nil, err
			}
			if fresh == nil || fresh.SourceHash != item.sourceHash ||
				!searchAccepts(request, fresh.State, fresh.Tags) || !searchDateAccepts(request, fresh.CreateTime) {
				continue
			}
			positions[item.name] = len(results)
			results = append(results, SearchHit{Note: fresh.Note(s.Store.Settings),
				Score: item.score, Matches: []SearchMatch{}})
		}
		position, ok := positions[item.name]
		if !ok {
			continue
		}
		hit := &results[position]
		if hit.Note.SourceHash != item.sourceHash {
			continue
		}
		chunk := item.chunk
		if chunk.ByteStart < 0 || chunk.ByteEnd > len(hit.Note.Content) || chunk.ByteEnd <= chunk.ByteStart ||
			hit.Note.Content[chunk.ByteStart:chunk.ByteEnd] != chunk.Content {
			continue
		}
		duplicate := false
		if deduplicate {
			for i := range hit.Matches {
				match := &hit.Matches[i]
				if match.Content == chunk.Content {
					for _, signal := range item.signals {
						if !slices.Contains(match.Signals, signal) {
							match.Signals = append(match.Signals, signal)
						}
					}
					duplicate = true
					break
				}
			}
		}
		if duplicate || len(hit.Matches) >= 3 {
			continue
		}
		hit.Matches = append(hit.Matches, SearchMatch{chunk.Ordinal, chunk.ByteStart, chunk.ByteEnd,
			chunk.LineStart, chunk.LineEnd, chunk.Content, item.signals})
	}
	return results, nil
}
