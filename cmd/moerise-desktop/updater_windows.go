package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"github.com/wailsapp/wails/v3/pkg/application"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"

	"moerise/cmd/moerise-desktop/internal/desktop"
	moerise "moerise/internal"
)

type desktopUpdateState struct {
	Status        string `json:"status"`
	LatestVersion string `json:"latestVersion"`
	Progress      int    `json:"progress"`
	ReleaseURL    string `json:"releaseUrl"`
	Error         string `json:"error"`
}

type pendingDesktopUpdate struct {
	target, staging string
	gate            windows.Handle
}

func desktopUpdateClient() *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = func(request *http.Request) (*url.URL, error) {
		proxy, err := http.ProxyFromEnvironment(request)
		if proxy != nil || err != nil {
			return proxy, err
		}
		for _, name := range []string{"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy"} {
			if os.Getenv(name) != "" {
				return nil, nil
			}
		}
		return windowsUpdateProxy(request.URL)
	}
	return &http.Client{Transport: transport}
}

func windowsUpdateProxy(target *url.URL) (*url.URL, error) {
	key, err := registry.OpenKey(registry.CURRENT_USER, `Software\Microsoft\Windows\CurrentVersion\Internet Settings`, registry.QUERY_VALUE)
	if err != nil {
		return nil, nil
	}
	defer key.Close()
	enabled, _, _ := key.GetIntegerValue("ProxyEnable")
	if enabled == 0 {
		return nil, nil
	}
	bypass, _, _ := key.GetStringValue("ProxyOverride")
	host := strings.ToLower(target.Hostname())
	for rule := range strings.SplitSeq(strings.ToLower(bypass), ";") {
		rule = strings.TrimSpace(rule)
		if rule == "<local>" && !strings.Contains(host, ".") {
			return nil, nil
		}
		if matched, _ := path.Match(rule, host); matched {
			return nil, nil
		}
	}
	server, _, _ := key.GetStringValue("ProxyServer")
	if strings.Contains(server, "=") {
		configured := server
		server = ""
		for entry := range strings.SplitSeq(configured, ";") {
			scheme, value, _ := strings.Cut(entry, "=")
			if strings.EqualFold(strings.TrimSpace(scheme), target.Scheme) {
				server = strings.TrimSpace(value)
				break
			}
		}
	}
	server = strings.TrimSpace(server)
	if server == "" {
		return nil, nil
	}
	if !strings.Contains(server, "://") {
		server = "http://" + server
	}
	return url.Parse(server)
}

func (host *desktopHost) stopUpdateNotice() {
	if host.updateNotice != nil {
		host.updateNotice.Stop()
		host.updateNotice = nil
	}
}

func (host *desktopHost) publishUpdate(status string, err error) {
	host.stopUpdateNotice()
	host.update.Status, host.update.Error = status, ""
	if err != nil {
		host.update.Error = err.Error()
	}
	label := "检查更新"
	enabled := true
	switch status {
	case "checking":
		label, enabled = "正在检查更新…", false
	case "current":
		var notice *time.Timer
		notice = time.AfterFunc(5*time.Second, func() {
			application.InvokeAsync(func() {
				if !host.closing.Load() && host.updateNotice == notice {
					host.publishUpdate("", nil)
				}
			})
		})
		host.updateNotice = notice
	case "available":
		label = "更新到 " + host.update.LatestVersion
	case "downloading":
		label, enabled = fmt.Sprintf("正在下载（%d%%）", host.update.Progress), false
	case "ready":
		label = "重启以完成更新"
	}
	host.updateMenu.SetLabel(label)
	host.updateMenu.SetEnabled(enabled)
	host.publishDesktopState()
}

func (host *desktopHost) trayUpdate() {
	switch host.update.Status {
	case "available", "ready":
		host.installUpdate(true)
	case "checking", "downloading":
	default:
		host.checkUpdate(true)
	}
}

func (host *desktopHost) checkUpdate(tray bool) {
	if host.updateCancel != nil || host.stagedUpdate != "" || host.closing.Load() {
		return
	}
	host.release = nil
	host.update = desktopUpdateState{ReleaseURL: desktop.ReleasePage}
	ctx, cancel := context.WithCancel(context.Background())
	host.updateCancel = cancel
	host.publishUpdate("checking", nil)
	go func() {
		defer cancel()
		release, err := desktop.CheckLatestRelease(ctx, host.updateClient, "", moerise.Version)
		application.InvokeAsync(func() {
			host.updateCancel = nil
			if host.closing.Load() {
				return
			}
			switch {
			case err != nil:
				host.publishUpdate("error", err)
				if tray {
					host.report(err)
				}
			case release == nil:
				host.publishUpdate("current", nil)
				if tray {
					host.app.Dialog.Info().SetTitle("Moerise").SetMessage("已是最新版本 v" + moerise.Version).Show()
				}
			default:
				host.release = release
				host.update.LatestVersion, host.update.ReleaseURL = "v"+release.Version, release.ReleaseURL
				host.publishUpdate("available", nil)
			}
		})
	}()
}

func (host *desktopHost) installUpdate(tray bool) {
	if !host.ready.Load() || host.updateCancel != nil || host.busy || host.closing.Load() || host.release == nil {
		return
	}
	target := filepath.Dir(host.executable)
	if err := desktop.CheckInstallDirWritable(target); err != nil {
		failure := fmt.Errorf("安装目录不可写，请从发行页面手动更新：%w", err)
		status := "available"
		if host.stagedUpdate != "" {
			status = "ready"
		}
		host.publishUpdate(status, failure)
		if tray {
			dialog := host.app.Dialog.Question().SetTitle("无法安装更新").SetMessage(failure.Error())
			dialog.AddButton("关闭").SetAsDefault().SetAsCancel()
			dialog.AddButton("打开发行页面").OnClick(host.openReleasePage)
			dialog.Show()
		}
		return
	}
	if host.stagedUpdate != "" {
		host.restartForUpdate(target)
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	host.updateCancel = cancel
	host.updateDone = make(chan struct{})
	done, release := host.updateDone, host.release
	host.update.Progress = 0
	host.publishUpdate("downloading", nil)
	go func() {
		defer close(done)
		staging, err := desktop.DownloadAndStage(ctx, host.updateClient, host.paths.Updates, release, func(percent int) {
			application.InvokeAsync(func() {
				if host.update.Status == "downloading" && !host.closing.Load() {
					host.update.Progress = percent
					host.publishUpdate("downloading", nil)
				}
			})
		})
		application.InvokeAsync(func() {
			defer cancel()
			host.updateCancel = nil
			if host.closing.Load() {
				return
			}
			if ctx.Err() != nil && staging != "" {
				_ = os.RemoveAll(staging)
				err = context.Canceled
			}
			if err != nil {
				if errors.Is(err, context.Canceled) {
					err = nil
				}
				host.publishUpdate("available", err)
				if err != nil && tray {
					host.report(err)
				}
				return
			}
			host.stagedUpdate = staging
			host.publishUpdate("ready", nil)
			host.restartForUpdate(target)
		})
	}()
}

func (host *desktopHost) cancelUpdate() {
	if host.update.Status == "downloading" && host.updateCancel != nil {
		host.updateCancel()
	}
}

func (host *desktopHost) openReleasePage() {
	if err := openShell(host.update.ReleaseURL, ""); err != nil {
		host.report(err)
	}
}

func (host *desktopHost) restartForUpdate(target string) {
	host.withLeaveCheck("更新并重启", func() {
		gate, err := acquireUpdateGate(true)
		if err != nil {
			host.publishUpdate("ready", err)
			host.report(err)
			return
		}
		if gate == 0 {
			return
		}
		host.pendingUpdate = &pendingDesktopUpdate{target, host.stagedUpdate, gate}
		host.app.Quit()
	})
}

func acquireUpdateGate(inherit bool) (windows.Handle, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return 0, err
	}
	var security *windows.SecurityAttributes
	if inherit {
		security = &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), InheritHandle: 1}
	}
	name := windows.StringToUTF16Ptr(`Local\MoeriseDesktopUpdate-` + user.User.Sid.String())
	handle, err := windows.CreateMutex(security, false, name)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		_ = windows.CloseHandle(handle)
		return 0, nil
	}
	return handle, err
}

func (update *pendingDesktopUpdate) launch() error {
	parent, err := windows.OpenProcess(windows.SYNCHRONIZE, true, uint32(os.Getpid()))
	if err != nil {
		return err
	}
	defer windows.CloseHandle(parent)
	command := exec.Command(filepath.Join(update.staging, "Moerise.exe"), "--apply-update",
		"--parent-handle", strconv.FormatUint(uint64(parent), 10), "--update-handle", strconv.FormatUint(uint64(update.gate), 10),
		"--target", update.target, "--staging", update.staging)
	command.Dir = update.staging
	command.SysProcAttr = &syscall.SysProcAttr{AdditionalInheritedHandles: []syscall.Handle{syscall.Handle(parent), syscall.Handle(update.gate)}}
	if err := command.Start(); err != nil {
		return err
	}
	_ = command.Process.Release()
	return nil
}

func runUpdateHelper(args []string) int {
	flags := flag.NewFlagSet("apply-update", flag.ContinueOnError)
	parent := flags.Uint64("parent-handle", 0, "")
	gate := flags.Uint64("update-handle", 0, "")
	target := flags.String("target", "", "")
	staging := flags.String("staging", "", "")
	if err := flags.Parse(args); err != nil || flags.NArg() != 0 || *parent == 0 || *gate == 0 ||
		!filepath.IsAbs(*target) || !filepath.IsAbs(*staging) || strings.EqualFold(filepath.Clean(*target), filepath.Clean(*staging)) {
		nativeError(0, "更新接力参数无效。")
		return 1
	}
	err := desktop.ValidateStagedUpdate(*staging)
	parentHandle := windows.Handle(*parent)
	defer windows.CloseHandle(parentHandle)
	wait, waitErr := windows.WaitForSingleObject(parentHandle, 30_000)
	if waitErr != nil || wait != windows.WAIT_OBJECT_0 {
		_ = windows.CloseHandle(windows.Handle(*gate))
		nativeError(0, "无法更新 Moerise，旧进程未退出。")
		return 1
	}
	if err == nil {
		err = desktop.ApplyStagedUpdate(*target, *staging)
	}
	_ = windows.CloseHandle(windows.Handle(*gate))
	if err != nil {
		nativeError(0, "无法更新 Moerise。\n\n"+err.Error())
	}
	if restartErr := restartDesktop(*target); restartErr != nil {
		nativeError(0, "无法重新打开 Moerise。\n\n"+restartErr.Error())
		return 1
	}
	if err != nil {
		return 1
	}
	return 0
}

func restartDesktop(target string) error {
	command := exec.Command(filepath.Join(target, "Moerise.exe"))
	command.Dir = target
	if err := command.Start(); err != nil {
		return err
	}
	_ = command.Process.Release()
	return nil
}
