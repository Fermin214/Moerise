package moerise

import (
	"errors"
	"os"
	"path/filepath"
	"sync"
)

const desktopLogLimit = 2 << 20

type desktopLog struct {
	mu        sync.Mutex
	file      *os.File
	path      string
	remaining int
}

func openDesktopLog(dir string) (*desktopLog, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	log := &desktopLog{path: filepath.Join(dir, "core.log")}
	return log, log.open()
}

func (l *desktopLog) open() error {
	file, err := os.OpenFile(l.path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	info, err := file.Stat()
	if err != nil {
		return errors.Join(err, file.Close())
	}
	l.file, l.remaining = file, int(max(0, desktopLogLimit-info.Size()))
	return nil
}

func (l *desktopLog) rotate() error {
	if err := l.file.Close(); err != nil {
		return err
	}
	l.file = nil
	if err := os.Rename(l.path, l.path+".1"); err != nil {
		return errors.Join(err, l.open())
	}
	return l.open()
}

func (l *desktopLog) Write(data []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.file == nil {
		return 0, os.ErrClosed
	}
	written := 0
	for len(data) > 0 {
		if l.remaining == 0 || written == 0 && len(data) > l.remaining && len(data) <= desktopLogLimit {
			if err := l.rotate(); err != nil {
				return written, err
			}
		}
		size, err := l.file.Write(data[:min(len(data), l.remaining)])
		written += size
		l.remaining -= size
		if err != nil {
			return written, err
		}
		data = data[size:]
	}
	return written, nil
}

func (l *desktopLog) Close() error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.file == nil {
		return nil
	}
	err := l.file.Close()
	l.file = nil
	return err
}
