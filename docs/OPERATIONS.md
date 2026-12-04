# Moerise 运行、维护与恢复指南

Moerise Core 支持 Docker Compose 与 Linux 原生二进制运行。单个 Core 提供 Web、Android 接口、检索、回顾与折枝。

---

## 一、配置参数与环境变量对照

配置模板位于仓库根目录的 `.env.example` 与 `config.example.json`。下表列出常用环境变量，非空值优先于 JSON；模型与渠道等日常字段仅在首次初始化时读取部署值，之后以加密持久设置为准。

| 环境变量 | JSON 键名 | 默认值 | 说明与约束 |
| --- | --- | --- | --- |
| `MOERISE_INSTANCE_ID` | `instance_id` | 首次生成 | 单作者实例标识。已有实例沿用状态库中的值。 |
| `MOERISE_SETUP_TOKEN` | — | 启动时生成 `.setup-token` | 部署者持有的首次认领令牌。 |
| `MOERISE_ATTACHMENT_QUOTA_BYTES` | `attachment_quota_bytes` | 2 GiB | 附件总容量上限。 |
| `MOERISE_MAX_IMPORT_BYTES` | `max_import_bytes` | 512 MiB | 导入 ZIP 的容量上限，单条目最多 64 MiB。 |
| `MOERISE_ACCESS_TOKEN` | `access_tokens` | 可选 | 环境变量提供静态只读令牌；JSON 可为每个静态令牌指定独立 Scope。无静态或活跃动态令牌时关闭外部接口。 |
| `MOERISE_CURSOR_SECRET` | `cursor_secret` | 必填 | 用于分页签名与资源安全哈希的独立随机密钥（至少 32 字符） |
| `MOERISE_STATE_ENCRYPTION_KEY` | `web.state_encryption_key` | Web 或机器人私聊收件必填 | 加密存储凭据和待写入正文的 32 字节 Base64 编码主密钥 |
| `MOERISE_WEB_ENABLED` | `web.enabled` | Compose 为 `true`；Core 默认 `false` | 是否启用 Web 客户端会话支持 |
| `MOERISE_TELEMETRY_FORWARDING` | `telemetry_forwarding` | `true` | 允许 Core 把用户同意分享的汇总转发给构建时指定的项目接收端。重启 Core 后生效。 |
| `MOERISE_PUBLIC_ORIGIN` | `web.public_origin` | Web 启用时必填 | Web 客户端公开 origin，协议、主机名和端口须与浏览器访问地址一致 |
| `MOERISE_EXTRA_ORIGINS` | `web.extra_origins` | `[]` | 本人会话和客户端同步的额外 HTTPS origin，环境变量使用逗号分隔，修改后重启 Core |
| `MOERISE_TIMEZONE` | `timezone` | `Asia/Hong_Kong` | IANA 时区标识，用于每日回顾计算与时间线显示 |
| `MOERISE_STATE_DIR` | `state_dir` | `/data/state` | 保存业务数据库 `state.sqlite3` 的持久化目录 |
| `MOERISE_INDEX_DIR` | `index_dir` | `/data/index` | 保存可重建索引库 `index.sqlite3` 的持久化目录 |
| `MOERISE_STARGAZING_ENABLED` | `stargazing.enabled` | 新实例为 `true` | 初始化折枝开关，已保存设置优先 |

### 独立随机密钥生成

在终端使用 OpenSSL 生成所需密钥并填入 `.env`：

```bash
openssl rand -hex 32     # MOERISE_ACCESS_TOKEN
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
```

---

## 二、Docker Compose 生产部署

### 1. 部署与账号

复制 `.env.example` 到 `.env`，填入游标密钥和状态加密密钥，再执行 `docker compose up -d --build moerise`。发布镜像可指定 `MOERISE_IMAGE_TAG` 后拉取。Compose 默认只启动 Core。

Core 使用只读根文件系统，Compose 挂载权限为 `1777` 的 `/tmp`。自定义部署同样需为非 root 运行用户提供可写的 `/tmp`，以便 SQLite 写入临时文件。

打开 Web 或 Android 登录页，使用部署端设置的 `MOERISE_SETUP_TOKEN` 认领实例。未设置时，用 `docker compose cp moerise:/data/state/.setup-token - | tar -xO` 读取令牌。认领后设置本地登录名和密码，认领入口关闭。

停服后可运行 `docker compose run --rm --no-deps moerise init-account --username <登录名>`。改密使用设置页「修改密码」或停服执行 `docker compose run --rm --no-deps moerise reset-password`。自动化通过 `--password-stdin` 输入密码。更改密码后需要重新登录各端。

### 2. 从旧版 Compose 升级折枝

将 Core 和 Android APK 同时升级到支持 `bough-v1` 的版本。Android 0.5.1 及更早的观星客户端不能读取新版快照，连接新版 Core 后可能显示「服务返回的地图格式无效，请刷新页面」；刷新不会解决，需升级 APK。新版 Android 客户端也不能用旧版 Core 的观星快照。

备份状态和附件，并保留旧 Compose 文件及 `.env`。在旧编排下停止并移除 `layout`，再启用新版单服务编排。若旧服务配置了 `stargazing` profile，可在两条命令中加 `--profile stargazing`。

```bash
docker compose stop layout && docker compose rm -f layout
```

删除 `.env` 中的 `MOERISE_LAYOUT_URL`、`MOERISE_LAYOUT_CHECK_SECONDS`、`LAYOUT_MEMORY_LIMIT`、`LAYOUT_CPU_LIMIT` 与 `COMPOSE_PROFILES` 中的 `stargazing`，再启动新版 `moerise`。保留 `state-data`、`index-data` 和 `backup-data`。旧 `layout-data` 保存模型与缓存，可为回退保留。确定无需回退后，可用 `docker volume rm <项目名>_layout-data` 定向删除。

回退时使用旧版 Core、匹配的旧客户端和旧 Compose 文件，再开启旧 profile。若保留旧卷，布局服务可继续使用缓存。旧卷已删除时由旧服务重新计算。按备份恢复流程保全升级后写入的笔记。

### 3. HTTPS 与运行检查

Core 的端口默认绑定回环地址。Core 在 `http://localhost:3000` 同时提供网页与 API。远程访问时，在 Core 前配置 HTTPS 反向代理，将 `MOERISE_PUBLIC_ORIGIN` 设为浏览器访问的完整 origin（如 `https://notes.example.com`）；按需开放 REST、MCP 和飞书回调路径。AI 客户端优先使用独立动态令牌，按需授权并可即时吊销。

同时使用桌面回环地址和手机同步地址时，将回环地址保留在 `web.public_origin`。可以将 Cloudflare Tunnel、反代或 Tailscale 提供的 HTTPS 地址写入 `web.extra_origins`，例如 `["https://notes.example.com"]`。CLI 和桌面 Core 均支持使用 `MOERISE_EXTRA_ORIGINS` 覆盖额外地址。最多配置四个不同的额外地址，各 HTTPS 入口须使用不同的主机名，因为同一主机的不同端口共用 Cookie。反代须保留访问时的 `Host`，并将 `X-Forwarded-Proto` 设置为单个 `https`。每个地址分别登录。Core 每次启动时都撤销已移除地址的会话，包括关闭 Web 后的启动。重新加入地址后须重新登录。额外地址仅用于本人会话认证与客户端同步。导入导出识别本站链接、飞书保存回执仍使用 `web.public_origin`。

Windows 本机 Core 在 `%LOCALAPPDATA%\Moerise\` 保存 `config.json`、`state\` 和 `index\`。`logs\` 中保留两份 Core 日志，每份最多 2 MiB。首次启动优先使用 `127.0.0.1:8787`，被占用时依次尝试 `18787` 至 `18810`，成功绑定后将地址写入配置。此后沿用同一端口。备份时一并保管 `config.json` 中的密钥。已有状态库但配置缺失或损坏时，应恢复原配置。给手机开通首次登录前，先退出桌面 Core 释放写锁，再用 `moerise-cli.exe reset-password --config "<路径>"` 为本机 `owner` 设置口令。

```bash
curl --fail http://localhost:3000/health/ready
docker compose logs --tail=100 moerise
```

就绪检查验证两份本地数据库及迁移状态。迁移期间返回 503。投影状态通过带 `sync:read` 凭据的 `GET /api/ext/v1/sync` 查看。

### 4. Linux 二进制运行

使用与部署版本一致的 Linux 二进制和独立配置，数据目录分别指向产品状态与索引：

```bash
./build/moerise check-config --config .local/config.json
./build/moerise serve --config .local/config.json --host 127.0.0.1
```

发行二进制内嵌 Web，启用 `web.enabled` 后由同一端口提供网页。源码构建依次运行 `npm --prefix web ci --omit=dev`、`npm --prefix web run build` 和 `go build .`。`--config` 优先于 `MOERISE_CONFIG_FILE`；二者省略时读取 `.local/config.json`。

折枝随 Core 提供。已有实例沿用「显示折枝」保存的值。Web 在「设置 → 通用」调整。

---

## 三、服务器资源配置建议

Moerise Core 会自动根据 Linux cgroup 的内存限制与 CPU 配额动态计算任务并发度与分批预算。在 `deploy/resources/` 目录下提供了常见主机规格的预设配置，可直接合并入 `.env`：

| 服务器规格 | 推荐配置文件 | Core 内存上限 |
| --- | --- | --- |
| 1 核 / 1 GiB | `deploy/resources/1c1g.env` | 256 MiB |
| 2 核 / 1 GiB | `deploy/resources/2c1g.env` | 384 MiB |
| 2 核 / 2–4 GiB | `deploy/resources/2c2g.env` | 512 MiB |
| 4 核 / 4–8 GiB | `deploy/resources/4c4g.env` | 768 MiB |

笔记长度、向量维度、分块数量和模型并发影响 Core 的峰值内存。Core 读取 cgroup v1/v2 及父级配额，设置 Go 内存预算与计算并发。显式 `GOMEMLIMIT` 优先。折枝热读复用内存快照。

---

## 四、备份、恢复和索引重建

备份范围包含 `state.sqlite3` 与 `<state_dir>/attachments/`。状态库保存笔记、附件清单、账号、设置、投递记录、API 令牌摘要和笔记修订；`index.sqlite3` 可重建，重建时会轮换同步代次。

停服后运行 `moerise backup`，指定一个尚不存在的输出目录，并单独保管 `.env`（或 `config.json`）与状态加密密钥。备份目录包含 `format: 2` 的 `manifest.json`、一致的 SQLite 快照和经 SHA-256 校验的附件。Core 在迁移已有状态库前自动生成的快照位于 `<state_dir>/backups/`，仅含数据库文件，完整备份仍需带上附件目录。

```bash
docker compose stop moerise
docker compose run --rm --no-deps -T moerise backup --output /backups/state-snapshot
docker compose up -d moerise
```

恢复会校验备份的所有文件及数据库完整性，校验通过后才替换现用数据。`--safety-backup` 指定一个新目录，原样保全被替换的状态库、SQLite 日志和现存附件。回滚旧版单文件快照前也会校验现用库的安全副本，替换失败时恢复原库的 SQLite 日志。恢复撤销旧会话与快照中的所有动态令牌，保留已送达通知的终态，启动后重建索引。静态令牌仍由部署配置控制。

现用库的实例 ID 和作者必须与备份一致，即使部署未显式配置 `instance_id`。如现用库损坏而无法读取绑定，核对备份 `manifest.json` 的 `instance_id` 和 `user` 后，用 `--confirm-unreadable-state` 确认恢复。此参数不允许覆盖已读到的不同绑定。

```bash
docker compose stop moerise
docker compose run --rm --no-deps -T moerise restore --source /backups/state-snapshot --safety-backup /backups/before-restore
docker compose up -d moerise
```

同版本 `rollback --backup <备份目录> --safety-backup <新目录>` 使用相同校验和替换流程。停服后可运行 `moerise rebuild-index` 立即重建。普通启动会自动修复缺失或落后的索引。

### 从 `v0.5.0` 升级至 `v0.5.1` 与回退

升级前停止 Core，用 `v0.5.0` 执行完整备份，并单独保存部署配置和状态加密密钥。

```bash
docker compose stop moerise
MOERISE_IMAGE_TAG=0.5.0 docker compose run --rm --no-deps -T moerise backup --output /backups/pre-0.5.1
MOERISE_IMAGE_TAG=0.5.1 docker compose up -d moerise
```

Core 启动时将状态库迁移至 `013`，索引库迁移至 `006`，并在需要时重新投影存量笔记的版本。保留原 origin、实例 ID 和作者 ID，Android 继续使用同一账号下的本机草稿与待发队列。

需要回退时，先导出升级后新增或修改的笔记。停服后，用 `v0.5.1` 将完整备份恢复至升级前的状态。恢复会清除索引，由 `v0.5.0` 启动时重建。安全副本包含被替换的状态库和附件。

```bash
docker compose stop moerise
MOERISE_IMAGE_TAG=0.5.1 docker compose run --rm --no-deps -T moerise rollback \
  --backup /backups/pre-0.5.1 --safety-backup /backups/before-rollback-0.5.0
MOERISE_IMAGE_TAG=0.5.0 docker compose up -d moerise
```

原生部署用相应版本的 `moerise` 二进制执行同样的 `backup` 和 `rollback` 命令，恢复后使用原配置和密钥启动 `v0.5.0`。将部署配置中的镜像标签或二进制路径固定到实际运行版本。

## 五、从 Memos 迁移与回退

此流程用于将 `v0.4.0` 实例绑定的 Memos 0.31.x 数据单向导入 Moerise 本地存储。迁移完成后，增量同步只在 Core 与 Moerise 客户端之间进行。

1. 在 `v0.4.0` 停写并备份 Core 状态、Memos 数据卷、旧配置与状态加密密钥。保留 Memos 服务供迁移读取。保持实例标识、公开 origin 和数据卷不变。
2. 用原数据目录运行 `v0.5.1` Core 或 `init-account`。状态库升级为 `013`，升级前快照写入 `<state_dir>/backups/`。初始化账号时继承原作者 ID，用户名可重新指定。
3. 停止 Core，执行 `moerise migrate-memos --url <Memos 0.31.x 地址>`，交互输入绑定作者的 PAT。自动化可使用 `--token-stdin`。Compose 一次性容器必须能访问该地址。旧 Memos 公开地址与连接地址不同时，可用 `--public-url <旧公开地址>` 指定，供 ZIP 导出识别正文中的旧链接。
4. 迁移命令读取正常与归档笔记的全部分页，并核验附件和索引。中断后重新运行。迁移完成前，就绪检查与业务接口返回 503。迁移完成后启动 Core，确认笔记和附件，再下线 Memos。
5. Android 使用新本地用户名重新登录。相同公开地址、实例 ID 和作者 ID 对应原来的 Room 草稿与待发队列。

回退 `v0.4.0` 前先导出迁移后新增的笔记。停止 Core，执行 `moerise rollback --backup <升级前的 010 裸快照> --safety-backup <新目录>`，恢复旧配置和密钥并换回 `v0.4.0` 二进制。旧 Core 会从保留的 Memos 服务重建索引。
