# Moerise API v1 规范

Moerise 服务端提供两组 RESTful API 以及一个 Model Context Protocol (MCP) 接口：

1. **客户端应用接口 (`/api/app/v1`)**：面向 Moerise Web 及 Android 客户端，基于同源 Cookie 与 CSRF Token 鉴权。
2. **外部开放接口 (`/api/ext/v1`)**：面向外部脚本与第三方集成，基于 Bearer Token 鉴权，仅开放只读接口。
3. **MCP 协议接口 (`/mcp`)**：面向支持 MCP 的客户端，按令牌权限开放阅读、创建、整理及编辑工具。

完整接口契约以服务内置的 `/openapi.json` 及交互式文档页面 `/docs` 为准。

`GET /api/app/v1/settings` 返回设置版本 `version`、产品设置、凭据配置状态和独立的 `channel_status`。`PATCH` 携带 `version` 增量提交，用 `settings.channel.kind` 选择定时回顾目的地，密钥支持 `{"action":"keep"}`、`{"action":"replace","value":"..."}` 或 `{"action":"clear"}`（分别对应 `secrets.embedding_api_key`、`secrets.qq_app_secret`、`secrets.app_secret`、`secrets.webhook_app_secret` 等），冲突时返回 `409 SETTINGS_CONFLICT`。配置分层见[运行与恢复](OPERATIONS.md#一配置分层与环境变量)。

---

## 一、客户端应用接口 (`/api/app/v1`)

客户端接口采用会话 Cookie 认证机制。登录请求校验 `Origin`；登录后的非只读请求还需校验 `X-CSRF-Token`。机器 Bearer Token 不用于客户端接口。

### 1. 认证与会话管理

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `GET` | `/api/app/v1/capabilities` | 获取登录方式、笔记能力、Core `version` 与统计转发状态 `telemetry: {"schema":1,"allowed":false}`。 |
| `POST` | `/api/app/v1/telemetry` | 用本人会话、同源和 CSRF 提交设备已同意分享的统计批次。 |
| `POST` | `/api/app/v1/session` | 提交 `username` 与 `password` 登录，返回用户信息与 `csrf_token` 并签发 Cookie。 |
| `GET` | `/api/app/v1/session` | 校验登录状态，返回用户身份、登录名 `username`、时区与会话过期时间。Windows 本机模式的回环会话还返回 `desktop_local: true` 和 `password_configured`。 |
| `DELETE` | `/api/app/v1/session` | 登出并销毁会话，清除浏览器 Cookie。 |

登录与会话读取均返回 `stargazing_enabled` 布尔值，供客户端控制折枝入口；该字段与 Embedding 开关独立。

统计请求采用 `application/json`，上限 48 KiB、1–256 行，每行计数 1–65,535。Core 按平台每 24 小时最多尝试转发一次。返回 `204` 后客户端丢弃该批次。实例禁止时返回 `403 TELEMETRY_DISABLED`，超限或字段不符时返回 `422 INVALID_ARGUMENT`。字段表与计数口径见[统计说明](PRIVACY.md)和[版本 1 协议](../internal/telemetry/schema-v1.json)。

#### Windows 本机局域网配对

前四项仅在桌面回环入口接受本人会话，写操作校验 `Origin` 与 `X-CSRF-Token`。

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `GET/PATCH` | `/api/app/v1/desktop/lan` | 查询 `enabled`、`origin`、`paired`、`pairing_pending`（有未使用且未过期的配对码）和 `addresses`。用 `{"enabled":true}` 开启，用 `{"address":"192.168.1.10"}` 选择返回列表中的地址，关闭时撤销配对会话。 |
| `POST` | `/api/app/v1/desktop/lan-pairing` | 生成 `lan_ips`、`port`、`ca_sha256`、`expires_at` 和 `qr_payload`，并废止旧配对码。 |
| `DELETE` | `/api/app/v1/desktop/lan-pairing` | 废止配对码，撤销所有配对会话并取消其正在处理的请求。 |
| `POST` | `/api/app/v1/desktop/lan-certificate` | 撤销配对并为桌面实例生成新的证书。 |
| `POST` | `/api/app/v1/pairing/exchange` | 仅在局域网 HTTPS 入口使用，校验同源 `Origin` 和 JSON 中的 `token`。有效码成功交换一次，返回本人会话与 `csrf_token`，签发 `Secure` Cookie。 |

`qr_payload` 是 `moerise-pair://v1?hosts=<IPv4>&port=<端口>&fp=<CA 的 SHA-256>&token=<配对码>`。配对码有效期五分钟。局域网 TLS 握手发送服务证书与签发 CA，手机校验 CA 指纹、服务证书签名、使用期限及 IP SAN。配对会话绑定局域网 Origin，剩余有效期少于十五天时续至三十天并重发 Cookie。更换地址需重新配对。

### 2. 笔记管理与时间线

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `GET` | `/api/app/v1/notes` | 从本地索引分页拉取时间线笔记，支持按标签、日期、归档状态筛选，按创建时间倒序。 |
| `GET` | `/api/app/v1/notes/{memo_id}` | 读取本地同步的单篇笔记详细内容与附件列表。 |
| `GET` | `/api/app/v1/sync/notes` | 按固定同步游标与日志序增量同步本地笔记变更与删除墓碑（支持 `full` / `delta` / `reset` 模式）。 |
| `POST` | `/api/app/v1/setup` | 同源认领，提交 `username`、`password` 和 `setup_token`。认领后返回 404。 |
| `PATCH` | `/api/app/v1/account` | 更新 `username`、`display_name` 或两者，返回更新后的会话身份。名称去除首尾空白后需为 1–256 个 UTF-8 字节，禁止控制字符。用户名保存为小写。`user.name` 是稳定的作者标识。 |
| `POST` | `/api/app/v1/account/password` | 提交 `current_password` 和 `new_password`，成功后撤销旧会话。服务器部署和 Windows 外部 HTTPS 入口返回 `204`，需要重新登录。Windows 本机模式的同源回环请求返回 `200`、新会话身份、新 `csrf_token` 与 Cookie。仅该回环会话在 `password_configured` 为 `false` 时允许省略 `current_password`。 |
| `GET` | `/api/app/v1/export` | 流式下载 Markdown 和附件 ZIP。 |
| `POST` | `/api/app/v1/import/preview` | 请求体为 ZIP 或 flomo HTML。使用 `format=auto` 探测 ZIP，或显式指定 `moerise-zip`、`memos-zip`、`flomo`、`markdown-zip`。返回 `preview_id`、条数、提示和冲突。 |
| `POST` | `/api/app/v1/import/commit` | 用 `preview_id` 确认导入。可传 `keep_both=true` 将同源不同内容保存为新笔记。 |
| `POST` | `/api/app/v1/import/cancel` | 用 `preview_id` 取消，清除暂存文件。 |
| `GET/DELETE` | `/api/app/v1/trash` | 列出回收站或清空。 |
| `POST` | `/api/app/v1/trash/{memo_id}/restore` | 恢复为删除前的正常或归档状态。 |
| `DELETE` | `/api/app/v1/trash/{memo_id}` | 永久删除一条回收站笔记。 |
| `POST` | `/api/app/v1/attachments` | 预上传单个二进制附件，返回 `token`、`filename`、`type`、`size` 和 `sha256`。 |
| `POST` | `/api/app/v1/notes` | 创建笔记，接收正文与附件，强制要求 `Idempotency-Key` 请求头；写入本地真源并刷新索引，返回轻量化 `attachment_receipts` 摘要回执。 |
| `PATCH` | `/api/app/v1/notes/{memo_id}` | 编辑笔记正文、更新标签、珍藏或取消珍藏、归档或恢复笔记，要求 `Idempotency-Key`；写入本地真源后同步刷新本地索引与变更日志。 |
| `DELETE` | `/api/app/v1/notes/{memo_id}` | 删除指定笔记，JSON 请求体需携带 `source_hash`；将笔记移入回收站并发布删除墓碑，重复删除返回 204。 |
| `GET` | `/api/app/v1/tags` | 获取所有使用中的 `#标签` 及其关联笔记统计计数。 |
| `GET` | `/api/app/v1/calendar` | 获取指定月份每天的笔记数量分布。 |
| `GET`, `HEAD` | `/api/app/v1/notes/{memo_id}/attachments/{attachment_id}/content` | 受保护的媒体附件内容流，支持分段 Range 请求。 |

预上传使用 `multipart/form-data` 的单个 `file` 字段，要求登录 Cookie、`Origin` 和 `X-CSRF-Token`。可通过 `X-Attachment-Filename` 传入以 UTF-8 百分号编码的原文件名，例如 Web 使用 `encodeURIComponent(file.name)`。省略此请求头时采用 `file` 部分的文件名。创建或编辑笔记时，按顺序提交 `uploaded_attachments: [{"token":"…"}]`。该字段和兼容旧客户端的 Base64 `attachments` 互斥。可以提交只含附件的笔记。写笔记的 JSON 请求上限为 16 MiB。

附件暂存满 24 小时后清理。新提交可复用附件目录中摘要和大小相同的文件。遇到 `409 ATTACHMENT_UPLOAD_EXPIRED` 时，按错误对象中从零开始的 `positions` 补传缺件，再用原 `Idempotency-Key` 重试。已经提交成功的请求可用原键重放，即使暂存文件已经清理。相同键提交不同附件内容、名称、类型或顺序会返回 `409 IDEMPOTENCY_CONFLICT`。

导入预览与登录会话绑定，有效期为一小时。过期预览返回 `404`，暂存文件由 Core 定时清理。ZIP 路径必须是安全的相对路径。默认不限大小。配置 `max_import_bytes` 为正数时，上传包和解压后全部条目分别受该上限约束。导出包包含 `manifest.json`、`notes/<YYYY>/` 的 YAML Frontmatter Markdown、`metadata/notes.json` 与 `attachments/`。正文中的受管链接使用包内相对路径。导入时，同源相同内容跳过，异源 ID 冲突时分配新 ID 并更新正文链接和笔记关系。

### 3. 检索、漫步与折枝

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `POST` | `/api/app/v1/search` | 查询 Core 本地索引：`keyword` 使用 FTS5 与标签条件，`semantic` 按向量相似度排序，`hybrid` 融合关键词、标签与语义排名，结果支持分页。 |
| `POST` | `/api/app/v1/walks/start` | 启动一次随机漫步，可指定起始笔记或由系统随机挑选起点。 |
| `POST` | `/api/app/v1/walks/next` | 提交走过的路径，基于语义关联抽取未访问过的下一篇漫步笔记。 |
| `GET` | `/api/app/v1/map` | 读取 `bough-v1` 快照，包含 `years`、`bounds`、`branches`、`moss`、`labels`、`points` 和 `links`。点位对应所有正常笔记，含花形、可见档位、摘要及创建时间。 |
| `POST` | `/api/app/v1/map/rebuild` | 清除快照并增加内存重建代次，返回 `202 {"status":"queued"}`；要求本人会话、同源与 CSRF 校验。 |

`status` 为 `ready`、`empty` 或 `disabled`。快照按已提交的 `projection_revision`、向量代及其投影修订、服务时区自然日和重建代次失效。`layout_frame` 随主枝集合、分组方式或手动重建变化，`layout_version` 标识完整快照。字段定义见 `/openapi.json`，布局见[折枝](FEATURES.md#四折枝-bough)。

关闭 `stargazing.enabled` 时，返回 `disabled_reason: stargazing` 与空点集，刷新返回 `409 STARGAZING_DISABLED`。关闭 Embedding 后，折枝继续提供正常笔记及关联和关键词回响。

### 4. 每日回顾

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `GET` | `/api/app/v1/reviews/daily` | 获取当天全天固定回顾计划及全部选中笔记。 |

### 5. 系统设置与诊断

| 方法 | 路径 | 功能说明 |
| --- | --- | --- |
| `GET` | `/api/app/v1/settings` | 读取系统设置与渠道能力矩阵。 |
| `PATCH` | `/api/app/v1/settings` | 版本化更新系统设置与敏感凭据。 |
| `GET` | `/api/app/v1/models` | 获取模型与向量索引构建进度与状态。 |
| `POST` | `/api/app/v1/models/embedding/check` | 用 `{version, settings?, secrets?}` 探测已保存或候选 Embedding 配置的连通性与维度。 |
| `POST` | `/api/app/v1/channels/check` | 用 `{version, target, settings?, secrets?}` 只读验证一个候选渠道的配置。 |

---

## 二、外部开放接口 (`/api/ext/v1`)

外部 REST 接口使用 `Authorization: Bearer <令牌>`，支持配置中的静态令牌，以及本人在「设置 → 连接与 AI → 访问令牌」创建的动态令牌。没有静态令牌且没有有效手动动态令牌时，`/api/ext/v1` 返回 `404`；启用后未认证或提交仅限 MCP 的 OAuth 令牌返回 `401`。REST 只允许下表操作，已认证的非白名单请求返回 `403`。

| 方法 | 路径 | 所需 Scope | 功能说明 |
| --- | --- | --- | --- |
| `GET` | `/api/ext/v1/notes` | `notes:read` | 分页读取绑定作者的笔记列表。 |
| `GET` | `/api/ext/v1/notes/{memo_id}` | `notes:read` | 获取单篇笔记最新原文与元数据。 |
| `POST` | `/api/ext/v1/search` | `notes:read` | 执行关键词、语义或混合搜索，默认 `hybrid`。 |
| `GET` | `/api/ext/v1/notes/{memo_id}/related` | `notes:read` | 结合关键词、标签及已有文档向量寻找相关笔记，不额外调用模型。 |
| `GET` | `/api/ext/v1/reviews/daily` | `reviews:read` | 读取当天已生成的每日回顾结果（不主动触发生成）。 |
| `GET` | `/api/ext/v1/reviews/{batch_id}` | `reviews:read` | 读取已有回顾批次，复查来源。 |
| `GET` | `/api/ext/v1/sync` | `sync:read` | 查看本地投影与向量索引状态。 |
| `GET` | `/api/ext/v1/sync/notes` | `notes:read` | 按 `cursor` 和 `limit` 读取全量或增量笔记与删除标记。 |
| `GET` | `/api/ext/v1/search/index` | `notes:read` | 查看向量构建与发布代次。 |
| `GET` | `/api/ext/v1/me` | `notes:read` | 查看实例绑定、凭据名称与 Scope。 |
| `GET` | `/api/ext/v1/jobs/{job_id}` | `sync:read` | 查询已保存的同步任务元数据。 |
| `POST` | `/api/ext/v1/discovery/walk` | `notes:read` | 提交起点及路径，执行只读语义漫步。 |

`sync:read` 只返回状态、计数和任务元数据。REST 列表、检索与相关候选默认只返回 `NORMAL`。使用 `include_archived=true` 纳入归档；单查归档时同时传 `state=ARCHIVED`。显式使用 `state=ALL` 也需要开启该开关。POST 检索在 JSON 中传 `include_archived`。

## 三、Model Context Protocol (`/mcp`)

`/mcp` 为 MCP 客户端提供笔记检索、主题探索及按权限授权的写入工具。

- **传输方式与认证**：`/mcp` 使用无会话 Streamable HTTP 并返回 JSON。通过反向代理访问时可保留公网 `Host`。支持静态令牌、手动动态令牌，以及内置 **MCP OAuth 2.1（CIMD + PKCE S256 + RFC 9207 + RFC 8707 + 严格一次性 Refresh Token 轮换）**。当启用了 Web、请求所属 `origin` 为 HTTPS（`public_origin` 或 `extra_origins`）且本地账号已配置密码并处于就绪状态时，OAuth 自动可用：
  - `GET /.well-known/oauth-protected-resource/mcp`（RFC 9728）：声明受保护资源 `<origin>/mcp`、授权服务器 `<origin>` 及最小默认读取权限（`notes:read`、`reviews:read`）。
  - `GET /.well-known/oauth-authorization-server`（RFC 8414）：声明 `authorization_endpoint`（`/oauth/authorize`）、`token_endpoint`（`/oauth/token`）、`client_id_metadata_document_supported: true`、`authorization_response_iss_parameter_supported: true`、`code_challenge_methods_supported: ["S256"]` 与 `token_endpoint_auth_methods_supported: ["none"]`。
  - 未认证调用 `/mcp` 返回 `401` 并附带 `WWW-Authenticate: Bearer resource_metadata="<origin>/.well-known/oauth-protected-resource/mcp", scope="notes:read reviews:read"`（凭据失效或撤销时附加 `error="invalid_token"`）。
  - 授权确认页（`/oauth/authorize`）要求本人会话显式确认权限（写权限默认不勾选）；授权码有效期 5 分钟并绑定发起会话与密码代次，Access Token 有效期 1 小时，Refresh Token 有效期 90 天且严格一次性轮换（重放立即吊销整条授权）。OAuth 令牌仅限 `/mcp` 资源，不可访问 `/api/ext/v1`。
  - 已认证的跨站浏览器请求返回 `403`。`tools/list` 仅列出该令牌当前生效权限授权的工具，直接调用未授权工具返回 JSON-RPC 错误。
- **暴露的 MCP 工具**：
  - `semantic_search`：多模式检索笔记，要求 `notes:read`。
  - `get_memo`：通过 `name`（如 `memos/abc123`）获取笔记，要求 `notes:read`。
  - `list_tags`：统计标签频次（按数量降序、名称升序）、总笔记数与无标签笔记数，支持 `state`、`include_archived` 与 `limit`（默认 200，范围 1–1000），要求 `notes:read`。
  - `list_memos`：分页列出笔记，要求 `notes:read`。默认列出 `NORMAL`；单传 `state: "ARCHIVED"` 只列归档，`include_archived: true` 列出全部状态；显式设置 `state: "ALL"` 时也须传 `include_archived: true`。可选按 `tags`（最多 20 个）、`untagged: true`（与 `tags` 互斥）、`from` / `until`（`YYYY-MM-DD` UTC）筛选，以及 `view: "compact"` 轻量预览（返回 `preview`、`content_length`、`truncated` 与 `attachment_count`）；筛选或 `compact` 游标绑定参数，无筛选 `full` 模式与 REST 游标互通。
  - `get_related_memos`：查找相关笔记，要求 `notes:read`。
  - `semantic_walk`：随机开始或沿语义候选前进，要求 `notes:read`。
  - `note_timeline`：按 `query` 检索并均分时间区间，取每桶排名最高的一条笔记。可选 `from`（含）、`until`（不含，均为 UTC 日期）、`buckets`（默认 6，范围 1–12）。未指定的边界取全部命中的最早或最晚创建时间；空桶返回 `sample: null`。
  - `topic_brief`：按 `query` 聚合命中，笔记去重后计算总数、创建时间跨度和共现标签，最多返回五条代表笔记及其去重片段。时间轴和主题摘要支持 `mode`、`tags`、`include_archived`；两者与 `related_clues` 均要求 `notes:read`。
  - `related_clues`：按 `name` 取起点，用 IDF 排序、排除覆盖超过一半候选笔记的标签，最多沿标签扩展两跳。候选默认只含活跃笔记，显式 `include_archived: true` 可纳入归档；结果不含起点。
  - `get_review_batch`：通过 `batch_id` 读取已有批次，要求 `reviews:read`。
  - `read_daily_review`：读取已生成的当日回顾，要求 `reviews:read`。
  - `create_note`（`notes:create`）：用 `content` 与 `idempotency_key` 创建笔记，可选历史 `create_time`（RFC 3339）。同一令牌与键的重试使用相同参数，不重复创建。
  - `organize_note`（`notes:organize`）：用 `name`、`source_hash` 指定笔记，只允许调整 `state`（`NORMAL` / `ARCHIVED`）、`add_tags`、`remove_tags`。只移除代码和链接之外完全匹配的独立标签；新增去重标签放入末尾标签行。
  - `batch_organize_notes`（`notes:organize`）：单次批量整理 1–50 篇不重复笔记，须提供 `idempotency_key`（同键同参原样重放，同键异参返回 MCP 业务错误 `IDEMPOTENCY_CONFLICT`），可选 `batch_id`（留空自动生成）与 `reason`。每条独立校验 `source_hash`，写入前业务失败隔离记入 `failures` 不影响同批其余条；状态库持久化/快照错误整批回滚。状态库提交后发布索引，若索引发布失败则标记索引待重建并返回错误，恢复索引后以原 `idempotency_key` 重试可直接取回原回执而不重复写入。返回 `batch_id`、`total`、`succeeded`、`changed`、`failed`、`results` 与 `failures`。
  - `edit_note`（`notes:edit`）：用 `name`、`source_hash` 和 `content` 替换正文，不改附件或归档状态。

写工具返回笔记资源名、状态、时间、`source_hash` 与 `revision`。创建和编辑共享 16 MiB 的 MCP HTTP JSON 请求上限。可用 `batch_id` 将同一令牌的多笔操作归为一批，用 `reason` 为修改记录补充说明。每次写入与修订快照同事务提交。MCP 与外部 REST 都不提供永久删除、清空回收站或回滚。

### 本人管理接口

以下路径相对于 `/api/app/v1`，使用本人会话，非读请求还须校验同源和 CSRF：

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| `GET` | `/ai/tokens` | 列出有效手动动态令牌与活跃 OAuth 授权（`kind: "oauth"`）的名称、来源域名、权限和最近使用时间。 |
| `POST` | `/ai/tokens` | 接收 `name`、`scopes`，在创建响应中一次性返回 `token`。 |
| `DELETE` | `/ai/tokens/{token_id}` | 删除手动动态令牌或撤销对应 OAuth 授权，客户端立即失去访问权限。 |
| `POST` | `/oauth/inspect` | 校验 `/oauth/authorize` 原始查询参数与 CIMD 客户端元数据，返回授权确认页所需信息。 |
| `POST` | `/oauth/authorize` | 提交本人授权决定（`allow` / `deny`）与所选 MCP 权限，返回带 `iss` 参数的回调跳转地址。 |
| `GET` | `/ai/revisions` | 按新增倒序列出 AI 修改，支持 `before` 游标，并附带页内各批次的摘要统计（`batches`：总修订数、有效数、去重篇数、最新修订 ID 与统一理由）。 |
| `POST` | `/ai/revisions/rollback` | 用 `revision_id` 回滚一条，或 `actor_id` + `batch_id` 倒序回滚一批；非强制整批回滚可附带 `expected_latest_id` 校验批次范围未被追加或删改（变化时返回 `409 BATCH_CHANGED`）。 |

回滚创建会将笔记移入回收站，其他修订恢复写前快照。成功回滚后，同一笔记从目标修订起的所有较新 AI 修订一并标记已回滚。结果按 `rolled_back`、`skipped_deleted` 和 `skipped_modified` 列出请求中实际应用的修订与仍需处理的项目。`rolled_back` 中的 `id` 标识修订记录，`revision` 是该笔记在整批回滚后的最终版本。批量请求可附上界面已知的 `known_revision_ids`，用于识别查看记录后被永久删除的项目。覆盖后续修改须显式传入 `force_conflicts: true`，并在 `confirmed_conflicts` 中提交用户已确认的 `{id, source_hash}`（取自 `skipped_modified`）。强制重试只处理确认清单里的修订，校验笔记在请求开始时仍是确认的版本，再按历史哈希衔接同一笔记的连续修订。

## 四、请求与失败处理

- 创建笔记接收 `content` 和可选 `attachments`，正文最多 65,536 UTF-8 字节。Core 从正文提取标签，编辑正文时保留导入的独立标签。编辑需提交最新 `source_hash`，可更新 `content`、`state`、`pinned`、`attachments` 和 `remove_attachments`。仅切换珍藏时提交 `{"pinned":true,"source_hash":"…"}`，用 `false` 取消珍藏。
- 笔记的 `revision` 从 1 开始，随内容、附件、珍藏或状态等持久化变更递增。详情、同步条目与写入回执都返回对应笔记版本。`Note` 响应始终返回 `pinned` 布尔值。`source_hash` 单独用于条件写入。
- 创建或编辑结果不明时，保留相同 `Idempotency-Key` 和完整请求体重试。命中幂等账本时返回笔记现存状态与 `revision`，版本保持不变；同键不同内容返回冲突。删除要求来源摘要匹配。
- 客户端处理同步时，同一 `sync_generation` 内只应应用 `revision` 大于或等于本地版本的实体，旧实体缺少 `revision` 时按 0 处理。备份恢复、成功导入新笔记或重建索引后，应用 `reset` 快照替换已确认笔记，另行保留未发草稿和待发任务。如果拉取期间收到本端写入回执，丢弃在途批次并从原游标重拉。
- 模型连接检查需提交设置 `version`；设置修改后先重新读取版本。
- `GET /api/app/v1/admin/notifications` 可按 `kind`（`review` 或 `reply`）和 `status` 组合筛选。筛选后优先返回失败记录，同一状态按创建时间倒序，最多 100 条。状态为 `pending`、`running`、`sent`、`failed`；失败记录通过 `POST /api/app/v1/admin/notifications/{id}/retry` 和空对象请求体重试，见[机器人与推送](BOTS.md#一定时调度与重试机制)。
- REST 错误响应为 `{"error":{"code":"...","message":"...","retryable":false,"request_id":"..."}}`。MCP 工具的业务错误带 `isError: true`，协议错误使用 JSON-RPC `error`。外部读接口在来源不可用时不返回缓存正文；当日回顾未生成时返回 `REVIEW_NOT_FOUND`。
