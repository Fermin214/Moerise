//go:build windows

package main

import (
	"log/slog"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/w32"

	"moerise/cmd/moerise-desktop/internal/desktop"
)

const windowGeometryTimer = 0x4d47

func (host *desktopHost) restoreWindow() {
	var primary desktop.WindowBounds
	var others []desktop.WindowBounds
	for _, screen := range host.app.Screen.GetAll() {
		work := desktop.WindowBounds(screen.WorkArea)
		if screen.IsPrimary {
			primary = work
		} else {
			others = append(others, work)
		}
	}
	placement := desktop.RestoreWindow(host.settings.Window, primary, others)
	host.savedSettings = host.settings
	host.windowPlacement = placement
	if primary.Width > 0 && primary.Height > 0 {
		host.window.SetBounds(application.Rect(placement.Bounds))
	}
}

func (host *desktopHost) revealWindow() {
	if host.shown || host.closing.Load() {
		return
	}
	host.shown = true
	if host.firstFrameTimer != nil {
		host.firstFrameTimer.Stop()
	}
	maximized := host.windowPlacement.Maximized
	host.window.Show()
	if maximized {
		host.window.Maximise()
	}
	host.windowPlacementReady = true
}

func (host *desktopHost) savePreferences(next desktop.Settings) error {
	host.settingsMu.Lock()
	defer host.settingsMu.Unlock()
	next.Window = host.savedSettings.Window
	if err := desktop.SaveSettings(host.paths.DesktopConfig, next); err != nil {
		return err
	}
	host.savedSettings = next
	return nil
}

func (host *desktopHost) recordWindow(hwnd uintptr) bool {
	if !host.windowPlacementReady || hwnd == 0 || w32.IsWindowMinimised(hwnd) || host.window.IsFullscreen() {
		return false
	}
	next := host.windowPlacement
	next.Maximized = w32.IsWindowMaximised(hwnd)
	if !next.Maximized {
		bounds := desktop.WindowBounds(host.window.Bounds())
		if bounds.Width > 0 && bounds.Height > 0 {
			next.Bounds = bounds
		}
	}
	changed := next != host.windowPlacement
	host.windowPlacement = next
	return changed
}

func (host *desktopHost) flushWindowGeometry() {
	if !host.windowPlacementReady {
		return
	}
	hwnd := uintptr(host.window.NativeWindow())
	if hwnd == 0 {
		return
	}
	w32.KillTimer(w32.HWND(hwnd), windowGeometryTimer)
	host.recordWindow(hwnd)
	host.settingsMu.Lock()
	defer host.settingsMu.Unlock()
	next := host.savedSettings
	geometry := host.windowPlacement.Geometry()
	if saved := next.Window; saved != nil && saved.X != nil && saved.Y != nil &&
		saved.Width == geometry.Width && saved.Height == geometry.Height &&
		*saved.X == *geometry.X && *saved.Y == *geometry.Y && saved.Maximized == geometry.Maximized {
		return
	}
	next.Window = geometry
	if err := desktop.SaveSettings(host.paths.DesktopConfig, next); err != nil {
		slog.Error("保存窗口位置和尺寸", "error", err)
		return
	}
	host.savedSettings = next
}

func (host *desktopHost) hideWindow() {
	host.flushWindowGeometry()
	host.window.Hide()
}
