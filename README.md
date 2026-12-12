<div align="center">
  <img src="web/src/icon-192.png" width="76" height="76" alt="Moerise">
  <h1>Moerise</h1>
  <p><strong>素纸风格的跨端随手记 —— 轻松写下当下，也与旧日念头自然重逢。</strong></p>
  <p>
    <a href="README.en.md">English</a> ·
    <a href="https://moerise.hifermin.com/zh/">官网</a> ·
    <a href="https://github.com/Fermin214/Moerise/releases/latest">下载发行版</a> ·
    <a href="#快速开始">快速开始</a> ·
    <a href="#文档导航">文档导航</a> ·
    <a href="CONTRIBUTING.md">参与贡献</a>
  </p>
</div>

<br>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/home-dark.png">
  <img src="docs/assets/home-light.png" alt="Moerise 素纸随笔主页" width="100%">
</picture>

大多数随手记写完就沉在时间线最底端。Moerise 想做一沓克制的素纸：没有文件夹负担，没有未读红点与打卡焦虑；随手记下 Markdown、标签与附件后，在**每日回顾**、**漫步**和**折枝**里重新遇见它们。

支持 **Web、Android 与 Windows**。数据保存在你自己的本地目录中——Windows 解压即可离线使用，也能连接自托管服务器；Android 支持离线写作，联网后自动增量同步。

---

## 折枝：让散落的随笔长成一株古梅

把所有历史随笔按主题或季节长成一株水墨古梅。按年份回看思绪脉络，点选枝头花朵即可直接阅读原文与关联记录。完全在本地生成，无需任何外部模型；配置向量服务后，还能串联跨年的「岁月回响」。

<img src="docs/assets/bough-growth.gif" alt="Moerise 折枝生长与点花阅读动画" width="100%">

---

## 每日回顾与漫步：无压重读往事

- **每日回顾 (Review)**：从沉淀了一段时间的旧笔记里随机挑出几条，生成固定的全天回顾计划，不设未读红点或打卡计数。
- **漫步 (Walk)**：从任意一条笔记或随机起点出发，沿着语义关联与适度随机在历史随笔间自由跳转，单次路径不走回头路。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/review-dark.png">
  <img src="docs/assets/review-light.png" alt="Moerise 每日回顾页面" width="100%">
</picture>

---

## 跨端同源：随时落笔，离线可用

Web、Windows 与 Android 共享同一套素纸视觉与浅/深色主题。手机端本地保存草稿与待发队列，没有网络也能打开即写、离线漫步。

<img src="docs/assets/android-showcase.png" alt="Moerise Android 随笔、折枝、漫步与深色模式" width="100%">

---

## 恰到好处的扩展能力

- **全文与语义检索**：内置本地关键词检索；需要时可配置任意兼容 Embedding 服务，开启语义与混合搜索（不配置也能完整使用全部核心功能）。
- **常用聊天软件私聊速记与推送**：接入你自己的 QQ、Telegram 或飞书应用，即可在私聊窗口直接发消息存笔记，或定时接收每日回顾推送（也支持飞书群 Webhook）。详见[机器人与定时推送](docs/BOTS.md)。
- **分级 MCP 与只读 REST**：`/api/ext/v1` 提供只读查询；`/mcp` 将检索、创建、整理、编辑拆分为独立权限令牌，每次 AI 改动都保留完整修订历史并支持一键回滚。详见 [Moerise Skill](skills/moerise/SKILL.md)。
- **数据完全掌握在自己手里**：内置 ZIP 一键导出、预览导入与回收站恢复，并支持从已有 Memos 实例单向迁移历史笔记与附件。

---

## 快速开始

### 1. Windows 桌面版（零配置，离线即用）

前往 [Releases](https://github.com/Fermin214/Moerise/releases/latest) 下载 `moerise_*_windows_amd64.zip`，解压后直接运行即可选择「本机使用」开始记录，也可随时切换到远程自托管服务器。支持全局快捷键（`Ctrl+Alt+M`）与托盘常驻，详见[Windows 桌面指南](docs/WINDOWS.md)。

### 2. Docker Compose 自托管（Web + 多端同步）

在仓库目录启动服务。首次启动会自动生成并保存实例密钥。

```bash
docker compose up -d --build moerise
```

打开 `http://localhost:3000`，使用 `MOERISE_SETUP_TOKEN`（或 `/data/state/.setup-token` 中自动生成的令牌）认领实例并设置本地账号密码。需要自定义端口或域名时，把 `.env.example` 复制为 `.env` 后修改。远程访问请配置 HTTPS，并将 `MOERISE_PUBLIC_ORIGIN` 设为实际访问地址。完整步骤见[运行与恢复](docs/OPERATIONS.md)。

### 3. Android 客户端

前往 [Releases](https://github.com/Fermin214/Moerise/releases/latest) 下载最新 APK，安装后可扫描 Windows 本机模式的配对码，或填写自托管服务地址登录。校验与升级说明见[Android 安装与升级](docs/android/INSTALL.md)。

### 4. Linux 与 macOS 命令行

从发布页下载对应平台的压缩包，解压后按运行指南启动 Core。macOS 的 Apple 芯片选 `darwin_arm64`，Intel 芯片选 `darwin_amd64`。[启动步骤](docs/OPERATIONS.md#3-linux-与-macos-命令行)

在「设置 → 通用」可以导入 Moerise ZIP、Memos ZIP、flomo HTML 或含图片的 flomo ZIP，以及标准 Markdown ZIP。

---

<details>
<summary><strong>技术架构与存储设计</strong></summary>

<br>

`state.sqlite3` 保存需备份的权威笔记、附件清单、账号会话、设置与回顾计划，附件原文独立存放在状态目录；每笔写入提交后同步刷新 `index.sqlite3` 中的全文、向量与折枝索引（索引库可随时重建）。

```mermaid
flowchart LR
    Web["Web 浏览器"] -->|"内嵌网页 / 同源会话 API"| Core["Moerise Core"]
    Android["Android 客户端"] -->|"HTTPS / 增量同步"| Core
    Windows["Windows 桌面应用"] -->|"本机回环 / 远程 HTTPS"| Core
    Clients["外部 REST / MCP 客户端"] -->|"分级 Bearer 令牌"| Core
    Bots["QQ / Telegram / 飞书"] <-->|"私聊速记与定时回顾"| Core

    Core --> State["state.sqlite3（权威状态）"]
    Core --> Attachments["附件目录"]
    Core --> Index["index.sqlite3（可重建索引）"]
    Core -.-> Embedding["Embedding 服务（可选）"]
```

</details>

---

## 文档导航

完整索引见[文档导航](docs/README.md)。

| 领域 | 文档 | 说明 |
| --- | --- | --- |
| **使用与运维** | [运行与恢复](docs/OPERATIONS.md) | 部署、配置分层、备份恢复与 Memos 迁移 |
| | [Windows 桌面](docs/WINDOWS.md) | 本机/远程双模式、快捷键、备份与手机连接 |
| | [Android 安装与升级](docs/android/INSTALL.md) | APK 校验、安装和覆盖升级 |
| | [机器人与定时推送](docs/BOTS.md) | QQ、Telegram、飞书私聊速记与定时回顾调度 |
| | [功能与原理](docs/FEATURES.md) | 每日回顾、检索与向量模型、漫步与折枝 |
| | [隐私与统计](docs/PRIVACY.md) | 可选统计的字段、保留期和关闭方式 |
| **接口与开发** | [API v1 规范](docs/API-V1.md) | `/api/app/v1`、只读 `/api/ext/v1` 和分级 `/mcp` |
| | [架构与源码导览](docs/ARCHITECTURE.md) | 双库边界、认证幂等、目录索引与改动清单 |
| | [开发、测试与发布](docs/DEVELOPMENT.md) | Go、Web、Android 构建测试与发布（脚本见 [scripts/README.md](scripts/README.md)） |
| | [路线图](docs/ROADMAP.md) | 已交付能力和后续规划 |

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。复用的 Memos 样式与资源遵循其[上游开源协议](web/MEMOS-LICENSE)。
