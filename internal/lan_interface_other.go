//go:build !windows

package moerise

import "net"

func physicalLANInterface(device net.Interface) bool {
	return len(device.HardwareAddr) > 0
}
