package desktop

import (
	"archive/zip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const releaseBase = "https://github.com/Fermin214/Moerise/releases"
const releaseAPI = "https://api.github.com/repos/Fermin214/Moerise/releases"
const ReleasePage = releaseBase + "/latest"
const maxUpdateBytes = 512 << 20

const desktopExecutable = "Moerise.exe"

var updateFiles = [...]string{"moerise-cli.exe", "LICENSE", "MEMOS-LICENSE", "WINDOWS.md", "THIRD-PARTY-NOTICES.txt", desktopExecutable}
var releaseTag = regexp.MustCompile(`^v([0-9]+)\.([0-9]+)\.([0-9]+)$`)
var assetDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)

type UpdateRelease struct {
	Version, ReleaseURL string
	archiveURL, digest  string
	size                int64
}

func parseVersion(tag string) ([3]uint64, error) {
	var parts [3]uint64
	matched := releaseTag.FindStringSubmatch(tag)
	if matched == nil {
		return parts, fmt.Errorf("无效的版本号 %q", tag)
	}
	for index, part := range matched[1:] {
		number, err := strconv.ParseUint(part, 10, 64)
		if err != nil {
			return parts, fmt.Errorf("无效的版本号 %q", tag)
		}
		parts[index] = number
	}
	return parts, nil
}

func newerVersion(remote, current string) (bool, error) {
	next, err := parseVersion(remote)
	if err != nil {
		return false, err
	}
	installed, err := parseVersion("v" + current)
	if err != nil {
		return false, err
	}
	for index, part := range next {
		if part != installed[index] {
			return part > installed[index], nil
		}
	}
	return false, nil
}

func CheckLatestRelease(ctx context.Context, client *http.Client, endpoint, current string) (*UpdateRelease, error) {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if endpoint != "" {
		return checkReleaseAPI(ctx, client, endpoint, current, "")
	}
	checker := *client
	checker.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	response, err := releaseRequest(ctx, &checker, ReleasePage, current, "")
	if err != nil {
		return nil, err
	}
	response.Body.Close()
	if response.StatusCode < 300 || response.StatusCode >= 400 {
		return nil, fmt.Errorf("检查更新失败（HTTP %d）", response.StatusCode)
	}
	location, err := response.Location()
	const tagPath = "/Fermin214/Moerise/releases/tag/"
	if err != nil || !strings.HasPrefix(location.Path, tagPath) || location.String() != "https://github.com"+location.Path {
		return nil, errors.New("正式版本查询重定向地址不受信任")
	}
	tag := strings.TrimPrefix(location.Path, tagPath)
	if newer, err := newerVersion(tag, current); err != nil || !newer {
		return nil, err
	}
	version := tag[1:]
	name := windowsUpdateName(version)
	archiveURL := releaseBase + "/download/" + tag + "/" + name
	checker.CheckRedirect = updateRedirect
	checksum, err := releaseRequest(ctx, &checker, archiveURL+".sha256", current, "")
	if err != nil {
		return nil, err
	}
	defer checksum.Body.Close()
	if checksum.StatusCode == http.StatusNotFound {
		checker.CheckRedirect = func(request *http.Request, via []*http.Request) error {
			if request.URL.Scheme != "https" || request.URL.Host != "api.github.com" || request.URL.User != nil || len(via) >= 10 {
				return errors.New("正式版本查询重定向地址不受信任或重定向次数过多")
			}
			return nil
		}
		return checkReleaseAPI(ctx, &checker, releaseAPI+"/tags/"+tag, current, tag)
	}
	if checksum.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("检查更新失败（HTTP %d）", checksum.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(checksum.Body, 512))
	if err != nil {
		return nil, err
	}
	digest, filename, found := strings.Cut(strings.TrimSuffix(string(body), "\n"), "  ")
	if !found || filename != name || !assetDigest.MatchString(digest) {
		return nil, errors.New("Windows 更新包 SHA-256 摘要文件无效")
	}
	return &UpdateRelease{Version: version, ReleaseURL: location.String(), archiveURL: archiveURL, digest: digest}, nil
}

func windowsUpdateName(version string) string {
	return "moerise_" + version + "_windows_amd64.zip"
}

func releaseRequest(ctx context.Context, client *http.Client, endpoint, current, accept string) (*http.Response, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, err
	}
	if accept != "" {
		request.Header.Set("Accept", accept)
	}
	request.Header.Set("User-Agent", "Moerise-Desktop/"+current)
	return client.Do(request)
}

func checkReleaseAPI(ctx context.Context, client *http.Client, endpoint, current, expectedTag string) (*UpdateRelease, error) {
	response, err := releaseRequest(ctx, client, endpoint, current, "application/vnd.github+json")
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("检查更新失败（HTTP %d）", response.StatusCode)
	}
	var release struct {
		Tag        string `json:"tag_name"`
		Draft      bool   `json:"draft"`
		Prerelease bool   `json:"prerelease"`
		Assets     []struct {
			Name   string `json:"name"`
			URL    string `json:"browser_download_url"`
			Digest string `json:"digest"`
			Size   int64  `json:"size"`
		} `json:"assets"`
	}
	if err := json.NewDecoder(response.Body).Decode(&release); err != nil {
		return nil, err
	}
	if release.Draft || release.Prerelease || expectedTag != "" && release.Tag != expectedTag {
		return nil, errors.New("更新源未返回正式版本")
	}
	if newer, err := newerVersion(release.Tag, current); err != nil || !newer {
		return nil, err
	}
	version := release.Tag[1:]
	for _, asset := range release.Assets {
		if asset.Name != windowsUpdateName(version) {
			continue
		}
		download, err := url.Parse(asset.URL)
		digest, hasDigest := strings.CutPrefix(asset.Digest, "sha256:")
		if err != nil || !allowedUpdateURL(download) || !hasDigest || !assetDigest.MatchString(digest) || asset.Size <= 0 || asset.Size > maxUpdateBytes {
			return nil, errors.New("Windows 更新包缺少有效的下载地址、大小或 SHA-256 摘要")
		}
		return &UpdateRelease{Version: version, ReleaseURL: releaseBase + "/tag/" + release.Tag,
			archiveURL: asset.URL, size: asset.Size, digest: digest}, nil
	}
	return nil, errors.New("正式版本缺少 Windows 更新包")
}

func allowedUpdateURL(address *url.URL) bool {
	host := strings.ToLower(address.Hostname())
	return address.Scheme == "https" && address.User == nil &&
		(host == "github.com" || strings.HasSuffix(host, ".githubusercontent.com"))
}

func updateRedirect(request *http.Request, via []*http.Request) error {
	if !allowedUpdateURL(request.URL) || len(via) >= 10 {
		return errors.New("更新包重定向地址不受信任或重定向次数过多")
	}
	return nil
}

func DownloadAndStage(ctx context.Context, client *http.Client, updates string, release *UpdateRelease, progress func(int)) (string, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, release.archiveURL, nil)
	if err != nil {
		return "", err
	}
	if !allowedUpdateURL(request.URL) {
		return "", errors.New("更新包下载地址不受信任")
	}
	downloader := *client
	downloader.CheckRedirect = updateRedirect
	if err := os.MkdirAll(updates, 0700); err != nil {
		return "", err
	}
	path := filepath.Join(updates, "download-"+release.Version+".zip.part")
	defer os.Remove(path)
	if err := downloadArchive(&downloader, request, path, release, progress); err != nil {
		return "", err
	}
	staging := filepath.Join(updates, "staging-"+release.Version)
	if err := os.Mkdir(staging, 0700); err != nil {
		return "", err
	}
	if err := extractUpdate(ctx, path, staging); err != nil {
		_ = os.RemoveAll(staging)
		return "", err
	}
	return staging, nil
}

func downloadArchive(client *http.Client, request *http.Request, path string, release *UpdateRelease, progress func(int)) error {
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("下载更新失败（HTTP %d）", response.StatusCode)
	}
	size := release.size
	if response.ContentLength >= 0 {
		if response.ContentLength == 0 || response.ContentLength > maxUpdateBytes || size > 0 && size != response.ContentLength {
			return errors.New("更新包大小不匹配")
		}
		size = response.ContentLength
	}
	limit := int64(maxUpdateBytes)
	if size > 0 {
		limit = size
	}
	file, err := os.Create(path)
	if err != nil {
		return err
	}
	hash := sha256.New()
	writer := io.MultiWriter(file, hash)
	var received int64
	var reported time.Time
	var copyErr error
	buffer := make([]byte, 128*1024)
	for {
		n, readErr := response.Body.Read(buffer)
		if n > 0 {
			received += int64(n)
			if received > limit {
				copyErr = errors.New("更新包大小不匹配")
				break
			}
			if _, copyErr = writer.Write(buffer[:n]); copyErr != nil {
				break
			}
			if progress != nil && size > 0 && time.Since(reported) >= 150*time.Millisecond {
				progress(int(float64(received) / float64(size) * 100))
				reported = time.Now()
			}
		}
		if readErr != nil {
			if readErr != io.EOF {
				copyErr = readErr
			}
			break
		}
	}
	if err := errors.Join(copyErr, file.Close()); err != nil {
		return err
	}
	if received == 0 || size > 0 && received != size || hex.EncodeToString(hash.Sum(nil)) != release.digest {
		return errors.New("更新包大小或 SHA-256 摘要不匹配")
	}
	return request.Context().Err()
}

func extractUpdate(ctx context.Context, path, staging string) error {
	archive, err := zip.OpenReader(path)
	if err != nil {
		return err
	}
	defer archive.Close()
	if len(archive.File) != len(updateFiles) {
		return errors.New("Windows 更新包必须包含 6 个发行文件")
	}
	entries := make(map[string]*zip.File, len(updateFiles))
	for _, file := range archive.File {
		entries[file.Name] = file
	}
	for _, name := range updateFiles {
		entry := entries[name]
		if entry == nil || !entry.Mode().IsRegular() || entry.UncompressedSize64 == 0 {
			return fmt.Errorf("更新包缺少有效的 %s", name)
		}
	}
	if entries[desktopExecutable].CRC32 == entries["moerise-cli.exe"].CRC32 {
		return errors.New("桌面程序和命令行程序必须不同")
	}
	for _, name := range updateFiles {
		if err := ctx.Err(); err != nil {
			return err
		}
		entry, err := entries[name].Open()
		if err != nil {
			return err
		}
		err = extractUpdateFile(entry, filepath.Join(staging, name), name)
		entry.Close()
		if err != nil {
			return err
		}
	}
	return ctx.Err()
}

func extractUpdateFile(entry io.Reader, path, name string) error {
	if strings.HasSuffix(name, ".exe") {
		var header [2]byte
		if _, err := io.ReadFull(entry, header[:]); err != nil || string(header[:]) != "MZ" {
			return fmt.Errorf("%s 不是 Windows 可执行文件", name)
		}
		entry = io.MultiReader(strings.NewReader("MZ"), entry)
	}
	return writeUpdateFile(path, entry)
}

func writeUpdateFile(path string, source io.Reader) error {
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	_, err = io.Copy(file, source)
	if err := errors.Join(err, file.Close()); err != nil {
		_ = os.Remove(path)
		return err
	}
	return nil
}

func CheckInstallDirWritable(target string) error {
	file, err := os.CreateTemp(target, ".moerise-update-probe-*")
	if err != nil {
		return err
	}
	return errors.Join(file.Close(), os.Remove(file.Name()))
}

func ValidateStagedUpdate(staging string) error {
	for _, name := range updateFiles {
		info, err := os.Lstat(filepath.Join(staging, name))
		if err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
			return fmt.Errorf("暂存的更新包缺少有效的 %s", name)
		}
	}
	return nil
}

func ApplyStagedUpdate(target, staging string) error {
	return applyStagedUpdate(target, staging, renameUpdateFile)
}

func applyStagedUpdate(target, staging string, rename func(string, string) error) (result error) {
	type replacement struct {
		path     string
		backedUp bool
	}
	var prepared []string
	var replaced []replacement
	defer func() {
		for _, path := range prepared {
			_ = os.Remove(path + ".moerise-new")
		}
		for index := len(replaced) - 1; index >= 0; index-- {
			item := replaced[index]
			if result == nil {
				if item.backedUp {
					_ = os.Remove(item.path + ".moerise-old")
				}
			} else if item.backedUp {
				result = errors.Join(result, rename(item.path+".moerise-old", item.path))
			} else if err := os.Remove(item.path); !errors.Is(err, os.ErrNotExist) {
				result = errors.Join(result, err)
			}
		}
	}()
	for _, name := range updateFiles {
		path := filepath.Join(target, name)
		if err := copyUpdateFile(filepath.Join(staging, name), path+".moerise-new"); err != nil {
			return err
		}
		prepared = append(prepared, path)
	}
	for _, path := range prepared {
		err := rename(path, path+".moerise-old")
		if err != nil && (!errors.Is(err, os.ErrNotExist) || filepath.Base(path) == desktopExecutable) {
			return err
		}
		replaced = append(replaced, replacement{path, err == nil})
		if err := rename(path+".moerise-new", path); err != nil {
			return err
		}
	}
	return nil
}

func copyUpdateFile(source, destination string) error {
	file, err := os.Open(source)
	if err != nil {
		return err
	}
	defer file.Close()
	return writeUpdateFile(destination, file)
}

func CleanupUpdateArtifacts(target, updates string) {
	file, err := os.Open(filepath.Join(target, desktopExecutable))
	if err != nil {
		return
	}
	var header [2]byte
	_, err = io.ReadFull(file, header[:])
	file.Close()
	if err != nil || string(header[:]) != "MZ" {
		return
	}
	for _, name := range updateFiles {
		_ = os.Remove(filepath.Join(target, name+".moerise-old"))
		_ = os.Remove(filepath.Join(target, name+".moerise-new"))
	}
	entries, _ := os.ReadDir(updates)
	for _, entry := range entries {
		name := entry.Name()
		if strings.HasPrefix(name, "staging-") || strings.HasSuffix(name, ".part") {
			_ = os.RemoveAll(filepath.Join(updates, name))
		}
	}
}
