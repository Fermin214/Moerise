# Android 安装与升级

Moerise Android 客户端支持 Android 10（API 29）及以上系统，发行 APK 包含 `arm64-v8a` 与 `x86_64` 架构。服务地址填写 Moerise 对外 Web 的 HTTPS 入口（仅包含协议、主机名和可选端口）。

## 连接 Windows 本机笔记库

在 Windows Moerise 的「设置 → 账号与数据 → 手机同步」开启局域网连接。手机连到同一 Wi-Fi，在 Android Moerise 的连接页点「扫码连接电脑」。相机权限关闭或设备没有可用相机时，复制电脑上的完整配对链接并粘贴到手机。若地址变化，从 Android「设置 → 账号与数据 → 账号与连接」重新配对，原笔记、草稿和待传附件会保留。

## 安装

从对应版本的 [GitHub Releases](https://github.com/Fermin214/Moerise/releases) 下载 `moerise-android-v<版本号>.apk`，通过文件管理器安装（如系统提示，请允许文件管理器安装未知应用）。可在 Release 的 APK 详情查看 SHA-256 摘要。

也可通过 ADB 安装。将命令中的 `<版本号>` 替换为下载的 APK 版本号。

```bash
adb install "moerise-android-v<版本号>.apk"
```

首次启动时，欢迎页的遥测开关默认关闭。填写服务地址与本地用户名和密码，登录后即可在主页写作：

- 点击保存后，笔记写入本机队列并立即显示在时间线中，网络恢复后自动上传；未点击保存的草稿仅保留在本机，不会自动提交。
- 完成本地索引同步后，时间线、标签、日历与关键词筛选均直接读取本机数据。顶栏仅在待同步、离线、需重新登录或存在冲突时显示同步图标；手动同步可通过主页下拉刷新或「设置 → 账号与数据 → 数据」发起。
- 笔记阅读、编辑、归档与删除均在主页完成；同一时间只编辑一条笔记，切换编辑目标前会自动将当前草稿落盘。

## 升级

已有正式发行版时，使用同包名（`io.github.fermin214.moerise`）、同签名且更高 `versionCode` 的发行 APK 直接覆盖安装，可保留本机 Room 数据、未提交草稿、待发队列和语言设置。

```bash
adb install -r "moerise-android-v<版本号>.apk"
```

升级至使用 `bough-v1` 折枝快照格式的版本时，Core 与 Android APK 需同步升级。仍在使用 `v0.4.0` 的实例按[迁移指南](../OPERATIONS.md#五从-memos-迁移与回退)从 Memos 迁移到本地认证。若签名证书不一致，Android 系统会拒绝覆盖安装。

开发包（`io.github.fermin214.moerise.dev`，应用名 Moerise Dev）与正式版数据相互独立，可并存安装；切换回正式版前请先将开发包中需要保留的草稿提交到服务端。

## 本机数据与清理

- 凭据、本地数据库和暂存附件均排除在系统云备份与设备迁移之外。
- 在「设置 → 账号与数据 → 账号与连接」退出登录时，可勾选「同时清除本机数据」。普通退出保留该账号的草稿、待发笔记与暂存附件；勾选清除后，若存在待发笔记、冲突副本或暂存附件，应用会列出数量并再次确认。清理仅影响当前账号的本机数据，已同步到 Core 的笔记仍可读取。卸载应用或在系统设置中清除应用数据会删除该应用的全部本机草稿。

## 发行附件

公开 Release 中的 Android 安装包为签名 APK。`Main CI` 的 `android-release` 产物保留 `.apk.sha256`、`.apk.json`、`-notices.zip`、`INSTALL.md` 和 `mapping.txt`，供发布前核验。开发构建与本地签名流程见 [开发指南](https://github.com/Fermin214/Moerise/blob/main/docs/DEVELOPMENT.md#四android-开发与构建)。
