# VMP 中文文档

VMP 是一个 Kotlin/JVM 实现的整数栈式虚拟机，支持 XYJ 高级源码的编译、VMSASM 汇编文本的汇编与反汇编，以及命令行和 Kotlin API 两种使用方式。本目录的文件从不同角度说明项目实现和使用方法。

## 文档导航

- [XYJ 可执行包与二进制布局](xyjar.md)
- [Linux 候选包与迁移](release.md)

| 文档 | 内容 |
| --- | --- |
| [各模块介绍](MODULES.md) | 从命令跟踪到运行时，按改动定位模块与测试 |
| [VMP 方法保护指南](method-protection.md) | 从 JAR 和 DEX 选择静态方法，保护方法引用和 Lambda，核对返回值、捕获变量与异常，排查转换失败 |
| [VMP 实现](vmp-implementation.md) | 项目分层、字节码格式、运行时、调用栈、数组堆、编译器流水线、调试器、覆盖率、测试运行器和命令行 |
| [类型检查与开发工具](xyj-types.md) | 静态推导、泛型、枚举、闭包、数值、包管理、格式化和 LSP |
| [XYJ 语言](vms-language.md) | 当前支持的词法、值类型、声明、表达式、控制流、函数、模块、测试、数组所有权和语法限制 |
| [帧和资源管理](vms-managed.md) | 宽栈帧、引用追踪、自动回收及旧字节码兼容 |
| [XYJ 前端](vms-frontend.md) | 词法扫描器、Token、源码导入、递归下降语法分析、代码生成、常量表达式、优化器和汇编器 |
| [示例说明](examples.md) | 在一个文件中运行成绩统计和四个独立测试 |
| [标准库](stdlib.md) | 7 个内置 `std:` 模块的职责、公开函数、数据结构和所有权约定 |
| [项目结构](PROJECT_STRUCTURE.md) | 源码目录、类职责、依赖方向和 API 导入路径 |
| [Ledger 多文件示例](../examples/ledger/README.md) | 模块导入、CSV 校验、月份筛选、文件输出和测试 |
| [性能评估](../tools/BENCHMARK.md) | 编译与执行基准、优化级别对照、测量条件和原始样本 |
| [VMP 后续开发规划](roadmap.md) | 虚拟机基础、语言与操作码、性能、JAR 保护四个阶段的交付内容和验收条件。另见[历史规划](roadmap-303422c.md) |

根目录的 [README](../README.md) 面向使用者，包含常用命令和 Linux/Windows 构建步骤。本目录更偏向项目内部实现和语言规范。

## 快速理解项目

```text
XYJ 源码 (.xyj)
   │  词法扫描、模块加载、语法分析
   ▼
VmCompiler ──> 中间指令序列 ──> VmsEmitter ──> VmAssembly
                                                   │
VMSASM (.vmasm) ──> VmAssembler ──────────────────┤
                                                   ▼
                                              VmProgram (.vmp)
                                                   │
                                                   ▼
                                           VmMachine / VmSession
                                                   │
                                                   ▼
                                          结果、输出、调试、统计
```

- 源码处理集中在 `vm/source/`、`vm/compiler/` 和 `vm/assembly/`。
- 字节码模型、构建器和快照在 `vm/model/`。
- 执行、调试会话、堆和宿主环境在 `vm/runtime/`。
- 调试命令、报告、覆盖率、测试和命令行分别在 `debug/`、`report/`、`cli/`。
- `protect/` 将 [DEX 或 JAR 中选定的静态方法与 lambda 实现编译为 VMP 指令](method-protection.md)，也提供构建检查、签名与加密。

## 构建和运行

从[环境准备](../README.md#准备运行环境)选择平台和启动器。下面的命令适用于 Linux 源码目录，首次构建需要获取依赖，缓存齐全时可以追加 `--offline`。

```sh
sh gradlew installDist --max-workers=1
vm=./build/install/vmp/bin/vmp
"$vm" check examples/main.xyj examples/ledger/main.xyj
"$vm" run --verify examples/main.xyj
"$vm" test --check-heap examples
```

发行包解压后进入 `vmp/`，将 `vm` 设为 `./bin/vmp`，直接执行后三条命令。包内附带示例和文档。源码、Gradle 工程、测试夹具和完整基准脚本需在仓库中使用。

## 当前支持范围一览

- XYJ：泛型、枚举、闭包、数组高阶函数、字符串插值、`when` 表达式、结构体、可选类型、自动回收、模块别名、表达式函数、默认参数和只读参数、递归、前向调用、独立语句块、成组声明、局部/全局变量、顶层常量、局部 `const`、`using` 自动释放、整数和 Unicode 字符/字符串、数组、可选参数文本、`if/else`、`while`、`do...while`、多段 `for`、区间 `for`、数组/字符串遍历、`switch`、`break/continue`，以及本地和内置 `std:` 模块导入。
- VMP 字节码：111 条指令（0x00–0x6E），有符号 32、64 位整数和单精度浮点运算，栈、局部变量、256 个全局槽位、调用帧、数组句柄、结构体字段读写、文本转换和断言指令。
- 工具：编译器、汇编器、反汇编器、批量检查、测试运行器、交互式调试器、覆盖率、性能统计、本地依赖锁定、格式化、LSP 和 Linux 发行验收。
- 标准库：`std:math`、`std:array`、`std:text`、`std:deque`、`std:map`、`std:csv`、`std:functional`。
