# Moerise

Moerise 0.5.1 · 单用户自托管笔记系统，基于本地 SQLite 存储，提供内嵌双语 Web 界面与离线优先的原生 Android 客户端。

[English](README.en.md) · [快速上手](docs/GETTING-STARTED.md) · [运行与恢复](docs/OPERATIONS.md) · [API 文档](docs/API-V1.md) · [参与贡献](CONTRIBUTING.md)

## 核心功能

- **多端记录与阅读**：Web 在浏览器会话内载入笔记副本用于翻页、筛选和阅读，提交新笔记后可继续输入；Android 将草稿和待发笔记保存在本机，支持离线记录与筛选，联网后自动同步。两端均支持 Markdown、`#标签` 和附件。
- **全文与语义混合检索**：Core 使用 SQLite FTS5 中文预分词索引执行关键词检索；配置 OpenAI 兼容或阿里云百炼 Embedding 后，支持语义检索及基于 RRF 的混合排序。
- **每日回顾 (Review)**：按成熟等待期与近期去重规则随机抽取历史笔记，生成固定的全天计划并分配到各时段。不设未读红点或打卡计数，可定时推送至 QQ 私聊、Telegram、飞书应用私聊或飞书群 Webhook。
- **漫步 (Walk)**：从指定笔记或随机起点出发，按向量相似度与受控随机抽样在历史笔记间跳转，单次路径自动去重；Android 离线时可从本机正常笔记中随机抽取。
- **可选观星 (Stargazing)**：使用均衡 UMAP 将笔记向量投影为二维星群，支持主题命名、平移缩放、全屏与点星阅读，增量更新保持未变笔记的坐标固定。布局由独立 Python 服务后台计算，客户端读取已发布快照，详见[观星指南](docs/STARGAZING.md)。
- **机器人私聊速记**：通过 QQ、Telegram 和飞书应用机器人私聊保存笔记，也可在私聊中查询当天回顾。
- **只读 REST 与分级 MCP**：`/api/ext/v1` 提供只读查询；`/mcp` 提供检索与主题梳理，创建、整理和编辑分别授权。可在 Web 或 Android 创建与吊销令牌、查看 AI 修改并回滚，接入方法见 [Moerise Skill](skills/moerise/SKILL.md)。
- **本地双库存储**：`state.sqlite3` 保存笔记正文、附件清单、账号、设置与回顾计划，附件文件单独存放在状态目录；Core 提交写入后同步刷新 `index.sqlite3` 中的可重建索引。

记录、阅读、关键词检索和每日回顾不依赖外部模型。语义检索、在线语义漫步和观星需要 Embedding；启用向量功能后，Core 会将相关笔记正文发送至你配置的 Embedding 服务。

## 系统架构

```mermaid
flowchart LR
    Web["Web 浏览器"] -->|"内嵌网页 / 同源会话 API"| Core["Moerise Core"]
    Android["Android 客户端"] -->|"HTTPS / 会话 API 与增量同步"| Core
    Clients["外部 REST / MCP 客户端"] -->|"分级 Bearer 令牌"| Core
    Bots["QQ / Telegram / 飞书机器人"] <-->|"私聊速记与回顾"| Core

    Core --> State["state.sqlite3（权威笔记与应用状态）"]
    Core --> Attachments["附件目录"]
    Core --> Index["index.sqlite3（可重建索引）"]
    Core -.-> Layout["私有 Python 布局服务（可选）"]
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

在「设置 → 通用 → 同步与数据」可导出 ZIP、预览并导入存档，以及恢复或永久删除回收站笔记。已有 Memos 实例可按[迁移指南](docs/OPERATIONS.md#五从-memos-迁移与回退)单向导入历史数据。

## 文档导航

完整索引见[文档导航](docs/README.md)。

| 领域 | 文档 | 说明 |
| --- | --- | --- |
| **入门与运维** | [快速上手](docs/GETTING-STARTED.md) | 安装、实例认领和首次登录 |
| | [运行与恢复](docs/OPERATIONS.md) | 配置、资源档位、备份、恢复与回退 |
| | [Android 安装与升级](docs/android/INSTALL.md) | APK 校验、安装和覆盖升级 |
| **功能说明** | [Web 界面](docs/WEB.md) | 页面交互、双语切换、观星操作和本地构建 |
| | [观星](docs/STARGAZING.md) | 均衡 UMAP、语义主题、增量更新和布局服务 |
| | [每日回顾](docs/DAILY-REVIEW.md) | 抽取规则、全天计划和时段分配 |
| | [通知与推送](docs/NOTIFICATIONS.md) | 调度、发送记录、重试和机器人收发 |
| | [飞书接入](docs/FEISHU.md) | 应用机器人私聊与群 Webhook |
| | [QQ 接入](docs/QQ.md) | 私聊速记与回顾 |
| | [Telegram 接入](docs/TELEGRAM.md) | 私聊速记与定时回顾 |
| | [向量模型](docs/EMBEDDING.md) | Embedding 协议、分块和索引代次 |
| | [检索与漫步](docs/SEARCH.md) | FTS5 分词、向量检索、RRF 和随机漫步 |
| | [系统设置](docs/SETTINGS.md) | 分层配置、凭据加密和版本化更新 |
| | [隐私与统计](docs/PRIVACY.md) | 可选统计的字段、保留期和关闭方式 |
| **架构与开发** | [产品与架构](docs/PRODUCT-ARCHITECTURE.md) | 组件职责、数据流和权限 |
| | [代码导览](docs/CODEBASE.md) | 源码入口、目录职责和修改清单 |
| | [系统设计](docs/DESIGN.md) | Web 集成、通信契约和前端模块 |
| | [API 规范](docs/API-V1.md) | `/api/app/v1`、只读 `/api/ext/v1` 和分级 `/mcp` |
| | [开发指南](docs/DEVELOPMENT.md) | 开发环境、测试和发布 |
| | [Android 开发](docs/ANDROID.md) | 工程结构、工具链、性能和发行 |
| | [开发脚本](scripts/README.md) | 联合验收、性能基准和质量评测 |
| | [路线图](docs/ROADMAP.md) | 已交付能力和后续规划 |

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。复用的 Memos 样式与资源遵循其[上游开源协议](web/MEMOS-LICENSE)。
