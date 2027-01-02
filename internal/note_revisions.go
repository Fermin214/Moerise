package moerise

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"slices"
	"strconv"
	"strings"
)

type noteRevisionWrite struct {
	Actor     machineAccess
	ActorKind string
	Operation string
	Before    *storedNote
	mcpWriteMetadata
}

func (s *Store) recordNoteRevision(ctx context.Context, tx *sql.Tx, revision noteRevisionWrite, after storedNote) error {
	var beforeHash, beforeBody, beforeState, beforeTags, beforeFiles, beforeTime any
	if before := revision.Before; before != nil {
		beforeHash, beforeBody, beforeState, beforeTime = before.SourceHash, before.Content, before.State, before.UpdateTime
		beforeTags = string(canonicalJSON(before.Tags))
		files := before.Files
		if files == nil {
			files = []storedAttachment{}
		}
		beforeFiles = string(canonicalJSON(files))
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO note_revisions(instance_id,user_name,memo_name,actor_kind,actor_id,actor_name,
		batch_id,op_kind,reason,before_source_hash,before_content,before_state,before_tags_json,before_attachments_json,
		before_update_time,after_source_hash,after_content,after_state,after_tags_json,created_at)
		VALUES(?,?,?,?,?,?,nullif(?,''),?,nullif(?,''),?,?,?,?,?,?,?,?,?,?,?)`,
		s.Settings.Memos.InstanceID, s.Settings.Memos.User, after.Name, revision.ActorKind,
		revision.Actor.ID, revision.Actor.Name, revision.BatchID, revision.Operation, revision.Reason,
		beforeHash, beforeBody, beforeState, beforeTags, beforeFiles, beforeTime,
		after.SourceHash, after.Content, after.State, string(canonicalJSON(after.Tags)), nowText())
	return err
}

type noteRevision struct {
	ID           int64  `json:"id"`
	Name         string `json:"name"`
	ActorID      string `json:"actor_id"`
	ActorName    string `json:"actor_name"`
	BatchID      string `json:"batch_id,omitempty"`
	Operation    string `json:"operation"`
	Reason       string `json:"reason,omitempty"`
	Title        string `json:"title"`
	CreatedAt    string `json:"created_at"`
	RolledBackAt string `json:"rolled_back_at,omitempty"`
}

type noteRevisionBatchSummary struct {
	ActorID   string `json:"actor_id"`
	BatchID   string `json:"batch_id"`
	Total     int    `json:"total"`
	Active    int    `json:"active"`
	NoteCount int    `json:"note_count"`
	LatestID  int64  `json:"latest_id"`
	Reason    string `json:"reason,omitempty"`
}

type noteRevisionList struct {
	Revisions  []noteRevision             `json:"revisions"`
	Batches    []noteRevisionBatchSummary `json:"batches,omitempty"`
	NextBefore int64                      `json:"next_before,omitempty"`
}

func (s *Store) listNoteRevisions(ctx context.Context, before int64) (noteRevisionList, error) {
	result := noteRevisionList{Revisions: []noteRevision{}}
	tx, err := s.state.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `SELECT id,memo_name,actor_id,actor_name,coalesce(batch_id,''),op_kind,
		coalesce(reason,''),substr(after_content,1,120),created_at,coalesce(rolled_back_at,'')
		FROM note_revisions WHERE instance_id=? AND user_name=? AND actor_kind='mcp' AND (?=0 OR id<?)
		ORDER BY id DESC LIMIT 51`, s.Settings.Memos.InstanceID, s.Settings.Memos.User, before, before)
	if err != nil {
		return result, err
	}
	type batchKey struct{ actorID, batchID string }
	var batchOrder []batchKey
	seenBatches := map[batchKey]bool{}
	for rows.Next() {
		var item noteRevision
		if err := rows.Scan(&item.ID, &item.Name, &item.ActorID, &item.ActorName, &item.BatchID, &item.Operation,
			&item.Reason, &item.Title, &item.CreatedAt, &item.RolledBackAt); err != nil {
			rows.Close()
			return result, err
		}
		if len(result.Revisions) == 50 {
			result.NextBefore = result.Revisions[49].ID
			break
		}
		item.Title = strings.SplitN(strings.TrimSpace(item.Title), "\n", 2)[0]
		result.Revisions = append(result.Revisions, item)
		if item.BatchID != "" {
			key := batchKey{item.ActorID, item.BatchID}
			if !seenBatches[key] {
				seenBatches[key] = true
				batchOrder = append(batchOrder, key)
			}
		}
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return result, err
	}
	if err := rows.Close(); err != nil {
		return result, err
	}
	for _, key := range batchOrder {
		var summary noteRevisionBatchSummary
		var distinctReasons int
		var singleReason string
		if err := tx.QueryRowContext(ctx, `SELECT COUNT(*),
			COALESCE(SUM(CASE WHEN rolled_back_at IS NULL THEN 1 ELSE 0 END), 0),
			COUNT(DISTINCT memo_name),
			COALESCE(MAX(id), 0),
			COUNT(DISTINCT coalesce(reason, '')),
			COALESCE(MIN(coalesce(reason, '')), '')
			FROM note_revisions
			WHERE instance_id=? AND user_name=? AND actor_kind='mcp' AND actor_id=? AND batch_id=?`,
			s.Settings.Memos.InstanceID, s.Settings.Memos.User, key.actorID, key.batchID).Scan(
			&summary.Total, &summary.Active, &summary.NoteCount, &summary.LatestID, &distinctReasons, &singleReason); err != nil {
			return result, err
		}
		summary.ActorID, summary.BatchID = key.actorID, key.batchID
		if distinctReasons == 1 && singleReason != "" {
			summary.Reason = singleReason
		}
		result.Batches = append(result.Batches, summary)
	}
	return result, nil
}

type rollbackNotesRequest struct {
	RevisionID         int64              `json:"revision_id,omitempty"`
	ActorID            string             `json:"actor_id,omitempty"`
	BatchID            string             `json:"batch_id,omitempty"`
	ExpectedLatestID   int64              `json:"expected_latest_id,omitempty"`
	KnownIDs           []int64            `json:"known_revision_ids,omitempty"`
	ForceConflicts     bool               `json:"force_conflicts,omitempty"`
	ConfirmedConflicts []rollbackConflict `json:"confirmed_conflicts,omitempty"`
}

type rollbackConflict struct {
	ID         int64  `json:"id"`
	SourceHash string `json:"source_hash"`
}

type rollbackNoteResult struct {
	ID         int64  `json:"id"`
	Name       string `json:"name,omitempty"`
	SourceHash string `json:"source_hash,omitempty"`
	Revision   int64  `json:"revision,omitempty"`
}

type rollbackNotesResult struct {
	RolledBack      []rollbackNoteResult `json:"rolled_back"`
	SkippedDeleted  []rollbackNoteResult `json:"skipped_deleted"`
	SkippedModified []rollbackNoteResult `json:"skipped_modified"`
}

type revisionSnapshot struct {
	ID                          int64
	Name, Operation, SourceHash string
	AfterHash, Content, State   string
	UpdateTime                  string
	Tags                        []string
	Files                       []storedAttachment
	RolledBack                  bool
}

type rollbackNoteState struct {
	note           storedNote
	initialHash    string
	historicalHash string
	rolledBackFrom int64
}

func (s *Store) rollbackSnapshots(ctx context.Context, tx *sql.Tx, input rollbackNotesRequest) ([]revisionSnapshot, error) {
	condition := "id=?"
	args := []any{s.Settings.Memos.InstanceID, s.Settings.Memos.User, input.RevisionID}
	if input.RevisionID == 0 {
		condition, args = "actor_id=? AND batch_id=?", append(args[:2], input.ActorID, input.BatchID)
	}
	if input.ForceConflicts {
		condition += " AND id IN (SELECT json_extract(j.value,'$.id') FROM json_each(?) j WHERE j.type='object')"
		args = append(args, string(canonicalJSON(input.ConfirmedConflicts)))
	}
	rows, err := tx.QueryContext(ctx, `SELECT id,memo_name,op_kind,coalesce(before_source_hash,''),after_source_hash,
		coalesce(before_content,''),coalesce(before_state,''),coalesce(before_update_time,''),
		coalesce(before_tags_json,'null'),coalesce(before_attachments_json,'null'),rolled_back_at IS NOT NULL
		FROM note_revisions WHERE instance_id=? AND user_name=? AND actor_kind='mcp' AND `+condition+` ORDER BY id DESC`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var snapshots []revisionSnapshot
	for rows.Next() {
		var snapshot revisionSnapshot
		var tags, files []byte
		if err := rows.Scan(&snapshot.ID, &snapshot.Name, &snapshot.Operation, &snapshot.SourceHash, &snapshot.AfterHash,
			&snapshot.Content, &snapshot.State, &snapshot.UpdateTime, &tags, &files, &snapshot.RolledBack); err != nil {
			return nil, err
		}
		if err := json.Unmarshal(tags, &snapshot.Tags); err != nil {
			return nil, err
		}
		if err := json.Unmarshal(files, &snapshot.Files); err != nil {
			return nil, err
		}
		for index := range snapshot.Files {
			snapshot.Files[index].Key = snapshot.Files[index].SHA256
		}
		snapshots = append(snapshots, snapshot)
	}
	return snapshots, rows.Err()
}

func (s *Store) rollbackNotes(ctx context.Context, input rollbackNotesRequest) (rollbackNotesResult, error) {
	result := rollbackNotesResult{RolledBack: []rollbackNoteResult{}, SkippedDeleted: []rollbackNoteResult{}, SkippedModified: []rollbackNoteResult{}}
	if input.RevisionID < 0 || input.ExpectedLatestID < 0 ||
		(input.RevisionID > 0 && (input.ActorID != "" || input.BatchID != "" || input.ExpectedLatestID > 0 || len(input.KnownIDs) != 0)) ||
		(input.RevisionID == 0 && (input.ActorID == "" || len(input.ActorID) > 80 || !idempotencyPattern.MatchString(input.BatchID))) || len(input.KnownIDs) > 1000 {
		return result, failure("INVALID_ARGUMENT", "Select one revision or one actor and batch", 422, false)
	}
	if input.ForceConflicts != (len(input.ConfirmedConflicts) > 0) {
		return result, failure("INVALID_ARGUMENT", "Forced rollback requires confirmed conflict versions", 422, false)
	}
	confirmed := make(map[int64]string, len(input.ConfirmedConflicts))
	for _, item := range input.ConfirmedConflicts {
		if item.ID <= 0 || !validSourceHash(item.SourceHash) || confirmed[item.ID] != "" ||
			input.RevisionID > 0 && input.RevisionID != item.ID {
			return result, failure("INVALID_ARGUMENT", "Invalid confirmed conflict version", 422, false)
		}
		confirmed[item.ID] = item.SourceHash
	}
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return result, err
	}
	changed := map[string]rollbackNoteState{}
	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		if input.RevisionID == 0 && input.ExpectedLatestID > 0 && !input.ForceConflicts {
			var latestID int64
			if err := tx.QueryRowContext(ctx, `SELECT COALESCE(MAX(id), 0) FROM note_revisions
				WHERE instance_id=? AND user_name=? AND actor_kind='mcp' AND actor_id=? AND batch_id=?`,
				s.Settings.Memos.InstanceID, s.Settings.Memos.User, input.ActorID, input.BatchID).Scan(&latestID); err != nil {
				return err
			}
			if latestID != input.ExpectedLatestID {
				return failure("BATCH_CHANGED", "Batch changed since it was loaded; reload and try again", 409, false)
			}
		}
		snapshots, err := s.rollbackSnapshots(ctx, tx, input)
		if err != nil {
			return err
		}
		known := slices.Clone(input.KnownIDs)
		if input.ForceConflicts {
			known = make([]int64, 0, len(confirmed))
			for id := range confirmed {
				known = append(known, id)
			}
		}
		if input.RevisionID > 0 {
			known = append(known, input.RevisionID)
		}
		slices.Sort(known)
		for _, id := range slices.Backward(slices.Compact(known)) {
			if id <= 0 {
				return invalidMCPWrite()
			}
			var exists bool
			if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM note_revisions WHERE id=?)`, id).Scan(&exists); err != nil {
				return err
			}
			if !exists {
				result.SkippedDeleted = append(result.SkippedDeleted, rollbackNoteResult{ID: id})
			}
		}
		for _, snapshot := range snapshots {
			if snapshot.RolledBack {
				continue
			}
			item := rollbackNoteResult{ID: snapshot.ID, Name: snapshot.Name}
			state, exists := changed[snapshot.Name]
			if !exists {
				notes, err := s.readNativeNotesFrom(ctx, tx, "name=?", []any{snapshot.Name})
				if err != nil {
					return err
				}
				if len(notes) == 0 {
					result.SkippedDeleted = append(result.SkippedDeleted, item)
					continue
				}
				state = rollbackNoteState{note: notes[0], initialHash: notes[0].SourceHash, historicalHash: notes[0].SourceHash}
			}
			note := state.note
			conflict := state.historicalHash != snapshot.AfterHash
			allowed := !conflict
			if input.ForceConflicts {
				allowed = confirmed[snapshot.ID] == state.initialHash && (!exists || !conflict)
			}
			if !allowed {
				item.SourceHash = note.SourceHash
				result.SkippedModified = append(result.SkippedModified, item)
				continue
			}
			before := note
			restoreRevisionNote(&note, snapshot, note.SourceHash != snapshot.AfterHash)
			if err := s.writeNativeNote(ctx, tx, &note); err != nil {
				return err
			}
			revision := noteRevisionWrite{Actor: machineAccess{ID: s.Settings.Memos.User, Name: s.Settings.Memos.User},
				ActorKind: "rollback", Operation: "rollback", Before: &before}
			if err := s.recordNoteRevision(ctx, tx, revision, note); err != nil {
				return err
			}
			if _, err := tx.ExecContext(ctx, `UPDATE note_revisions SET rolled_back_at=?
				WHERE instance_id=? AND user_name=? AND memo_name=? AND id>=? AND actor_kind='mcp' AND rolled_back_at IS NULL`,
				nowText(), s.Settings.Memos.InstanceID, s.Settings.Memos.User, snapshot.Name, snapshot.ID); err != nil {
				return err
			}
			state.note, state.historicalHash = note, snapshot.SourceHash
			state.rolledBackFrom = snapshot.ID
			changed[snapshot.Name] = state
			result.RolledBack = append(result.RolledBack, item)
		}
		result.SkippedModified = slices.DeleteFunc(result.SkippedModified, func(item rollbackNoteResult) bool {
			state, ok := changed[item.Name]
			return ok && item.ID >= state.rolledBackFrom
		})
		return nil
	})
	if err != nil || len(changed) == 0 {
		return result, err
	}
	updates := make([]storedNote, 0, len(changed))
	for _, state := range changed {
		updates = append(updates, state.note)
	}
	if err := s.publishNativeNotes(ctx, updates); err != nil {
		return result, err
	}
	for index := range result.RolledBack {
		item := &result.RolledBack[index]
		item.Revision = changed[item.Name].note.Revision
	}
	return result, nil
}

func (a *ClientAPI) noteRevisionsRoute(w http.ResponseWriter, r *http.Request) (any, int, error) {
	switch {
	case r.URL.Path == "/api/app/v1/ai/revisions" && r.Method == http.MethodGet:
		query := r.URL.Query()
		var before int64
		if len(query) > 0 {
			var err error
			before, err = strconv.ParseInt(query.Get("before"), 10, 64)
			if len(query) != 1 || len(query["before"]) != 1 || err != nil || before <= 0 {
				return nil, 0, failure("INVALID_ARGUMENT", "Invalid revision cursor", 422, false)
			}
		}
		result, err := a.app.Store.listNoteRevisions(r.Context(), before)
		return result, 200, err
	case r.URL.Path == "/api/app/v1/ai/revisions/rollback" && r.Method == http.MethodPost:
		var input rollbackNotesRequest
		if err := readClientJSON(w, r, 1<<20, []string{"revision_id", "actor_id", "batch_id", "expected_latest_id", "known_revision_ids", "force_conflicts", "confirmed_conflicts"}, &input); err != nil {
			return nil, 0, err
		}
		result, err := a.app.Store.rollbackNotes(r.Context(), input)
		return result, 200, err
	default:
		return nil, 0, failure("NOT_FOUND", "Not Found", 404, false)
	}
}
