# Moerise

Moerise 0.5.0 · 单用户自托管个人笔记系统。

[English](README.en.md) · [快速上手](docs/GETTING-STARTED.md) · [运行与恢复](docs/OPERATIONS.md) · [API 文档](docs/API-V1.md) · [参与贡献](CONTRIBUTING.md)

Moerise 提供内嵌于服务端的双语 Web 界面、原生 Android 客户端、全文与语义混合检索，以及「回顾」「漫步」和可选的「观星」，并支持通过 QQ、Telegram 和飞书机器人私聊速记与定时接收回顾。

Core 保存在本地的 Markdown 正文、标签与附件，提交写入时同步刷新检索索引。

## 核心功能

- **多端记录与阅读**：内置浅色两栏式 Web 界面（中英双语），提供配套 Android 原生客户端（Jetpack Compose，支持离线记录队列、本地索引直读与恢复）。支持 Markdown 写作、原生 `#标签`、图片附件管理与卡片内就地编辑。
- **全文与语义混合检索**：使用 SQLite FTS5 中文预分词索引实现关键词筛选；接入 OpenAI 兼容或阿里云百炼 Embedding 后，支持语义搜索和基于 RRF 的混合检索。
- **漫步 (Walk)**：从指定笔记或随机起点出发，按向量相似度与受控随机抽样在历史笔记间跳转，单次漫步自动去重。
- **观星 (Stargazing)**：使用均衡 UMAP 将笔记向量投影为二维星群，支持增量定位（未变笔记坐标固定）、主题聚类命名、平移缩放、全屏及点星阅读原文。布局由独立 Python 服务后台计算，页面直接读取快照，详见[观星指南](docs/STARGAZING.md)。
- **每日回顾 (Review)**：按成熟等待期与近期去重规则随机抽取历史笔记，生成固定的全天回顾计划并按时段分配。不设未读红点或打卡计数，可按需推送至 QQ 私聊、Telegram、飞书应用私聊或飞书群 Webhook。
- **只读 REST 与分级 MCP**：`/api/ext/v1` 只读；`/mcp` 支持检索、主题梳理及独立授权的创建、整理、编辑。Web 和 Android 可吊销令牌、查看 AI 修改并回滚。接入方法见 [Moerise Skill](skills/moerise/SKILL.md)。
- **单作者隔离与双库存储**：`state.sqlite3` 与附件目录保存笔记、账号、设置和回顾计划。`index.sqlite3` 保存可重建的检索、向量与星图索引。

基础记录、阅读、关键词检索和每日回顾不依赖外部模型。语义检索、漫步与观星需要 Embedding 模型。启用向量功能后，相关笔记正文会发往你配置的模型服务。

## 系统架构

```mermaid
flowchart LR
    Web["Web 浏览器"] -->|"内嵌网页 / 同源 Cookie API"| Core["Moerise Core"]
    Android["Android 客户端"] -->|"HTTPS / Cookie API + 增量同步"| Core
    Agent["外部 Agent / MCP 客户端"] -->|"分级 Bearer Token"| Core
    Bots["QQ / Telegram / 飞书机器人"] <-->|"私聊速记与定时回顾"| Core

    Core --> State["state.sqlite3（业务状态）"]
    Core --> Index["index.sqlite3（可重建索引）"]
    Core -.->|"已有向量 / 后台布局"| Layout["私有 Python 布局服务（可选）"]
    Core -.-> Embedding["向量服务（可选）"]
```

## 快速开始

复制环境变量模板，配置两个独立随机密钥。

```bash
cp .env.example .env
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
docker compose up -d --build moerise
```

在 `http://localhost:3000` 使用 `MOERISE_SETUP_TOKEN` 或 `/data/state/.setup-token` 中的令牌认领实例，设置本地用户名和密码。也可停服后运行 `moerise init-account`。Android 使用同一账号，远程部署请配置 HTTPS 与匹配的 `MOERISE_PUBLIC_ORIGIN`。

在「设置 → 通用 → 同步与数据」可以导出 ZIP、预览并导入存档、恢复或永久清除回收站笔记。历史 Memos 实例的迁移步骤见[运行与恢复](docs/OPERATIONS.md#五从-memos-迁移与回退)。

## 文档导航

完整索引见[文档导航](docs/README.md)。

| 领域 | 文档 | 说明 |
| --- | --- | --- |
| **入门与运维** | [快速上手](docs/GETTING-STARTED.md) | 首次安装、账号绑定与 Compose 升级 |
| | [运行与恢复](docs/OPERATIONS.md) | 环境变量、资源档位、热备份、恢复与回滚 |
| | [Android 安装与升级](docs/android/INSTALL.md) | APK 安装、校验与覆盖升级说明 |
| **功能说明** | [Web 界面](docs/WEB.md) | 页面交互、双语切换、观星操作与本地构建 |
| | [观星](docs/STARGAZING.md) | 均衡 UMAP、语义主题、增量更新与布局服务 |
| | [每日回顾](docs/DAILY-REVIEW.md) | 抽取规则、全天计划与时段分配 |
| | [通知与推送](docs/NOTIFICATIONS.md) | 通知调度、发送记录重试与机器人收发 |
| | [飞书接入](docs/FEISHU.md) | 飞书应用私聊速记与群 Webhook 推送 |
| | [QQ 接入](docs/QQ.md) | 私人 QQ 机器人私聊速记与回顾 |
| | [Telegram 接入](docs/TELEGRAM.md) | Telegram 私聊速记与定时回顾推送 |
| | [向量模型](docs/EMBEDDING.md) | Embedding 协议适配、分块与索引代次 |
| | [检索与漫步](docs/SEARCH.md) | FTS5 分词、向量检索、RRF 融合与随机漫步 |
| | [系统设置](docs/SETTINGS.md) | 分层配置、凭据加密与版本化热更新 |
| | [隐私与统计](docs/PRIVACY.md) | 可选匿名统计范围、保留期与关闭方式 |
| **架构与开发** | [产品与架构](docs/PRODUCT-ARCHITECTURE.md) | 组件职责、数据边界与安全模型 |
| | [代码导览](docs/CODEBASE.md) | 源码入口、目录职责与修改清单 |
| | [系统设计](docs/DESIGN.md) | Web 集成、通信契约与前端模块设计 |
| | [API 规范](docs/API-V1.md) | `/api/app/v1`、只读 `/api/ext/v1` 与分级 `/mcp` 接口 |
| | [开发指南](docs/DEVELOPMENT.md) | 本地研发环境、测试套件与发布流程 |
| | [Android 开发](docs/ANDROID.md) | Android 工程结构、工具链、性能与发行 |
| | [开发脚本](scripts/README.md) | 联合验收、性能基准与质量评测 |
| | [路线图](docs/ROADMAP.md) | 已完成阶段与后续规划 |

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。复用的 Memos 样式与资源遵循其[上游开源协议](web/MEMOS-LICENSE)。
