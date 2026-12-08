package moerise

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

func DesktopDataDir() (string, error) {
	if runtime.GOOS != "windows" {
		return "", errors.New("an explicit desktop data directory is required outside Windows")
	}
	root := os.Getenv("LOCALAPPDATA")
	if !filepath.IsAbs(root) {
		return "", errors.New("LOCALAPPDATA must specify an absolute path")
	}
	return filepath.Join(root, "Moerise"), nil
}

type DesktopPaths struct {
	Config, DesktopConfig, State, Index, WebView, Logs, Updates string
}

func DesktopDataPaths(root string) (DesktopPaths, error) {
	if root == "" {
		var err error
		root, err = DesktopDataDir()
		if err != nil {
			return DesktopPaths{}, err
		}
	}
	root, err := filepath.Abs(root)
	if err != nil {
		return DesktopPaths{}, err
	}
	return DesktopPaths{
		Config: filepath.Join(root, "config.json"), DesktopConfig: filepath.Join(root, "desktop.json"),
		State: filepath.Join(root, "state"), Index: filepath.Join(root, "index"),
		WebView: filepath.Join(root, "webview2"), Logs: filepath.Join(root, "logs"), Updates: filepath.Join(root, "updates"),
	}, nil
}

func prepareDesktopConfig(paths DesktopPaths) (Settings, net.Listener, error) {
	path, stateDir, indexDir := paths.Config, paths.State, paths.Index
	settings := DefaultSettings()
	content, err := os.ReadFile(path)
	if err == nil {
		restoreConfig := errors.New("desktop configuration is invalid; restore the original config.json")
		if decodeDeploymentSettings(content, &settings) != nil || !settings.Web.Enabled {
			return Settings{}, nil, restoreConfig
		}
		settings.Web.loadExtraOriginsEnvironment()
		if err := settings.Validate(); err != nil {
			return Settings{}, nil, fmt.Errorf("%w: %w", restoreConfig, err)
		}
		stateRel, stateErr := filepath.Rel(stateDir, settings.StateDir)
		indexRel, indexErr := filepath.Rel(indexDir, settings.IndexDir)
		origin, _ := url.Parse(settings.Web.PublicOrigin)
		if stateErr != nil || indexErr != nil || stateRel != "." || indexRel != "." ||
			origin.Scheme != "http" || origin.Hostname() != "127.0.0.1" || origin.Port() == "" {
			return Settings{}, nil, restoreConfig
		}
		listener, err := net.Listen("tcp", origin.Host)
		if err != nil {
			return Settings{}, nil, fmt.Errorf("cannot bind the configured desktop address %s: %w", origin.Host, err)
		}
		return settings, listener, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return Settings{}, nil, fmt.Errorf("cannot read desktop config.json: %w", err)
	}
	if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
		return Settings{}, nil, errors.New("desktop configuration is unreadable; restore the original config.json")
	}
	if _, err := os.Lstat(filepath.Join(stateDir, "state.sqlite3")); err == nil {
		return Settings{}, nil, errors.New("desktop state already exists; restore the original config.json")
	} else if !errors.Is(err, os.ErrNotExist) {
		return Settings{}, nil, err
	}
	listener, err := listenDesktop()
	if err != nil {
		return Settings{}, nil, err
	}
	settings.Web.Enabled = true
	settings.Web.PublicOrigin = "http://" + listener.Addr().String()
	settings.Web.StateEncryptionKey = base64.StdEncoding.EncodeToString(randBytes32())
	settings.CursorSecret = base64.RawURLEncoding.EncodeToString(randBytes32())
	settings.Timezone = desktopTimeZone()
	settings.StateDir, settings.IndexDir = stateDir, indexDir
	persisted := settings
	settings.Web.loadExtraOriginsEnvironment()
	if err := settings.Validate(); err != nil {
		_ = listener.Close()
		return Settings{}, nil, err
	}
	if err := writeDesktopConfig(path, persisted); err != nil {
		_ = listener.Close()
		return Settings{}, nil, err
	}
	return settings, listener, nil
}

func listenDesktop() (net.Listener, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:8787")
	if err == nil {
		return listener, nil
	}
	for port := 18787; port <= 18810; port++ {
		listener, err = net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
		if err == nil {
			return listener, nil
		}
	}
	return nil, fmt.Errorf("no desktop port available on 127.0.0.1 (8787 or 18787–18810): %w", err)
}

func randBytes32() []byte {
	data := make([]byte, 32)
	_, _ = rand.Read(data)
	return data
}

func writeDesktopConfig(path string, settings Settings) error {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".desktop-config-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	config := struct {
		Web          WebConfig `json:"web"`
		CursorSecret string    `json:"cursor_secret"`
		Timezone     string    `json:"timezone"`
		StateDir     string    `json:"state_dir"`
		IndexDir     string    `json:"index_dir"`
	}{settings.Web, settings.CursorSecret, settings.Timezone, settings.StateDir, settings.IndexDir}
	encoder := json.NewEncoder(file)
	encoder.SetIndent("", "  ")
	if err := errors.Join(encoder.Encode(config), file.Sync(), file.Close()); err != nil {
		return err
	}
	return os.Link(file.Name(), path)
}

func desktopTimeZone() string {
	localtime, _ := filepath.EvalSymlinks("/etc/localtime")
	_, linked, _ := strings.Cut(filepath.ToSlash(localtime), "/zoneinfo/")
	configured, _ := os.ReadFile("/etc/timezone")
	for _, name := range []string{os.Getenv("TZ"), platformTimeZone(), time.Local.String(),
		linked, strings.TrimSpace(string(configured)), "Asia/Shanghai", "UTC"} {
		if name != "" && name != "Local" {
			if _, err := time.LoadLocation(name); err == nil {
				return name
			}
		}
	}
	return "UTC"
}
