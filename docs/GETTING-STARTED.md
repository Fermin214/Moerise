# Moerise 快速上手

常规部署只需 Moerise Core。Core 使用本地 SQLite 存储，在同一地址提供内嵌 Web 界面与 Android 所用的 API。

## 安装与认领

1. 在仓库根目录复制模板，生成两个独立密钥并填入 `.env` 对应变量：

   ```bash
   cp .env.example .env
   openssl rand -hex 32     # MOERISE_CURSOR_SECRET
   openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
   ```

2. 运行 `docker compose up -d --build moerise`，访问 `http://localhost:3000`。远程访问需配置 HTTPS 入口，并将 `MOERISE_PUBLIC_ORIGIN` 设为实际访问的协议、主机名和端口。
3. 使用 `MOERISE_SETUP_TOKEN`（未配置时用 `docker compose cp moerise:/data/state/.setup-token - | tar -xO` 读取）在登录页认领实例，设置本地用户名和密码。也可按[部署与账号](OPERATIONS.md#1-部署与账号)停服，通过 Compose 创建账号。
4. Android 使用同一用户名和密码登录，正式 APK 的服务地址填写 HTTPS 入口，安装步骤见[安装与升级](android/INSTALL.md)。

## 记录与整理

- 笔记使用 Markdown，支持标签和附件，可归档或移入回收站。回收站保留 30 天，支持恢复、单条永久删除和清空。
- 在「设置 → 通用 → 导入与导出」可选择 Moerise ZIP、Memos ZIP、flomo HTML 或 Markdown ZIP，预览条数、兼容提示和冲突后确认导入。导出的 ZIP 包含笔记正文与附件。Android 的入口位于「同步与数据」。
- 在 Web 的「设置 → 通用 → 高级设置 → 向量模型」配置 Embedding 后，可使用语义检索和在线语义漫步。[折枝](STARGAZING.md)默认开启，可直接浏览。
- 日常备份、故障恢复与 Core 版本升级见[运行与恢复](OPERATIONS.md)；已有 Memos 实例可按[迁移步骤](OPERATIONS.md#五从-memos-迁移与回退)单向导入历史数据。
