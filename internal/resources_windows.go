package moerise

import (
	"unsafe"

	"golang.org/x/sys/windows"
)

type memoryStatusEx struct {
	length, load                                       uint32
	totalPhys, availPhys, totalPageFile, availPageFile uint64
	totalVirtual, availVirtual, availExtendedVirtual   uint64
}

func platformPhysicalMemory() int64 {
	proc := windows.NewLazySystemDLL("kernel32.dll").NewProc("GlobalMemoryStatusEx")
	status := memoryStatusEx{length: uint32(unsafe.Sizeof(memoryStatusEx{}))}
	ok, _, _ := proc.Call(uintptr(unsafe.Pointer(&status)))
	if ok == 0 {
		return 0
	}
	return int64(status.totalPhys)
}

func platformTimeZone() string {
	proc := windows.NewLazySystemDLL("icu.dll").NewProc("ucal_getDefaultTimeZone")
	if proc.Find() != nil {
		return ""
	}
	zone := make([]uint16, 128)
	var status int32
	length, _, _ := proc.Call(uintptr(unsafe.Pointer(&zone[0])), uintptr(len(zone)), uintptr(unsafe.Pointer(&status)))
	if status > 0 || length >= uintptr(len(zone)) {
		return ""
	}
	return windows.UTF16ToString(zone[:length])
}
