package moerise

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestClientProtectedAttachmentBoundary(t *testing.T) {
	for _, scenario := range []string{"get", "head", "range", "active-content", "unrelated", "deleted", "invalid-range", "anonymous", "bearer"} {
		t.Run(scenario, func(t *testing.T) {
			api, _ := clientFixture(t)
			rawID, _, err := api.app.localSessions.Login(t.Context(), "owner", "correct")
			if err != nil {
				t.Fatal(err)
			}
			file := CreateAttachment{"picture.png", "image/png", []byte("01234567")}
			if scenario == "active-content" {
				file.Type, file.Filename = "image/svg+xml", "untrusted.svg"
			}
			if scenario == "get" {
				file.Content = imageFixture(t)
			}
			parent := writeTestNote(t, api.app.Store, rawMemo("parent", ""), file)
			method, want := http.MethodGet, 200
			if scenario == "head" {
				method = http.MethodHead
			}
			parentID := "parent"
			if scenario == "unrelated" {
				writeTestNote(t, api.app.Store, rawMemo("other", "unrelated body"))
				parentID, want = "other", 404
			}
			if scenario == "deleted" {
				if err := api.app.Notes.Delete(t.Context(), parent.Name, parent.SourceHash); err != nil {
					t.Fatal(err)
				}
				want = 404
			}
			target := "/api/app/v1/notes/" + parentID + "/" + parent.Files[0].Name + "/content"
			request := httptest.NewRequest(method, "https://notes.example.com"+target, nil)
			if scenario != "anonymous" {
				request.AddCookie(&http.Cookie{Name: api.cookieName(), Value: rawID})
			} else {
				want = 401
			}
			if scenario == "bearer" {
				request.Header.Set("Authorization", "Bearer external")
				want = 403
			}
			if scenario == "range" {
				request.Header.Set("Range", "bytes=2-4")
				want = 206
			}
			if scenario == "invalid-range" {
				request.Header.Set("Range", "bytes=0-1,3-4")
				want = 416
			}
			response := httptest.NewRecorder()
			api.ServeHTTP(response, request)
			if response.Code != want {
				t.Fatalf("status=%d want=%d body=%s", response.Code, want, response.Body.String())
			}
			if want >= 400 {
				if strings.Contains(response.Body.String(), "01234567") {
					t.Fatal("file opened or returned outside the parent/session boundary")
				}
				return
			}
			if response.Header().Get("Cache-Control") != "private, no-store" ||
				response.Header().Get("X-Content-Type-Options") != "nosniff" {
				t.Fatalf("file response headers: %v", response.Header())
			}
			if scenario == "active-content" {
				if response.Header().Get("Content-Type") != "application/octet-stream" ||
					!strings.HasPrefix(response.Header().Get("Content-Disposition"), "attachment;") {
					t.Fatal("active content was served inline")
				}
			}
			if scenario == "head" && response.Body.Len() != 0 {
				t.Fatal("HEAD returned a file body")
			}
			if scenario == "range" && (response.Body.String() != "234" ||
				response.Header().Get("Content-Range") != "bytes 2-4/8") {
				t.Fatal("range was not preserved")
			}
		})
	}
}

func TestClientNoteAttachmentDTO(t *testing.T) {
	note := clientNote(Note{Name: "memos/parent", Attachments: []map[string]any{{
		"name": "attachments/picture", "filename": "picture.png", "type": "image/png",
		"size": "8", "externalLink": "https://internal.example/private", "content": "private",
	}}})
	if len(note.Attachments) != 1 || len(note.Attachments[0]) != 5 ||
		note.Attachments[0]["content_url"] != "/api/app/v1/notes/parent/attachments/picture/content" ||
		note.Attachments[0]["size"] != int64(8) || note.URL != "/notes/parent" {
		t.Fatalf("unexpected browser DTO: %+v", note)
	}
}
