package moerise

import (
	"cmp"
	"context"
	"encoding/json"
	"math"
	"slices"
	"time"
)

type topicArgs struct {
	Query           string   `json:"query"`
	Mode            string   `json:"mode,omitempty"`
	Tags            []string `json:"tags,omitempty"`
	IncludeArchived bool     `json:"include_archived,omitempty"`
}

type timelineArgs struct {
	topicArgs
	From    string `json:"from,omitempty" jsonschema:"First creation date, inclusive (YYYY-MM-DD UTC)"`
	Until   string `json:"until,omitempty" jsonschema:"Last boundary, exclusive (YYYY-MM-DD UTC)"`
	Buckets int    `json:"buckets,omitempty" jsonschema:"Number of equal time buckets, default 6, range 1–12"`
}

type timelineBucket struct {
	From   string     `json:"from"`
	Until  string     `json:"until"`
	Sample *SearchHit `json:"sample"`
}

type noteTimeline struct {
	Buckets []timelineBucket `json:"buckets"`
}

type topicEvidence struct {
	name, hash string
	created    time.Time
	tags       []string
	score      float64
	semantic   searchCandidate
}

func (s *SearchService) topicEvidence(ctx context.Context, args topicArgs, from, until *time.Time) (SearchRequest, []topicEvidence, error) {
	state, _ := machineNoteState("", args.IncludeArchived)
	request, err := normalizeSearch(SearchRequest{Query: args.Query, Mode: args.Mode, Tags: args.Tags,
		State: state, createdFrom: from, createdUntil: until})
	if err != nil {
		return request, nil, err
	}
	if err := s.verify(ctx); err != nil {
		return request, nil, err
	}
	matched := map[string]topicEvidence{}
	var semantic []searchCandidate
	if request.Mode != "keyword" {
		matrix, query, status, err := s.semanticQuery(ctx, request.Query)
		if err != nil {
			return request, nil, err
		}
		if status.Used {
			norm := vectorNorm(query)
			best := map[string]searchCandidate{}
			for index, entry := range matrix.entries {
				if index%256 == 0 && ctx.Err() != nil {
					return request, nil, ctx.Err()
				}
				if !searchAccepts(request, entry.state, entry.tags) || !searchDateAccepts(request, entry.createTime) {
					continue
				}
				var dot float64
				for index, value := range entry.vector {
					dot += float64(value) * float64(query[index])
				}
				candidate := entry.candidate
				candidate.score = dot / (norm * entry.norm)
				if candidate.score > best[candidate.name].score {
					best[candidate.name] = candidate
				}
			}
			semantic = make([]searchCandidate, 0, len(best))
			for _, candidate := range best {
				semantic = append(semantic, candidate)
			}
			sortSearchCandidates(semantic)
		} else if request.Mode == "semantic" {
			return request, nil, failure(status.Reason, "Semantic search unavailable: "+status.Reason, 503, status.Reason != "EMBEDDING_DISABLED")
		}
	}
	var direct []directRankedNote
	if request.Mode != "semantic" {
		direct, err = s.Store.directMatchedNotes(ctx, request)
		if err != nil {
			return request, nil, err
		}
	}
	if len(direct) == 0 {
		for _, item := range semantic {
			matched[item.name] = topicEvidence{name: item.name, hash: item.sourceHash, score: clampUnit(item.score), semantic: item}
		}
	} else {
		for rank, item := range direct {
			matched[item.name] = topicEvidence{
				name:  item.name,
				hash:  item.sourceHash,
				score: directTierBaseScore(item.rank.tier) + 1.0/float64(10+rank),
			}
		}
		for _, item := range semantic {
			sim := clampUnit(item.score)
			if entry, ok := matched[item.name]; ok {
				if entry.hash == item.sourceHash {
					entry.score += 1.5 * sim
					entry.semantic = item
					matched[item.name] = entry
				}
			} else {
				matched[item.name] = topicEvidence{name: item.name, hash: item.sourceHash, score: sim, semantic: item}
			}
		}
	}
	notes, err := s.currentTopicNotes(ctx, request, matched)
	if err != nil {
		return request, nil, err
	}
	slices.SortFunc(notes, func(left, right topicEvidence) int {
		return cmp.Or(cmp.Compare(right.score, left.score), cmp.Compare(left.name, right.name))
	})
	return request, notes, nil
}

func (s *SearchService) currentTopicNotes(ctx context.Context, request SearchRequest, matched map[string]topicEvidence) ([]topicEvidence, error) {
	notes := make([]topicEvidence, 0, len(matched))
	accept := func(item topicEvidence, hash, state, created string, tags []string) error {
		if item.hash != hash || (state != "NORMAL" && state != "ARCHIVED") || !searchAccepts(request, state, tags) || !searchDateAccepts(request, created) {
			return nil
		}
		at, err := time.Parse(time.RFC3339Nano, created)
		if err != nil {
			return err
		}
		item.created, item.tags = at, tags
		notes = append(notes, item)
		return nil
	}
	if len(matched) == 0 {
		return notes, nil
	}
	if _, native := s.Source.(nativeSource); !native {
		for _, item := range matched {
			memo, err := s.liveSearchMemo(ctx, item.name)
			if err != nil {
				return nil, err
			}
			if memo != nil {
				if err := accept(item, memo.SourceHash, memo.State, memo.CreateTime, memo.Tags); err != nil {
					return nil, err
				}
			}
		}
		return notes, nil
	}
	rows, err := s.Store.state.QueryContext(ctx, `SELECT name,source_hash,state,create_time,tags_json FROM notes
		WHERE instance_id=? AND user_name=? AND state IN ('NORMAL','ARCHIVED')`, s.Store.Settings.Memos.InstanceID, s.Store.Settings.Memos.User)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var name, hash, state, created string
		var data []byte
		if err := rows.Scan(&name, &hash, &state, &created, &data); err != nil {
			return nil, err
		}
		item, ok := matched[name]
		if !ok || item.hash != hash {
			continue
		}
		var tags []string
		if err := json.Unmarshal(data, &tags); err != nil {
			return nil, err
		}
		if err := accept(item, hash, state, created, tags); err != nil {
			return nil, err
		}
	}
	return notes, rows.Err()
}

func (s *SearchService) topicSample(ctx context.Context, request SearchRequest, item topicEvidence) (*SearchHit, error) {
	var direct []directRankedNote
	var semantic []searchCandidate
	if item.semantic.name != "" {
		semantic = []searchCandidate{item.semantic}
	}
	query := prepareDirectSearchQuery(request.Query)
	if request.Mode != "semantic" {
		memo, err := s.Store.GetMemoLocal(ctx, item.name)
		if err != nil {
			return nil, err
		}
		if memo != nil && memo.SourceHash == item.hash {
			if rank := scoreDirectNote(query, memo.Content, memo.Tags); rank.matched {
				sec, nsec := parseSearchTimeOrder(memo.CreateTime)
				direct = []directRankedNote{{
					name:       memo.Name,
					sourceHash: memo.SourceHash,
					createTime: memo.CreateTime,
					content:    memo.Content,
					tags:       memo.Tags,
					rank:       rank,
					instant:    sec,
					nanos:      nsec,
				}}
			}
		}
	}
	candidates := slices.DeleteFunc(fuseQuerySearch(query, direct, semantic), func(candidate searchCandidate) bool { return candidate.sourceHash != item.hash })
	if len(candidates) == 0 {
		candidates = []searchCandidate{{name: item.name, sourceHash: item.hash}}
	}
	result, err := s.loadSearchHits(ctx, request, candidates, "", true)
	if err != nil || len(result) == 0 {
		return nil, err
	}
	result[0].Score = item.score
	return &result[0], nil
}

func (s *SearchService) noteTimeline(ctx context.Context, args timelineArgs) (noteTimeline, error) {
	result := noteTimeline{Buckets: []timelineBucket{}}
	bad := failure("INVALID_ARGUMENT", "Invalid timeline dates or bucket count", 422, false)
	if args.Buckets == 0 {
		args.Buckets = 6
	}
	if args.Buckets < 1 || args.Buckets > 12 {
		return result, bad
	}
	var from, until *time.Time
	for _, bound := range []struct {
		value  string
		target **time.Time
	}{{args.From, &from}, {args.Until, &until}} {
		if bound.value != "" {
			day, err := time.Parse(time.DateOnly, bound.value)
			if err != nil || day.Year() < 1 {
				return result, bad
			}
			*bound.target = &day
		}
	}
	if from != nil && until != nil && !from.Before(*until) {
		return result, bad
	}
	request, notes, err := s.topicEvidence(ctx, args.topicArgs, from, until)
	if err != nil {
		return result, err
	}
	if len(notes) == 0 && (from == nil || until == nil) {
		return result, s.verify(ctx)
	}
	var first, last int64
	for index, note := range notes {
		at := note.created.UnixMicro()
		if index == 0 {
			first, last = at, at+1
		} else {
			first, last = min(first, at), max(last, at+1)
		}
	}
	if from != nil {
		first = from.UnixMicro()
	}
	if until != nil {
		last = until.UnixMicro()
	}
	count := min(int64(args.Buckets), last-first)
	for index := int64(0); index < count; index++ {
		start, end := first+(last-first)*index/count, first+(last-first)*(index+1)/count
		lower, upper := time.UnixMicro(start).UTC(), time.UnixMicro(end).UTC()
		bucket := timelineBucket{From: lower.Format(time.RFC3339Nano), Until: upper.Format(time.RFC3339Nano)}
		for _, note := range notes {
			if at := note.created.UnixMicro(); at < start || at >= end {
				continue
			}
			bucket.Sample, err = s.topicSample(ctx, request, note)
			if err != nil {
				return result, err
			}
			if bucket.Sample != nil {
				break
			}
		}
		result.Buckets = append(result.Buckets, bucket)
	}
	return result, s.verify(ctx)
}

type topicBrief struct {
	MatchedNotes    int         `json:"matched_notes"`
	Representatives []SearchHit `json:"representatives"`
	CooccurringTags []TagCount  `json:"cooccurring_tags"`
	FirstCreatedAt  string      `json:"first_create_time,omitempty"`
	LastCreatedAt   string      `json:"last_create_time,omitempty"`
}

func (s *SearchService) topicBrief(ctx context.Context, args topicArgs) (topicBrief, error) {
	result := topicBrief{Representatives: []SearchHit{}, CooccurringTags: []TagCount{}}
	request, notes, err := s.topicEvidence(ctx, args, nil, nil)
	if err != nil {
		return result, err
	}
	result.MatchedNotes = len(notes)
	counts := map[string]int{}
	var first, last time.Time
	for index, note := range notes {
		at := note.created
		if index == 0 || at.Before(first) {
			first = at
		}
		if index == 0 || at.After(last) {
			last = at
		}
		for _, tag := range uniqueStrings(note.tags) {
			counts[tag]++
		}
		if len(result.Representatives) < 5 {
			sample, err := s.topicSample(ctx, request, note)
			if err != nil {
				return result, err
			}
			if sample != nil {
				result.Representatives = append(result.Representatives, *sample)
			}
		}
	}
	if len(notes) > 0 {
		result.FirstCreatedAt, result.LastCreatedAt = first.Format(time.RFC3339Nano), last.Format(time.RFC3339Nano)
	}
	for tag, count := range counts {
		result.CooccurringTags = append(result.CooccurringTags, TagCount{Tag: tag, Count: count})
	}
	slices.SortFunc(result.CooccurringTags, func(left, right TagCount) int {
		return cmp.Or(cmp.Compare(right.Count, left.Count), cmp.Compare(left.Tag, right.Tag))
	})
	result.CooccurringTags = result.CooccurringTags[:min(10, len(result.CooccurringTags))]
	return result, s.verify(ctx)
}

func uniqueStrings(values []string) []string {
	result := slices.Clone(values)
	slices.Sort(result)
	return slices.Compact(result)
}

type clueArgs struct {
	Name            string `json:"name"`
	IncludeArchived bool   `json:"include_archived,omitempty"`
}

type clueTag struct {
	Tag string  `json:"tag"`
	IDF float64 `json:"idf"`
}

type clueNote struct {
	Note    Note     `json:"note"`
	Hop     int      `json:"hop"`
	ViaTags []string `json:"via_tags"`
}

type relatedClues struct {
	Tags  []clueTag  `json:"tags"`
	Notes []clueNote `json:"notes"`
}

func (s *SearchService) relatedClues(ctx context.Context, args clueArgs) (relatedClues, error) {
	result := relatedClues{Tags: []clueTag{}, Notes: []clueNote{}}
	seed, err := NewNoteService(s.Store.Settings, s.Store, s.Source).Get(ctx, args.Name)
	if err != nil {
		return result, err
	}
	state, _ := machineNoteState("", args.IncludeArchived)
	where, params := searchFilter(s.Store.Settings, SearchRequest{State: state})
	rows, err := s.Store.indexReader().QueryContext(ctx, `SELECT m.name,t.tag FROM memos m LEFT JOIN memo_tags t
		ON t.instance_id=m.instance_id AND t.user_name=m.user_name AND t.memo_name=m.name
		WHERE `+where+` ORDER BY m.name,t.tag`, params...)
	if err != nil {
		return result, err
	}
	defer rows.Close()
	byName, byTag := map[string][]string{}, map[string][]string{}
	for rows.Next() {
		var name string
		var tag *string
		if err := rows.Scan(&name, &tag); err != nil {
			return result, err
		}
		if _, exists := byName[name]; !exists {
			byName[name] = nil
		}
		if tag != nil {
			byName[name] = append(byName[name], *tag)
			byTag[*tag] = append(byTag[*tag], name)
		}
	}
	if err := rows.Err(); err != nil {
		return result, err
	}
	weights := map[string]float64{}
	for tag, names := range byTag {
		if len(names)*2 <= len(byName) {
			weights[tag] = math.Log(float64(len(byName)) / float64(len(names)))
		}
	}
	visited := map[string]bool{seed.Name: true}
	frontier := uniqueStrings(seed.Tags)
	used := map[string]bool{}
	for hop := 1; hop <= 2; hop++ {
		via := map[string][]string{}
		for _, tag := range uniqueStrings(frontier) {
			weight, ok := weights[tag]
			if !ok || used[tag] {
				continue
			}
			used[tag] = true
			result.Tags = append(result.Tags, clueTag{tag, weight})
			for _, name := range byTag[tag] {
				if !visited[name] {
					via[name] = append(via[name], tag)
				}
			}
		}
		type rankedClue struct {
			name  string
			score float64
		}
		candidates := make([]rankedClue, 0, len(via))
		for name, tags := range via {
			var score float64
			for _, tag := range tags {
				score += weights[tag]
			}
			candidates = append(candidates, rankedClue{name, score})
		}
		slices.SortFunc(candidates, func(left, right rankedClue) int {
			return cmp.Or(cmp.Compare(right.score, left.score), cmp.Compare(left.name, right.name))
		})
		frontier = nil
		accepted := 0
		for _, candidate := range candidates {
			if accepted == 10 {
				break
			}
			memo, err := s.liveSearchMemo(ctx, candidate.name)
			if err != nil {
				return result, err
			}
			if memo == nil || !searchAccepts(SearchRequest{State: state}, memo.State, memo.Tags) {
				continue
			}
			tags := slices.DeleteFunc(via[candidate.name], func(tag string) bool { return !slices.Contains(memo.Tags, tag) })
			if len(tags) == 0 {
				continue
			}
			visited[memo.Name] = true
			accepted++
			result.Notes = append(result.Notes, clueNote{memo.Note(s.Store.Settings), hop, tags})
			frontier = append(frontier, memo.Tags...)
		}
	}
	slices.SortFunc(result.Tags, func(left, right clueTag) int {
		return cmp.Or(cmp.Compare(right.IDF, left.IDF), cmp.Compare(left.Tag, right.Tag))
	})
	return result, s.verify(ctx)
}
