//go:build !windows

package desktop

import "os"

func replaceSettingsFile(temp, path string) error {
	return os.Rename(temp, path)
}
