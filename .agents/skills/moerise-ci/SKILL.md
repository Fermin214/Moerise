---
name: moerise-ci
description: 核对 Moerise 验收分支与 PR 的范围、修改 CI 任务名、排查合并阻塞或 GitHub Actions 失败时使用。
---

从仓库根目录运行。`scope` 只读本地 Git 对象，查询 GitHub 使用已登录的 `gh` 和 `jq`。

- 并行功能共用开发目录时，从目标分支建独立工作树。推送验收分支前先 `git fetch origin main`，再运行 `bash .agents/skills/moerise-ci/inspect.sh scope origin/main <功能的第一个提交> [候选提交]`。首提交取自功能开发记录。命令列出候选 PR 的全部提交和文件，并指出混入的前置或旁支提交。对照交付内容核对文件，尤其是服务端、客户端、模板、文档和验收脚本。依赖另一项功能时，应显式选择对应的 PR 基线。
- 判断两个 PR 能否一起合入时，使用 `git merge-tree --write-tree --name-only --no-messages <提交一> <提交二>`，记录对应提交和实际冲突文件。

- 拆分、矩阵化或重命名任务时，推送前运行 `bash .agents/skills/moerise-ci/inspect.sh workflow main`（需要 Python 3 和 PyYAML）。它读取目标分支生效的 ruleset，检查每个绑定 GitHub Actions 的必需名称在 `checks.yml` 中是否恰好有一个固定名称的普通任务。矩阵任务可并行执行，由固定名称的任务汇总结果。任一适用任务失败时，汇总也须失败。
- 调整分组或矩阵成员后也运行 `bash .agents/skills/moerise-ci/inspect.sh workflow main`。CI 交接记录 `head SHA`、`run ID`、`attempt` 和 `PR gate` 状态。
- 查询 PR 用 `bash .agents/skills/moerise-ci/inspect.sh pr <编号>`。对照目标分支的必需名称、提交上实际出现的检查和 GitHub 的合并状态。尚在排队的任务可能稍后才出现。查看历史提交时，远端规则反映查询时的配置。
- 查询一次运行用 `bash .agents/skills/moerise-ci/inspect.sh run <ID>`。任务运行中用 Jobs API 查看 `Debug, JVM and lint`、`Release APK and lint`、`Performance APKs` 和 `Core API` 的任务及步骤状态、起止时间。日志下载 API 在任务完成后提供完整日志。Gradle 步骤满 15 分钟时，可在对应 attempt 的网页日志查看是否仍有输出。网页日志不可用时按步骤状态和 35 分钟超时判断。取证记录 run ID、attempt、SHA、最后推进时间、首错和产物 ID。任务完成后按对应 attempt 读取日志，按 ID 下载所需产物到 `.local/ci/`，复测只重跑异常项。

- 预取、刷新或重连可能与用户操作并发。Web 和设备流程都通过用户入口触发操作，等待目标正文、月份、卡片位置或已保存的结果。模拟请求失败时按方法和目标资源注入一次故障。页签按名称或稳定 ID 选择。测试滚动位置时，记录可见卡片的键和偏移，操作后直接比较，别让测试自己滚回原位。
- 草稿恢复用最少的笔记。跨页编辑用隔离服务预置超过一页的数据，再从界面滚动触发分页。等待超时时记录卡在哪一步、已加载多少条、还有没有下一页、同步是否在跑，再判断要改测试还是产品。
- Android Debug、JVM 或 Debug Lint 失败时查看 `android-check-reports`，发行 APK 或 Release Lint 失败时查看 `android-variant-reports`，Core API 失败时查看 `android-api-reports`。性能 APK 失败时查看构建与校验日志。结合任务日志、JUnit 或 Lint 报告找到首个异常。复测同一提交用 `gh run rerun <ID> --failed`。
- Dallas 本地先跑受影响的测试类或任务。改到 Room、首页副本或冷启入口时，定向补跑 `:androidApp:compileBenchmarkKotlin` 与相应 Lint。复用同一提交上未受影响的结果，重型任务串行执行。
- 修改 Android 打包或发布校验后，可对已推送的分支运行 `gh workflow run android-release.yml --ref <分支>`。预演使用临时签名并校验 APK、16 KiB 对齐与发布附件。正式包真机检查使用同一次 `Main CI` 的签名 APK，步骤见 `docs/android/RELEASE-CHECKLIST.md`。
- Linux 镜像失败时，从失败架构的步骤日志查找容器退出码与首个 HTTP 探测错误。用同一提交的 `scripts/release/build-images.sh` 复现，容器进程启动和健康端点返回成功是两个检查点。
- 用日志区分产品错误、测试数据或断言错误、运行环境中断。证据缺失时指出缺哪份产物。
- 对比耗时使用相同的 `scope`、套件覆盖和缓存冷热条件，记录排队时间、单次运行的关键路径耗时及首次触发到复测通过的总等待时间。沿 `needs` 与矩阵汇总定位决定 `PR gate` 完成时间的最慢步骤。
- 回答性能验收问题时，列明测的是哪个动作、在哪种设备上测、有无实测值。涉及可选遥测时，分别说明手机是否计数、数据发给谁、默认构建能否外发，依据见 `docs/PRIVACY.md`。
- 汇报 PR 可合并前，重新读取 `headRefOid`，确认对应提交的 `PR gate` 及适用任务都已成功。Main 发布依据是同一提交的成功 Main CI 和匹配的产物。
