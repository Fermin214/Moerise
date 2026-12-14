# Moerise 开发指引

Moerise 是单用户自托管笔记系统。`internal/` 是按业务前缀组织的单个 Go 包，使用双 SQLite；`web/` 是原生 JS/HTML/CSS，由 Node 构建并由 Go 内嵌；`cmd/moerise-desktop/` 为 Windows 桌面壳；`mobile/` 为原生 Android（Kotlin + Compose + Room）。工具链版本以 [go.mod](go.mod) 和 [web/package.json](web/package.json) 为准。

## 文档与专项入口

| 场景 | 入口 |
| --- | --- |
| 架构、目录索引与改动检查表 | [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| 环境配置、完整测试与发布流程 | [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)、[scripts/README.md](scripts/README.md) |
| 接口契约与 MCP 权限 | [docs/API-V1.md](docs/API-V1.md) |
| 运维配置、Windows 桌面、机器人、功能原理 | [docs/OPERATIONS.md](docs/OPERATIONS.md)、[docs/WINDOWS.md](docs/WINDOWS.md)、[docs/BOTS.md](docs/BOTS.md)、[docs/FEATURES.md](docs/FEATURES.md) |
| 专项交付规范（按任务读取） | `.agents/skills/`：`moerise-go-delivery`、`moerise-client-ui`、`moerise-bot-channels`、`moerise-ci` |

## 架构硬不变量

- **双库隔离**：`state.sqlite3` + `attachments/` 是唯一权威备份源；`index.sqlite3`（投影、FTS5、向量）可随时从状态库重建且不得丢失产品状态。
- **权限边界**：`/api/app/v1` 仅本人会话（同源 + Cookie + CSRF）；`/api/ext/v1` 只读；`/mcp` 按 Scope 注册且写入须与写前快照同事务落盘；`sync:read` 永不返回笔记正文；令牌管理、回滚与永久删除仅限本人会话。
- **单向迁移与单一真源**：数据库结构变更在 `internal/migrations/{state,index}/` 新增编号 SQL，不改旧迁移；前端源码只改 `web/src/`（`web/dist/` 为构建产物）；公开文档不写内部计划或过程记录（统一放 Git 忽略的 `.local/`）。
- **业务下沉**：业务规则写在共享服务中，路由负责协议与权限；折枝从已提交投影计算内存快照。

## 常用验证命令（仓库根目录执行）

| 改动范围 | 命令 |
| --- | --- |
| Go 业务与接口 | `gofmt -l main.go internal tests web/*.go scripts/testweb`、`go vet ./...`、`go test ./...`、`go test -race -timeout=30m -count=1 ./...` |
| Web 逻辑与界面 | `npm --prefix web run build`、`npm --prefix web test`、`npm --prefix web run test:browser` |
| 界面交互态自查 | `node scripts/ui-review-shots.mjs`（逐张查看 `.local/tmp/ui-review/*.png`，提交前删除） |
| Android JVM 单测 | `./mobile/gradlew -p mobile --no-daemon --max-workers=2 :androidApp:testDebugUnitTest`（与 `go test -race` 分开运行） |
| 检索语料与脚本守护 | `go test -tags=integration ./tests -run '^TestSearchQualityCorpus$'`、`node --test scripts/lib/*.test.mjs scripts/android/fixture-policy.test.mjs`、`python3 -B -m unittest discover -s scripts/release -p 'test_*.py'` |
| CI 范围与门禁 | `python3 -B scripts/android/ci-scope.test.py`、`bash .agents/skills/moerise-ci/inspect.sh workflow main` |

原生/Memos 迁移集成测试、Docker Compose 联合验收与 Android 真机检查入口见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) 与 [docs/android/RELEASE-CHECKLIST.md](docs/android/RELEASE-CHECKLIST.md)。
