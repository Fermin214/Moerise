package moerise

import (
	"context"
	"database/sql"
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

func (m mcpWriteMetadata) valid() bool {
	return (m.BatchID == "" || idempotencyPattern.MatchString(m.BatchID)) && len(m.Reason) <= 512 &&
		!strings.ContainsFunc(m.Reason, unicode.IsControl)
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
	add, validAdd := organizeTags(args.AddTags)
	remove, validRemove := organizeTags(args.RemoveTags)
	if !validAdd || !validRemove || (args.State != "" && args.State != "NORMAL" && args.State != "ARCHIVED") ||
		(args.State == "" && len(add)+len(remove) == 0) {
		return mcpNoteVersion{}, invalidMCPWrite()
	}
	for _, tag := range add {
		if slices.Contains(remove, tag) {
			return mcpNoteVersion{}, invalidMCPWrite()
		}
	}
	return s.mutateMCPNote(ctx, actor, args.mcpWriteMetadata, "organize", args.Name, args.SourceHash, func(note *storedNote) error {
		if args.State != "" {
			note.State = args.State
		}
		return applyOrganizeTags(note, add, remove)
	})
}

func (s *Store) editMCPNote(ctx context.Context, actor machineAccess, args editNoteArgs) (mcpNoteVersion, error) {
	if len(args.Content) > 65536 {
		return mcpNoteVersion{}, invalidMCPWrite()
	}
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
