---
name: moerise-ci
description: 核对 Moerise 验收分支与 PR 范围、修改 CI 任务名、排查合并阻塞或 GitHub Actions 失败时使用。
---

# Moerise CI 与 PR 排查

从仓库根目录运行；查询 GitHub 依赖已登录的 `gh` 与 `jq`，`workflow` 子命令需 Python 3 与 PyYAML。

## 常用检查（统一走 `inspect.sh`）

- **推送前核对提交范围**：先 `git fetch origin main`，运行 `bash .agents/skills/moerise-ci/inspect.sh scope origin/main <功能首提交> [候选提交]`，排查是否混入旁支提交；判断两个 PR 能否共合用 `git merge-tree --write-tree --name-only --no-messages <提交一> <提交二>`。
- **改动 `checks.yml` 任务名或矩阵**：推送前运行 `bash .agents/skills/moerise-ci/inspect.sh workflow main`，确保 ruleset 必需检查名在 `checks.yml` 中各有唯一固定名普通任务且任一适用失败即汇总失败。
- **排查 PR / Run**：运行 `inspect.sh pr <编号>` 或 `inspect.sh run <ID>`；复测同一提交只重跑失败项 `gh run rerun <ID> --failed`。
- **Android 发行预演**：改动打包或校验后，对已推分支运行 `gh workflow run android-release.yml --ref <分支>`；正式发版必须复用同提交成功 `Main CI` 产物。

## 失败取证与产物定位

- **产物映射**：Android Debug/JVM/Lint 看 `android-check-reports`；Release APK/Lint 看 `android-variant-reports`；Core API 看 `android-api-reports`；Linux 镜像失败用同提交 `scripts/release/build-images.sh` 复现。
- **定向验证**：改动 Room、首页副本或冷启入口时，补跑 `:androidApp:compileBenchmarkKotlin` 与对应 Lint；重型测试与 `go test -race` 串行执行。
- **合入前门禁**：汇报 PR 可合并前重新读取 `headRefOid`，确认该提交对应的 `PR gate` 及全部适用任务均为 `success`。
