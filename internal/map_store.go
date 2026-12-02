package moerise

import (
	"context"
	"database/sql"
	"encoding/binary"
	"math"
	"slices"
	"strings"
	"time"

	"github.com/segmentio/encoding/json"
)

func readBoughRevision(ctx context.Context, tx *sql.Tx, key *boughCacheKey, embedding EmbeddingConfig) error {
	if !embedding.Enabled {
		return tx.QueryRowContext(ctx, `SELECT revision FROM projection_meta WHERE instance_id = ?`, key.instance).
			Scan(&key.revision)
	}
	return tx.QueryRowContext(ctx, `SELECT p.revision, COALESCE(g.id, ''), COALESCE(g.projection_revision, 0)
		FROM projection_meta p LEFT JOIN vector_generations g ON g.instance_id = p.instance_id
			AND g.user_name = ? AND g.status = 'active' AND g.space_hash = ? WHERE p.instance_id = ?`,
		key.user, embeddingSpace(embedding), key.instance).Scan(&key.revision, &key.generation, &key.vectorRevision)
}

func readBoughDocuments(ctx context.Context, tx *sql.Tx, key boughCacheKey, location *time.Location, dimensions int) ([]boughDocument, error) {
	documents, err := readBoughNotes(ctx, tx, key, location)
	if err != nil {
		return nil, err
	}
	if key.generation != "" {
		if err := readBoughVectors(ctx, tx, key, documents, dimensions); err != nil {
			return nil, err
		}
	}
	return documents, ctx.Err()
}

func readBoughNotes(ctx context.Context, tx *sql.Tx, key boughCacheKey, location *time.Location) ([]boughDocument, error) {
	rows, err := tx.QueryContext(ctx, `SELECT name, source_hash, CAST(payload_json AS BLOB) FROM memos
		WHERE instance_id = ? AND user_name = ? AND state = 'NORMAL'`,
		key.instance, key.user)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var documents []boughDocument
	for rows.Next() {
		var note boughDocument
		var raw sql.RawBytes
		var memo struct {
			Creator     string           `json:"creator"`
			Content     string           `json:"content"`
			CreateTime  string           `json:"create_time"`
			UpdateTime  string           `json:"update_time"`
			Tags        []string         `json:"tags"`
			Attachments []map[string]any `json:"attachments"`
			Relations   []map[string]any `json:"relations"`
			Pinned      bool             `json:"pinned"`
		}
		if err := rows.Scan(&note.name, &note.sourceHash, &raw); err != nil {
			return nil, err
		}
		if err := json.Unmarshal(raw, &memo); err != nil {
			return nil, err
		}
		if memo.Creator != key.user {
			continue
		}
		note.created, err = time.Parse(time.RFC3339Nano, memo.CreateTime)
		if err != nil {
			return nil, err
		}
		note.created = note.created.In(location)
		note.updated, _ = time.Parse(time.RFC3339Nano, memo.UpdateTime)
		note.createTime, note.pinned = memo.CreateTime, memo.Pinned
		note.tags = memo.Tags
		slices.Sort(note.tags)
		note.tags = slices.Compact(note.tags)
		if note.tags == nil {
			note.tags = []string{}
		}
		original := boughOriginal(memo.Content)
		note.wordCount = boughWordCount(original)
		note.excerpt = mapPointExcerpt(boughPrefix(memo.Content, 320), memo.Attachments)
		note.keywords = mapKeywords(boughPrefix(original, 2048))
		for _, attachment := range memo.Attachments {
			mime, _ := attachment["type"].(string)
			if strings.HasPrefix(strings.ToLower(mime), "image/") {
				note.image = true
				break
			}
		}
		for _, relation := range memo.Relations {
			for _, field := range []string{"relatedMemo", "related_memo", "memo"} {
				target, _ := relation[field].(map[string]any)
				if name, _ := target["name"].(string); name != "" && name != note.name {
					note.relations = append(note.relations, name)
				}
			}
		}
		if len(memo.Relations) > 0 && len(note.relations) == 0 {
			note.relations = []string{""}
		}
		documents = append(documents, note)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return documents, ctx.Err()
}

func readBoughVectors(ctx context.Context, tx *sql.Tx, key boughCacheKey, documents []boughDocument, dimensions int) error {
	eligible := make(map[string]*boughDocument, len(documents))
	for index := range documents {
		eligible[documents[index].name] = &documents[index]
	}
	rows, err := tx.QueryContext(ctx, `SELECT c.name, c.content_hash, c.vector FROM vector_chunks c
		JOIN vector_notes n USING (generation_id, name)
		JOIN memos m ON m.instance_id = ? AND m.user_name = ? AND m.name = n.name AND m.source_hash = n.source_hash
		WHERE c.generation_id = ? AND (c.vector IS NULL) = 0 AND m.state = 'NORMAL'
		ORDER BY c.name, c.ordinal`, key.instance, key.user, key.generation)
	if err != nil {
		return err
	}
	defer rows.Close()
	seen := make(map[string]bool)
	var current *boughDocument
	multiple := false
	finish := func() {
		if multiple && !normalizeBoughVector(current.vector) {
			current.vector = nil
		}
	}
	scratch := make([]float32, dimensions)
	var slab []float32
	for rows.Next() {
		var name, content string
		var raw sql.RawBytes
		if err := rows.Scan(&name, &content, &raw); err != nil {
			return err
		}
		note := eligible[name]
		if note == nil || len(raw) != dimensions*4 {
			continue
		}
		if current != note {
			finish()
			current, multiple = note, false
			clear(seen)
		}
		if seen[content] {
			continue
		}
		seen[content] = true
		if note.vector == nil {
			if len(slab) < dimensions {
				slab = make([]float32, 128*dimensions)
			}
			vector := slab[:dimensions:dimensions]
			if decodeBoughVector(vector, raw) {
				note.vector, slab = vector, slab[dimensions:]
			}
			continue
		}
		if decodeBoughVector(scratch, raw) {
			multiple = true
			vector := note.vector[:dimensions]
			for index, value := range scratch {
				vector[index] += value
			}
		}
	}
	finish()
	return rows.Err()
}

func decodeBoughVector(vector []float32, raw []byte) bool {
	var norm float64
	for index := 0; len(raw) >= 4; index++ {
		value := math.Float32frombits(binary.LittleEndian.Uint32(raw))
		raw = raw[4:]
		vector[index] = value
		component := float64(value)
		norm += component * component
	}
	if norm == 0 || math.IsNaN(norm) || math.IsInf(norm, 0) {
		return false
	}
	scale := float32(1 / math.Sqrt(norm))
	for index := range vector {
		vector[index] *= scale
	}
	return true
}

func normalizeBoughVector(vector []float32) bool {
	var norm float64
	for _, value := range vector {
		norm += float64(value) * float64(value)
	}
	if norm == 0 || math.IsNaN(norm) || math.IsInf(norm, 0) {
		return false
	}
	norm = 1 / math.Sqrt(norm)
	for index, value := range vector {
		vector[index] = float32(float64(value) * norm)
	}
	return true
}
