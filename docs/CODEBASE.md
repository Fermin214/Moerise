# Moerise 代码导览

本指南介绍仓库布局、服务依赖与常见改动入口。产品行为见[产品与架构](PRODUCT-ARCHITECTURE.md)，环境准备和测试命令见[开发指南](DEVELOPMENT.md)。

---

## 一、从哪里开始阅读

1. **进程入口**：`main.go` 解析命令、加载配置，再由 `internal/app.go` 创建服务并管理生命周期。
2. **请求入口**：`internal/client_api.go` 接收本人会话请求；`internal/api.go` 接收只读外部 REST 请求，`internal/mcp.go` 按令牌权限注册 MCP 工具。
3. **业务服务**：沿路由找到笔记、检索、回顾或地图服务。路由负责协议和权限，业务规则放在共享服务中。
4. **数据边界**：`internal/native_notes.go` 管理笔记与附件；`internal/store.go` 管理双库和事务。`migrate_memos.go` 专用于历史数据迁移。

从一次手机保存可以看清两种同步。`EditorController.enqueue` 将草稿和冻结请求写入 Room，`SyncController` 调用 `NoteWriteQueue` 发送请求。Core 的 `RecordService.Create` 在状态库里保存笔记和幂等记录，提交后刷新索引。响应丢失时，手机用原幂等键重试。

```mermaid
flowchart TD
    Main["main.go"] --> App["App：装配与生命周期"]
    Web["Web / Android"] --> Client["client_*.go：本人会话"]
    External["REST / MCP"] --> ReadOnly["api.go / mcp.go：只读 REST / 分级 MCP"]
    Feishu["飞书私聊"] --> Capture["feishu.go：原样记录"]
    App --> Services["笔记、检索、回顾、地图"]
    Client --> Services
    ReadOnly --> Services
    Capture --> Services
    Services --> Source["附件目录"]
    Services --> State[("state.sqlite3")]
    Services --> Index[("index.sqlite3")]
    Schedule["通知调度"] --> Delivery["review_delivery.go：分片与顺序"]
    Services --> Schedule
    Delivery --> Channels["QQ / 飞书 / Telegram"]
```

`internal/` 是一个 Go 包，按业务前缀组织文件，共享服务由 `App` 显式装配。增加文件时沿用所属业务的前缀；提取独立包时，先明确其职责、依赖方向和对外接口。

---

## 二、仓库目录

| 路径 | 用途 |
| --- | --- |
| `main.go`、根目录 `*_test.go` | 命令行、配置检查、备份恢复和模型诊断命令及其测试 |
| `internal/` | Core 业务服务、平台适配、接口契约和相邻单元测试 |
| `internal/migrations/state/` | 产品状态库结构；`001.sql` 为首次安装基线 |
| `internal/migrations/index/` | 可重建索引库结构；`001.sql` 为首次安装基线 |
| `web/src/` | 浏览器应用源码 |
| `web/test/` | Node 单元测试与 Playwright 浏览器流程 |
| `tests/` | 带 `integration` 构建标签的原生与迁移集成测试 |
| `tests/testdata/` | 检索问题标注与测试数据 |
| `mobile/androidApp/` | Android 入口、生命周期、平台资源和设备流程；`src/benchmark/` 仅进入性能包 |
| `mobile/androidApp/`、`mobile/core/` | 原生 Android 界面、平台存储与纯 Kotlin 模型、同步和 Markdown |
| `mobile/benchmark/` | 独立 Macrobenchmark runner 与 Profile 采集流程 |
| `mobile/gradle/` | 工具链版本、Wrapper 和依赖完整性校验 |
| `scripts/android/` | 构建、隔离服务、设备验收、性能与发行入口 |
| `docs/android/` | 发版前真机检查、安装和第三方许可，工程说明见 [Android 开发](ANDROID.md) |
| `scripts/acceptance/` | Compose、浏览器与 Core 的联合验收 |
| `scripts/performance/` | CPU 配置基准与检索质量评测 |
| `scripts/lib/` | 脚本共用的进程管理工具及测试 |
| `deploy/resources/` | 按 CPU 核数和内存划分的 Compose 资源配置档位 |
| `.github/workflows/` | Go、Web、Android、浏览器和迁移夹具 的 CI 检查及发行 |
| `docs/` | 产品、开发、接口与运维文档 |

根目录保留通用入口：`Dockerfile` 和 `compose.yaml` 定义部署，`.env.example` 与 `config.example.json` 提供配置模板，`go.mod`/`go.sum` 固定 Go 依赖。`.dockerignore`、`.gitignore`、`.gitattributes` 分别约束构建上下文、版本管理和文本格式。`LICENSE`、`CONTRIBUTING*` 与 `AGENTS.md` 说明许可证和贡献约定。

`.local/` 用于本地配置、临时数据和报告，`web/dist/` 是构建产物；两者均不进入版本管理。
Android 文件的版本管理规则见 [Android 开发](ANDROID.md#文件与产物)。

---

## 三、Core 模块索引

以下路径均相对于 `internal/`。同名 `*_test.go` 与实现放在一起。

| 模块 | 源码入口与职责 |
| --- | --- |
| 应用与配置 | `app.go` 装配与关闭；`config.go`、`config_environment.go` 校验部署配置；`resources.go` 识别 CPU/内存并计算后台预算 |
| 接口与权限 | `api.go`、`external_policy.go` 管理外部只读白名单；`api_tokens.go` 管理动态令牌；`client_api.go` 管理本人会话路由；`mcp.go` 注册分级工具 |
| AI 笔记操作 | `mcp_reads.go` 提供时间轴、主题摘要和关联线索；`mcp_writes.go` 限定写入行为；`note_tags.go` 解析标签；`note_revisions.go` 管理修订快照与回滚 |
| 数据契约 | `models.go`、`client_models.go` 定义请求与响应；`openapi_gen.go` 与 `openapi.go` 由 Go DTO 生成 OpenAPI 规范并嵌入 `docs.html` |
| Memos 迁移 | `migrate_memos.go` 拉取并校验迁移数据；`native_transfer_formats.go` 读取 Memos ZIP 和 flomo。 |
| 会话与设置 | `local_auth.go` 管理本地账号、会话和 CSRF。`settings.go` 加密持久设置，`settings_runtime.go` 热更新服务配置。 |
| 笔记与附件 | `notes.go`、`notes_list.go` 提供正文和列表读取；`records.go`、`notes_mutations.go` 校验创建、编辑与删除；`native_notes.go` 提交权威数据；`attachments.go` 管理附件；`native_legacy_writes.go` 续接迁移前的写入记录 |
| 客户端适配 | `client_notes.go`、`client_attachments.go`、`client_search.go`、`client_discovery.go`、`client_map.go` 将共享服务接到本人会话接口 |
| 同步与存储 | `native_index.go` 重建本地投影；`store_local.go` 提供查询与增量变更；`native_backup.go` 处理状态快照和附件恢复。 |
| 检索与漫步 | `chunks.go` 分块并保留原文偏移；`search_index.go` 维护 FTS5；`search.go` 混合排序；`related.go` 查找相关笔记；`discovery.go` 选择漫步候选；`discovery_api.go` 适配只读接口 |
| 向量与观星 | `embedding.go` 适配向量协议；`vector_index.go` 发布向量代次；`map_stars.go` 调用 `services/layout/` 计算星图与关键词主题；`map_stars_store.go` 保存快照；`map.go` 每日 03:00 调度与手动重建；`map_layout.go`、`map_store.go` 提供共享快照类型与索引增量对账 |
| 每日回顾 | `reviews.go` 选择笔记并读取计划；`review_plans.go` 冻结规则与时段分配；`reviews_api.go` 提供只读查询 |
| 通知与渠道 | `notifications.go` 管理调度、发送记录和失败重试；`notification_channels.go` 绑定任务接收方；`review_delivery.go` 生成有序回顾分片；`feishu_delivery.go`、`feishu_review_parts.go`、`telegram_delivery.go` 适配平台 |
| 飞书记录 | `feishu.go` 接收私聊并原样记录；`feishu_crypto.go` 验证回调和加密队列；`feishu_client.go` 处理平台凭据、资源与消息 |
| 机器人私聊 | `bot_qq_gateway.go` 与 `bot_telegram.go` 接收事件，`bot_inbox.go` 在同一事务绑定地址、去重和提交进度，`bot_runtime.go` 写入私密笔记、查询回顾并保存发送结果；`channel_runtime.go` 统一 QQ、Telegram、飞书应用连接与事件唤醒 |

---

## 四、前端模块索引

| 路径 | 用途 |
| --- | --- |
| `web/src/app.js` | 页面启动、会话、笔记卡片、编辑与附件交互 |
| `store.js`、`timeline.js` | 会话内存副本与增量同步；主页和归档的筛选、分页与阅读位置恢复 |
| `shell.js` | 桌面与手机布局切换、导航侧栏、搜索展开与触控手势 |
| `client.js`、`router.js`、`routes.js` | 会话请求、超时与取消；URL、历史、路由焦点与筛选 |
| `draft.js`、`leave-guard.js`、`search-input.js`、`errors.js` | 冻结写入、会话内草稿、输入离开确认、输入法保护与错误文案 |
| `dom.js`、`notes.js`、`modal.js`、`menus.js`、`media.js` | DOM 与图标、笔记卡片、原生模态、菜单键盘与定位、图片尺寸缓存 |
| `discovery.js` | 每日回顾、随机漫步、会话缓存与预取生命周期 |
| `markdown.js` | 安全 Markdown 渲染 |
| `settings.js`、`forms.js` | 按需加载的设置页、字段签名、修改状态与保存 |
| `map.js`、`map-stars-scene.js` | 按需加载的观星页、视口、点位摘要预览与点击命中网格 |
| `map-star-renderer.js`、`map-render-worker.js`、`map-star-paint.js` | 星图后台绘制、摘要增量更新、ImageBitmap 合成与分批回退 |
| `map-star-cloud.js`、`map-density-worker.js`、`map-star-density.js` | 密度任务生命周期、Worker 与共享密度算法 |
| `i18n.js`、`en.js` | 语言选择、消息绑定与英语翻译 |
| `styles.css`、`tokens.css`、`interaction.css`、`shell.css`、`memos.css` | CSS 分层入口、视觉变量、共享交互、主界面与登录样式 |
| `index.html`、`favicon.svg` | HTML 入口和站点图标 |
| `web/build.mjs`、`web/assets.go` | 带内容摘要的静态构建、压缩资源、内嵌服务与缓存策略 |
| `web/MEMOS-LICENSE` | Memos 衍生登录界面代码与样式的许可证 |

---

## 五、修改功能时要一起看什么

| 改动 | 关联入口 |
| --- | --- |
| 请求、响应或权限 | 路由、Go 模型、`openapi_gen.go`、[API 文档](API-V1.md)和相应接口测试 |
| 部署或产品设置 | `config*.go`、`settings*.go`、配置模板、前端设置页与[运行指南](OPERATIONS.md) |
| 数据表结构 | 新增编号 SQL、对应读写、备份恢复与集成测试 |
| 同步、原文或附件 | `native_notes.go`、`native_index.go`、`migrate_memos.go` 与原生及迁移验收 |
| 推送渠道 | 通知队列、共享回顾分片、平台适配与[通知文档](NOTIFICATIONS.md) |
| 界面文字 | 中文源文案、`en.js` 和对应浏览器流程 |

新增工具先放到用途相符的脚本目录，并补充[脚本说明](../scripts/README.md)。新增公开文档在[文档导航](README.md)登记入口。测试按功能命名，生成报告写入 `.local/`。
