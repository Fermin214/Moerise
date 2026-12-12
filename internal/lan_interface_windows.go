package moerise

import (
	"net"
	"strings"

	"golang.org/x/sys/windows"
)

func classifyLANInterface(device net.Interface) (physical, excluded bool) {
	row := windows.MibIfRow2{InterfaceIndex: uint32(device.Index)}
	err := windows.GetIfEntry2Ex(windows.MibIfEntryNormalWithoutStatistics, &row)
	name := strings.ToLower(device.Name + " " + windows.UTF16ToString(row.Description[:]))
	for _, marker := range []string{"vmware", "vmnet", "virtualbox", "host-only", "vethernet", "hyper-v", "wsl", "docker"} {
		if strings.Contains(name, marker) {
			return false, true
		}
	}
	const hardwareInterface = 1
	return err == nil && row.InterfaceAndOperStatusFlags&hardwareInterface != 0 &&
		(row.Type == windows.IF_TYPE_ETHERNET_CSMACD || row.Type == windows.IF_TYPE_IEEE80211), false
}
