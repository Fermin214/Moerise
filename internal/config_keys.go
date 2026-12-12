package moerise

import (
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"

	"github.com/gofrs/flock"
)

const instanceKeysFile = "instance-keys.json"

var missingStateKey = errors.New("encrypted state requires its original state encryption key; restore MOERISE_STATE_ENCRYPTION_KEY or instance-keys.json from a backup")

type instanceKeys struct {
	Version            int    `json:"version"`
	CursorSecret       string `json:"cursor_secret,omitempty"`
	StateEncryptionKey string `json:"state_encryption_key,omitempty"`
}

func readInstanceKeys(directory string) (instanceKeys, error) {
	path := filepath.Join(directory, instanceKeysFile)
	info, err := os.Lstat(path)
	if err != nil {
		return instanceKeys{}, err
	}
	if !info.Mode().IsRegular() || runtime.GOOS != "windows" && info.Mode().Perm()&0077 != 0 {
		return instanceKeys{}, fmt.Errorf("%s must be a private regular file (0600)", path)
	}
	file, err := os.Open(path)
	if err != nil {
		return instanceKeys{}, err
	}
	defer file.Close()
	var keys instanceKeys
	if err := strictJSON(file, &keys); err != nil || keys.Version != 1 || keys.CursorSecret == "" && keys.StateEncryptionKey == "" {
		return instanceKeys{}, fmt.Errorf("invalid managed keys in %s", path)
	}
	if keys.CursorSecret != "" {
		key, err := base64.RawURLEncoding.DecodeString(keys.CursorSecret)
		if err != nil || len(key) != 32 {
			return instanceKeys{}, fmt.Errorf("invalid cursor secret in %s", path)
		}
	}
	if keys.StateEncryptionKey != "" {
		if _, err := stateEncryptionKey(keys.StateEncryptionKey); err != nil {
			return instanceKeys{}, fmt.Errorf("invalid state encryption key in %s", path)
		}
	}
	return keys, nil
}

func (keys instanceKeys) apply(settings *Settings) {
	if settings.CursorSecret == "" {
		settings.CursorSecret = keys.CursorSecret
	}
	if settings.Web.StateEncryptionKey == "" {
		settings.Web.StateEncryptionKey = keys.StateEncryptionKey
	}
}

func lockInstanceKeys(directory string) (*flock.Flock, error) {
	if err := os.MkdirAll(directory, 0700); err != nil {
		return nil, err
	}
	lock := flock.New(filepath.Join(directory, ".instance-keys.lock"))
	if err := lock.Lock(); err != nil {
		return nil, err
	}
	return lock, nil
}

func (s *Settings) resolveInstanceKeys(persist bool) error {
	if s.CursorSecret != "" && s.Web.StateEncryptionKey != "" {
		return nil
	}
	keys, err := readInstanceKeys(s.StateDir)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	resolved := *s
	keys.apply(&resolved)
	if !persist {
		if _, err := resolved.fillMissingKeys(&keys); err != nil {
			return err
		}
		keys.apply(&resolved)
		*s = resolved
		return nil
	}
	if resolved.CursorSecret != "" && resolved.Web.StateEncryptionKey != "" {
		*s = resolved
		return nil
	}
	lock, err := lockInstanceKeys(s.StateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	keys, err = readInstanceKeys(s.StateDir)
	first := errors.Is(err, os.ErrNotExist)
	if err != nil && !first {
		return err
	}
	keys.apply(s)
	changed, err := s.fillMissingKeys(&keys)
	if err != nil || !changed {
		return err
	}
	path := filepath.Join(s.StateDir, instanceKeysFile)
	install := os.Rename
	if first {
		install = os.Link
	}
	if err := writePrivateJSON(path, keys, install); err != nil {
		return err
	}
	keys.apply(s)
	fmt.Fprintf(os.Stderr, "Instance keys saved in %s. Keep them with your Moerise backups.\n", path)
	return nil
}

func (s *Settings) fillMissingKeys(keys *instanceKeys) (bool, error) {
	if s.CursorSecret != "" && s.Web.StateEncryptionKey != "" {
		return false, nil
	}
	if s.Web.StateEncryptionKey == "" {
		encrypted, err := stateContainsCiphertext(filepath.Join(s.StateDir, "state.sqlite3"))
		if err != nil {
			return false, err
		}
		if encrypted {
			return false, missingStateKey
		}
		keys.StateEncryptionKey = base64.StdEncoding.EncodeToString(randBytes32())
	}
	if s.CursorSecret == "" {
		keys.CursorSecret = base64.RawURLEncoding.EncodeToString(randBytes32())
	}
	keys.Version = 1
	return true, nil
}

func writePrivateJSON(path string, value any, install func(string, string) error) error {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".private-json-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	encoder := json.NewEncoder(file)
	encoder.SetIndent("", "  ")
	if err := errors.Join(encoder.Encode(value), file.Sync(), file.Close()); err != nil {
		return err
	}
	return install(file.Name(), path)
}

func stateContainsCiphertext(path string) (bool, error) {
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		return false, nil
	} else if err != nil {
		return false, err
	}
	db, err := openDBWithOptions(path, "FULL", true, false, 1)
	if err != nil {
		return false, err
	}
	defer db.Close()
	for _, item := range [][2]string{{"product_settings", "ciphertext"}, {"bot_inbox", "body"}, {"channel_events", "payload"}, {"client_sessions", "refresh_ciphertext"}} {
		exists, err := hasTable(db, item[0])
		if err != nil {
			return false, err
		}
		if exists {
			var encrypted bool
			if err := db.QueryRow("SELECT EXISTS(SELECT 1 FROM " + item[0] + " WHERE " + item[1] + " IS NOT NULL)").Scan(&encrypted); err != nil || encrypted {
				return encrypted, err
			}
		}
	}
	return false, nil
}

func hasTable(db *sql.DB, name string) (bool, error) {
	var exists bool
	err := db.QueryRow(`SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?)`, name).Scan(&exists)
	return exists, err
}
