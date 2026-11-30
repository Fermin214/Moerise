# Moerise 快速上手

Moerise Core 同时提供 Web 与 Android API。常规部署只需 Core，通过 SQLite 保存笔记及产品状态。

## 安装与认领

1. 在项目根目录复制 `.env.example` 到 `.env`。用 `openssl rand -hex 32` 生成 `MOERISE_CURSOR_SECRET`，用 `openssl rand -base64 32` 生成 `MOERISE_STATE_ENCRYPTION_KEY`。
2. 执行 `docker compose up -d --build moerise`，打开 `http://localhost:3000`。远程访问请配置 HTTPS 并设置匹配的 `MOERISE_PUBLIC_ORIGIN`。
3. 用 `MOERISE_SETUP_TOKEN` 或 `docker compose cp moerise:/data/state/.setup-token - | tar -xO` 取得认领令牌，在登录页填写令牌、本地用户名和密码。也可停服执行 `moerise init-account`。
4. Android 使用相同用户名和密码登录。签名 APK 安装见[安装与升级](android/INSTALL.md)。

## 记录与整理

- 正文使用 Markdown，支持标签和附件。笔记可以归档或移入回收站。回收站保留 30 天，可恢复、单条永久删除或清空。
- 在「设置 → 通用 → 同步与数据 → 导入与导出」选择 Moerise ZIP、Memos ZIP、flomo HTML 或 Markdown ZIP，预览条数、兼容提示和冲突后确认写入。导出保存 ZIP，附件随包保留。
- 语义检索及漫步需要配置 Embedding。启用[观星](STARGAZING.md)时还要启动可选的布局服务。
- 日常备份、故障恢复和历史 Memos 实例升级见[运行与恢复](OPERATIONS.md)。
