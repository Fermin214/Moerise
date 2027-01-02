package moerise

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

type sharedSearchRankingFixture struct {
	Cases []struct {
		Name  string `json:"name"`
		Query string `json:"query"`
		Notes []struct {
			Name       string   `json:"name"`
			Content    string   `json:"content"`
			Tags       []string `json:"tags"`
			CreateTime string   `json:"create_time"`
		} `json:"notes"`
		Expected []string `json:"expected"`
	} `json:"cases"`
}

func TestSharedDirectSearchRankingFixture(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "mobile", "core", "markdown", "src", "test", "resources", "search-ranking.json"))
	if err != nil {
		t.Fatal(err)
	}
	var fixture sharedSearchRankingFixture
	if err := json.Unmarshal(raw, &fixture); err != nil {
		t.Fatal(err)
	}
	if len(fixture.Cases) == 0 {
		t.Fatal("empty search-ranking fixture")
	}
	for _, tc := range fixture.Cases {
		t.Run(tc.Name, func(t *testing.T) {
			query := prepareDirectSearchQuery(tc.Query)
			var ranked []directRankedNote
			for _, note := range tc.Notes {
				r := scoreDirectNote(query, note.Content, note.Tags)
				if !r.matched {
					continue
				}
				sec, nsec := parseSearchTimeOrder(note.CreateTime)
				ranked = append(ranked, directRankedNote{
					name:       note.Name,
					createTime: note.CreateTime,
					content:    note.Content,
					tags:       note.Tags,
					rank:       r,
					instant:    sec,
					nanos:      nsec,
				})
			}
			slices.SortFunc(ranked, compareDirectRankedNotes)
			got := make([]string, len(ranked))
			for i, item := range ranked {
				got[i] = item.name
			}
			if !slices.Equal(got, tc.Expected) {
				t.Fatalf("query=%q got=%v want=%v", tc.Query, got, tc.Expected)
			}
		})
	}
}

type scriptedEmbedding struct {
	dims    int
	vectors map[string][]float32
}

func (*scriptedEmbedding) Close() {}
func (p *scriptedEmbedding) Embed(_ context.Context, texts []string, _ EmbeddingPurpose) (EmbeddingResult, error) {
	out := make([][]float32, len(texts))
	for i, text := range texts {
		if vec, ok := p.vectors[text]; ok {
			out[i] = vec
			continue
		}
		v := make([]float32, p.dims)
		v[p.dims-1] = 1
		out[i] = v
	}
	return EmbeddingResult{Vectors: out}, nil
}

func TestHybridSearchFixesNaturalLanguageNoiseAndExactTitleRecallBeyond100(t *testing.T) {
	store, index, memos, _ := indexFixture(t)
	dims := store.Settings.Embedding.Dimensions
	vec := func(a, b, c float32) []float32 {
		v := make([]float32, dims)
		v[0], v[1], v[2] = a, b, c
		return v
	}
	// Seed >110 noise notes mentioning "提问" repeatedly, plus an older exact-title note "提问".
	for i := range 115 {
		id := fmt.Sprintf("noise-%03d", i)
		raw := rawMemo(id, "日常复盘\n今天反复练习提问提问提问提问技巧。")
		raw["createTime"] = time.Date(2027, 1, 2, 10, 0, i, 0, time.UTC).Format(time.RFC3339)
		memos["memos/"+id] = raw
		refreshIndexMemo(t, store, raw)
	}
	add := func(id, content string, tags []string, created time.Time) {
		raw := rawMemo(id, content)
		raw["tags"] = tags
		raw["createTime"] = created.Format(time.RFC3339)
		memos["memos/"+id] = raw
		refreshIndexMemo(t, store, raw)
	}
	socraticBody := "苏格拉底式提问\n用反问引导思考。"
	exactPromptBody := "提问\n不要默认我提出的问题定义就是正确的。"
	busBody := "感觉我还是不会去硬挤公交车或者地铁啊。"
	worldBody := "对世界来说，我的存在根本无关紧要，是不是想太多了。"
	openWorldBody := "感觉我玩游戏的想象力在丧失，玩 GTA6 的时候我好像陷入了某种思维怪圈。"
	parkingBody := "GTA6 里停车间距很窄时，Jason 会侧身挤出去。"

	add("socratic", socraticBody, []string{"Prompt"}, time.Date(2027, 1, 2, 12, 0, 0, 0, time.UTC))
	add("exact-prompt", exactPromptBody, []string{"Prompt"}, time.Date(2026, 1, 1, 8, 0, 0, 0, time.UTC))
	add("bus", busBody, []string{"生活"}, time.Date(2027, 1, 2, 11, 0, 0, 0, time.UTC))
	add("world", worldBody, []string{"想法"}, time.Date(2027, 1, 2, 11, 5, 0, 0, time.UTC))
	add("open-world", openWorldBody, []string{"游戏", "GTA6"}, time.Date(2026, 12, 30, 8, 0, 0, 0, time.UTC))
	add("parking", parkingBody, []string{"游戏", "GTA6"}, time.Date(2026, 12, 29, 8, 0, 0, 0, time.UTC))

	provider := &scriptedEmbedding{
		dims: dims,
		vectors: map[string][]float32{
			"我是不是越来越不会玩开放世界了": vec(1.0, 0.0, 0.0),
			openWorldBody:   vec(0.95, 0.1, 0.0),
			busBody:         vec(0.40, 0.9, 0.0),
			worldBody:       vec(0.35, 0.9, 0.0),
			"GTA6 停车太窄怎么下车": vec(0.0, 1.0, 0.0),
			parkingBody:     vec(0.0, 0.98, 0.1),
			"提问":            vec(0.0, 0.0, 1.0),
			socraticBody:    vec(0.0, 0.10, 0.995),
			exactPromptBody: vec(0.0, 0.80, 0.60),
		},
	}
	index.Provider = provider
	finishIndex(t, index)
	service := NewSearchService(store, index.Source, provider)

	// 1. Pure semantic ranks socratic (#1) ahead of exact-prompt because socratic has much higher cosine;
	// keyword AND hybrid both restore exact title "提问" strictly at #1.
	semPrompt, err := service.Search(t.Context(), SearchRequest{Query: "提问", Mode: "semantic", Limit: 5})
	if err != nil || len(semPrompt.Results) < 2 || semPrompt.Results[0].Note.Name != "memos/socratic" {
		t.Fatalf("semantic '提问' should put higher-cosine socratic first: %+v %v", semPrompt.Results, err)
	}
	for _, mode := range []string{"keyword", "hybrid"} {
		res, err := service.Search(t.Context(), SearchRequest{Query: "提问", Mode: mode, Limit: 5})
		if err != nil || len(res.Results) < 2 || res.Results[0].Note.Name != "memos/exact-prompt" || res.Results[1].Note.Name != "memos/socratic" {
			t.Fatalf("%s '提问' ranking wrong: %+v %v", mode, res.Results, err)
		}
	}

	// 2. Natural-language Chinese query produces 0 keyword noise, and hybrid matches semantic #1 ("open-world").
	kw, err := service.Search(t.Context(), SearchRequest{Query: "我是不是越来越不会玩开放世界了", Mode: "keyword"})
	if err != nil || len(kw.Results) != 0 {
		t.Fatalf("keyword natural-language query leaked noise: %+v %v", kw.Results, err)
	}
	sem, err := service.Search(t.Context(), SearchRequest{Query: "我是不是越来越不会玩开放世界了", Mode: "semantic"})
	hyb, err2 := service.Search(t.Context(), SearchRequest{Query: "我是不是越来越不会玩开放世界了", Mode: "hybrid"})
	if err != nil || err2 != nil || len(sem.Results) == 0 || len(hyb.Results) == 0 ||
		sem.Results[0].Note.Name != "memos/open-world" || hyb.Results[0].Note.Name != "memos/open-world" {
		t.Fatalf("hybrid did not preserve semantic #1: sem=%+v hyb=%+v err=%v/%v", sem.Results, hyb.Results, err, err2)
	}

	// 3. Mixed natural-language query "GTA6 停车太窄怎么下车" ranks parking #1 in hybrid.
	park, err := service.Search(t.Context(), SearchRequest{Query: "GTA6 停车太窄怎么下车", Mode: "hybrid"})
	if err != nil || len(park.Results) == 0 || park.Results[0].Note.Name != "memos/parking" {
		t.Fatalf("hybrid parking query wrong: %+v %v", park.Results, err)
	}

	// 4. Direct match beyond #100 with highest semantic cosine still retains its direct tier in hybrid fusion (H8).
	deepTarget := "第 105 条正文含 提问 但时间最早"
	add("deep-105", deepTarget, nil, time.Date(2025, 1, 1, 0, 0, 0, 0, time.UTC))
	provider.vectors[deepTarget] = vec(0.0, 0.01, 0.9999)
	finishIndex(t, index)
	hybDeep, err := service.Search(t.Context(), SearchRequest{Query: "提问", Mode: "hybrid", Limit: 5})
	if err != nil {
		t.Fatalf("hybrid deep search failed: %v", err)
	}
	foundDeep := false
	for _, hit := range hybDeep.Results {
		if hit.Note.Name == "memos/deep-105" {
			foundDeep = true
		}
	}
	if !foundDeep {
		t.Fatalf("expected #105 direct match with highest cosine to promote into top 5 of hybrid: %+v", hybDeep.Results)
	}
}
