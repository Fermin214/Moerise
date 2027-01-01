# Moerise 架构与源码导览

Moerise 是单用户自托管笔记系统。单个 Go 二进制（Moerise Core）负责存储、本地索引、检索、回顾、折枝、机器人收发与接口，并内嵌原生 JavaScript/HTML/CSS Web 应用；Windows 桌面应用与原生 Android 客户端通过同一套会话接口接入。

---

## 一、架构设计原则

1. **单实例单作者**：登录名与作者 ID 分开保存，从 Memos 迁移时继承原 `users/<id>` 资源名。外部令牌严格限定本人资源，不能跨作者访问。
2. **双 SQLite 物理分离**：
   - `state.sqlite3`：唯一需要备份的权威业务库，保存笔记正文、标签、附件清单、幂等记录、账号会话、加密凭据、产品设置、回顾计划、通知日志与 AI 修订；附件原文件保存在 `<state_dir>/attachments/`。
   - `index.sqlite3`：可随时从状态库重建的索引库，保存笔记投影、同步变更日志、FTS5 全文索引与向量；重建索引保留全部产品状态与设置。
3. **同源与分级权限**：`/api/app/v1` 服务本人会话；`/api/ext/v1` 保持只读白名单；`/mcp` 按 Scope 分别授予阅读、创建、整理、编辑权限，令牌管理、回滚与永久删除仅限本人会话。

```mermaid
flowchart LR
    Web["Web / Windows 桌面"] -->|"同源 / 回环会话 API"| Core["Moerise Core"]
    Android["Android 客户端"] -->|"HTTPS / 增量同步"| Core
    Agent["外部 REST / MCP"] -->|"分级 Bearer Token"| Core
    Bots["QQ / Telegram / 飞书"] <-->|"私聊与定时推送"| Core
    Core --> State[("state.sqlite3 + attachments/")]
    Core --> Index[("index.sqlite3（可重建）")]
    Core -.-> Embedding["Embedding（可选）"]
```

---

## 二、核心机制

### 1. 认证与会话安全体系

- **本地账号**：通过停服 CLI 或一次性 Setup 令牌认领实例；密码使用 Argon2id 哈希，登录实施 IP 与账号阶梯限流。
- **本人会话**：HTTPS 使用 `__Host-moerise_session` Cookie（`HttpOnly`、`SameSite=Lax`、`Secure`），本地回环使用 `moerise_local_session`。登录校验 `Origin`，登录后非只读请求同时校验 `Origin` 与内存 `X-CSRF-Token`。改密递增密码代次并吊销旧会话。
- **外部令牌与 MCP OAuth**：`/api/ext/v1` 接受静态或手动动态 Bearer 令牌，无可用手动令牌时返回 `404`；`/mcp` 在此基础上内置 MCP OAuth 2.1（CIMD + PKCE S256 + RFC 9207 + RFC 8707 + 严格一次性 Refresh Token 轮换），当 Web 启用、配置了 HTTPS 公开源且本地账号已设置密码并就绪时自动开放发现与本人授权页。所有动态令牌、授权码与 OAuth 令牌仅存 SHA-256 摘要，OAuth 令牌严格绑定当前 HTTPS origin 的 `/mcp` 资源且不访问 `/api/ext/v1`，恢复备份时统一吊销。`sync:read` 仅返回同步状态，读取笔记内容须具备 `notes:read`。

### 2. 笔记读写与幂等保障

- **权威落盘 + 端侧副本**：笔记、附件元数据与幂等记录在 `state.sqlite3` 同事务提交，随即刷新 `index.sqlite3`。Web（内存副本）与 Android（Room 本地库 + 离线写入队列）通过 `/api/app/v1/sync/notes` 维护各自副本。
- **防重复与冲突保护**：创建与编辑携带 `Idempotency-Key`，Core 将幂等键、内容摘要与已分配 `memoId` 持久化在状态库，超时重放复用原键原体避免重复创建；编辑与删除校验 `source_hash` 防止静默覆盖。
- **AI 写入回滚**：MCP 写入与写前快照同事务提交，本人可按单条或批次倒序回滚，永久删除时级联清除修订。

---

## 三、仓库目录与模块索引

`internal/` 为按业务前缀组织的单个 Go 包，共享服务由 `App` 显式装配；路由层负责协议和权限，业务规则留在共享服务中。

| 路径 | 职责 |
| --- | --- |
| `main.go` | CLI 入口、配置校验、账号/密码管理、备份恢复、迁移与服务启动 |
| `cmd/moerise-desktop/` | Windows 桌面壳（Wails + WebView2 宿主、本机/远程双模式、托盘与全局热键） |
| `internal/app.go`、`config*.go`、`resources.go` | 服务装配、生命周期、部署配置校验与 cgroup/内存自适应预算 |
| `internal/client_*.go`、`local_auth.go`、`settings*.go` | 本人会话 API、Argon2id 认证与 CSRF、加密设置与热生效 |
| `internal/api.go`、`mcp*.go`、`api_tokens.go`、`openapi*.go` | 只读 REST、分级 MCP 工具、动态令牌、修订回滚与 OpenAPI 生成 |
| `internal/native_notes.go`、`records.go`、`notes*.go`、`attachments.go` | 笔记真源读写、创建幂等、冲突校验与附件流 |
| `internal/store*.go`、`native_index.go`、`maintenance.go`、`migrations/` | 双 SQLite 管理、增量同步、版本化迁移、备份恢复与 Memos 迁移 |
| `internal/search*.go`、`chunks.go`、`embedding.go`、`vector_index.go` | FTS5 中文分词、文本分块、向量协议适配与 RRF 混合检索 |
| `internal/discovery*.go`、`related.go`、`map*.go`、`bough_*.go` | 随机漫步、相关笔记与折枝快照/古梅构图计算 |
| `internal/reviews*.go`、`notifications*.go`、`bot_*.go`、`feishu*.go`、`telegram_*.go` | 每日回顾计划、通知调度分片、QQ/Telegram/飞书机器人收发 |
| `web/src/`、`web/build.mjs`、`web/test/` | 原生 JS/HTML/CSS 前端、CodeMirror 打包与 Playwright 浏览器测试 |
| `mobile/androidApp/`、`mobile/core/`、`mobile/benchmark/` | 原生 Android 应用（Compose + Room）、纯 Kotlin 核心模块与性能测试 |
| `tests/`、`scripts/`、`deploy/resources/` | 集成与迁移测试、联合验收与发布脚本、Compose 资源档位模板 |

### 历史兼容命名

- `stargazing` 及其配置/接口/环境变量键对应**折枝（Bough）**。
- `memos/<id>` 是兼容保留的笔记资源名格式。
- `StarMap*` 是兼容保留的 Android 折枝模块文件名。

---

## 四、改动关联检查表

| 改动类型 | 同步核对 |
| --- | --- |
| 接口、字段或权限 | 路由、`internal/*models.go`、`internal/openapi_gen.go`、[API v1](API-V1.md) 与多端调用方 |
| 配置项或产品设置 | `config*.go`、`settings*.go`、`.env.example`、`config.example.json`、前端设置页与 [运行与恢复](OPERATIONS.md) |
| 数据库结构 | 在 `internal/migrations/state/` 或 `index/` 新增编号 SQL（不改旧迁移），验证存量升级与恢复 |
| 界面与文案 | 遵循 [moerise-client-ui](../.agents/skills/moerise-client-ui/SKILL.md)，同步维护中文文案、`web/src/en.js` 与验收脚本 |
| 推送渠道 | 通知队列、分片逻辑、平台适配与 [机器人与推送](BOTS.md) |
