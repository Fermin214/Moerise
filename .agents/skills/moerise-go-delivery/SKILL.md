---
name: moerise-go-delivery
description: 开发、重构或排查 Moerise 跨端接口、认证会话、同步、双库迁移回滚，或编写高并发 Go 与验收测试时使用。
---

# Moerise 后端交付边界

- OpenAPI 为所有非 `204`、非 `HEAD` 的成功响应声明媒体类型与 `content` Schema，包括 `206`。`[]byte` 使用 Base64 `string` 和 `byte` 格式。
- 客户端联调与种子脚本通过 `/api/app/v1` 写入，保证本地直读投影可见。
- 入口身份校验、同步分页、原文复查与结束校验的每处 `UPSTREAM_AUTH` 或 `IDENTITY_MISMATCH` 都经共享认证失败处理，淘汰会话缓存并取消活跃请求。并发登记和登出撤销使用代次原子校验。
- `Restore` 和 `Rollback` 共用队列、机器人收件箱和时间屏障重置，防止重发通知或重收快照前的事件。
- SQLite `json_each` 展开的值用 `j.type` 判型，`json_type(j.value)` 会尝试解析普通文本。索引迁移以普通文本、中文、数字字符串、重复标签和 `NULL` 的存量行验证。
- 通道、流和锁会阻塞测试收尾时，用 `t.Cleanup` 释放它们，确保前置 `t.Fatal` 也能退出。定向 `-race` 显式指定 `-timeout=120s`。
- 依赖 Git 历史或外部二进制的回归与核心迁移、状态断言分开，保证 `fetch-depth: 1` 的检出仍执行核心断言。
- 迁移或删夹具时经真实 Core 写入准备数据，重建后核对正文、`revision` 与记录集合。修改回执时同时检查普通写、幂等重放及受影响的回滚路径。
