# Moerise 产品与架构

Moerise 是单用户自托管笔记系统。Moerise Core 负责笔记存储、本地索引、每日回顾调度、检索与模型适配，通过内嵌 Web、Android、只读 REST、分级 MCP 以及 QQ、Telegram、飞书机器人提供服务。

## 一、架构设计原则

1. **本地权威存储**：状态库保存 Markdown 正文、标签、附件元数据和写入幂等记录，附件文件存放在 `<state_dir>/attachments/`。
2. **单实例单作者**：登录名与作者 ID 分开保存，从 Memos 单向迁移时继承原 `users/<id>` 资源名。
3. **状态与索引分离（双 SQLite 架构）**：
   - `state.sqlite3`：保存需要备份的笔记与产品状态，包括账号、会话、加密凭据、用户设置、回顾计划、通知发送记录与 AI 修订。
   - `index.sqlite3`：保存本地笔记投影、同步变更日志、FTS5 全文索引、向量与观星快照。Core 可直接从状态库重建投影与全文索引，向量与星图则由已配置的 Embedding 和布局服务重新生成。
4. **按接口授权**：`/api/ext/v1` 限制为只读白名单；`/mcp` 分别授予阅读、创建、整理和编辑权限。令牌管理、回滚、永久删除与清空回收站仅限本人会话。

## 二、系统组件与职责

| 组件 | 职责 | 存储与运行形态 |
| --- | --- | --- |
| **Moerise Core（含内嵌 Web）** | 保存真源并维护索引，提供内嵌 Web、客户端 `/api/app/v1`、只读 `/api/ext/v1`、分级 `/mcp`、检索、回顾与机器人收发。 | Go 单体二进制、`state.sqlite3`、`index.sqlite3` |
| **Android 客户端** | 原生 Jetpack Compose 应用，支持离线写入队列、增量同步、本地索引直读、漫步与观星。 | Android APK、Room（系统 SQLite）、Keystore |
| **布局服务（可选）** | 基于已有笔记向量计算均衡 UMAP、语义主题、增量坐标与星体属性。 | 私有 Python HTTP 服务、`layout-data` 缓存卷 |
| **消息渠道适配器** | QQ 私人机器人、Telegram 机器人、飞书应用机器人（私聊速记、查询回顾与定时推送）及飞书群 Webhook（定时推送）。 | Core 内部常驻协程驱动 |

## 三、总体架构与数据流

```mermaid
flowchart LR
    subgraph Access["接入层"]
        Web["Web 浏览器"]
        Android["Android 客户端"]
        Agent["外部 REST / MCP 客户端"]
        Bots["QQ / Telegram / 飞书"]
    end
    subgraph Runtime["Moerise Core（内嵌 Web，默认对外 3000）"]
        Core["HTTP 服务与共享业务层"]
        Worker["向量、回顾、观星与回收站清理"]
        Core --> Worker
    end
    subgraph Storage["数据存储"]
        Attachments[("附件目录")]
        State[("state.sqlite3")]
        Index[("index.sqlite3")]
    end
    Web -->|"同源网页与 /api/app/v1"| Core
    Android -->|"HTTPS /api/app/v1 + 增量同步"| Core
    Agent -->|"分级 Bearer Token"| Core
    Bots <-->|"私聊收发与定时推送"| Core
    Core --> Attachments
    Core --> State
    Core --> Index
    Worker --> Index
    Worker -.->|"已有笔记向量"| Layout["私有 Python 布局服务（可选）"]
    Core -.->|"查询向量"| Embedding["Embedding（可选）"]
    Worker -.->|"正文向量"| Embedding
```

## 四、核心子系统设计

### 1. 认证与会话安全体系

- **账号认领和登录**：部署者通过停服 CLI 或同源 Setup 令牌创建唯一账号。密码使用 Argon2id，登录使用 IP 与账号阶梯限流。
- **客户端会话**：
  - Web 与 Android 统一访问 `/api/app/v1`，通过服务端签发的会话 Cookie 鉴权。
  - HTTPS 环境使用 `__Host-moerise_session` Cookie（`HttpOnly`、`SameSite=Lax`、`Secure`）；本地回环调试使用 `moerise_local_session`。
  - 登录校验 `Origin`；登录后的非只读请求（POST / PATCH / DELETE）同时校验 `Origin` 与 `X-CSRF-Token`。
  - 会话 ID 摘要、CSRF 令牌、有效期与密码代次保存于 `local_sessions`。改密递增密码代次并吊销会话。
- **外部机器接口**：
  - `/api/ext/v1` 与 `/mcp` 接受静态或动态 Bearer 令牌。未配置静态令牌且无有效动态令牌时返回 `404`；接口启用后缺少或提交无效令牌返回 `401`。动态令牌仅保存 SHA-256 摘要，恢复备份时统一吊销。
  - `sync:read` 只返回状态及任务信息，包含笔记的增量同步要求 `notes:read`。MCP 写操作分别要求 `notes:create`、`notes:organize`、`notes:edit`。

### 2. 笔记读写与幂等保障

- **一份权威数据，两端各一份副本**：笔记、附件元数据和幂等记录在同一状态库事务落盘，提交后同步刷新索引。Web 内存和 Android Room 各自通过 `/api/app/v1/sync/notes` 维护唯一的已确认笔记副本，供时间线、标签、日历与正文读取。语义与混合检索继续由 Core 执行。
- **防重复创建（幂等键）**：
  - 创建和编辑请求提交 `Idempotency-Key`，Core 将幂等键、内容摘要和已分配的 `memoId` 持久化在 `state.sqlite3`。
  - 网络超时或连接中断后，客户端沿用相同幂等键和请求体重试，避免生成重复笔记；编辑与删除同时校验 `source_hash` 防止覆盖外部改动。
- **AI 写入与回滚**：笔记和写前快照同事务提交。本人可按令牌和批次倒序回滚，默认跳过找不到或摘要不符的笔记，永久删除时级联清除修订。

### 3. 检索与观星

- **混合检索**：
  - 关键词通道使用 SQLite FTS5，对中文按单字与相邻双字分词，英文数字整词小写化。
  - 语义通道通过配置的 Embedding 模型生成分块向量，在内存中计算余弦相似度。
  - 混合模式用 Reciprocal Rank Fusion（RRF，k=60）融合关键词、标签与语义通道得分。
- **观星布局**：
  - 使用均衡 UMAP 将聚合后的笔记向量降为二维；独立 10 维 UMAP 与 HDBSCAN 识别主题，结合 c-TF-IDF 关键词生成星系名称。
  - 向量索引首次就绪时触发初次布局，之后在每日服务时区 `03:00` 按需检查增量变化或重建，也可手动触发重新生成。增量更新复用未变笔记的坐标与星体属性；计算期间旧快照保持可读。
  - 细节见[观星指南](STARGAZING.md)。

### 4. 每日回顾与消息渠道

- **固定日计划与时段分配**：
  - 索引就绪后，后台在当天首次运行时按时区生成全天回顾计划（客户端读取也可触发）。
  - 候选笔记需满足成熟等待期（默认 72 小时）并排除近期已选笔记（默认 7 天）。
  - 各时段分配互不重叠的笔记，候选不足时优先填满较早时段；计划生成后当天保持固定。
- **无压力阅读**：仅供浏览与翻页，不设未读红点、已读标记或打卡计数。
- **发送记录与重试**：
  - 通知发送记录使用 `pending`、`running`、`sent`、`failed` 四种状态，长文按平台限制顺序分片发送。
  - 仅平台明确限流时自动退避重试；其余失败保留在发送记录中，由用户在设置页核对后手动重试，沿用原平台幂等标识。

## 五、代码结构与模块职责

完整文件分组与修改清单见[代码导览](CODEBASE.md)，脚本入口见[脚本说明](../scripts/README.md)。

| 路径 | 职责 |
| --- | --- |
| `main.go` | CLI 入口、配置校验、备份/恢复/回滚、模型诊断与服务启动 |
| `internal/app.go` | 应用装配、生命周期管理与后台任务池 |
| `internal/migrate_memos.go` | 历史 Memos 数据迁移、原作者与附件校验 |
| `internal/client_*.go`、`local_auth.go` | 本人会话 API、Argon2id 账号与会话、CSRF 与客户端适配 |
| `internal/api.go`、`mcp.go`、`openapi_gen.go` | 外部只读 REST、分级 MCP 与内嵌 OpenAPI 生成 |
| `internal/records.go`、`notes*.go`、`attachments.go` | 笔记读写、创建幂等、冲突校验与附件流 |
| `internal/native_index.go`、`store*.go`、`migrations/` | 双库管理、增量同步、本地直读查询与版本化迁移 |
| `internal/search*.go`、`discovery*.go`、`related.go` | FTS5、向量检索、RRF 融合与随机漫步 |
| `internal/embedding.go`、`vector_index.go` | 分块、Embedding 适配与增量向量维护 |
| `internal/map*.go`、`services/layout/` | 观星调度、UMAP 布局服务与快照管理 |
| `internal/reviews*.go` | 每日回顾计划 |
| `internal/notifications.go`、`bot_*.go`、`feishu*.go`、`telegram_*.go` | 通知调度、分片推送与 QQ/Telegram/飞书私聊收发 |
| `internal/maintenance.go` | 迁移前状态库快照、停服备份、恢复、回滚与索引重建 |
| `web/` | 原生 JS/HTML/CSS 前端，CodeMirror 编辑器随 Web 产物内嵌进 Core |
| `mobile/` | 原生 Android 应用（Jetpack Compose + Room + 纯 Kotlin 核心模块） |
