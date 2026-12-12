package moerise

import (
	"net"

	"golang.org/x/sys/windows"
)

func physicalLANInterface(device net.Interface) bool {
	row := windows.MibIfRow2{InterfaceIndex: uint32(device.Index)}
	if err := windows.GetIfEntry2Ex(windows.MibIfEntryNormalWithoutStatistics, &row); err != nil {
		return false
	}
	const hardwareInterface = 1
	return row.InterfaceAndOperStatusFlags&hardwareInterface != 0 &&
		(row.Type == windows.IF_TYPE_ETHERNET_CSMACD || row.Type == windows.IF_TYPE_IEEE80211)
}
