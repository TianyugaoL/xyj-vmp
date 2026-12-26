# Contributing to XYJ VMP

感谢你对 XYJ VMP 的关注。项目的实现、语言规范和测试入口位于 `docs/`，开始修改前请先阅读 [模块介绍](docs/MODULES.md) 和 [项目结构](docs/PROJECT_STRUCTURE.md)。

## 本地开发

项目使用 JDK 17 和 Gradle Wrapper。

```powershell
.\gradlew.bat test --max-workers=1
```

Linux 使用 `sh gradlew test --max-workers=1`。修改编译器、运行时或二进制格式时，请同时覆盖 `-O0`、`-O1` 以及普通运行和调试运行。新增 CLI 功能时同步更新帮助、文档和示例。

## 提交变更

提交标题使用简洁的 `(type) subject` 格式，例如 `(fix) preserve stack on invalid store`。提交前执行 `git diff --cached --check`，不要提交 `build/`、密钥或临时文件。提交说明应列出验证命令和兼容边界。

## XYJ 操作码变更

修改 Kotlin 操作码定义后，运行以下任务更新 VMFlow 的 XYJ 操作码表。

```powershell
.\gradlew.bat updateVmflowCatalog --max-workers=1
```

提交生成的 `examples/vmflow/core/catalog.xyj`，并运行完整测试。详细约定见 [AGENTS.md](AGENTS.md)。

## Pull request 建议

请在描述中说明问题、设计、测试结果和用户可见变化。性能优化请提供相同输入、相同 JDK 和相同优化等级下的对照数据。语言或二进制格式变更请补充旧文件、损坏输入和边界值测试。
