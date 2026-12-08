package moerise

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"strconv"
	"strings"
)

type noteMutation struct {
	Step       int    `json:"step"`
	Checkpoint string `json:"checkpoint"`
	Pending    string `json:"pending,omitempty"`
}

type noteMutationStep struct {
	Kind string
	Name string
	File CreateAttachment
}

func mutationFingerprint(memo *Memo, step noteMutationStep, input UpdateNote, expected bool) string {
	copy := *memo
	copy.SourceHash, copy.ContentHash, copy.UpdateTime = "", "", ""
	copy.Attachments = slices.Clone(memo.Attachments)
	switch step.Kind {
	case "add":
		if !expected {
			copy.Attachments = slices.DeleteFunc(copy.Attachments, func(raw map[string]any) bool { return raw["name"] == step.Name })
		}
	case "remove":
		if expected {
			copy.Attachments = slices.DeleteFunc(copy.Attachments, func(raw map[string]any) bool { return raw["name"] == step.Name })
		}
	case "memo":
		if input.Content != nil {
			if expected {
				copy.Content = *input.Content
			}
			copy.Tags = nil
		}
		if expected && input.State != "" {
			copy.State = input.State
		}
	}
	return hashBytes(canonicalJSON(copy))
}

func mutationApplied(memo *Memo, step noteMutationStep, input UpdateNote, pending string) bool {
	if step.Kind == "add" && !slices.ContainsFunc(memo.Attachments, func(raw map[string]any) bool {
		return raw["name"] == step.Name && raw["memo"] == memo.Name &&
			raw["filename"] == step.File.Filename && raw["type"] == step.File.Type
	}) {
		return false
	}
	if step.Kind == "remove" && hasAttachment(memo, step.Name) {
		return false
	}
	return mutationFingerprint(memo, step, input, false) == pending
}

func migratedLegacyMemo(note storedNote) (*Memo, error) {
	var raw map[string]any
	decoder := json.NewDecoder(strings.NewReader(note.Extras))
	decoder.UseNumber()
	if err := decoder.Decode(&raw); err != nil || raw == nil {
		return nil, sourceChanged()
	}
	raw["content"] = note.Content
	memo, err := normalizeMemo(raw)
	if err != nil || memo.SourceHash != note.SourceHash {
		return nil, sourceChanged()
	}
	return &memo, nil
}

func (s *Store) legacyAttachmentNames(key string, files []CreateAttachment) ([]string, error) {
	records := RecordService{Store: s}
	names := make([]string, len(files))
	for position := range files {
		name, exists, err := records.existingAttachmentName(key, position)
		if err != nil {
			return nil, err
		}
		if !exists {
			name = s.nativeAttachmentName(key, position)
		}
		names[position] = name
	}
	return names, nil
}

func (s *Store) nativeAttachmentName(key string, position int) string {
	return "attachments/" + derivedID(s.Settings.CursorSecret, "attachment", s.Settings.Memos.InstanceID,
		s.Settings.Memos.User, key, strconv.Itoa(position))
}

func (s *Store) resumeLegacyAttachments(note *storedNote, names []string, files []CreateAttachment, completed int) ([]storedAttachment, []string, error) {
	linked := make([]storedAttachment, 0, len(files))
	var keys []string
	for position, file := range files {
		name := names[position]
		index := slices.IndexFunc(note.Files, func(saved storedAttachment) bool { return saved.Name == name })
		if index >= 0 {
			saved := note.Files[index]
			if saved.Filename != file.Filename || saved.MediaType != file.Type {
				return nil, keys, sourceChanged()
			}
			linked = append(linked, saved)
			continue
		}
		if position < completed {
			return nil, keys, sourceChanged()
		}
		saved, err := s.saveNativeAttachment(name, note.UpdateTime, file)
		if err != nil {
			return nil, keys, err
		}
		note.Files = append(note.Files, saved)
		linked = append(linked, saved)
		keys = append(keys, saved.Key)
	}
	return linked, keys, nil
}

func legacyUpdateRemaining(note storedNote, input UpdateNote, files []CreateAttachment, names []string, checkpoint sql.NullString) (UpdateNote, int, error) {
	journal := noteMutation{Checkpoint: input.SourceHash}
	if checkpoint.Valid && (json.Unmarshal([]byte(checkpoint.String), &journal) != nil || !validSourceHash(journal.Checkpoint)) {
		return input, 0, sourceChanged()
	}
	steps := make([]noteMutationStep, 0, len(files)+1+len(input.RemoveAttachments))
	for position, file := range files {
		steps = append(steps, noteMutationStep{Kind: "add", Name: names[position], File: file})
	}
	hasMemoStep := input.Content != nil || input.State != ""
	if hasMemoStep {
		steps = append(steps, noteMutationStep{Kind: "memo"})
	}
	firstRemoval := len(steps)
	for _, name := range input.RemoveAttachments {
		steps = append(steps, noteMutationStep{Kind: "remove", Name: name})
	}
	if journal.Step < 0 || journal.Step > len(steps) || (journal.Step == len(steps) && journal.Pending != "") {
		return input, 0, sourceChanged()
	}
	completed := journal.Step
	if note.SourceHash != journal.Checkpoint {
		if journal.Pending == "" {
			return input, 0, sourceChanged()
		}
		memo, err := migratedLegacyMemo(note)
		if err != nil || !mutationApplied(memo, steps[journal.Step], input, journal.Pending) {
			return input, 0, sourceChanged()
		}
		completed++
	}
	if hasMemoStep && completed > len(files) {
		input.Content, input.State = nil, ""
	}
	input.RemoveAttachments = input.RemoveAttachments[max(0, completed-firstRemoval):]
	return input, min(completed, len(files)), nil
}

func (s *Store) finishLegacyCreation(ctx context.Context, note *storedNote, key, hash string, input CreateNote) (Note, int, error) {
	if _, err := migratedLegacyMemo(*note); err != nil || note.Content != input.Content || note.Visibility != "PRIVATE" {
		return Note{}, 0, sourceChanged()
	}
	names, err := s.legacyAttachmentNames(key, input.Attachments)
	if err != nil {
		return Note{}, 0, err
	}
	previousTime := note.UpdateTime
	note.UpdateTime = nativeNoteTime()
	files, keys, err := s.resumeLegacyAttachments(note, names, input.Attachments, 0)
	if err == nil {
		if len(keys) != 0 {
			refreshNativeHash(note)
		} else {
			note.UpdateTime = previousTime
		}
		err = s.writeNativeMutation(ctx, note, key, hash, note.Name, files)
	}
	if err != nil {
		return Note{}, 0, errors.Join(err, s.collectAttachmentBlobs(context.WithoutCancel(ctx), keys))
	}
	result := note.memo().Note(s.Settings)
	result.AttachmentReceipts, err = buildAttachmentReceipts(func(position int) (string, error) {
		return names[position], nil
	}, key, attachmentDigests(input.Attachments, nil), result.Attachments)
	return result, 200, err
}
