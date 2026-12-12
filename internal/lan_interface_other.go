//go:build !windows

package moerise

import "net"

func classifyLANInterface(device net.Interface) (physical, excluded bool) {
	return len(device.HardwareAddr) > 0, false
}
