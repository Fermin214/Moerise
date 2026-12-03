# Windows 桌面应用

从 Moerise Release 下载 `moerise_<版本>_windows_amd64.zip` 并完整解压到任意目录。双击 `Moerise.exe` 打开桌面应用。同目录的 `moerise-cli.exe` 用于检查配置、备份、恢复和其他 Core 运维命令。

如果 Windows SmartScreen 弹出「Windows 已保护你的电脑」，确认 ZIP 来自 Moerise 官方 GitHub Release 后，选择「更多信息」→「仍要运行」。应用使用 [Microsoft Edge WebView2 Evergreen Runtime](https://developer.microsoft.com/microsoft-edge/webview2/#download-section)。如果应用提示缺失或无法启动 WebView2，请从微软页面安装或修复对应 Windows 架构的 Evergreen Runtime，再打开 Moerise。

## 首次打开

- **在本机直接使用**。直接进入随笔工作区，初次打开会出现隐私统计欢迎页，统计默认关闭。关闭欢迎页即可开始写作。
- **连接已有 Moerise 服务器**。输入 HTTPS Origin，例如 `https://notes.example.com`，然后使用该实例的账号登录。笔记保存在服务器，桌面应用只维护此模式所需的桌面配置和 WebView2 浏览器资料。

Moerise 记住上次选择。在系统托盘打开「切换资料源」可改用另一种模式或更换服务器。本机数据在切换后继续保存在数据目录。服务器首次加载失败时可重试、更换地址或切回本机。写作过程中断网时，工作区留在原页，恢复网络后可继续提交。

## 快捷键与托盘

- 在其他软件中按 `Ctrl+Alt+M`，可唤起 Moerise 并聚焦写作框。托盘「启用 Ctrl+Alt+M 快捷键」控制开关。
- 关闭主窗口会隐藏到托盘。本机模式的 Core 继续运行，Android 仍可同步。单击或双击托盘图标可恢复窗口。
- 「在浏览器中打开」会打开所选资料源。本机模式使用一次性引导链接进入工作区，远程模式沿用系统浏览器自身的登录会话。
- 从托盘选择「退出 Moerise」会关闭本机服务。存在未保存草稿、已选附件或在途提交时，应用会询问是否继续编辑。

## 数据目录、备份与恢复

托盘「打开数据目录」指向 `%LOCALAPPDATA%\Moerise`。

| 文件或目录 | 内容 |
| --- | --- |
| `desktop.json` | 资料源、远程地址和快捷键开关 |
| `config.json` | 本机 Core 的地址、密钥和数据路径 |
| `state\` | 权威笔记数据库、附件和迁移快照 |
| `index\` | 可重建的检索索引 |
| `webview2\` | 登录会话、浏览器偏好和桌面写作缓存 |
| `logs\` | 本机 Core 日志 |

运行维护命令前，从托盘退出 Moerise，等待本机 Core 排空并释放写锁。在解压目录打开命令提示符，执行对应命令。备份输出目录和恢复时的安全副本目录必须尚未存在。

```bat
moerise-cli.exe backup --config "%LOCALAPPDATA%\Moerise\config.json" --output "D:\MoeriseBackups\notes"
moerise-cli.exe restore --config "%LOCALAPPDATA%\Moerise\config.json" --source "D:\MoeriseBackups\notes" --safety-backup "D:\MoeriseBackups\before-restore"
```

**单独备份 `config.json`**，保留状态加密密钥和配置中的数据路径，并妥善保管副本。换机恢复时，将 `config.json` 放回 Moerise 数据目录，并根据新机器的绝对路径调整 `state_dir` 和 `index_dir`。更多操作见[运行与恢复](OPERATIONS.md)。

## 让 Android 连接本机模式

1. 在 Windows 托盘退出 Moerise。运行 `moerise-cli.exe reset-password --config "%LOCALAPPDATA%\Moerise\config.json" --username owner`，为本机账号设定手机登录用的密码。重置密码会撤销此前的登录会话。
2. 保留 `config.json` 中现有的 `web.public_origin` 回环地址。使用 Cloudflare Tunnel、HTTPS 反向代理或 Tailscale Serve，将 HTTPS 入口代理到该回环地址。代理保留外部请求的 `Host`，并传入单个 `X-Forwarded-Proto: https`。
3. 将手机要访问的 HTTPS Origin 加入 `config.json` 的 `web.extra_origins`，例如 `["https://notes.example.com"]`。重新打开桌面版，切到本机模式，在 Android 中填写该 HTTPS 地址并以 `owner` 登录。

Android 通常只允许一个 VPN 应用处于活动状态。已有 VPN 必须保持连接时，可使用 Cloudflare Tunnel 的公网 HTTPS 主机名或有可信证书的公网 HTTPS 反向代理，手机通过普通 HTTPS 访问。使用 Tailscale Serve 的私有地址时，手机需要使用 Tailscale 作为当前活动 VPN。

## 从源码打包

在 Windows AMD64 的仓库根目录安装 Web 构建依赖，构建 Web，再运行打包脚本。脚本会从解压目录运行 CLI 冒烟检查，生成的 ZIP 位于 `build/`。

```bat
npm --prefix web ci --omit=dev
npm --prefix web run build
python -B scripts/release/windows_package.py
```

`cmd/moerise-desktop/resources/` 保存从 Web 品牌图生成的 `Moerise.ico` 和 Per-Monitor V2 DPI manifest。更新任一资源后，使用下列命令重生成随 Go 链接的资源文件。

```bat
go run github.com/akavel/rsrc@v0.10.2 -arch amd64 -manifest cmd/moerise-desktop/resources/Moerise.manifest -ico cmd/moerise-desktop/resources/Moerise.ico -o cmd/moerise-desktop/resources_windows_amd64.syso
```

导航拦截、导航结果和新窗口处理通过 Wails v3.1.0 窗口的 WebView2 COM 接口接入。升级 Wails 时，在 Windows 验证首启、外链、附件预览、下载和首导失败后的重试。

在安装了 WebView2 Runtime 的交互式 Windows 桌面上，可从仓库根目录用 PowerShell 执行原生回归，检查工作区和附件预览的渲染器恢复、页内锚点、预览窗关闭和托盘退出。

```powershell
$env:MOERISE_TEST_WEBVIEW2 = "1"
go test -p 2 -parallel 2 -run '^TestNativeDesktopLifecycle$' -count=1 -timeout=90s ./cmd/moerise-desktop
Remove-Item Env:MOERISE_TEST_WEBVIEW2
```
