//go:build windows

package main

import (
	"reflect"
	"testing"

	"github.com/wailsapp/wails/v3/pkg/w32"
)

func TestWindowChromeIgnoresRepeatedRestoreDuringResize(t *testing.T) {
	var state windowChromeState
	var queued int
	var sent []bool
	enqueue := func() { queued++ }
	publish := func(maximized bool) { sent = append(sent, maximized) }
	for range 25 {
		state.resize(w32.SIZE_RESTORED, enqueue)
	}
	if queued != 0 {
		t.Fatalf("ordinary resize queued %d updates", queued)
	}
	for range 25 {
		state.resize(w32.SIZE_MAXIMIZED, enqueue)
	}
	state.flush(publish)
	state.resize(w32.SIZE_MINIMIZED, enqueue)
	for range 25 {
		state.resize(w32.SIZE_RESTORED, enqueue)
	}
	state.flush(publish)
	if queued != 2 || !reflect.DeepEqual(sent, []bool{true, false}) {
		t.Fatalf("queued = %d, sent = %v", queued, sent)
	}
}
