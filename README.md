# Moerise

Moerise 是一款素纸风格的随手记。用 Web、Android 和 Windows 记录与同步笔记，在每日回顾和折枝中重读往事。Windows 无需配置即可离线使用，也可连接自托管服务器。Android 支持离线记录，联网后自动同步。

[English](README.en.md) · [运行与恢复](docs/OPERATIONS.md) · [Windows 桌面](docs/WINDOWS.md) · [API 文档](docs/API-V1.md) · [参与贡献](CONTRIBUTING.md)

## 核心功能

- **多端记录与阅读**：三端均支持 Markdown、`#标签` 和附件。Web 与 Windows 在会话内载入笔记副本用于翻页、筛选和阅读。Android 在设备上保存草稿和待发笔记。
- **每日回顾 (Review)**：按成熟等待期与近期去重规则随机抽取历史笔记，生成固定的全天计划并分配到各时段。不设未读红点或打卡计数，可定时推送至 QQ 私聊、Telegram、飞书应用私聊或飞书群 Webhook。
- **漫步 (Walk)**：从指定笔记或随机起点出发，按向量相似度与受控随机抽样在历史笔记间跳转，单次路径自动去重；Android 离线时可从本机正常笔记中随机抽取。
- **折枝 (Bough)**：以一株水墨古梅展开全部正常笔记，支持点花阅读、年份与主枝聚焦。Core 直接生成布局，已有向量可丰富「岁月回响」。详见[功能与原理](docs/FEATURES.md#四折枝-bough)。
- **全文与语义检索**：支持关键词检索，配置 Embedding 后可使用语义和混合搜索。
- **机器人私聊速记**：通过 QQ、Telegram 和飞书应用机器人私聊保存笔记，也可在私聊中查询当天回顾。
- **只读 REST 与分级 MCP**：`/api/ext/v1` 提供只读查询；`/mcp` 提供检索与主题梳理，创建、整理和编辑分别授权。可在 Web 或 Android 创建与吊销令牌、查看 AI 修改并回滚，接入方法见 [Moerise Skill](skills/moerise/SKILL.md)。
- **本地双库存储**：`state.sqlite3` 保存笔记正文、附件清单、账号、设置与回顾计划，附件文件单独存放在状态目录；Core 提交写入后同步刷新 `index.sqlite3` 中的可重建索引。

记录、阅读、关键词检索、每日回顾和折枝不依赖外部模型。语义检索和在线语义漫步需要 Embedding；启用向量功能后，Core 会将相关笔记正文发送至你配置的 Embedding 服务。

## 系统架构

```mermaid
flowchart LR
    Web["Web 浏览器"] -->|"内嵌网页 / 同源会话 API"| Core["Moerise Core"]
    Android["Android 客户端"] -->|"HTTPS / 会话 API 与增量同步"| Core
    Windows["Windows 桌面应用"] -->|"本机回环 / 远程 HTTPS"| Core
    Clients["外部 REST / MCP 客户端"] -->|"分级 Bearer 令牌"| Core
    Bots["QQ / Telegram / 飞书机器人"] <-->|"私聊速记与回顾"| Core

    Core --> State["state.sqlite3（权威笔记与应用状态）"]
    Core --> Attachments["附件目录"]
    Core --> Index["index.sqlite3（可重建索引）"]
    Core -.-> Embedding["Embedding 服务（可选）"]
```

## 快速开始

在仓库根目录复制配置模板，分别生成游标签名密钥和状态加密密钥，填入 `.env` 后启动 Core：

```bash
cp .env.example .env
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
docker compose up -d --build moerise
```

打开 `http://localhost:3000`，使用 `MOERISE_SETUP_TOKEN` 或 `/data/state/.setup-token` 中的令牌认领实例并设置本地用户名和密码。也可按[部署与账号](docs/OPERATIONS.md#1-部署与账号)停服，通过 Compose 创建账号。Android 使用同一账号；远程访问请配置 HTTPS，并将 `MOERISE_PUBLIC_ORIGIN` 设为实际访问的源地址。

在「设置 → 通用」可导出 ZIP、预览并导入存档，以及恢复或永久删除回收站笔记。Android 将这些入口放在「同步与数据」。已有 Memos 实例可按[迁移指南](docs/OPERATIONS.md#五从-memos-迁移与回退)单向导入历史数据。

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
| | [开发、测试与发布](docs/DEVELOPMENT.md) | Go、Web、Android 构建测试与发布（验收脚本见[scripts/README.md](scripts/README.md)） |
| | [路线图](docs/ROADMAP.md) | 已交付能力和后续规划 |

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。复用的 Memos 样式与资源遵循其[上游开源协议](web/MEMOS-LICENSE)。
