package desktop

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	moerise "moerise/internal"
)

type SourceMode string

const (
	LocalMode   SourceMode = "local"
	RemoteMode  SourceMode = "remote"
	CloseToTray            = "tray"
	CloseToQuit            = "quit"
)

type Settings struct {
	Mode          SourceMode                `json:"mode"`
	RemoteOrigin  string                    `json:"remote_origin,omitempty"`
	DisableHotkey bool                      `json:"disable_hotkey,omitempty"`
	CloseAction   string                    `json:"close_action,omitempty"`
	Window        *WindowGeometry           `json:"window,omitempty"`
	LAN           *moerise.DesktopLANConfig `json:"lan,omitempty"`
}

func (settings Settings) validated() (Settings, error) {
	switch settings.Mode {
	case "", LocalMode, RemoteMode:
	default:
		return Settings{}, errors.New("使用方式无效")
	}
	if settings.RemoteOrigin != "" || settings.Mode == RemoteMode {
		origin, err := ValidateRemoteOrigin(settings.RemoteOrigin)
		if err != nil {
			return Settings{}, err
		}
		settings.RemoteOrigin = origin
	}
	switch settings.CloseAction {
	case "", CloseToTray, CloseToQuit:
	default:
		return Settings{}, errors.New("关闭窗口的选项无效")
	}
	if settings.Window != nil && !settings.Window.validSize() {
		settings.Window = nil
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
