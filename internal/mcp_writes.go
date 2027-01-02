package moerise

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"time"
	"unicode"
)

type mcpWriteMetadata struct {
	BatchID string `json:"batch_id,omitempty" jsonschema:"Identifier shared by writes in the same batch for this token"`
	Reason  string `json:"reason,omitempty" jsonschema:"Short reason shown in the owner's AI change history"`
}

type createNoteArgs struct {
	mcpWriteMetadata
	Content        string `json:"content" jsonschema:"Markdown note content"`
	IdempotencyKey string `json:"idempotency_key" jsonschema:"Stable key for safe retries with identical arguments"`
	CreateTime     string `json:"create_time,omitempty" jsonschema:"Historical creation time in RFC 3339; defaults to now"`
}

type organizeNoteArgs struct {
	mcpWriteMetadata
	Name       string   `json:"name" jsonschema:"Note resource name, such as memos/abc"`
	SourceHash string   `json:"source_hash" jsonschema:"Current source_hash from the note"`
	State      string   `json:"state,omitempty" jsonschema:"NORMAL or ARCHIVED"`
	AddTags    []string `json:"add_tags,omitempty" jsonschema:"Tags to append without rewriting prose"`
	RemoveTags []string `json:"remove_tags,omitempty" jsonschema:"Standalone tags to remove outside code and links"`
}

type batchOrganizeOperation struct {
	Name       string   `json:"name,omitempty" jsonschema:"Note resource name, such as memos/abc"`
	SourceHash string   `json:"source_hash,omitempty" jsonschema:"Current source_hash from the note"`
	State      string   `json:"state,omitempty" jsonschema:"NORMAL or ARCHIVED"`
	AddTags    []string `json:"add_tags,omitempty" jsonschema:"Tags to append without rewriting prose"`
	RemoveTags []string `json:"remove_tags,omitempty" jsonschema:"Standalone tags to remove outside code and links"`
	Reason     string   `json:"reason,omitempty" jsonschema:"Optional per-note reason overriding top-level reason"`
}

type batchOrganizeNotesArgs struct {
	mcpWriteMetadata
	IdempotencyKey string                   `json:"idempotency_key" jsonschema:"Stable key for safe retries with identical arguments"`
	Operations     []batchOrganizeOperation `json:"operations" jsonschema:"1 to 50 distinct note organize operations"`
}

type batchOrganizeItemResult struct {
	Name       string `json:"name"`
	SourceHash string `json:"source_hash"`
	State      string `json:"state"`
	Revision   int64  `json:"revision,omitempty"`
	Changed    bool   `json:"changed"`
}

type batchOrganizeFailure struct {
	Name    string `json:"name"`
	Code    string `json:"code"`
	Message string `json:"message"`
}

type batchOrganizeNotesResult struct {
	BatchID   string                    `json:"batch_id"`
	Total     int                       `json:"total"`
	Succeeded int                       `json:"succeeded"`
	Changed   int                       `json:"changed"`
	Failed    int                       `json:"failed"`
	Results   []batchOrganizeItemResult `json:"results"`
	Failures  []batchOrganizeFailure    `json:"failures"`
}

type editNoteArgs struct {
	mcpWriteMetadata
	Name       string `json:"name" jsonschema:"Note resource name, such as memos/abc"`
	SourceHash string `json:"source_hash" jsonschema:"Current source_hash from the note"`
	Content    string `json:"content" jsonschema:"Replacement Markdown content; attachments are not changed"`
}

type mcpNoteVersion struct {
	Name       string `json:"name"`
	SourceHash string `json:"source_hash"`
	State      string `json:"state"`
	CreateTime string `json:"create_time"`
	UpdateTime string `json:"update_time"`
	Revision   int64  `json:"revision,omitempty"`
}

func noteVersion(note Note) mcpNoteVersion {
	return mcpNoteVersion{note.Name, note.SourceHash, note.State, note.CreateTime, note.UpdateTime, note.Revision}
}

func validReason(reason string) bool {
	return len(reason) <= 512 && !strings.ContainsFunc(reason, unicode.IsControl)
}

func (m mcpWriteMetadata) valid() bool {
	return (m.BatchID == "" || idempotencyPattern.MatchString(m.BatchID)) && validReason(m.Reason)
}

func (a *API) createMCPNote(ctx context.Context, actor machineAccess, args createNoteArgs) (mcpNoteVersion, error) {
	stamp := ""
	if args.CreateTime != "" {
		created, err := time.Parse(time.RFC3339Nano, args.CreateTime)
		if err != nil || created.UTC().Year() < 1 || created.After(time.Now()) {
			return mcpNoteVersion{}, failure("INVALID_ARGUMENT", "create_time must be an RFC 3339 date in the past", 422, false)
		}
		stamp = created.UTC().Format(nativeTimeLayout)
	}
	if !args.mcpWriteMetadata.valid() || !idempotencyPattern.MatchString(args.IdempotencyKey) {
		return mcpNoteVersion{}, invalidMCPWrite()
	}
	key := "~mcp-create:" + hashBytes(canonicalJSON([]string{actor.ID, args.IdempotencyKey}))
	revision := noteRevisionWrite{Actor: actor, ActorKind: "mcp", Operation: "create", mcpWriteMetadata: args.mcpWriteMetadata}
	note, _, err := a.Records.createNative(ctx, key, CreateNote{Content: args.Content}, "mcp", stamp, revision)
	return noteVersion(note), err
}

func invalidMCPWrite() error {
	return failure("INVALID_ARGUMENT", "Invalid note write parameters", 422, false)
}

type preparedOrganize struct {
	state  string
	add    []string
	remove []string
}

func prepareOrganizeOp(state string, addTags, removeTags []string) (preparedOrganize, error) {
	add, validAdd := organizeTags(addTags)
	remove, validRemove := organizeTags(removeTags)
	if !validAdd || !validRemove || (state != "" && state != "NORMAL" && state != "ARCHIVED") ||
		(state == "" && len(add)+len(remove) == 0) {
		return preparedOrganize{}, invalidMCPWrite()
	}
	for _, tag := range add {
		if slices.Contains(remove, tag) {
			return preparedOrganize{}, invalidMCPWrite()
		}
	}
	return preparedOrganize{state: state, add: add, remove: remove}, nil
}

func applyOrganizeOp(before *storedNote, op preparedOrganize) (storedNote, bool, error) {
	after := *before
	after.Tags = slices.Clone(before.Tags)
	if op.state != "" {
		after.State = op.state
	}
	if err := applyOrganizeTags(&after, op.add, op.remove); err != nil {
		return storedNote{}, false, err
	}
	if after.Content != before.Content && (strings.TrimSpace(after.Content) == "" && len(after.Files) == 0) {
		return storedNote{}, false, invalidMCPWrite()
	}
	changed := after.Content != before.Content || after.State != before.State || !slices.Equal(after.Tags, before.Tags)
	return after, changed, nil
}

func (s *Store) mutateMCPNote(ctx context.Context, actor machineAccess, meta mcpWriteMetadata,
	operation, name, hash string, apply func(*storedNote) error) (mcpNoteVersion, error) {
	if !meta.valid() || !memoPattern.MatchString(name) || !validSourceHash(hash) {
		return mcpNoteVersion{}, invalidMCPWrite()
	}
	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return mcpNoteVersion{}, err
	}
	if err := s.checkMachineWriter(ctx, actor); err != nil {
		return mcpNoteVersion{}, err
	}
	before, err := s.readNativeNote(ctx, name)
	if err != nil {
		return mcpNoteVersion{}, err
	}
	if before == nil || before.State == "DELETED" {
		return mcpNoteVersion{}, missingNote()
	}
	if before.SourceHash != hash {
		return mcpNoteVersion{}, sourceChanged()
	}
	after := *before
	if err := apply(&after); err != nil {
		return mcpNoteVersion{}, err
	}
	if after.Content != before.Content && (strings.TrimSpace(after.Content) == "" && len(after.Files) == 0) {
		return mcpNoteVersion{}, invalidMCPWrite()
	}
	if after.Content != before.Content || after.State != before.State || !slices.Equal(after.Tags, before.Tags) {
		after.UpdateTime = nativeNoteTime()
		refreshNativeHash(&after)
		revision := noteRevisionWrite{Actor: actor, ActorKind: "mcp", Operation: operation, Before: before, mcpWriteMetadata: meta}
		if err := s.writeNativeMutation(ctx, &after, "", "", "", nil, revision); err != nil {
			return mcpNoteVersion{}, err
		}
	}
	return noteVersion(after.memo().Note(s.Settings)), nil
}

func (s *Store) organizeMCPNote(ctx context.Context, actor machineAccess, args organizeNoteArgs) (mcpNoteVersion, error) {
	op, err := prepareOrganizeOp(args.State, args.AddTags, args.RemoveTags)
	if err != nil {
		return mcpNoteVersion{}, err
	}
	return s.mutateMCPNote(ctx, actor, args.mcpWriteMetadata, "organize", args.Name, args.SourceHash, func(note *storedNote) error {
		if op.state != "" {
			note.State = op.state
		}
		return applyOrganizeTags(note, op.add, op.remove)
	})
}

const maxBatchOrganizeOperations = 50

func batchFailureFromError(name string, err error) batchOrganizeFailure {
	var service *ServiceError
	if errors.As(err, &service) {
		return batchOrganizeFailure{Name: name, Code: service.Code, Message: service.Message}
	}
	return batchOrganizeFailure{Name: name, Code: "INVALID_ARGUMENT", Message: err.Error()}
}

func (s *Store) batchOrganizeMCPNotes(ctx context.Context, actor machineAccess, args batchOrganizeNotesArgs) (batchOrganizeNotesResult, error) {
	if !args.mcpWriteMetadata.valid() || !idempotencyPattern.MatchString(args.IdempotencyKey) ||
		len(args.Operations) < 1 || len(args.Operations) > maxBatchOrganizeOperations {
		return batchOrganizeNotesResult{}, invalidMCPWrite()
	}
	seenNames := make(map[string]bool, len(args.Operations))
	for _, op := range args.Operations {
		if op.Name != "" {
			if seenNames[op.Name] {
				return batchOrganizeNotesResult{}, failure("INVALID_ARGUMENT", "Duplicate note name in batch", 422, false)
			}
			seenNames[op.Name] = true
		}
	}
	requestHash := hashBytes(canonicalJSON(map[string]any{
		"batch_id":   args.BatchID,
		"reason":     args.Reason,
		"operations": args.Operations,
	}))

	s.noteMu.Lock()
	defer s.noteMu.Unlock()
	if err := s.requireReady(ctx); err != nil {
		return batchOrganizeNotesResult{}, err
	}
	if err := s.checkMachineWriter(ctx, actor); err != nil {
		return batchOrganizeNotesResult{}, err
	}

	var result batchOrganizeNotesResult
	var updated []storedNote
	replayed := false
	instance, author := s.Settings.Memos.InstanceID, s.Settings.Memos.User

	err := transactionContext(ctx, s.state, func(tx *sql.Tx) error {
		var savedHash, savedResponse string
		err := tx.QueryRowContext(ctx, `SELECT request_hash, response_json FROM mcp_batch_writes
			WHERE instance_id=? AND user_name=? AND actor_id=? AND idempotency_key=?`,
			instance, author, actor.ID, args.IdempotencyKey).Scan(&savedHash, &savedResponse)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if err == nil {
			if savedHash != requestHash {
				return idempotencyConflict()
			}
			if err := json.Unmarshal([]byte(savedResponse), &result); err != nil {
				return err
			}
			replayed = true
			return nil
		}

		batchID := args.BatchID
		if batchID == "" {
			batchID = newID()
		}
		result = batchOrganizeNotesResult{
			BatchID:  batchID,
			Total:    len(args.Operations),
			Results:  []batchOrganizeItemResult{},
			Failures: []batchOrganizeFailure{},
		}
		for _, item := range args.Operations {
			if !memoPattern.MatchString(item.Name) || !validSourceHash(item.SourceHash) || !validReason(item.Reason) {
				result.Failures = append(result.Failures, batchFailureFromError(item.Name, invalidMCPWrite()))
				continue
			}
			prepared, err := prepareOrganizeOp(item.State, item.AddTags, item.RemoveTags)
			if err != nil {
				result.Failures = append(result.Failures, batchFailureFromError(item.Name, err))
				continue
			}
			notes, err := s.readNativeNotesFrom(ctx, tx, "name=?", []any{item.Name})
			if err != nil {
				return err
			}
			if len(notes) == 0 || notes[0].State == "DELETED" {
				result.Failures = append(result.Failures, batchFailureFromError(item.Name, missingNote()))
				continue
			}
			before := notes[0]
			if before.SourceHash != item.SourceHash {
				result.Failures = append(result.Failures, batchFailureFromError(item.Name, sourceChanged()))
				continue
			}
			after, changed, err := applyOrganizeOp(&before, prepared)
			if err != nil {
				result.Failures = append(result.Failures, batchFailureFromError(item.Name, err))
				continue
			}
			if changed {
				after.UpdateTime = nativeNoteTime()
				refreshNativeHash(&after)
				if err := s.writeNativeNote(ctx, tx, &after); err != nil {
					return err
				}
				reason := args.Reason
				if item.Reason != "" {
					reason = item.Reason
				}
				revision := noteRevisionWrite{
					Actor:            actor,
					ActorKind:        "mcp",
					Operation:        "organize",
					Before:           &before,
					mcpWriteMetadata: mcpWriteMetadata{BatchID: batchID, Reason: reason},
				}
				if err := s.recordNoteRevision(ctx, tx, revision, after); err != nil {
					return err
				}
				updated = append(updated, after)
				result.Changed++
			}
			result.Succeeded++
			result.Results = append(result.Results, batchOrganizeItemResult{
				Name:       after.Name,
				SourceHash: after.SourceHash,
				State:      after.State,
				Revision:   after.Revision,
				Changed:    changed,
			})
		}
		result.Failed = len(result.Failures)
		payload, err := json.Marshal(result)
		if err != nil {
			return err
		}
		_, err = tx.ExecContext(ctx, `INSERT INTO mcp_batch_writes
			(instance_id,user_name,actor_id,idempotency_key,request_hash,batch_id,response_json,created_at)
			VALUES(?,?,?,?,?,?,?,?)`,
			instance, author, actor.ID, args.IdempotencyKey, requestHash, batchID, string(payload), nowText())
		return err
	})
	if err != nil {
		return batchOrganizeNotesResult{}, err
	}
	if !replayed && len(updated) > 0 {
		if err := s.publishNativeNotes(ctx, updated); err != nil {
			return batchOrganizeNotesResult{}, err
		}
	}
	return result, nil
}

func (s *Store) editMCPNote(ctx context.Context, actor machineAccess, args editNoteArgs) (mcpNoteVersion, error) {
	return s.mutateMCPNote(ctx, actor, args.mcpWriteMetadata, "edit", args.Name, args.SourceHash, func(note *storedNote) error {
		if args.Content != note.Content {
			note.Tags = mergePreservedTags(note.Tags, nativeTags(note.Content), nativeTags(args.Content), nil, nil)
			note.Content = args.Content
		}
		return nil
	})
}

func restoreRevisionNote(note *storedNote, snapshot revisionSnapshot, force bool) {
	if snapshot.Operation == "create" {
		softDeleteNative(note)
		note.UpdateTime = nativeNoteTime()
		refreshNativeHash(note)
		return
	}
	note.Content, note.State, note.Tags, note.Files = snapshot.Content, snapshot.State, snapshot.Tags, snapshot.Files
	note.DeletedFrom, note.DeletedAt = sql.NullString{}, sql.NullString{}
	if force {
		note.UpdateTime = nativeNoteTime()
		refreshNativeHash(note)
	} else {
		note.UpdateTime, note.SourceHash = snapshot.UpdateTime, snapshot.SourceHash
		note.ContentHash = hashBytes([]byte(note.Content))
	}
}
