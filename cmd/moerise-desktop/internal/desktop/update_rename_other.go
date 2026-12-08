//go:build !windows

package desktop

import "os"

func renameUpdateFile(source, destination string) error {
	return os.Rename(source, destination)
}
