package moerise

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestClientSourceReadCanceledWhileWaitingForSettings(t *testing.T) {
	api, _ := clientFixture(t)
	api.app.runtimeMu.Lock()
	defer api.app.runtimeMu.Unlock()
	for _, deadline := range []bool{false, true} {
		ctx, cancel := context.WithCancel(t.Context())
		if deadline {
			ctx, cancel = context.WithDeadline(t.Context(), time.Now().Add(-time.Second))
		}
		cancel()
		r := httptest.NewRequest(http.MethodGet, "/api/app/v1/tags", nil).WithContext(ctx)
		w := httptest.NewRecorder()
		api.ServeHTTP(w, r)
		want := "LIVE_LIST_CANCELED"
		if deadline {
			want = "LIVE_LIST_LIMIT"
		}
		if w.Code != 503 || !strings.Contains(w.Body.String(), want) || strings.Contains(w.Body.String(), `"tags"`) {
			t.Fatalf("resource wait escaped budget: %d %s", w.Code, w.Body.String())
		}
	}
}

func TestClientSourceReadCancelsIndexConnectionWait(t *testing.T) {
	for _, path := range []string{"/notes", "/tags"} {
		for _, deadline := range []bool{false, true} {
			t.Run(path+map[bool]string{false: "/cancel", true: "/deadline"}[deadline], func(t *testing.T) {
				api, _ := clientFixture(t)
				cookie, _ := settingsSession(t, api)
				refreshIndexMemo(t, api.app.Store, rawMemo("one", "original"))
				readerDB := api.app.Store.indexReader()
				readerDB.SetMaxOpenConns(1)
				defer readerDB.SetMaxOpenConns(4)
				connection, err := readerDB.Conn(t.Context())
				if err != nil {
					t.Fatal(err)
				}
				defer connection.Close()
				ctx, cancel := context.WithCancel(t.Context())
				if deadline {
					cancel()
					ctx, cancel = context.WithTimeout(t.Context(), 100*time.Millisecond)
				}
				defer cancel()
				r := httptest.NewRequest("GET", "/api/app/v1"+path, nil).WithContext(ctx)
				r.AddCookie(cookie)
				w := httptest.NewRecorder()
				done := make(chan struct{})
				go func() { api.ServeHTTP(w, r); close(done) }()
				if !deadline {
					time.Sleep(25 * time.Millisecond)
					cancel()
				}
				<-ctx.Done()
				select {
				case <-done:
				case <-time.After(500 * time.Millisecond):
					connection.Close()
					<-done
					t.Fatal("canceled request kept waiting for the index connection")
				}
				want := "LIVE_LIST_CANCELED"
				if deadline {
					want = "LIVE_LIST_LIMIT"
				}
				if w.Code != 503 || !strings.Contains(w.Body.String(), want) {
					t.Fatalf("index wait escaped request cancellation: %d %s", w.Code, w.Body.String())
				}
			})
		}
	}
}
