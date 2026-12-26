# VMP 开发约定

## 每轮交付

- 开始前检查 `git status --short`、暂存区和相关差异，保留用户已有工作。仅提交本轮任务涉及的改动。不要覆盖、撤销或顺带提交无关内容。
- 每轮产生项目改动后，在结束前完成检查并创建本地 Git 提交。按职责拆分，可独立验证。提交标题使用 `(type) subject`，如 `(feat) add executable XYJ archives`。正文说明原因、兼容边界、测试及相关问题编号。没有文件改动时不创建空提交。
- 提交前检查 `git diff --cached --check` 和暂存差异，禁止提交密钥、构建缓存及临时产物。提交后核对状态，答复中列出提交短哈希、验证结果、跳过的检查和遗留事项。除非用户明确要求，不推送、不改写历史。

## 入口和分层

- 从 `src/main/kotlin/cn/xingyeji/vmp/` 开始。先读 [模块介绍](docs/MODULES.md) 和 [目录与依赖](docs/PROJECT_STRUCTURE.md)。新增或移动源码前核对依赖方向。
- `Main.kt` 连接标准流。`cli/` 处理参数和文件，`debug/` 与 `report/` 消费执行状态，`protect/` 负责 JAR 和 DEX 方法转换。
- `vm/source/` 处理词法和导入，`vm/compiler/` 处理语义和代码生成，`vm/assembly/` 处理汇编文本，`vm/model/` 定义指令、格式和验证，`vm/runtime/` 执行程序与管理堆。模型层不依赖其他业务层。
- 嵌入式解释器位于 `src/main/java/cn/xingyeji/vmp/vm/runtime/IntMethodVm.java`，单独验证其指令子集。标准库和编辑器资源位于 `src/main/resources/vmp/`。
- Kotlin 使用官方风格和四空格缩进，类型用 PascalCase，函数用 camelCase，操作码全大写。脚本和示例遵守 `.gitattributes` 的 LF 约定。

## 编译与验证

- 普通编译、源码执行和可执行包默认使用 `-O1`，显式 `-O0` 保留兼容路径。调试和覆盖率按各入口约定处理。变更二进制格式时测试旧文件读取、损坏输入、边界与往返。
- 在仓库根目录使用 JDK 17 和 Gradle Wrapper。Windows 使用 `.\gradlew.bat`，Linux 使用 `sh gradlew`。手机或资源受限时优先源码和差异检查，必要时只运行相关任务，使用 `--max-workers=1`。复用产物要确认对应的源码版本。
- 测试在 `src/test/kotlin/cn/xingyeji/vm/`，使用 kotlin.test 与 JUnit Platform，夹具放在 `src/test/fixtures/`。示例放在 `examples/<项目>/`，入口旁保留模块、输入和说明。
- 常用任务包括 `test --tests cn.xingyeji.vm.OptimizerTest`、`test`、`installDist`、`checkLinuxArchive`。Linux 真机验收使用 `verifyLinux`。不要用归档检查代替运行验收。
- 编译器变更对照两种优化等级的结果、输出与错误。运行时变更比较普通执行与调试执行的计数和故障快照。性能结论提供相同条件的测量。新增 CLI 能力同步更新帮助、文档、真实示例和发行包。
