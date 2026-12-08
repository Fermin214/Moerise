package desktop

import (
	"errors"
	"os"
	"time"

	"golang.org/x/sys/windows"
)

func renameUpdateFile(source, destination string) error {
	deadline := time.Now().Add(5 * time.Second)
	for delay := 50 * time.Millisecond; ; delay = min(delay*2, 250*time.Millisecond) {
		err := os.Rename(source, destination)
		if time.Now().After(deadline) || !(errors.Is(err, windows.ERROR_SHARING_VIOLATION) ||
			errors.Is(err, windows.ERROR_LOCK_VIOLATION) || errors.Is(err, windows.ERROR_ACCESS_DENIED)) {
			return err
		}
		time.Sleep(delay)
	}
}
