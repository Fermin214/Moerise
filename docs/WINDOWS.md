# Windows 桌面应用

从 Moerise Release 下载 `moerise_<版本>_windows_amd64.zip` 并完整解压到任意目录。双击 `Moerise.exe` 打开桌面应用。同目录的 `moerise-cli.exe` 用于检查配置、备份、恢复和其他 Core 运维命令。

如果 Windows SmartScreen 弹出「Windows 已保护你的电脑」，确认 ZIP 来自 Moerise 官方 GitHub Release 后，选择「更多信息」→「仍要运行」。应用使用 [Microsoft Edge WebView2 Evergreen Runtime](https://developer.microsoft.com/microsoft-edge/webview2/#download-section)。如果应用提示缺失或无法启动 WebView2，请从微软页面安装或修复对应 Windows 架构的 Evergreen Runtime，再打开 Moerise。

## 首次打开

- **本机使用**。笔记保存在这台电脑，随笔工作区可离线使用。首次打开的隐私统计欢迎页默认关闭统计。
- **连接服务器**。在开场页展开地址输入，填写 HTTPS 源地址，例如 `https://notes.example.com`，然后登录或认领实例。远程登录页和认领页的「‹ 更换服务器」与语言选择器位于同一行，返回地址面板时预填原地址，也适用于 `0.5.2` 服务端。

Moerise 记住上次的使用方式和服务器地址。在系统托盘打开「切换使用方式」可改用另一种方式或更换服务器。本机数据在切换后继续保存在数据目录。服务器首次加载失败时可重试、更换地址或切回本机。远程模式会在 WebView2 保存服务端已确认的笔记正文与附件元数据。在缓存会话有效期内，启动时可先浏览和搜索上次同步的笔记，断网时也可重新打开。恢复连接并确认会话后可以继续提交。退出登录或服务器返回会话失效时清空笔记缓存。

## 快捷键与托盘

打开「设置 → 常规 → 桌面应用」可设定关闭窗口时的行为、开关 `Ctrl+Alt+M`、打开数据目录或检查更新；打开「设置 → 账号与数据 → 账号与连接」可切换使用方式（远程模式显示服务器主机名）。关闭行为和快捷键与托盘菜单同步更新。切换使用方式期间若偏好未保存，设置页恢复显示宿主实际采用的值。通过普通浏览器访问时桌面专属项隐藏。连接旧版 Core 时可通过托盘操作这些设置。

- 在其他软件中按 `Ctrl+Alt+M`，可唤起 Moerise 并聚焦写作框。托盘「启用 Ctrl+Alt+M 快捷键」控制开关。点击关闭、最小化或用 `Alt+F4` 关闭到托盘时，窗控先恢复静止态。窗口唤起后移动鼠标到按钮区域可重新触发悬停。
- 主窗口顶部可拖动，双击空白处可切换最大化和还原。附件预览子窗使用 Windows 标题栏。Windows 11 提供原生阴影、圆角与边缘缩放。
- 主窗口首次以 `1240 × 820` 打开，尺寸受显示器工作区限制。移动或缩放后自动保存正常窗口的尺寸和位置，隐藏到托盘或退出前立即保存。再次启动时恢复上次的最大化状态，点击还原可回到记住的正常尺寸。原显示器移除且保存位置已超出可用工作区时，窗口在主屏居中。
- 首次关闭主窗口时可选「最小化到托盘」或「直接退出」，并可勾选「记住我的选择」。托盘「关闭窗口时」可随时修改。隐藏到托盘后，本机 Core 继续运行，Android 仍可同步。单击或双击托盘图标可恢复窗口。
- 「在浏览器中打开」会打开所选工作区。本机模式使用一次性引导链接，远程模式沿用系统浏览器自身的登录会话。
- 从托盘选择「退出 Moerise」会关闭本机服务。存在未保存草稿、已选附件或在途提交时，应用会询问是否继续编辑。

在笔记卡片或详情页点击照片可在应用内翻看同一条笔记的图片，用方向键翻页、`Esc` 关闭，或选择「保存原图」。附件下载到系统默认下载目录。

## 手机同步

1. 在 Windows 选择「本机使用」，打开「设置 → 账号与数据 → 手机同步」，开启「允许局域网手机连接」。如果 Windows 防火墙询问，允许在专用网络上访问。
2. 将 Android 和电脑连到同一 Wi-Fi 或同一 Tailscale 网络。在 Android 登录页左上角点「连接电脑」，再点「扫码连接电脑」，扫描桌面上的二维码。也可在电脑复制配对链接，粘贴到手机的「粘贴配对链接」。
3. 平时可在手机离线记录，回到同一网络后自动同步。电脑换了 IP 时，从 Android「设置 → 账号与数据 → 账号与连接」重新配对。再次连接同一实例会沿用已经下载的笔记、草稿和待传附件。

电脑同时接入多个网络时，可在「局域网地址」选择手机所在网络的地址。二维码五分钟内有效，每个码可用一次。配对成功后桌面会显示「已连接手机」并收起二维码。需要连接另一台手机时，点击「配对其他设备」。关闭局域网连接或点击「断开连接」会撤销手机会话。

## 应用内更新

在「设置 → 常规 → 桌面应用 → 版本」或系统托盘选择「检查更新」。发现新版后选择「更新到 vX.Y.Z」。桌面应用从官方 GitHub Release 获取版本和 Windows ZIP 的 `.sha256` 摘要。下载完整 ZIP 后校验 SHA-256，下载完成后重启并替换安装目录中的发行文件。有未保存草稿、已选附件或在途提交时，应用会先询问是否重启。选择继续编辑后，下次可以直接从「重启以完成更新」继续。

安装目录需要写入权限。如果目录不可写，可从提示打开正式发行页面，退出 Moerise 后手动解压更新。笔记、配置和 WebView2 数据继续保存在 `%LOCALAPPDATA%\Moerise`。

## 数据目录、备份与恢复

托盘「打开数据目录」指向 `%LOCALAPPDATA%\Moerise`。

| 文件或目录 | 内容 |
| --- | --- |
| `desktop.json` | 使用方式、服务器地址、快捷键开关、关闭窗口选项和主窗口位置、尺寸及最大化状态 |
| `config.json` | 本机 Core 的地址、密钥和数据路径 |
| `state\` | 权威笔记数据库、附件和迁移快照 |
| `index\` | 可重建的检索索引 |
| `webview2\` | 登录会话、浏览器偏好和桌面写作缓存 |
| `logs\` | 本机 Core 日志 |
| `updates\` | 下载中的 ZIP 和等待安装的更新文件 |

运行维护命令前，从托盘退出 Moerise，等待本机 Core 排空并释放写锁。在解压目录打开命令提示符，执行对应命令。备份输出目录和恢复时的安全副本目录必须尚未存在。

```bat
moerise-cli.exe backup --config "%LOCALAPPDATA%\Moerise\config.json" --output "D:\MoeriseBackups\notes"
moerise-cli.exe restore --config "%LOCALAPPDATA%\Moerise\config.json" --source "D:\MoeriseBackups\notes" --safety-backup "D:\MoeriseBackups\before-restore"
```

**单独备份 `config.json`**，保留状态加密密钥和配置中的数据路径，并妥善保管副本。换机恢复时，将 `config.json` 放回 Moerise 数据目录，并根据新机器的绝对路径调整 `state_dir` 和 `index_dir`。更多操作见[运行与恢复](OPERATIONS.md)。

## 跨网络连接本机模式

打开「设置 → 账号与数据 → 手机连接指引」，可复制登录名和本机服务地址，查看访问密码状态。「账号与数据 → 账号与连接」默认编辑显示名称，展开弹窗内的「登录名」可单独修改登录名。

1. 新建的本机账号用「设置访问密码」首次设密，随后用「修改密码」并提供当前密码。设密或改密后，本机回环窗口自动续签会话，其他设备需要重新登录。
2. 保留 `config.json` 中现有的 `web.public_origin` 回环地址。使用 Cloudflare Tunnel、HTTPS 反向代理或 Tailscale Serve，将 HTTPS 入口代理到该回环地址。代理保留外部请求的 `Host`，并传入单个 `X-Forwarded-Proto: https`。
3. 将手机要访问的 HTTPS Origin 加入 `config.json` 的 `web.extra_origins`，例如 `["https://notes.example.com"]`。重新打开桌面版，切到本机模式，在 Android 中填写该 HTTPS 地址和设置里的登录用户名及密码。默认用户名为 `owner`。

从旧版桌面预演包升级时，已有的本机账号保留密码，并显示「修改密码」。如果旧版自动生成了随机密码，或已忘记当前密码，请从托盘退出 Moerise，在解压目录的命令提示符中执行以下命令并按提示输入新密码。

```bat
moerise-cli.exe reset-password --config "%LOCALAPPDATA%\Moerise\config.json"
```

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

导航、新窗口和宿主消息通过 WebView2 COM 事件接入。更新 Wails 或 WebView2 后，核对开场页、本机回环和 HTTPS 工作区的离开检查、主题和窗口控件，以及外链、附件预览、下载和首次加载失败后的重试。

在安装了 WebView2 Runtime 的交互式 Windows 桌面上，可从仓库根目录用 PowerShell 执行原生回归。测试采用与正式桌面包相同的 Windows GUI 子系统，使用普通窗口快捷方式的启动参数，检查启动时恢复已保存的最大化状态，点击「还原」后回到记住的正常尺寸。测试还覆盖控制页、本机回环和 HTTPS 页面的主题消息、未登录时更换服务器、脏稿取消离开、关闭窗口时隐藏到托盘或退出，以及页面和预览窗的渲染器恢复。

```powershell
$env:MOERISE_TEST_WEBVIEW2 = "1"
go test -p 2 -parallel 2 -ldflags=-H=windowsgui -run '^TestNativeDesktopLifecycle$' -count=1 -timeout=90s ./cmd/moerise-desktop
Remove-Item Env:MOERISE_TEST_WEBVIEW2
```
