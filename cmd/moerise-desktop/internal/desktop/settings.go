package desktop

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
)

type SourceMode string

const (
	LocalMode  SourceMode = "local"
	RemoteMode SourceMode = "remote"
)

type Settings struct {
	Mode          SourceMode `json:"mode"`
	RemoteOrigin  string     `json:"remote_origin,omitempty"`
	DisableHotkey bool       `json:"disable_hotkey,omitempty"`
}

func (settings Settings) validated() (Settings, error) {
	switch settings.Mode {
	case "", LocalMode:
		if settings.RemoteOrigin != "" {
			return Settings{}, errors.New("服务器地址只能用于远程模式")
		}
	case RemoteMode:
		origin, err := ValidateRemoteOrigin(settings.RemoteOrigin)
		if err != nil {
			return Settings{}, err
		}
		settings.RemoteOrigin = origin
	default:
		return Settings{}, errors.New("资料源模式无效")
	}
	return settings, nil
}

func LoadSettings(path string) (Settings, error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return Settings{}, nil
	}
	if err != nil {
		return Settings{}, err
	}
	var settings *Settings
	if err := json.Unmarshal(data, &settings); err != nil {
		return Settings{}, err
	}
	if settings == nil {
		return Settings{}, errors.New("桌面配置必须是 JSON 对象")
	}
	return settings.validated()
}

func SaveSettings(path string, settings Settings) error {
	settings, err := settings.validated()
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".desktop-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	encoder := json.NewEncoder(file)
	encoder.SetIndent("", "  ")
	if err := errors.Join(encoder.Encode(settings), file.Sync(), file.Close()); err != nil {
		return err
	}
	return replaceSettingsFile(file.Name(), path)
}
