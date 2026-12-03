package moerise

import (
	"io/fs"
	"testing"
)

func TestWindowsPhysicalMemoryBudget(t *testing.T) {
	physical := platformPhysicalMemory()
	if physical <= 0 {
		t.Fatal("GlobalMemoryStatusEx did not return physical memory")
	}
	got := detectResources(func(string) ([]byte, error) { return nil, fs.ErrNotExist })
	if want := min(physical/4, 1024*mebibyte); got.MemoryBytes != want {
		t.Fatalf("memory budget = %d, want %d", got.MemoryBytes, want)
	}
}
