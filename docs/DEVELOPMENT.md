# Moerise 开发、测试与发布指南

面向贡献者的环境准备、构建测试与发布入口。架构与源码模块索引见[架构与导览](ARCHITECTURE.md)，联合验收与基准脚本见[脚本说明](../scripts/README.md)，界面规范见 [moerise-client-ui](../.agents/skills/moerise-client-ui/SKILL.md)。

---

## 一、环境与本地启动

- **Go 1.27.4+**：纯 Go SQLite 驱动，构建无需 C 编译器；运行 `go test -race` 需 C 工具链。
- **Node.js 24+ 与 npm**：Web 构建（`esbuild` + `CodeMirror`）与 Playwright 测试。
- **Docker Engine + Compose 2.24+**（按需）：运行 Memos 迁移夹具与 Compose 联合验收。
- **Python 3.11+**：运行发布守护、CI 范围与 Android 打包辅助脚本。

本地调试（Core + Web 热刷新）：

```bash
mkdir -p .local && cp config.example.json .local/config.json
# 将 state_dir / index_dir 设为 .local/state 与 .local/index，配置 cursor_secret、web.enabled、web.public_origin、web.state_encryption_key
npm --prefix web ci
npm --prefix web run build
go run . init-account --username dev
go run . check-config
go run . serve --host 127.0.0.1 --port 3000 --web-dir web/dist
```

`--web-dir` 每次请求直接读取磁盘产物（修改 `web/src/` 后重新 `npm --prefix web run build` 即可刷新）；正式构建省略 `--web-dir`，由二进制内嵌并自带内容哈希与 Brotli/Gzip 预压缩。

---

## 二、Go、Web 与 Windows 验证

```bash
# Go 格式、静态检查、单测与竞态
gofmt -l main.go internal tests web/*.go scripts/testweb
go vet ./...
go test ./...
go test -race -timeout=30m -count=1 ./...

# Web 构建、单测与 Playwright 端到端（首次需 npx --prefix web playwright install chromium）
npm --prefix web run build
npm --prefix web test
npm --prefix web run test:browser
```

- Web 或 Windows 界面改动构建后，运行 `node scripts/ui-review-shots.mjs` 生成交互态 PNG 到 `.local/tmp/ui-review/`，逐张查看确认后清理目录。
- Windows Core 构建与单测（PowerShell）：
  ```powershell
  npm --prefix web ci --omit=dev; npm --prefix web run build
  $env:CGO_ENABLED = '0'; go build -trimpath -o build/moerise-cli.exe .; go vet ./...; go test -count=1 ./...
  ```
  桌面应用 `Moerise.exe` 打包与 WebView2 回归见 [Windows 指南](WINDOWS.md#从源码打包)。

---

## 三、原生与迁移集成测试

涉及存储、迁移、备份恢复或通知改动时，解压 `v0.4.0` 与 `v0.5.0` Linux 发行包运行完整集成测试：

```bash
MOERISE_V040_BINARY=/path/to/moerise_0.4.0_linux_amd64/moerise \
MOERISE_V050_BINARY=/path/to/moerise_0.5.0_linux_amd64/moerise \
go test -tags=integration ./tests -v -count=1
```

修改公开文档标题后，用以下命令校验检索评测语料引用（无需模型配置）：

```bash
go test -tags=integration ./tests -run '^TestSearchQualityCorpus$'
```

向量/折枝基准与真实供应商可选评测（默认跳过）：
- 基准：`go test -p 2 -parallel 2 ./internal -run '^$' -bench 'Benchmark(VectorIndex|Semantic|Bough)' -benchmem`、`node scripts/acceptance/check-stars.mjs --keep`
- 真实 Embedding 检索评测：设置 `MOERISE_SEARCH_QUALITY_CONFIG` 与 `MOERISE_SEARCH_QUALITY_OUTPUT` 运行 `TestSearchQualityLiveAcceptance`（另可用 `scripts/performance/evaluate-search.py`）
- 真实渠道联调：设置 `MOERISE_FEISHU_LIVE_CONFIG`（可选 `MOERISE_FEISHU_LIVE_WEBHOOK`）或 `MOERISE_BOTS_LIVE_CONFIG`（支持 `qq_peer`、`telegram_private_chat_id`、`first`、`quiet_day_qq`）运行 `TestFeishuLiveReviewAcceptance` / `TestFourLiveBotDestinations`

---

## 四、Android 开发与构建

工程位于 `mobile/`（应用模块 `androidApp`，纯 Kotlin 核心 `core/model`、`core/sync`、`core/markdown`，性能模块 `benchmark`），包名 `io.github.fermin214.moerise`（debug 包 `io.github.fermin214.moerise.dev`），最低支持 Android 10（API 29，编译/目标 SDK 36）。

### 文件与产物

- **提交源码**：`mobile/androidApp/src/{main,debug,test,androidTest,benchmark}`、`mobile/core/`、`mobile/benchmark/`、`mobile/androidApp/schemas/`（保留历史 Room schema，版本为 v4）、`mobile/androidApp/src/main/baselineProfiles/`、`mobile/gradle/`、`scripts/android/`、`docs/android/`。
- **忽略产物**：`mobile/**/build/`、`.gradle/`、`.local/android/`、`mobile/local.properties` 与发行签名密钥。

### 工具链与常用命令

Linux 需要 JDK 17、Android SDK 命令行工具（`platforms;android-36`、`build-tools;36.0.0`、`platform-tools`）与 Python 3.11+。脚本默认使用 `JAVA_HOME`/`ANDROID_HOME` 或 `~/.local/share/moerise-android/`：

```bash
# 全套 JVM 单测、Robolectric、Lint 与 debug APK
scripts/android/check.sh

# 仅跑应用 JVM/Robolectric 单测（低配机限制并发）
./mobile/gradlew -p mobile --no-daemon --max-workers=2 :androidApp:testDebugUnitTest

# 真实 Core API 联调
scripts/android/live-check.sh
```

### 性能测量与 Baseline Profile

在 USB 连接 arm64 真机的 Linux/WSL2 环境中，配置 `ANDROID_SERIAL` 与 `MOERISE_ANDROID_FIXTURE` 后执行：

```bash
scripts/android/benchmark.sh profile   # 采集并更新 baseline-prof.txt / startup-prof.txt
scripts/android/benchmark.sh run       # 测量冷启动、后台返回与 1k/5k 折枝首绘/手势（也可单跑 startup / stars）
```

### 许可校验与签名打包

更新 Gradle 依赖后重新导出依赖并同步许可声明：

```bash
python3 scripts/android/licenses.py            # 更新 docs/android/THIRD_PARTY_NOTICES.md
python3 scripts/android/licenses.py --check    # CI 校验模式
```

构建发行 APK（ABI `arm64-v8a`、`x86_64`，自动校验 R8、签名与 16 KiB 对齐）：

```bash
scripts/android/release.sh --unsigned
# 或配置 MOERISE_ANDROID_KEYSTORE / KEY_ALIAS / STORE_PASSWORD / KEY_PASSWORD 后：
scripts/android/release.sh --sign
```

---

## 五、CI 与发布流程

- **PR 门禁（`Checks`）**：按修改路径自动运行 Go（含 Linux/Windows 构建与竞态）、Web（单测 + Chromium 端到端）、Android（JVM/Lint、Release/Performance APK、Core API）及发布守护检查，由 `PR gate` 汇总。排查方式见 [moerise-ci](../.agents/skills/moerise-ci/SKILL.md)。
- **主干构建（`Main CI`）**：合并至 `main` 后并行产出 Linux `amd64`/`arm64` 安装包与镜像摘要、Windows `amd64` 压缩包（`windows-amd64`）与正式签名 Android APK（`android-release`，自动核对与旧正式版同签名且 `versionCode` 递增）。
- **正式发布（`Publish release`）**：
  1. 先通过 PR 对齐版本号：`internal/config.go`、`web/package.json`（及锁文件）、`compose.yaml`、`.env.example`、`mobile/androidApp/build.gradle.kts`（`versionName` 与递增 `versionCode`）。
  2. 用发布提交对应成功 `Main CI` 的正式签名 APK 完成[发版前真机检查](android/RELEASE-CHECKLIST.md)。
  3. 在 GitHub Actions 运行 `Publish release`，填入同一 `Main CI` 运行 ID，复用已验证产物发布 `v<版本>`（支持 `both`、`core-web`、`android` 模式）。
