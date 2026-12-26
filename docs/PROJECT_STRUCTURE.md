# VMP 项目结构

本文记录按功能重新划分后的源码结构、包依赖和后续维护约定。
历史说明（2026-12-19，提交 `b8ae8c0`）。当时的重构只调整文件位置、包声明、`import` 以及拆分类时必需的可见性，没有改变指令语义、编译结果、命令行参数、输出文本或测试断言。

首次阅读可从[各模块介绍](MODULES.md)了解调用流程和测试入口。完整的中文项目文档导航见 [docs/README.md](README.md)。

## 设计原则

- 按职责分包：入口、命令行、调试、报告与虚拟机内核分开。
- 虚拟机内核再按模型、运行时、汇编、源码与编译拆分，避免所有类型堆在一个 `vm` 包。
- 依赖只能指向更底层的包，`vm.model` 不依赖其他业务包；命令行层可以依赖调试、报告和虚拟机各层。
- 一个文件优先只放一个主要类型；多个紧密相关的数据模型或工具可以放在同一文件。
- 公开入口保持简单：命令行只依赖各功能的公开入口，不直接在命令行里实现解释器或编译器逻辑。

统一后的根包为 `cn.xingyeji.vmp`。原根包 `cn.xingyeji.cn.xingyeji.vmp` 存在重复段，已一并清理；`VmDisassembler` 原来单独使用 `cn.xingyeji.vmp.vm`，现在也回到统一的 `vm.assembly`。

## 源码目录

```text
src/main/kotlin/cn/xingyeji/vmp/
├── Main.kt                         程序入口，连接标准流与 VmCli
├── cli/
│   ├── VmCli.kt                    命令分发，run/debug 会话编排
│   ├── VmOptions.kt                命令行参数解析与资源上限
│   ├── VmProtection.kt             protect 子命令、密码输入和输出文件管理
│   └── VmTestRunner.kt             test 子命令与用例执行
├── protect/
│   ├── MethodProtection.kt         解析目标方法、汇总试译结果并编码 VMP 程序
│   ├── JarMethods.kt               JVM 指令翻译与 JAR 改写
│   ├── DexMethods.kt               DEX 指令翻译与方法改写
│   ├── ArtifactFormat.kt           DEX 和 JAR 的构建检查
│   ├── ArtifactSignature.kt        独立文件签名和验签
│   └── ArtifactEncryption.kt       密码加密和还原
├── debug/
│   ├── VmDebugger.kt               调试命令循环与断点命令分发
│   ├── VmDebugView.kt              源码、变量、调用栈与数组查看
│   └── VmDebugExpressions.kt       条件断点、表达式求值与 display
├── report/
│   ├── VmReport.kt                 统计格式化、失败定位、堆检查扩展
│   ├── VmDiagnostics.kt            结构化诊断与 JSONL 输出
│   └── VmCoverage.kt               源码行覆盖率统计
└── vm/
    ├── model/
    │   ├── VmCode.kt               Op 操作码常量与 VmCode 枚举
    │   ├── VmProgram.kt            字节码容器、校验与 VMP 二进制格式
    │   ├── VmArchive.kt            XYJ 可执行包、入口清单、函数表和行号表
    │   ├── VmReturnFlow.kt         追踪直接调用的返回路径和受影响的调用点
    │   ├── VmReferenceState.kt     操作数栈与局部槽的引用检查、分支合并和栈重排
    │   ├── VmStackVerifier.kt      可达控制流、单帧栈高度和调用约定验证
    │   ├── VmBuilder.kt            程序构建器
    │   ├── VmAssembly.kt           VmLocal、函数表条目 VmFunction 与带源码信息的 VmAssembly
    │   ├── VmSnapshot.kt           VmStats、VmStackFrame、VmSnapshot
    │   └── VmArithmetic.kt         整数除法与二元运算语义
    ├── runtime/
    │   ├── VmMachine.kt            会话创建与普通运行入口
    │   ├── VmSession.kt            执行状态、单步、断点、堆与检查接口
    │   ├── VmEnvironment.kt        输入输出与文本参数环境
    │   └── VmHeap.kt               数组句柄、内存限制与文本转换
    ├── assembly/
    │   ├── VmAssembler.kt          VMSASM 汇编器
    │   └── VmDisassembler.kt       字节码反汇编器
    ├── source/
    │   ├── VmsPackages.kt           本地依赖锁定与导入校验
    │   ├── Token.kt                Token、标识符与整数字面量
    │   ├── VmsSource.kt            词法扫描、本地/内置源码单元加载
    │   ├── VmsNamespaces.kt        导入别名与模块符号解析
    │   ├── VmsLibrary.kt           内置 std:* 模块目录与签名读取
    │   └── Expression.kt           运算符优先级、二元操作映射、只读表达式
    └── compiler/
        ├── VmCompiler.kt           XYJ 编译入口与语法/代码生成主流程
        ├── VmsExpressions.kt       表达式、调用与闭包代码生成
        ├── VmsStatements.kt        语句、作用域与控制流
        ├── VmsTypes.kt             类型规则与推导
        ├── VmsEmitter.kt           指令发射、常量折叠与可达性优化
        ├── VmsConstants.kt         全局常量与初值解析
        └── VmsSuite.kt             测试入口到夹具的绑定
```

用于虚拟化方法的独立 32 位解释器位于 [IntMethodVm.java](../src/main/java/cn/xingyeji/vmp/vm/runtime/IntMethodVm.java)。它使用 `vm.model.Op` 的编译期常量，生成的类可脱离 Kotlin 运行库执行。Gradle 的 `runtimeDex` 任务将该类编译为内置资源 `vmp/runtime/classes.dex`。

## 包职责与依赖

| 包 | 职责 | 允许依赖 |
| --- | --- | --- |
| `cn.xingyeji.vmp` | `Main` 启动、标准流包装和退出码处理 | `cli`、`vm.model`、`vm.runtime` |
| `cn.xingyeji.vmp.cli` | 参数解析、子命令分发、会话执行与测试运行 | `debug`、`protect`、`report`、`vm.*` |
| `cn.xingyeji.vmp.protect` | DEX 和 JAR 方法虚拟化、检查、签名、验签、加密和还原 | `vm.model` |
| `cn.xingyeji.vmp.debug` | 调试交互、断点表达式、源码和内存查看 | `report`、`vm.model`、`vm.runtime`、`vm.source` |
| `cn.xingyeji.vmp.report` | 失败信息、执行统计、堆检查和覆盖率报告 | `vm.model`、`vm.runtime` |
| `cn.xingyeji.vmp.vm.compiler` | XYJ 语法分析、指令生成、优化、常量解析和测试套件 | `vm.model`、`vm.runtime`、`vm.source` |
| `cn.xingyeji.vmp.vm.source` | 词法分析、源码与模块加载、只读表达式求值 | `vm.model`、`vm.runtime` |
| `cn.xingyeji.vmp.vm.assembly` | 汇编文本与字节码互转 | `vm.model` |
| `cn.xingyeji.vmp.vm.runtime` | 解释执行、会话调试、堆和环境 | `vm.model` |
| `cn.xingyeji.vmp.vm.model` | 操作码、程序、构建器、汇编模型、运行快照与运算语义 | 无业务包依赖 |

依赖方向为：

```text
Main
  └─> cli
        ├─> debug ──> report, vm.source, vm.runtime, vm.model
        ├─> protect ──> vm.model
        ├─> report ──> vm.runtime, vm.model
        ├─> vm.compiler ──> vm.source, vm.runtime, vm.model
        ├─> vm.source ──> vm.runtime, vm.model
        ├─> vm.assembly ──> vm.model
        └─> vm.runtime ──> vm.model
```

`vm.model` 不应反过来依赖运行时、编译器或命令行；`vm.runtime` 不应依赖编译器、调试器或报告；`cli` 只负责编排，不新增语言或执行细节。

## 历史分包对照

| 原文件 | 新位置 | 拆分原因 |
| --- | --- | --- |
| `vm/VmMachine.kt` | `vm/runtime/VmMachine.kt`、`vm/runtime/VmSession.kt`、`vm/model/VmSnapshot.kt`、`vm/model/VmArithmetic.kt` | 机器入口、会话执行、快照数据和运算语义分别归属运行时与模型 |
| `vm/VmHeap.kt` | `vm/runtime/VmHeap.kt`、`vm/runtime/VmEnvironment.kt` | 数组堆与宿主输入输出环境是独立职责 |
| `vm/VmAssembler.kt` | `vm/assembly/VmAssembler.kt`、`vm/model/VmAssembly.kt` | `VmAssembly`、`VmLocal` 是编译、汇编、调试共用的模型 |
| `VmReport.kt` | `report/VmReport.kt`、`report/VmCoverage.kt` | 通用失败/统计辅助与覆盖率统计分开 |
| `vm/VmCompiler.kt` | `vm/compiler/VmCompiler.kt`、`vm/compiler/VmsSuite.kt` | 编译入口与测试夹具绑定分开 |
| `vm/VmsSource.kt` | `vm/source/Token.kt`、`vm/source/VmsSource.kt`、`vm/source/VmsLibrary.kt` | 词法单元、源码加载、内置库目录分开 |
| `vm/VmsConstants.kt` | `vm/compiler/VmsConstants.kt`、`vm/source/Expression.kt` | 编译期常量解析与编译器/调试器共用的表达式解析分开 |
| `vm/VmCode.kt` | `vm/model/VmCode.kt` | 操作码属于字节码模型 |
| `vm/VmProgram.kt` | `vm/model/VmProgram.kt` | 二进制程序模型 |
| `vm/VmBuilder.kt` | `vm/model/VmBuilder.kt` | 字节码构建器 |
| `vm/VmsEmitter.kt` | `vm/compiler/VmsEmitter.kt` | XYJ 指令发射与优化 |
| `vm/VmDisassembler.kt` | `vm/assembly/VmDisassembler.kt` | 与汇编器同属汇编层，并修正原包名不一致 |

其余入口、命令行、调试器、`report/VmReport.kt` 和 `report/VmCoverage.kt` 的代码主体保持不变。

## Kotlin API 导入变化

| 类型 | 新导入路径 |
| --- | --- |
| `VmCli` | `cn.xingyeji.vmp.cli.VmCli` |
| `VmOptions` | `cn.xingyeji.vmp.cli.VmOptions` |
| `VmCompiler` | `cn.xingyeji.vmp.vm.compiler.VmCompiler` |
| `VmBuilder` | `cn.xingyeji.vmp.vm.model.VmBuilder` |
| `VmProgram` | `cn.xingyeji.vmp.vm.model.VmProgram` |
| `VmAssembly` | `cn.xingyeji.vmp.vm.model.VmAssembly` |
| `VmMachine` | `cn.xingyeji.vmp.vm.runtime.VmMachine` |
| `VmSession` | `cn.xingyeji.vmp.vm.runtime.VmSession` |
| `VmEnvironment` | `cn.xingyeji.vmp.vm.runtime.VmEnvironment` |
| `VmAssembler` | `cn.xingyeji.vmp.vm.assembly.VmAssembler` |
| `VmDisassembler` | `cn.xingyeji.vmp.vm.assembly.VmDisassembler` |

Gradle 启动类为 `cn.xingyeji.vmp.MainKt`。测试包沿用 `cn.xingyeji.vm`，因此筛选测试时使用 `--tests cn.xingyeji.vm.OptimizerTest`。

## 其他目录

- `src/main/resources/vmp/stdlib/`：包含 7 个内置模块。相邻的 `editor.py` 为格式化和 LSP 提供实现，`version.txt` 在构建时填入项目版本。
- `examples/main.xyj` 是单文件教程。[Ledger](../examples/ledger/README.md) 是多模块项目。测试专用输入保存在 `src/test/fixtures/`。
- `src/test/kotlin/cn/xingyeji/vm/`：Kotlin 测试，按测试类组织。
- `tools/`：`tools/pack/` 保存源码打包脚本，`tools/linux/` 保存发行包检查和自检脚本。[基准测试](../tools/BENCHMARK.md)使用 `tools/bench/` 的 XYJ 负载和 `tools/benchJava/` 的 Java 程序。
- `docs/`：中文使用指南、语言与实现文档。

## 后续维护约定

- 新增字节码、程序模型或共用数据类，放到 `vm/model/`。
- 新增解释执行、会话状态或宿主环境能力，放到 `vm/runtime/`。
- 新增 XYJ 语法、模块加载、源码词法或只读表达式逻辑，放到 `vm/source/`；代码生成和优化放到 `vm/compiler/`。
- 新增汇编文本/字节码互转能力，放到 `vm/assembly/`。
- 新增调试命令放到 `debug/`，命令行参数和子命令编排放到 `cli/`。
- 新增覆盖率、统计或失败报告放到 `report/`。
- 拆分类型时保持原有行为、公开构造器和错误文本不变；如果只是移动文件，先确认新包的职责和依赖方向。
- 核对结构可以执行 `sh gradlew compileKotlin compileTestKotlin --offline --max-workers=1`；完整验证执行 `sh gradlew test --offline --max-workers=1`。
