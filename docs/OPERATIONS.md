# Moerise 运行、维护与恢复指南

Moerise Core 支持 Docker Compose、Linux 与 macOS 命令行、Windows 本机模式。单个进程提供内嵌 Web、客户端 API、检索、回顾、折枝与机器人收发。

---

## 一、配置分层与环境变量

Moerise 配置分三层：

1. **部署配置（基础设施）**：通过 `.env`（非空值优先）或 `config.json` 传入，如密钥、监听端口、公开源地址、数据目录与配额。模板见根目录 `.env.example` 与 `config.example.json`。
2. **产品持久设置（日常偏好与凭据）**：时区、回顾规则、折枝开关、Embedding 与机器人凭据仅在首次初始化时读取部署值，之后以 `state.sqlite3` 中加密保存的设置为准（AES-256-GCM，由 `MOERISE_STATE_ENCRYPTION_KEY` 派生），保存后热生效；重启或重建索引均保留。
3. **本机偏好**：外观、语言与可选统计开关保存在各设备本地（Web `localStorage` / Android `SharedPreferences`）。

| 环境变量 | JSON 键名 | 默认值 | 说明与约束 |
| --- | --- | --- | --- |
| `MOERISE_INSTANCE_ID` | `instance_id` | 首次生成 | 单作者实例标识，已有实例沿用状态库中的值 |
| `MOERISE_SETUP_TOKEN` | — | 自动生成 `.setup-token` | 首次认领实例用令牌 |
| `MOERISE_CURSOR_SECRET` | `cursor_secret` | 自动生成 | 分页签名与安全哈希随机密钥（至少 32 字符） |
| `MOERISE_STATE_ENCRYPTION_KEY` | `web.state_encryption_key` | 自动生成 | 32 字节 Base64 主密钥，用于加密凭据与待写正文 |
| `MOERISE_WEB_ENABLED` | `web.enabled` | Compose 为 `true`；Core 默认 `false` | 启用内嵌 Web 与本人会话接口 |
| `MOERISE_PUBLIC_ORIGIN` | `web.public_origin` | Web 启用时必填 | 浏览器访问的完整 origin（协议 + 主机名 + 端口） |
| `MOERISE_EXTRA_ORIGINS` | `web.extra_origins` | `[]` | 本人会话与客户端同步的额外 HTTPS origin（逗号分隔，最多 4 个不同主机名） |
| `MOERISE_ACCESS_TOKEN` | `access_tokens` | 可选 | 静态外部访问令牌（无静态或活跃手动动态令牌时关闭 `/api/ext/v1`；启用 Web、配置 HTTPS 公开源且本地账号已配置密码就绪后 `/mcp` 自动支持内置 OAuth 2.1） |
| `MOERISE_TIMEZONE` | `timezone` | `Asia/Hong_Kong` | IANA 时区，用于回顾计划与时间线显示 |
| `MOERISE_STARGAZING_ENABLED` | `stargazing.enabled` | `true` | 初始化折枝开关，已保存设置优先 |
| `MOERISE_TELEMETRY_FORWARDING` | `telemetry_forwarding` | `true` | 是否允许转发用户同意分享的匿名汇总计数（重启生效） |
| `MOERISE_ATTACHMENT_QUOTA_BYTES` | `attachment_quota_bytes` | `0`（不限） | 正数同时限制预上传单文件与附件去重后的总容量 |
| `MOERISE_MAX_IMPORT_BYTES` | `max_import_bytes` | `0`（不限） | 正数分别限制导入包大小与解压总量 |
| `MOERISE_STATE_DIR` | `state_dir` | `/data/state` | 权威状态库 `state.sqlite3` 与 `attachments/` 目录 |
| `MOERISE_INDEX_DIR` | `index_dir` | `/data/index` | 可重建索引库 `index.sqlite3` 目录 |

沿用旧模板的部署若需要取消配额，可移除旧的正数配置或设为 `0`。回退至 0.6.1 前需移除显式的 `0`，使旧版采用其内置上限。

未显式配置的实例密钥保存在 `<state_dir>/instance-keys.json`。已有环境变量或 `config.json` 中的密钥继续生效，升级时保留它们。状态库已有加密数据时，启动必须能读取它原来使用的主密钥。

需要显式配置时，分别生成独立随机值。

```bash
openssl rand -hex 32     # MOERISE_ACCESS_TOKEN
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
```

---

## 二、部署与账号

### 1. 部署与账号

在仓库目录启动。需要修改端口、域名或镜像版本时，将 `.env.example` 复制为 `.env` 后修改。

```bash
docker compose up -d --build moerise
```

- 直接部署已发布镜像时，将 `MOERISE_IMAGE_TAG` 设为所需版本，并省略 `--build`。
- 容器使用只读根文件系统，自定义编排需为非 root 用户挂载可写 `/tmp`（权限 `1777`）供 SQLite 临时文件使用。
- 打开 `http://localhost:3000`，使用 `MOERISE_SETUP_TOKEN`（未设置时通过 `docker compose cp moerise:/data/state/.setup-token - | tar -xO` 读取）认领实例并设置登录名和密码；也可停服执行 `docker compose run --rm --no-deps moerise init-account --username <登录名>`。
- 改密可在设置页操作或停服运行 `docker compose run --rm --no-deps moerise reset-password`（自动化支持 `--password-stdin`），改密后各端需重新登录。
- 「设置 → 账号与数据」支持导入 Moerise ZIP、Memos ZIP、flomo HTML 或含图片的 flomo ZIP，以及标准 Markdown ZIP。数据导出和 30 天回收站也在此处。

### 2. HTTPS、多入口与健康检查

Core 默认绑定回环地址并在 `3000` 端口同时提供网页与 API。远程访问须前置 HTTPS 反向代理，并将 `MOERISE_PUBLIC_ORIGIN` 设为实际外部 origin。

同时使用本机回环地址与手机远程同步时，将回环地址留在 `web.public_origin`，把 Cloudflare Tunnel、反代或 Tailscale Serve 提供的 HTTPS 地址写入 `web.extra_origins`（各入口须不同主机名；反代须透传原始 `Host` 与单个 `X-Forwarded-Proto: https`）。各地址分别登录，移除地址后重启自动撤销对应会话。

健康检查端点：
- `GET /health/live`：返回 `200` 表示进程存活。
- `GET /health/ready`：返回 `200 {"status":"ready"}` 表示双库与迁移就绪（迁移中返回 `503`）。

```bash
curl --fail http://localhost:3000/health/ready
docker compose logs --tail=100 moerise
```

### 3. Linux 与 macOS 命令行

Linux 和 macOS 的命令行包内嵌 Web。macOS 在发布页按芯片选择 `darwin_arm64`（Apple 芯片）或 `darwin_amd64`（Intel）。解压后在包目录运行：

```bash
MOERISE_STATE_DIR=./state MOERISE_INDEX_DIR=./index MOERISE_WEB_ENABLED=true MOERISE_PUBLIC_ORIGIN=http://localhost:3000 ./moerise serve --host 127.0.0.1 --port 3000
```

用 `state/.setup-token` 中的令牌在 `http://localhost:3000` 认领实例。

如果 macOS 拦截从 Moerise 发布页下载的二进制文件，可以在「系统设置 → 隐私与安全性」中为这一次启动选择「仍要打开」，再运行命令。[Apple 启动说明](https://support.apple.com/zh-cn/102445)

### 4. 旧版折枝升级

若从包含独立 `layout` 副服务的旧版 Compose 升级：先完整备份，执行 `docker compose stop layout && docker compose rm -f layout`，清理 `.env` 中的 `MOERISE_LAYOUT_*`、`LAYOUT_*` 及 `stargazing` profile 后启动新版单容器 `moerise`，并同步升级 Android APK。

回退到未提供 `/sw.js` 的 Core 时，首次打开 Web 可能仍显示缓存的新版页面。后台收到 `/sw.js` 的 `404` 后会清除缓存首页，下次打开加载回退版本。

---

## 三、服务器资源配置建议

Core 自动读取 Linux cgroup v1/v2 配额计算 Go 内存预算与后台并发（显式 `GOMEMLIMIT` 优先）。`deploy/resources/` 提供常见规格预设，可直接合并进 `.env`：

| 服务器规格 | 推荐预设 | Core 内存上限 |
| --- | --- | --- |
| 1 核 / 1 GiB | `deploy/resources/1c1g.env` | 256 MiB |
| 2 核 / 1 GiB | `deploy/resources/2c1g.env` | 384 MiB |
| 2 核 / 2–4 GiB | `deploy/resources/2c2g.env` | 512 MiB |
| 4 核 / 4–8 GiB | `deploy/resources/4c4g.env` | 768 MiB |

---

## 四、备份、恢复和索引重建

完整备份包含 `state.sqlite3`、`<state_dir>/attachments/` 和已有的 `instance-keys.json`。如果通过 `.env` 或 `config.json` 指定了状态加密主密钥，另外保存该配置，恢复时继续提供原密钥。`index.sqlite3` 中的投影、FTS5 与向量索引可从状态库重建。

停服后执行备份（输出目录必须尚未存在；Core 迁移前自动生成的 `<state_dir>/backups/` 仅含数据库文件，完整备份请使用 `backup` 命令）：

```bash
docker compose stop moerise
docker compose run --rm --no-deps -T moerise backup --output /backups/state-snapshot
docker compose up -d moerise
```

恢复与同版本回滚会校验文件 SHA-256、数据库完整性和加密设置，通过后才替换数据。原状态库、附件和已有的 `instance-keys.json` 会保全到 `--safety-backup` 指定的新目录。恢复后自动撤销旧会话与动态令牌，停止旧通知重发，并在启动后重建索引。

```bash
docker compose stop moerise
docker compose run --rm --no-deps -T moerise restore \
  --source /backups/state-snapshot --safety-backup /backups/before-restore
docker compose up -d moerise
```

- 现用库的实例 ID 与作者须与备份一致；仅当现用库损坏无法读取绑定时，核对 `manifest.json` 后可加 `--confirm-unreadable-state`。
- 同版本回滚命令：`moerise rollback --backup <备份目录> --safety-backup <新目录>`。
- 立即重建索引：停服执行 `moerise rebuild-index`（普通启动也会自动补齐缺失或落后的索引）。

---

## 五、从 Memos 迁移与回退

适用于将 `v0.4.0` 绑定的 Memos 0.31.x 数据单向迁移至 Moerise 自有存储：

1. 停写并备份 `v0.4.0` 状态库、Memos 数据卷、旧配置与状态加密密钥，保留 Memos 服务供迁移读取；保持实例标识与 `MOERISE_PUBLIC_ORIGIN` 不变。
2. 启动新版 Core 或运行 `init-account` 完成状态库升级与本地账号初始化（自动继承原作者 ID）。
3. 停服后运行迁移命令，输入原作者 PAT（自动化支持 `--token-stdin`；若旧公开地址与内网拉取地址不同，加 `--public-url <旧公开地址>`）：

   ```bash
   moerise migrate-memos --url <Memos 0.31.x 地址>
   ```

4. 命令会分页拉取全部正常与归档笔记、核验附件并重建索引（中断可重跑；完成前业务接口返回 `503`）。完成后启动 Core 核对数据再下线 Memos；Android 使用新本地用户名重新登录即可衔接原有本地队列。
5. 如需回退 `v0.4.0`：先导出新增笔记，停服执行 `moerise rollback --backup <升级前裸快照> --safety-backup <新目录>`，换回旧配置与 `v0.4.0` 二进制。
