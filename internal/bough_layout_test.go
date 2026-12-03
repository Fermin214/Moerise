package moerise

import (
	"cmp"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

func boughTestDate(year int, month time.Month, day int) time.Time {
	return time.Date(year, month, day, 12, 0, 0, 0, time.UTC)
}

func boughTestNote(index int, created time.Time, tags ...string) boughDocument {
	if tags == nil {
		tags = []string{}
	}
	return boughDocument{name: fmt.Sprintf("memos/bough-%04d", index), sourceHash: "source",
		created: created, updated: created, createTime: created.Format(time.RFC3339), tags: tags}
}

func TestBoughEveryYearAndAppendStability(t *testing.T) {
	now := boughTestDate(2026, 12, 2)
	key := boughCacheKey{instance: "demo", user: "users/author"}
	empty := buildBough(nil, key, now)
	if empty.Status != "empty" || empty.Algorithm != boughAlgorithm || empty.Points == nil {
		t.Fatalf("empty snapshot: %+v", empty)
	}
	notes := []boughDocument{boughTestNote(0, boughTestDate(2017, 12, 15))}
	single := buildBough(slices.Clone(notes), key, now)
	if single.Status != "ready" || len(single.Points) != 1 {
		t.Fatalf("single snapshot: %+v", single.Points)
	}
	for year := 2018; year <= 2026; year++ {
		notes = append(notes, boughTestNote(year, boughTestDate(year, 12, 1)))
	}
	before := buildBough(slices.Clone(notes), key, now)
	if before.Grouping != "seasons" || len(before.Points) != 10 || len(before.Years) != 10 {
		t.Fatalf("lost sparse years: %v %v", before.Years, before.Points)
	}
	for _, year := range before.Years {
		if !slices.ContainsFunc(before.Branches, func(branch BoughBranch) bool { return branch.Depth == 2 && branch.Year == year }) {
			t.Fatalf("year %d lacks a flowering branch", year)
		}
	}
	notes = append(notes, boughTestNote(27, boughTestDate(2026, 12, 2)))
	after := buildBough(slices.Clone(notes), key, now)
	if before.LayoutFrame != after.LayoutFrame || before.LayoutVersion == after.LayoutVersion {
		t.Fatal("append did not preserve frame and replace snapshot")
	}
	for index, prior := range before.Points {
		next := after.Points[index]
		if prior.Name != next.Name || prior.X != next.X || prior.Y != next.Y {
			t.Fatalf("append moved %s", prior.Name)
		}
	}
	slices.Reverse(notes)
	if reversed := buildBough(notes, key, now); !reflect.DeepEqual(after, reversed) {
		t.Fatal("snapshot depends on incoming order")
	}
	key.epoch++
	rebuilt := buildBough(notes, key, now)
	if rebuilt.LayoutFrame == after.LayoutFrame || rebuilt.Points[0].X == after.Points[0].X {
		t.Fatal("manual rebuild did not change the composition")
	}
}

func TestBoughTagTieAndOriginalBlossom(t *testing.T) {
	now := boughTestDate(2026, 12, 2)
	notes := []boughDocument{}
	for index, tag := range []string{"F", "E", "D", "C", "B", "A"} {
		notes = append(notes, boughTestNote(index, now.AddDate(-1, 0, 0), tag))
	}
	result := buildBough(notes, boughCacheKey{}, now)
	if result.Grouping != "tags" || !slices.ContainsFunc(result.Labels, func(label BoughLabel) bool { return label.Label == "E" }) ||
		slices.ContainsFunc(result.Labels, func(label BoughLabel) bool { return label.Label == "F" }) {
		t.Fatalf("unstable fifth tag: %v", result.Labels)
	}
	noise := "```go\n" + strings.Repeat("lots of code data\n", 800) + "```\n" +
		strings.Repeat("2025-01-01T08:03:12 attached long log\n", 600) + "#tags #only\nhttps://example.test/path"
	if count := boughWordCount(boughOriginal(noise)); count != 0 {
		t.Fatalf("noise counted as original text: %d", count)
	}
	original := boughTestNote(99, now.AddDate(-1, 0, 0))
	original.wordCount = 480
	original.updated = original.created.AddDate(0, 0, 31)
	notes = []boughDocument{boughTestNote(0, original.created), original}
	for index := 1; index <= 5; index++ {
		note := boughTestNote(index, original.created)
		note.pinned = true
		notes = append(notes, note)
	}
	result = buildBough(notes, boughCacheKey{}, now)
	for _, point := range result.Points {
		if point.Name == original.name && point.Reason != "milestone" {
			t.Fatal("original writing did not receive a milestone slot")
		}
	}
}

func TestBoughYearAppendKeepsExistingBranches(t *testing.T) {
	now := boughTestDate(2026, 12, 20)
	key := boughCacheKey{instance: "demo", user: "users/author"}
	for _, count := range []int{12, 190, 720} {
		notes := make([]boughDocument, count)
		for index := range notes {
			notes[index] = boughTestNote(index, boughTestDate(2025, 12, 1+index%20))
		}
		before := buildBough(slices.Clone(notes), key, now)
		for _, year := range []int{2026, 2024} {
			notes = append(notes, boughTestNote(len(notes), boughTestDate(year, 12, 1)))
			after := buildBough(slices.Clone(notes), key, now)
			if before.LayoutFrame != after.LayoutFrame || before.LayoutVersion == after.LayoutVersion {
				t.Fatalf("%d notes, added %d: unexpected snapshot identity", count, year)
			}
			byName := make(map[string]MapPoint, len(after.Points))
			for _, point := range after.Points {
				byName[point.Name] = point
			}
			for _, point := range before.Points {
				next := byName[point.Name]
				if point.X != next.X || point.Y != next.Y {
					t.Fatalf("%d notes, added %d: moved %s", count, year, point.Name)
				}
			}
			byID := make(map[string]BoughBranch, len(after.Branches))
			for _, branch := range after.Branches {
				byID[branch.ID] = branch
			}
			for _, branch := range before.Branches {
				if !slices.Equal(branch.Points, byID[branch.ID].Points) {
					t.Fatalf("%d notes, added %d: moved branch %s", count, year, branch.ID)
				}
			}
			before = after
		}
	}
}

func TestBoughSnapshotTracksDayAndVectorRevision(t *testing.T) {
	store, index, _, _ := indexFixture(t)
	finishIndex(t, index)
	service := NewMapService(store)
	first, err := service.Read(t.Context())
	if err != nil || first.Status != "ready" {
		t.Fatalf("first Bough: %s %v", first.Status, err)
	}
	cache := service.cache
	if cache == nil || cache.key.generation == "" {
		t.Fatal("active vector generation was not captured")
	}
	if _, err := store.index.Exec(`UPDATE vector_generations SET projection_revision = projection_revision + 1 WHERE id = ?`, cache.key.generation); err != nil {
		t.Fatal(err)
	}
	if _, err := service.Read(t.Context()); err != nil || service.cache == cache || service.cache.key.generation != cache.key.generation ||
		service.cache.key.vectorRevision != cache.key.vectorRevision+1 {
		t.Fatalf("same-generation increment did not invalidate: %v", err)
	}
	raw := rawMemo("day-boundary", "A short entry written in December")
	raw["createTime"], raw["updateTime"] = "2026-11-19T05:00:00Z", "2026-11-19T05:00:00Z"
	writeTestNote(t, store, raw)
	location, err := time.LoadLocation(store.Settings.Timezone)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 12, 2, 23, 59, 0, 0, location)
	yesterday, err := service.readAt(t.Context(), now)
	if err != nil {
		t.Fatal(err)
	}
	tomorrow, err := service.readAt(t.Context(), now.Add(2*time.Minute))
	if err != nil {
		t.Fatal(err)
	}
	before := slices.IndexFunc(yesterday.Points, func(point MapPoint) bool { return point.Name == "memos/day-boundary" })
	after := slices.IndexFunc(tomorrow.Points, func(point MapPoint) bool { return point.Name == "memos/day-boundary" })
	if before < 0 || after < 0 || yesterday.Points[before].Reason != "recent" || tomorrow.Points[after].Reason == "recent" ||
		yesterday.LayoutVersion == tomorrow.LayoutVersion || yesterday.ProjectionRevision != tomorrow.ProjectionRevision {
		t.Fatalf("local midnight did not expire recent flower: %v → %v", yesterday.Points, tomorrow.Points)
	}
}

func TestBoughVectorsUseOnlyCurrentNormalNotes(t *testing.T) {
	store, index, _, _ := indexFixture(t)
	finishIndex(t, index)
	load := func() map[string][]float32 {
		t.Helper()
		tx, err := store.indexReader().BeginTx(t.Context(), &sql.TxOptions{ReadOnly: true})
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback()
		key := boughCacheKey{instance: store.Settings.Memos.InstanceID, user: store.Settings.Memos.User}
		if err := readBoughRevision(t.Context(), tx, &key, store.Settings.Embedding); err != nil {
			t.Fatal(err)
		}
		documents, err := readBoughDocuments(t.Context(), tx, key, time.UTC, store.Settings.Embedding.Dimensions)
		if err != nil {
			t.Fatal(err)
		}
		vectors := make(map[string][]float32, len(documents))
		for _, note := range documents {
			vectors[note.name] = note.vector
		}
		return vectors
	}
	before := load()
	if len(before["memos/a"]) == 0 || len(before["memos/b"]) == 0 {
		t.Fatalf("missing current vectors: %v", before)
	}
	dimensions := store.Settings.Embedding.Dimensions
	extra := make([]float32, dimensions)
	extra[1] = 2
	encoded, err := encodeVector(extra, dimensions)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.index.Exec(`INSERT INTO vector_chunks
		(generation_id,name,ordinal,byte_start,byte_end,line_start,line_end,content_hash,content,vector)
		SELECT generation_id,name,ordinal+1,byte_start,byte_end,line_start,line_end,content_hash,content,vector
		FROM vector_chunks WHERE name = 'memos/b' AND ordinal = 0
		UNION ALL
		SELECT generation_id,name,ordinal+2,byte_start,byte_end,line_start,line_end,'other-content','other content',?
		FROM vector_chunks WHERE name = 'memos/b' AND ordinal = 0`, encoded); err != nil {
		t.Fatal(err)
	}
	merged := load()["memos/b"]
	if len(merged) != dimensions || math.Abs(float64(merged[0])-math.Sqrt(.5)) > 1e-6 || merged[0] != merged[1] {
		t.Fatalf("duplicate chunk changed the normalized mean: %v", merged)
	}
	if _, err := store.index.Exec(`UPDATE vector_notes SET source_hash = 'stale' WHERE name = 'memos/a'`); err != nil {
		t.Fatal(err)
	}
	after := load()
	if stale, present := after["memos/a"]; !present || len(stale) != 0 || !slices.Equal(after["memos/b"], merged) {
		t.Fatalf("stale vector entered the snapshot or removed its note: %v", after)
	}
	if _, archived := after["memos/e"]; archived {
		t.Fatalf("archived note entered the snapshot: %v", after)
	}
}

func BenchmarkBoughLayout2500(b *testing.B) {
	now := boughTestDate(2026, 12, 2)
	for _, dimensions := range []int{0, 1024} {
		b.Run(fmt.Sprintf("dimensions_%d", dimensions), func(b *testing.B) {
			notes := make([]boughDocument, 2500)
			vector := make([]float32, dimensions)
			for index := range vector {
				vector[index] = .03125
			}
			for index := range notes {
				notes[index] = boughTestNote(index, now.AddDate(0, 0, -index%1800), fmt.Sprintf("tag-%d", index%5))
				notes[index].keywords = []string{fmt.Sprintf("motif-%02d", index%23), fmt.Sprintf("topic-%02d", index%29)}
				notes[index].vector = vector
			}
			b.ResetTimer()
			for range b.N {
				boughGeometry(slices.Clone(notes), boughCacheKey{instance: "bench", user: "user"}, now)
			}
		})
	}
}

func BenchmarkBoughSnapshot2500(b *testing.B) {
	settings := DefaultSettings()
	settings.Memos.InstanceID, settings.Memos.User = "bough-benchmark", "users/owner"
	settings.Embedding = embeddingTestConfig("http://embedding.test")
	settings.Embedding.Dimensions = 1024
	settings.Web = WebConfig{Enabled: true, PublicOrigin: "http://localhost:3000", StateEncryptionKey: "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE="}
	root := b.TempDir()
	settings.StateDir, settings.IndexDir = filepath.Join(root, "state"), filepath.Join(root, "index")
	store, err := NewStore(settings)
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { _ = store.Close() })
	app := newApp(settings, store, nativeSource{store})
	b.Cleanup(app.Close)
	app.localSessions, err = newLocalSessions(store, store.localSessionBindings())
	if err != nil {
		b.Fatal(err)
	}
	if err := app.localSessions.claim(b.Context(), accountSetup{Username: "owner", Password: "correct", SetupToken: app.localSessions.setupToken}); err != nil {
		b.Fatal(err)
	}
	settings = store.Settings
	session, _, err := app.localSessions.Login(b.Context(), "owner", "correct")
	if err != nil {
		b.Fatal(err)
	}
	api := NewClientAPI(app)
	now := boughTestDate(2026, 12, 2)
	space := embeddingSpace(settings.Embedding)
	const generation = "bench-vector-generation"
	err = transactionContext(b.Context(), store.index, func(tx *sql.Tx) error {
		if _, err := tx.Exec(`INSERT INTO vector_generations
			(id, instance_id, user_name, space_hash, provider, protocol, base_url, model, dimensions, chunk_version, projection_revision, status, created_at)
			VALUES (?, ?, ?, ?, 'bench', 'bench', '', 'bench', 1024, 'bench', 1, 'active', ?)`,
			generation, settings.Memos.InstanceID, settings.Memos.User, space, now.Format(time.RFC3339)); err != nil {
			return err
		}
		for index := range 2500 {
			note := boughTestNote(index, now.AddDate(0, 0, -index%1800), fmt.Sprintf("tag-%d", index%5))
			memo := Memo{Name: note.name, Creator: settings.Memos.User, SourceHash: fmt.Sprintf("source-%d", index),
				ContentHash: fmt.Sprintf("content-%d", index), State: "NORMAL", Tags: note.tags, CreateTime: note.createTime,
				UpdateTime: note.createTime, Content: fmt.Sprintf("Personal entry about motif%c and topic%c%c, in group %d.",
					'a'+index%23, 'a'+index%29/6, 'a'+index%29%6, index%5)}
			payload, err := json.Marshal(memo)
			if err != nil {
				return err
			}
			if _, err := tx.Exec(`INSERT INTO memos(instance_id,user_name,name,state,update_time,source_hash,content_hash,payload_json,observed_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`, settings.Memos.InstanceID, settings.Memos.User, memo.Name, memo.State,
				memo.UpdateTime, memo.SourceHash, memo.ContentHash, string(payload), memo.UpdateTime); err != nil {
				return err
			}
			if _, err := tx.Exec(`INSERT INTO vector_notes(generation_id,name,source_hash,content_hash) VALUES (?, ?, ?, ?)`,
				generation, memo.Name, memo.SourceHash, memo.ContentHash); err != nil {
				return err
			}
			vector := make([]float32, settings.Embedding.Dimensions)
			for dim := range vector {
				vector[dim] = .02 + float32(index%53+dim%19)*.0003
			}
			data, err := encodeVector(vector, len(vector))
			if err != nil {
				return err
			}
			if _, err := tx.Exec(`INSERT INTO vector_chunks(generation_id,name,ordinal,byte_start,byte_end,line_start,line_end,content_hash,content,vector)
				VALUES (?, ?, 0, 0, 20, 1, 1, ?, ?, ?)`, generation, memo.Name, memo.ContentHash, memo.Content, data); err != nil {
				return err
			}
		}
		return store.advanceProjection(tx)
	})
	if err != nil {
		b.Fatal(err)
	}
	service := app.Map
	snapshot, err := service.snapshotAt(b.Context(), now)
	if err != nil || len(snapshot.response.Points) != 2500 || len(snapshot.response.Links) == 0 {
		b.Fatalf("invalid benchmark snapshot: %v", err)
	}
	for _, cold := range []bool{false, true} {
		name := "hot"
		if cold {
			name = "cold_with_vectors"
		}
		b.Run(name, func(b *testing.B) {
			for b.Loop() {
				if cold {
					service.cache = nil
				}
				if _, err := service.snapshotAt(b.Context(), now); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
	b.Run("cold_get", func(b *testing.B) {
		server := httptest.NewServer(api)
		b.Cleanup(server.Close)
		client := server.Client()
		for b.Loop() {
			if err := service.Rebuild(b.Context()); err != nil {
				b.Fatal(err)
			}
			request, err := http.NewRequestWithContext(b.Context(), http.MethodGet, server.URL+"/api/app/v1/map", nil)
			if err != nil {
				b.Fatal(err)
			}
			request.AddCookie(&http.Cookie{Name: api.cookieName(), Value: session})
			response, err := client.Do(request)
			if err != nil {
				b.Fatal(err)
			}
			length, err := io.Copy(io.Discard, response.Body)
			response.Body.Close()
			if response.StatusCode != http.StatusOK || err != nil || length < int64(len(snapshot.body))/2 {
				b.Fatalf("GET returned %d, %d bytes, %v", response.StatusCode, length, err)
			}
		}
	})
	b.Run("cold_phases", func(b *testing.B) {
		var notesTime, vectorsTime, geometryTime, encodeTime time.Duration
		for b.Loop() {
			started := time.Now()
			key := snapshot.key
			tx, err := store.indexReader().BeginTx(b.Context(), &sql.TxOptions{ReadOnly: true})
			if err != nil {
				b.Fatal(err)
			}
			documents, err := readBoughNotes(b.Context(), tx, key, now.Location())
			if err != nil {
				_ = tx.Rollback()
				b.Fatal(err)
			}
			notesDone := time.Now()
			if err := readBoughVectors(b.Context(), tx, key, documents, settings.Embedding.Dimensions); err != nil {
				_ = tx.Rollback()
				b.Fatal(err)
			}
			if err := tx.Commit(); err != nil {
				b.Fatal(err)
			}
			vectorsDone := time.Now()
			result := boughGeometry(documents, key, now)
			geometryDone := time.Now()
			encodeBough(&result)
			notesTime += notesDone.Sub(started)
			vectorsTime += vectorsDone.Sub(notesDone)
			geometryTime += geometryDone.Sub(vectorsDone)
			encodeTime += time.Since(geometryDone)
		}
		for _, phase := range []struct {
			name     string
			duration time.Duration
		}{{"notes", notesTime}, {"vectors", vectorsTime}, {"geometry", geometryTime}, {"encode", encodeTime}} {
			b.ReportMetric(float64(phase.duration)/float64(b.N)/float64(time.Millisecond), phase.name+"-ms/op")
		}
	})
	b.Run("echoes_with_vectors", func(b *testing.B) {
		tx, err := store.indexReader().BeginTx(b.Context(), &sql.TxOptions{ReadOnly: true})
		if err != nil {
			b.Fatal(err)
		}
		defer tx.Rollback()
		documents, err := readBoughDocuments(b.Context(), tx, snapshot.key, now.Location(), settings.Embedding.Dimensions)
		if err != nil {
			b.Fatal(err)
		}
		if err := tx.Commit(); err != nil {
			b.Fatal(err)
		}
		slices.SortFunc(documents, func(first, second boughDocument) int {
			if order := first.created.Compare(second.created); order != 0 {
				return order
			}
			return cmp.Compare(first.name, second.name)
		})
		_, groups := boughGroups(documents)
		for b.Loop() {
			boughEchoes(documents, groups)
		}
	})
}
