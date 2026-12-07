# Moerise 开发指南

本指南面向 Moerise 代码贡献者，提供本地开发环境配置、测试套件执行、端到端集成验收及评测流程说明。

源码阅读顺序与模块职责见[代码导览](CODEBASE.md)；跨服务验收和性能工具见[开发脚本](../scripts/README.md)。

---

## 一、环境准备

- **Go 1.27.4+**：服务端编译、运行测试与静态检查。构建无需 C 编译器（`modernc.org/sqlite` 纯 Go 驱动）；运行 `go test -race` 需 C 工具链。
- **Node.js 24+ 与 npm**：构建和测试 Web 前端。
- **Docker Engine 与 Compose 2.24+**：运行迁移夹具及 Compose 联合验收。日常单元测试无需 Docker。
- **Git**：版本控制。
- **Python 3**：运行发布守护和含 ZIP 夹具的验收。

---

## 二、本地开发起步

### 1. 依赖管理
```bash
go mod download
go mod verify
```

### 2. 本地 Core 服务调试

1. 复制配置模板到本地：

   ```bash
   mkdir -p .local
   cp config.example.json .local/config.json
   ```

2. 将 `state_dir` 和 `index_dir` 分别设为 `.local/state` 与 `.local/index`，生成独立的 `cursor_secret`；如需调试外部接口，为 `access_tokens` 配置独立令牌及所需 Scope。
3. 启用 `web.enabled`，将 `web.public_origin` 设为 `http://localhost:3000`，用 `openssl rand -base64 32` 生成独立的 `web.state_encryption_key`。
4. 用 `moerise init-account`（源码运行可执行 `go run . init-account --username dev`）创建测试账号。按下一节完成 Web 构建后，校验配置并启动 Core：

   ```bash
   go run . check-config
   go run . serve --host 127.0.0.1 --port 3000
   ```

### 3. Web 前端开发与热运行
先构建网页，再编译或启动 Core：
```bash
npm --prefix web ci
npm --prefix web run build
go run . serve --host 127.0.0.1 --port 3000 --web-dir web/dist
```

访问 `http://localhost:3000`。`--web-dir` 在每次请求时读取磁盘文件；修改源码后重新执行 Web 构建即可刷新。发布构建不传此参数，网页由二进制内嵌提供。

仅构建发行产物时使用 `npm --prefix web ci --omit=dev` 安装 CodeMirror 和 esbuild。浏览器测试使用完整的 `npm --prefix web ci` 安装 Playwright。

---

## 三、代码检查与测试套件

### 1. 基础代码分析与单元测试
日常提交前必须通过以下检查：
```bash
# 代码格式化检查（无输出即为通过）
gofmt -l main.go internal tests

# Go 静态分析
go vet ./...

# Go 后端单元测试
go test ./...

# 前端构建与测试
npm --prefix web run build
npm --prefix web test
```

### 2. 内存竞争检测 (Race Detector)
在具备 C 工具链的环境中执行：
```bash
go test -race ./...
```

### 3. Windows Core 构建与单元测试

在仓库根目录用 PowerShell 执行。命令行产物为 `build/moerise-cli.exe`，可运行 `.\build\moerise-cli.exe version` 查看版本。桌面应用 `Moerise.exe` 的构建与打包见 [Windows 桌面指南](WINDOWS.md)。

```powershell
npm --prefix web ci --omit=dev
npm --prefix web run build
$env:CGO_ENABLED = '0'
go build -trimpath -o build/moerise-cli.exe .
.\build\moerise-cli.exe version
go vet ./...
go test -count=1 ./...
```

---

## 四、Playwright 浏览器自动化测试

发往 `main` 的 PR 按变更路径运行检查。Go 改动并行运行 Linux 构建与单元测试、竞态检测、原生及迁移集成测试，以及 `windows-latest` 上的 Core 构建与单元测试。Web 或其共用脚本改动运行 Web 检查。Android 客户端、Core 或隔离联调输入改动运行 Android JVM 测试、Lint、APK 构建与真实 Core API 联调。发布守护测试由 `scope` 按路径执行。手动运行 `Checks` 覆盖全部组及 Linux 发布预演。同一 PR 推送新提交会取消旧检查，`PR gate` 要求新提交的全部适用检查通过。失败步骤、耗时和产物的查询方法见 [CI 排查技能](../.agents/skills/moerise-ci/SKILL.md)。

Moerise Web 前端使用 Playwright 覆盖真实的端到端浏览器交互：

```bash
# 安装 Chromium 浏览器内核
cd web
npx playwright install chromium

# 执行完整浏览器测试套件
npm run test:browser
```

浏览器缺少系统库时，按 Playwright 提示安装依赖。CI 通过 `MOERISE_PLAYWRIGHT_CHANNEL=chrome` 使用 Runner 预装 Chrome，并通过 `MOERISE_PLAYWRIGHT_MODULE` 指定 Playwright 模块路径。本地安装 Chromium 后可直接运行测试。

### 专项浏览器测试说明
- `web/test/browser.mjs`：基础页面交互、Markdown 渲染与实时预览、写作区输入法和严格 CSP、多维筛选。
- `web/test/settings-browser.mjs`：动态设置保存、凭据加密、版本冲突与时区热更新。
- `web/test/discovery-browser.mjs`：每日回顾全天计划浏览、随机漫步路径步进与中断重试。
- `web/test/map-browser.mjs`：年份与 LOD、键盘阅读、回响跳转和版本不匹配；单二进制截图流程见 `scripts/acceptance/check-stars.mjs`。

---

## 五、原生与迁移集成测试

存储、迁移、备份恢复和通知改动使用隔离实例验收。

先解压正式 `v0.4.0` 与 `v0.5.0` Linux 发行包，保留包内的 `moerise` 与同目录的 `config.example.json`。折枝集成场景使用隔离 Core。

```bash
MOERISE_V040_BINARY=/path/to/moerise_0.4.0_linux_amd64/moerise \
MOERISE_V050_BINARY=/path/to/moerise_0.5.0_linux_amd64/moerise \
go test -tags=integration ./tests -v -count=1
```

原生场景使用隔离 Core。`v0.5.0` 升级场景用正式旧版写入带附件的笔记，验证升级后的版本回执、增量同步和完整目录回退。`v0.4.0` 迁移场景启动固定摘要的 Memos 0.31.x 容器，验证附件与作者 ID 保留、重新登录和回退，并清理容器与匿名数据卷。

需要同时验证 Compose 部署、内嵌 Web 和真实浏览器时，使用[联合验收脚本](../scripts/README.md#一联合验收)。

### 可选的真实供应商测试

以下测试均需 Docker 和独立测试配置，普通 CI 默认跳过。配置文件放在 `.local/`，报告使用新的输出路径。

| 测试 | 必需环境变量 | 行为 |
| --- | --- | --- |
| `TestSearchQualityLiveAcceptance` | `MOERISE_SEARCH_QUALITY_CONFIG`、`MOERISE_SEARCH_QUALITY_OUTPUT` | Linux 下以仓库文档为材料调用真实 Embedding，测量检索质量、延迟与资源占用；可能产生模型费用 |
| `TestFeishuLiveReviewAcceptance` | `MOERISE_FEISHU_LIVE_CONFIG` | 向配置的真实飞书接收方发送虚构笔记与图片；可用 `MOERISE_FEISHU_LIVE_WEBHOOK` 提供含 `url`、`secret` 的 JSON 文件，追加群 Webhook 测试 |
| `TestFourLiveBotDestinations` | `MOERISE_BOTS_LIVE_CONFIG` | 在隔离 Core 中核对三种私聊的笔记、回执和回顾，按真实时钟依次向四种目的地投递 |

四渠道测试配置为 JSON。`channel` 使用配置模板中的字段，填写专用 QQ、Telegram、飞书应用凭据和飞书群 Webhook。`timezone` 填实例时区。首次接入时，在约 8 分钟内向三个机器人各发一句带 `#验收` 的笔记，再发 `/回顾`。Telegram 启动链接保存在配置文件旁的私有临时文件中，按日志给出的路径打开链接并点「开始」。

已有私聊地址时，可在顶层填写 `qq_peer`（该 QQ 机器人的本人 OpenID）和 `telegram_private_chat_id`（该 Telegram 机器人的本人私聊 ID，使用字符串）。填写 `qq_peer` 后，程序先发一条 QQ 定时回顾作为通知，收到后有约 20 分钟发送三种私聊消息。填写 `telegram_private_chat_id` 后可直接在原私聊发消息。用 `first` 可指定第一个时段，格式为带时区偏移的 RFC 3339 整分时间。四个目的地在同一天验收，运行时设置 `-timeout=1h`。

要额外验证 QQ 在当天没有私聊消息且回复窗口已过时能主动推送，可在顶层设置 `quiet_day_qq` 为 `true`，并使用 `-timeout=36h`。发送测试消息后保持 QQ 私聊安静，程序会在次日同一时刻检查平台回执。测试结束后自动清理临时链接、Docker 实例和笔记。

单独排查私聊收发时，用 `-run '^TestFourLiveBotDestinations$/^private$'`。`first` 可以设晚一些，为人工发消息预留时间。需要在多次联调中复用同一 Telegram 启动链接时，在私有配置里设置固定的随机 `cursor_secret`。

设置对应环境变量后，按测试名选择执行：

```bash
go test -tags=integration ./tests -run '^TestSearchQualityLiveAcceptance$' -v -count=1 -timeout=30m
```

检索评测读取 `tests/testdata/search-quality.json` 的来源列表和问题标注，并记录各篇材料的 SHA-256。修改文档标题时需同步标注引用，可用 `go test -tags=integration ./tests -run '^TestSearchQualityCorpus$'` 检查语料引用，无需真实模型配置。

---

## 六、基准测试与检索质量评测

### 1. 向量扫描与折枝联合验收

```bash
go test -p 2 -parallel 2 ./internal -run '^$' -bench 'Benchmark(VectorIndex|Semantic|Bough)' -benchmem
node scripts/acceptance/check-stars.mjs --keep
```

折枝验收使用单个 Core 导入 100 记、2200 记和无标签四时夹具，测量快照读耗时，在宽窄屏检查全岁、单年与双主题构图。已有 Web 构建时可传 `--skip-web-build`。自定义笔记和预生成向量见[脚本说明](../scripts/README.md#一联合验收)。

### 2. 检索效果评测脚本
提供标准评测脚本 `scripts/performance/evaluate-search.py`，用于对标注问题集评测 Hit@5、MRR@5 及查询延迟：

```bash
python3 scripts/performance/evaluate-search.py --config .local/config.json --credential reader --questions .local/search-questions.json
```

先运行已完成同步与向量构建的 Core，在配置中提供名为 `reader`、含 `notes:read` 的访问凭据。问题文件为 JSON 数组，每项包含 `query` 与预期资源名数组 `expected`，可附 `state` 和 `tags`；输出路径默认 `.local/search-evaluation.json`，需使用新的文件名。向量扫描基准只测计算过程，完整 API 延迟还包含来源认证、模型请求与原文复查。

---

## 七、开发与提交规范

1. **接口规范同步**：当修改 `internal/models.go` 或 `internal/client_models.go` 或路由时，同步更新 `internal/openapi_gen.go` 生成规则以及 [API 文档](API-V1.md)。
2. **数据库迁移规范**：涉及 SQLite 数据表结构变动时，必须在 `internal/migrations/` 中新增编号递增的 SQL 迁移文件，**严禁修改已发布的旧迁移文件**。
3. **敏感信息隔离**：测试用例、脚本与文档中严禁硬编码真实的私有密钥、生产 Token 或包含用户私人数据的笔记原文。

## 发布

PR 按改动范围运行 Linux 发布预演。AMD64 和 ARM64 各自构建安装包和 Core 镜像，并验证镜像启动与服务探测。AMD64 还验证单容器 Compose 部署。手动运行 `Android release` 使用临时密钥，验证 APK 构建、签名、16 KiB 对齐和发布附件。

Go 检查的 `go-suites (windows)` 从解压目录运行 CLI 冒烟，并上传 `windows-preview-amd64` 供真机验收。合并后，`Main CI` 并行构建 Linux AMD64、Linux ARM64、Windows AMD64 和签名 APK。Linux 任务保存安装包和镜像摘要。Windows 任务将正式 ZIP 和校验元数据上传到 `windows-amd64`。Android 任务使用生产密钥签名，校验产物的签名证书与 `v0.5.0` 正式 APK 一致、`versionCode` 严格高于该包，并保存 APK、校验和及构建附件。发布前用该次运行的正式签名 APK 完成[发版前真机检查](android/RELEASE-CHECKLIST.md)。

准备联合发版时，通过一个 PR 对齐 Core、Web 和 Android 的版本号，同时更新 OpenAPI、npm 锁文件、Compose 和 `.env.example` 中的版本。Core 与 Web 的版本以 `internal/config.go` 和 `web/package.json` 为准。Android 在 `mobile/androidApp/build.gradle.kts` 中更新 `versionName` 并递增 `versionCode`。

在 Actions 启动 `Publish release`，填写发布提交对应的成功 `Main CI` 运行 ID。默认的 `both` 核对同一次运行的产物及版本，发布一个 `v<版本>` Release。公开附件包括 Linux AMD64 和 ARM64 安装包、`moerise_<版本>_windows_amd64.zip` 和签名 APK。APK 的校验和、构建元数据、许可归档、安装说明和混淆映射保存在 `Main CI` 的 `android-release` 产物中，供发布前核验。同版本 Core 镜像使用该次运行记录的摘要。

单独发布 Core/Web 时选择 `core-web`，标签为 `v<版本>`，公开附件包括 Linux 安装包和 Windows ZIP。单独发布 Android 时选择 `android`，标签为 `android-v<版本>`，公开附件为签名 APK。标签已指向其他提交或已公开的同标签附件不同，工作流会终止。正式构建产物保留 90 天，或以仓库设置允许的期限为准。
