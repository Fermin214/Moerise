# 参与 Moerise 贡献

欢迎使用中文或英文提交 Issue、Pull Request 与架构讨论。

报告问题时，提供 Moerise 版本、操作步骤、预期行为和实际结果；涉及 Android 时注明系统版本，涉及 Memos 迁移时注明源实例版本。提交示例前去除凭据与私人笔记内容。

较大的功能提议先通过 Issue 讨论需求与设计；修复问题时提供能够复现与验证结果的步骤或测试。

---

## 开发环境

使用 Linux 或 Linux 容器、Go 1.27.4+、Node.js 24+ 与 npm。常规单元测试与 Web 构建无需 Docker 或在线服务；Memos 迁移夹具和 Compose 联合验收需要 Docker，真实模型与渠道测试需独立测试凭据。

```bash
# 下载 Go 依赖
go mod download

# 安装并构建前端
npm --prefix web ci
npm --prefix web run build

# 后端与前端单元测试
go test ./...
npm --prefix web test
```

### 从源码运行

1. 运行 `mkdir -p .local` 和 `cp config.example.json .local/config.json`，把 `state_dir` 和 `index_dir` 分别设为 `.local/state` 与 `.local/index`。
2. 用 `openssl rand -hex 32` 生成 `cursor_secret`。启用 `web.enabled`，将 `web.public_origin` 设为 `http://localhost:3000`，用 `openssl rand -base64 32` 生成独立的 `web.state_encryption_key`。如需调试外部接口，为 `access_tokens` 配置独立令牌及所需 Scope。
3. 构建 Web、校验配置并启动 Core：

```bash
npm --prefix web run build
go run . check-config
go run . serve --host 127.0.0.1 --port 3000 --web-dir web/dist
```

打开 `http://localhost:3000`，使用 `MOERISE_SETUP_TOKEN` 或 `.local/state/.setup-token` 中的令牌认领测试实例，也可停服运行 `go run . init-account --username dev`。Core 在同一端口提供 API 与 `web/dist` 静态文件，修改前端源码后重新构建即可。完整流程见[开发指南](docs/DEVELOPMENT.md)。

---

## 代码结构

完整模块分组与阅读顺序见[架构与源码导览](docs/ARCHITECTURE.md)。

| 路径 | 职责 |
| --- | --- |
| `main.go`、`internal/` | 命令行、共享服务、HTTP API 与平台适配 |
| `internal/openapi_gen.go` | 由 Go 结构体生成的内嵌 OpenAPI v3 契约 |
| `internal/migrations/` | 状态库与索引库的版本化 SQLite 迁移 |
| `web/src/` | 原生 JavaScript、HTML 和 CSS 前端，含同源打包的 CodeMirror 编辑器 |
| `web/assets.go`、`web/build.mjs` | 内嵌静态服务与构建 |
| `web/test/` | Node 单元测试与 Playwright 浏览器测试 |
| `tests/` | 原生 Core、版本升级、Memos 迁移及可选真实供应商集成测试 |
| `scripts/` | 联合验收、性能评测与共用工具，见[脚本说明](scripts/README.md) |
| `docs/` | 产品、架构、接口与运维文档 |

### 开发约定

1. **单作者本地存储**：同一实例的笔记与附件归属绑定作者。笔记正文和附件元数据写入 `state.sqlite3`，附件文件存于状态目录；Memos API 仅用于读取历史迁移数据。
2. **双库边界**：`state.sqlite3` 与附件目录为备份范围。`index.sqlite3` 保存可重建的笔记投影、FTS5 和向量。折枝从已提交投影计算并缓存于内存。
3. **数据库迁移**：结构变化新增编号 SQL 文件，保持已应用迁移不变。
4. **接口权限**：`/api/app/v1` 使用本人会话；`/api/ext/v1` 仅开放只读操作，`/mcp` 按 Scope 分别授权读取、创建、整理和编辑。令牌管理、回滚与永久删除仅限本人会话。

源码与测试约定见[开发指引](AGENTS.md#实现与文档)。

---

## 验证改动

按改动范围选择已有检查：

```bash
go vet ./...
gofmt -l main.go internal tests web/*.go scripts/testweb
go test ./...
npm --prefix web run build
npm --prefix web test

# 浏览器端到端流程
cd web && npx playwright install chromium && npm run test:browser
```

修改同步、Memos 迁移或备份恢复时，先按[原生与迁移集成测试](docs/DEVELOPMENT.md#三原生与迁移集成测试)准备两个发行版基线及 Docker，再执行：

```bash
MOERISE_V040_BINARY=/path/to/moerise_0.4.0_linux_amd64/moerise \
MOERISE_V050_BINARY=/path/to/moerise_0.5.0_linux_amd64/moerise \
go test -tags=integration ./tests -v -count=1
```

---

## 界面国际化

Web 支持简体中文与英语，翻译层位于 `web/src/i18n.js`：

- 中文源文案作为消息键，`web/src/en.js` 提供英语对应文案。
- 缺失翻译回退到中文源文案。
- 浏览器语言未匹配中文时使用英文。

### 界面翻译规范

- 使用 `l('中文文案', { name: value })`，通过 `setText` 或 `setAttr` 绑定；使用完整文案与占位符，让译文能够调整语序。
- 静态元素标注 `data-i18n`，输入提示与辅助名称使用 `data-i18n-placeholder`、`data-i18n-aria-label` 等属性。
- 避免动态拼接消息；保留图标、快捷键与可访问性信息。
- 仅翻译控件和系统提示，笔记正文、标签和附件文件名保持原样。

## 开源协议

贡献内容遵循项目的 [MIT License](LICENSE)。
