package moerise

import (
	"bytes"
	"io"
	"strings"
	"sync"
	"testing"
)

func TestNativeConcurrentRecordsUseOneResource(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	input := CreateNote{Content: "one note"}
	type receipt struct {
		note   Note
		status int
		err    error
	}
	const attempts = 8
	results := make(chan receipt, attempts)
	var workers sync.WaitGroup
	for range attempts {
		workers.Go(func() {
			note, status, err := app.Records.Create(t.Context(), "shared-key", input)
			results <- receipt{note, status, err}
		})
	}
	workers.Wait()
	close(results)
	created := 0
	var name string
	for result := range results {
		if result.err != nil || result.note.Name == "" || result.note.Revision != 1 || result.note.Content != input.Content ||
			(name != "" && name != result.note.Name) || (result.status != 201 && result.status != 200) {
			t.Fatalf("unexpected receipt: %+v", result)
		}
		name = result.note.Name
		if result.status == 201 {
			created++
		}
	}
	if created != 1 {
		t.Fatalf("created %d notes for one key", created)
	}
	if _, _, err := app.Records.Create(t.Context(), "shared-key", CreateNote{Content: "different"}); errorCode(err) != "IDEMPOTENCY_CONFLICT" {
		t.Fatalf("different request reused the key: %v", err)
	}
}

func TestNativeAttachmentOnlyCreateAndEditReplayAfterRestart(t *testing.T) {
	settings := nativeTestSettings(t)
	app := openTestApp(t, settings)
	ctx := t.Context()
	input := CreateNote{Attachments: []CreateAttachment{{"original.pdf", "application/pdf", []byte("original")}}}
	if _, status, err := app.Records.Create(ctx, "lost-create", input); err != nil || status != 201 {
		t.Fatalf("initial create: %d %v", status, err)
	}
	app.Close()
	app = openTestApp(t, settings)
	note, status, err := app.Records.Create(ctx, "lost-create", input)
	if err != nil || status != 200 || note.Content != "" || note.Revision != 1 || len(note.Attachments) != 1 {
		t.Fatalf("create replay: %+v %d %v", note, status, err)
	}
	fileName := note.Attachments[0]["name"].(string)
	update := UpdateNote{Content: new("edited #tag"), SourceHash: note.SourceHash, RemoveAttachments: []string{fileName}}
	files := []CreateAttachment{{"replacement.pdf", "application/pdf", []byte("replacement")}}
	update.Attachments = &files
	if _, err := app.Notes.Update(ctx, note.Name, "lost-edit", update); err != nil {
		t.Fatal(err)
	}
	app.Close()
	app = openTestApp(t, settings)
	updated, err := app.Notes.Update(ctx, note.Name, "lost-edit", update)
	if err != nil || updated.Content != *update.Content || updated.Revision != 2 || updated.CreateTime != note.CreateTime ||
		len(updated.Attachments) != 1 || updated.Attachments[0]["name"] == fileName {
		t.Fatalf("edit replay: %+v %v", updated, err)
	}
	file, err := (nativeSource{app.Store}).DownloadAttachment(ctx, updated.Attachments[0])
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(file.Content)
	file.Content.Close()
	if err != nil || !bytes.Equal(data, files[0].Content) {
		t.Fatalf("replacement data: %+v %v", file, err)
	}
	conflict := UpdateNote{Content: new("must not overwrite"), SourceHash: note.SourceHash}
	if _, err := app.Notes.Update(ctx, note.Name, "stale-edit", conflict); errorCode(err) != "SOURCE_CHANGED" {
		t.Fatalf("new edit accepted a stale source hash: %v", err)
	}
	conflict.SourceHash = updated.SourceHash
	if _, err := app.Notes.Update(ctx, note.Name, "lost-edit", conflict); errorCode(err) != "IDEMPOTENCY_CONFLICT" {
		t.Fatalf("completed edit key accepted a different request: %v", err)
	}
	stored, err := app.Notes.Get(ctx, note.Name)
	if err != nil || stored.Content != updated.Content || stored.Revision != updated.Revision {
		t.Fatalf("rejected edits changed the saved note: %+v %v", stored, err)
	}
	if err := app.Notes.Delete(ctx, note.Name, note.SourceHash); errorCode(err) != "SOURCE_CHANGED" {
		t.Fatalf("stale delete succeeded: %v", err)
	}
	if err := app.Notes.Delete(ctx, note.Name, updated.SourceHash); err != nil {
		t.Fatal(err)
	}
	if _, _, err := app.Records.Create(ctx, "lost-create", input); errorCode(err) != "SOURCE_NOT_FOUND" {
		t.Fatalf("replay recreated a deleted note: %v", err)
	}
}

func TestNativeAttachmentQuotaRejectsWholeMutation(t *testing.T) {
	settings := nativeTestSettings(t)
	settings.AttachmentQuota = 8
	app := openTestApp(t, settings)
	ctx := t.Context()
	stage := func(name, data string) UploadedAttachmentRef {
		t.Helper()
		upload, err := app.Store.stageAttachment(ctx, name, "text/plain", strings.NewReader(data), nil)
		if err != nil {
			t.Fatal(err)
		}
		return upload.UploadedAttachmentRef
	}
	note, _, err := app.Records.Create(ctx, "fits", CreateNote{Content: "original", UploadedAttachments: []UploadedAttachmentRef{stage("first.txt", "first")}})
	if err != nil {
		t.Fatal(err)
	}
	files := []UploadedAttachmentRef{stage("second.txt", "second")}
	if _, _, err := app.Records.Create(ctx, "too-large", CreateNote{Content: "not saved", UploadedAttachments: files}); errorCode(err) != "ATTACHMENT_QUOTA" {
		t.Fatalf("quota not enforced on create: %v", err)
	}
	update := UpdateNote{Content: new("not saved"), SourceHash: note.SourceHash, UploadedAttachments: files}
	if _, err := app.Notes.Update(ctx, note.Name, "too-large-update", update); errorCode(err) != "ATTACHMENT_QUOTA" {
		t.Fatalf("quota not enforced on update: %v", err)
	}
	actual, err := app.Notes.Get(ctx, note.Name)
	if err != nil || actual.SourceHash != note.SourceHash || actual.Revision != note.Revision || len(actual.Attachments) != 1 {
		t.Fatalf("quota failure changed note: %+v %v", actual, err)
	}
	for _, table := range []string{"notes", "note_attachments", "note_writes"} {
		var count int
		if err := app.Store.state.QueryRow("SELECT count(*) FROM " + table).Scan(&count); err != nil || count != 1 {
			t.Fatalf("quota failure left rows in %s: count=%d err=%v", table, count, err)
		}
	}
	replacement := UpdateNote{SourceHash: note.SourceHash, UploadedAttachments: files, RemoveAttachments: []string{note.AttachmentReceipts[0].Name}}
	if _, err := app.Notes.Update(ctx, note.Name, "replacement", replacement); err != nil {
		t.Fatal(err)
	}
	duplicate := stage("copy.txt", "second")
	if _, _, err := app.Records.Create(ctx, "deduplicate", CreateNote{UploadedAttachments: []UploadedAttachmentRef{duplicate}}); err != nil {
		t.Fatalf("same bytes consumed quota twice: %v", err)
	}
}
