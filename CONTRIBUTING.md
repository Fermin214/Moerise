# 参与 Moerise 贡献

欢迎使用中文或英文提交 Issue、Pull Request 与架构讨论。

- **反馈问题**：提供 Moerise 版本、复现步骤、预期与实际结果；涉及 Android 注明系统版本，涉及 Memos 迁移注明源实例版本。提交前清除凭据与私人笔记内容。
- **提交改动**：较大的功能提议先开 Issue 讨论需求与设计；修 Bug 附可复现或验证结果的测试。

## 开发与验证入口

工具链版本以 [go.mod](go.mod) 与 [web/package.json](web/package.json) 为准。

- **架构、目录与改动检查表**：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- **环境准备、本地运行、单元测试与集成测试**：[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)
- **联合验收与性能脚本**：[scripts/README.md](scripts/README.md)
- **源码与协作约束**：[AGENTS.md](AGENTS.md)

快速验证基础套件：

```bash
npm --prefix web ci
npm --prefix web run build
npm --prefix web test
go vet ./...
go test ./...
```

## 界面国际化规范

Web 支持简体中文与英语，翻译层位于 `web/src/i18n.js`：中文源文案作为消息键，`web/src/en.js` 提供英文译文（`npm --prefix web test` 会自动校验字面键覆盖），缺失时回退中文。

- 使用 `l('中文文案', { name: value })` 配合 `setText` / `setAttr` 绑定，写完整句子与占位符方便译文调整语序，避免动态拼接。
- 静态元素使用 `data-i18n` 及 `data-i18n-placeholder`、`data-i18n-aria-label`、`data-i18n-title`。
- 仅翻译控件和系统提示，保留图标、快捷键与可访问性信息；笔记正文、标签和附件文件名保持原样。

## 开源协议

贡献内容遵循项目的 [MIT License](LICENSE)。
