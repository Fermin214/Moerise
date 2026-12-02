package moerise

import (
	"context"
	"errors"
	"net/http"
	"time"
)

func isMapRead(r *http.Request) bool {
	return r.URL.Path == "/api/app/v1/map" && r.Method == http.MethodGet
}

func (a *ClientAPI) mapRoute(r *http.Request) (any, int, error) {
	if r.URL.Path == "/api/app/v1/map/rebuild" {
		if r.Method != http.MethodPost {
			return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
		}
		err := a.app.Map.Rebuild(r.Context())
		return map[string]string{"status": "queued"}, http.StatusAccepted, err
	}
	if r.Method != http.MethodGet {
		return nil, 0, failure("METHOD_NOT_ALLOWED", "Method Not Allowed", 405, false)
	}
	snapshot, err := a.app.Map.snapshotAt(r.Context(), time.Now())
	if errors.Is(err, context.Canceled) {
		err = failure("MAP_REQUEST_CANCELED", "Map request was canceled", 503, true)
	}
	if err != nil {
		return nil, 0, err
	}
	return snapshot.body, http.StatusOK, nil
}
