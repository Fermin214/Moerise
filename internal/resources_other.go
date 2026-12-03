//go:build !windows

package moerise

func platformPhysicalMemory() int64 { return 0 }

func platformTimeZone() string { return "" }
