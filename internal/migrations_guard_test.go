package moerise

import (
	"fmt"
	"sort"
	"strings"
	"testing"
)

func TestReleasedMigrationsImmutable(t *testing.T) {
	released := map[string]map[string]string{
		"state": {
			"001": "28c2c934736d1d267256ac4a8f58a7554ed3680c85078e24575766851833339c",
			"002": "85fc85a3a4e3505fcf9d0fab8aedf6c9d7b9c8cc2434d88414c8befcb386bb05",
			"003": "e54c884901bdccc8c07bafb22bb1126c04f67968bd5db6aa82292209021b46b5",
			"004": "418e90fcd4c645abcfd84ccaa0049ad01539f329a5b5900329098a974853efff",
			"005": "b00def967947daa59b6a195b5a88c61dda23969b19a06c26864d327e45007eba",
			"006": "d078941d85c40d5fb0c7577244b84173400fa85faa4b2b6110c3b5cc0477aa6d",
			"007": "0dd208335f1caec4b2ef32bf873866867f1dc50c4914584b47fc0fc457c03b81",
			"008": "6d86463a2b3414af7731370fccfae8f0fcff75c139dad8745575f7c7c2c4a913",
			"009": "031114a23638a393240161d3ca52984e873abed9d8eeeb5dc5167ee08033e623",
			"010": "2c96eecfe66f90ddd83b1e060b99b6a419c87e9911792e84a3300cfe84074f92",
			"011": "30fc278ad4645bccad573d3f6e2c6d9e55ad3d0a7b531acc8cb47947f1bc7f46",
			"012": "1c31ed216122c2690e24219050f7507e2c1075d3ed80c5018e2bf835fc9772a0",
			"013": "76762c5f07d7aa100122b029d222f8af72b520b6db2477e5a7a47d72e481ec5c",
			"014": "3a2673cf91c35b069dbd27d7b13edfdc9064669c439b98d694c8f4cff1bda692",
			"015": "fa0f907d6fa6702a400e14f0dee12af82974f50799e5dc725662d25e5ee513ef",
		},
		"index": {
			"001": "2322b64d453ca9b20165bfa11b024f54ac716f6fd0e965118ce4685560eb92e3",
			"002": "c7f6bbaec4164f9a190ee1d3396cbddb3345c7a6e925c2d8baf71b391999d14e",
			"003": "8d6ecdd9be3f9cfe8004b444da348352d0abaecb440117f0155b426c99f50221",
			"004": "2e5087b59133577627dacc1a795484313916b2e7278337bec3738591f140e45f",
			"005": "87c17d519aac776f5dbcc87240cfdced79ff1047a1989dfc45d1089a15942313",
			"006": "47160f40672b0c1269acb46f2aa571cd4804225d746db6711b3e062cb391cc18",
		},
	}

	for kind, expected := range released {
		entries, err := migrations.ReadDir("migrations/" + kind)
		if err != nil {
			t.Fatalf("read %s migrations: %v", kind, err)
		}
		var versions []string
		for _, entry := range entries {
			if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".sql") {
				continue
			}
			versions = append(versions, strings.TrimSuffix(entry.Name(), ".sql"))
		}
		sort.Strings(versions)
		for i, version := range versions {
			want := fmt.Sprintf("%03d", i+1)
			if version != want {
				t.Errorf("%s migration sequence gap: got %s, want %s", kind, version, want)
			}
		}
		for version, wantSum := range expected {
			body, err := migrationSQL(kind, version)
			if err != nil {
				t.Errorf("missing released %s migration %s: %v", kind, version, err)
				continue
			}
			if got := hashBytes(body); got != wantSum {
				t.Errorf("released %s migration %s changed: got %s, want %s", kind, version, got, wantSum)
			}
		}
	}
}
