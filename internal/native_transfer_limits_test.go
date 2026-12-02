package moerise

import (
	"archive/zip"
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestNativeImportPreviewEnforcesDirectoryAndTextLimits(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	api := NewClientAPI(app)
	for _, test := range []struct {
		name, format, filename, message string
		size, entries, comment          int
	}{
		{name: "entry count", format: "flomo", entries: maxTransferEntries + 1, message: "more than 20000 entries"},
		{name: "central directory bytes", entries: 260, comment: 65535, message: "central directory exceeds 16 MiB"},
		{name: "manifest", filename: "manifest.json", size: maxTransferManifest + 1, message: "manifest.json exceeds the 8 MiB text limit"},
		{name: "flomo in ZIP", filename: "notes.html", size: maxTransferHTML + 1, message: "notes.html exceeds the 32 MiB text limit"},
		{name: "bare flomo", format: "flomo", size: maxTransferHTML + 1, message: "flomo HTML exceeds the 32 MiB text limit"},
		{name: "Markdown", filename: "notes.md", size: maxTransferMarkdown + 1, message: "notes.md exceeds the 4 MiB text limit"},
	} {
		t.Run(test.name, func(t *testing.T) {
			file, err := os.Create(filepath.Join(t.TempDir(), "import"))
			if err != nil {
				t.Fatal(err)
			}
			defer file.Close()
			if test.entries == 0 && test.filename == "" {
				if err := file.Truncate(int64(test.size)); err != nil {
					t.Fatal(err)
				}
			} else {
				archive := zip.NewWriter(file)
				comment := strings.Repeat("x", test.comment)
				for index := range test.entries {
					_, err := archive.CreateHeader(&zip.FileHeader{Name: fmt.Sprintf("file-%d", index), Comment: comment})
					if err != nil {
						t.Fatal(err)
					}
				}
				if test.filename != "" {
					entry, err := archive.Create(test.filename)
					if err != nil {
						t.Fatal(err)
					}
					chunk := bytes.Repeat([]byte("x"), 64<<10)
					for remaining := test.size; remaining > 0; remaining -= len(chunk) {
						if _, err := entry.Write(chunk[:min(remaining, len(chunk))]); err != nil {
							t.Fatal(err)
						}
					}
				}
				if err := archive.Close(); err != nil {
					t.Fatal(err)
				}
			}
			if _, err := file.Seek(0, io.SeekStart); err != nil {
				t.Fatal(err)
			}
			request := httptest.NewRequest("POST", "/api/app/v1/import/preview?format="+test.format, file)
			_, _, err = api.previewImport(httptest.NewRecorder(), request, &SessionIdentity{})
			var serviceErr *ServiceError
			if !errors.As(err, &serviceErr) || serviceErr.Code != "IMPORT_INVALID" || serviceErr.Status != 422 ||
				!strings.Contains(serviceErr.Message, test.message) {
				t.Fatalf("preview error = %v, want %q", err, test.message)
			}
		})
	}
}

func TestNativeImportPreflightsZIP64Directory(t *testing.T) {
	var buffer bytes.Buffer
	writer := zip.NewWriter(&buffer)
	if _, err := writer.Create("note.md"); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	end := buffer.Len() - 22
	eocd := bytes.Clone(buffer.Bytes()[end:])
	order := binary.LittleEndian
	var zip64 [76]byte
	order.PutUint32(zip64[:], 0x06064b50)
	order.PutUint64(zip64[4:], 44)
	order.PutUint64(zip64[24:], 1)
	order.PutUint64(zip64[32:], 1)
	order.PutUint64(zip64[40:], uint64(order.Uint32(eocd[12:])))
	order.PutUint64(zip64[48:], uint64(order.Uint32(eocd[16:])))
	order.PutUint32(zip64[56:], 0x07064b50)
	order.PutUint64(zip64[64:], uint64(end))
	order.PutUint32(zip64[72:], 1)
	order.PutUint16(eocd[10:], 0xffff)
	buffer.Truncate(end)
	buffer.Write(zip64[:])
	buffer.Write(eocd)
	if err := checkTransferDirectory(bytes.NewReader(buffer.Bytes()), int64(buffer.Len())); err != nil {
		t.Fatalf("preflight rejected valid ZIP64: %v", err)
	}
	if archive, err := zip.NewReader(bytes.NewReader(buffer.Bytes()), int64(buffer.Len())); err != nil || len(archive.File) != 1 {
		t.Fatalf("archive/zip rejected ZIP64 fixture: %v", err)
	}
	order.PutUint64(buffer.Bytes()[end+32:], maxTransferEntries+1)
	if err := checkTransferDirectory(bytes.NewReader(buffer.Bytes()), int64(buffer.Len())); err == nil ||
		!strings.Contains(err.Error(), "more than 20000 entries") {
		t.Fatalf("oversized ZIP64 preflight error = %v", err)
	}
}

func TestNativeImportPreviewEnforcesStructureAndMetadataLimits(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	api := NewClientAPI(app)
	const moeriseManifest = `{"format":2,"kind":"moerise-zip","instance_id":"export-source","author_id":"users/owner"}`
	const memosManifest = `{"format":"memos-export","formatVersion":"1.0","scope":{"user":{"username":"owner"}}}`
	var manyNotes strings.Builder
	manyNotes.WriteByte('[')
	for index := range maxTransferEntries + 1 {
		if index > 0 {
			manyNotes.WriteByte(',')
		}
		fmt.Fprintf(&manyNotes, `{"name":"memos/n%d","relations":[],"extras":{}}`, index)
	}
	manyNotes.WriteByte(']')
	var svgTag strings.Builder
	svgTag.WriteString("<g")
	for index := range maxFlomoHTMLTokens/10 + 1 {
		svgTag.WriteString(" x")
		svgTag.WriteString(strconv.FormatInt(int64(index), 36))
	}
	svgTag.WriteString("></g>")
	for _, test := range []struct {
		name, format, manifest, member, content, message string
	}{
		{name: "bare flomo tokens", format: "flomo", content: strings.Repeat("<br>", maxFlomoHTMLTokens+1),
			message: "flomo HTML exceeds the 200000-token or attribute limit"},
		{name: "ZIP flomo tokens", format: "flomo", member: "notes.html", content: strings.Repeat("<br>x", maxFlomoHTMLTokens/2+1),
			message: "flomo HTML exceeds the 200000-token or attribute limit"},
		{name: "SVG title attributes", format: "flomo", member: "notes.html",
			content: "<svg><title>" + strings.Repeat(svgTag.String(), 10) + "</title></svg>",
			message: "flomo HTML exceeds the 200000-token or attribute limit"},
		{name: "Moerise metadata bytes", manifest: moeriseManifest, member: "metadata/notes.json",
			content: "[" + strings.Repeat(" ", maxTransferMetadata) + "]", message: "metadata/notes.json exceeds the 8 MiB text limit"},
		{name: "Moerise metadata entries", manifest: moeriseManifest, member: "metadata/notes.json",
			content: manyNotes.String(), message: "Moerise note metadata contains more than 20000 records"},
		{name: "Moerise relation nodes", manifest: moeriseManifest, member: "metadata/notes.json",
			content: `[{"name":"memos/relation","relations":[{"nested":[` +
				strings.Repeat("{},", maxTransferRelationTokens/2) + `{}]}],"extras":{}}]`,
			message: "memos/relation: note relations exceed the 20000-token limit"},
		{name: "Memos metadata bytes", manifest: memosManifest, member: "memos/note.json",
			content: "{" + strings.Repeat(" ", maxMemosNoteMetadata) + "}", message: "memos/note.json exceeds the 1 MiB text limit"},
		{name: "Memos attachments", manifest: memosManifest, member: "memos/note.json",
			content: `{"Attachments":[` + strings.Repeat("{},", maxMemosNoteItems) + `{}]}`,
			message: "attachments: Memos note metadata contains more than 2000 items"},
		{name: "Memos relations", manifest: memosManifest, member: "memos/note.json",
			content: `{"relations":[` + strings.Repeat("{},", maxMemosNoteItems) + `{}]}`,
			message: "relations: Memos note metadata contains more than 2000 items"},
	} {
		t.Run(test.name, func(t *testing.T) {
			var payload io.Reader = strings.NewReader(test.content)
			if test.member != "" {
				var buffer bytes.Buffer
				archive := zip.NewWriter(&buffer)
				for name, content := range map[string]string{"manifest.json": test.manifest, test.member: test.content} {
					if name == "manifest.json" && content == "" {
						continue
					}
					entry, err := archive.Create(name)
					if err != nil {
						t.Fatal(err)
					}
					if _, err := io.WriteString(entry, content); err != nil {
						t.Fatal(err)
					}
				}
				if err := archive.Close(); err != nil {
					t.Fatal(err)
				}
				payload = &buffer
			}
			request := httptest.NewRequest("POST", "/api/app/v1/import/preview?format="+test.format, payload)
			_, _, err := api.previewImport(httptest.NewRecorder(), request, &SessionIdentity{})
			var serviceErr *ServiceError
			if !errors.As(err, &serviceErr) || serviceErr.Code != "IMPORT_INVALID" || serviceErr.Status != 422 ||
				!strings.Contains(serviceErr.Message, test.message) {
				t.Fatalf("preview error = %v, want %q", err, test.message)
			}
		})
	}
}

func TestNativeImportPreviewLimitsUniqueFlomoNotesAcrossArchive(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	var payload bytes.Buffer
	archive := zip.NewWriter(&payload)
	for member := range 2 {
		entry, err := archive.Create(fmt.Sprintf("notes-%d.html", member))
		if err != nil {
			t.Fatal(err)
		}
		for index := range maxTransferEntries/2 + 1 {
			if _, err := fmt.Fprintf(entry, `<div class="memo" data-id="n%d-%d"><p class="content">note</p></div>`, member, index); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	api := NewClientAPI(app)
	request := httptest.NewRequest("POST", "/api/app/v1/import/preview?format=flomo", &payload)
	_, _, err := api.previewImport(httptest.NewRecorder(), request, &SessionIdentity{})
	var serviceErr *ServiceError
	if !errors.As(err, &serviceErr) || serviceErr.Code != "IMPORT_INVALID" || serviceErr.Status != 422 ||
		serviceErr.Message != "flomo export contains more than 20000 unique notes" {
		t.Fatalf("preview error = %v", err)
	}
}

func TestNativeExportReportsLegacyMarkdownBeyondImportLimit(t *testing.T) {
	app := openTestApp(t, nativeTestSettings(t))
	setup := accountSetup{Username: "owner", Password: "local-test-credential"}
	if err := app.Store.claimLocalAccount(t.Context(), setup); err != nil {
		t.Fatal(err)
	}
	session, _, err := app.localSessions.Login(t.Context(), setup.Username, setup.Password)
	if err != nil {
		t.Fatal(err)
	}
	note, _, err := app.Records.Create(t.Context(), "legacy-note", CreateNote{Content: "旧导入笔记"})
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := app.Records.Create(t.Context(), "short-note", CreateNote{Content: "仍可导出的短笔记"}); err != nil {
		t.Fatal(err)
	}
	if _, err := app.Store.state.ExecContext(t.Context(), "UPDATE notes SET content=? WHERE name=?",
		strings.Repeat("x", maxTransferMarkdown), note.Name); err != nil {
		t.Fatal(err)
	}
	api := NewClientAPI(app)
	for _, endpoint := range []string{"/api/app/v1/export", "/api/app/v1/export?check=1"} {
		response := clientCall(api, http.MethodGet, endpoint, "", &http.Cookie{Name: api.cookieName(), Value: session}, "", "")
		var result struct {
			Error ServiceError `json:"error"`
		}
		if response.Code != 422 || response.Header().Get("Content-Disposition") != "" ||
			!strings.HasPrefix(response.Header().Get("Content-Type"), "application/json") ||
			json.NewDecoder(response.Body).Decode(&result) != nil ||
			result.Error.Code != "EXPORT_LIMIT_EXCEEDED" || !strings.Contains(result.Error.Message, note.Name) ||
			!strings.Contains(result.Error.Message, "backup and restore") {
			t.Fatalf("export failure = %d, %s, %+v", response.Code, response.Header(), result)
		}
	}
}
