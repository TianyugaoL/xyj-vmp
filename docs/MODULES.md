# VMP 各模块介绍

第一次读代码时，可以从一条命令开始。下面的示例假定已把启动器加入 PATH，并在仓库根目录或 Linux 发行包根目录执行。

```sh
vmp verify --refs --assigned examples/main.xyj
vmp run --stats examples/main.xyj
```

第一条命令把源码编译成指令并检查栈、局部槽和引用。第二条命令重新加载源码，创建独立会话并执行，统计写入标准错误。需要在同一次运行中先验证再执行，可用 `vmp run --verify-refs --verify-assigned --stats examples/main.xyj`。

## 一份程序怎样进入虚拟机

```text
Main.kt → VmCli
           ├─ .xyj   → VmsSource → VmCompiler → VmsEmitter ─┐
           ├─ .vmasm → VmAssembler ─────────────────────────┤
           ├─ .vmp   → VmProgram.fromByteArray ─────────────┤
           └─ .xyjar → VmArchive.read ──────────────────────┘
                                 ↓
                       VmAssembly 中的 VmProgram
                                 ├─ verify → VmStackVerifier
                                 ├─ run    → VmMachine → VmSession → VmHeap
                                 └─ debug  → VmDebugger ↔ VmSession
```

`VmProgram` 封装可执行指令。`VmAssembly` 还可以携带标签、源码位置和变量作用域。裸 `.vmp` 缺少源码行号，[可执行包](xyjar.md) 保留行号和函数信息，可直接统计覆盖率。调试时看到的 `pc` 是逻辑字地址，每条指令占两个字，和压缩文件中的字节偏移不同。

## 各模块负责什么

下表中的包名相对于 `cn.xingyeji.vmp`。按文件查找实现和依赖方向时，可直接查看[项目结构](PROJECT_STRUCTURE.md)。

| 模块 | 输入与输出 | 何时查看 |
| --- | --- | --- |
| 入口与命令行 `Main.kt`、`cli` | `Main.kt` 连接标准流，`VmCli` 分发命令，`VmOptions` 解析执行选项并创建资源限制与环境 | 参数解析、退出码、输入输出文件、测试筛选 |
| 源码与模块 `vm.source` | `VmsSource` 扫描文本和加载导入，`VmsNamespaces` 解析名称，`VmsPackages` 校验依赖，`VmsLibrary` 提供内置库 | 导入失败、别名冲突、令牌位置错误 |
| 编译器 `vm.compiler` | `VmCompiler` 组织声明、类型、表达式和语句处理，`VmsEmitter` 生成指令并执行优化，`VmsSuite` 组织测试入口 | 增加语法、定位类型错误、对照 `-O0` 与 `-O1` |
| 汇编与反汇编 `vm.assembly` | `VmAssembler` 将助记符和标签转换为程序，`VmDisassembler` 将指令还原成可读文本 | 编写最小复现程序、检查编译器输出 |
| 字节码模型 `vm.model` | `VmCode` 定义操作码与操作数约束，`VmBuilder` 构造程序，`VmProgram` 读写二进制，`VmSnapshot` 描述会话状态 | 格式兼容、跳转地址、快照字段 |
| 静态验证 `vm.model` | `VmStackVerifier` 传播栈高度和局部槽状态，`VmReferenceState` 合并引用信息，`VmReturnFlow` 将返回值变化传回调用点 | 运行前发现栈下溢、越界、未赋值和明确的引用误用 |
| 执行与内存 `vm.runtime` | `VmMachine` 创建会话，`VmSession` 维护指令位置、栈与帧，`VmHeap` 管理数组句柄，`VmEnvironment` 提供文本参数和 I/O | 指令结果、资源上限、回收、调用返回 |
| 调试 `debug` | `VmDebugger` 驱动会话，`VmDebugView` 展示源行和变量，`VmDebugExpressions` 求值条件断点和观察表达式 | 单步、断点、调用栈和变量显示 |
| 报告 `report` | `VmReport` 将运行结果和故障关联到源码，`VmDiagnostics` 输出结构化诊断，`VmCoverage` 统计行覆盖率 | 错误定位、JSONL、覆盖率和执行统计 |
| 方法保护 `protect` | `MethodProtection` 解析目标，`JarMethods` 和 `DexMethods` 转换支持的方法，`ArtifactFormat` 检查产物，另有签名和加密工具 | 查看方法可转换性、排查转换与产物检查错误 |

## 三个容易混淆的边界

### 程序和执行会话

同一个程序可以创建多个会话。每个会话独立拥有操作数栈、局部槽、全局槽、调用记录与堆。整数参数进入根帧，命令行分隔符 `--` 后的文本由 `ARGC` 和 `ARG` 读取。普通运行和调试共用执行语义，单步时必须能看见每条指令的结果。

### 帧和堆

`CALL` 保存返回地址，目标首条 `ENTER n` 将实参移入新帧。没有 `ENTER` 的旧式调用共享调用方的数据。独立帧的 `RET` 恢复调用方并留下返回值。数组通过整数句柄访问，托管模式还会记录哪些槽保存引用。回收时从活动栈、当前及暂停帧、全局槽出发，沿数组中的引用遍历。详见[帧和资源管理](vms-managed.md)。

### 主解释器和嵌入式解释器

普通 XYJ、汇编与二进制程序由 Kotlin 的 `VmSession` 运行。转换 JAR 或 DEX 时，工具会把 Java 实现的 `IntMethodVm` 嵌入产物。两条执行路径支持的指令范围不同。修改公共指令时应核对嵌入式解释器是否支持该指令。参见[方法保护指南](method-protection.md)。

## 资源、示例与交付

- `src/main/resources/vmp/stdlib/` 提供数组、文本、数学、CSV、双端队列、映射和高阶函数七个 [XYJ 标准库模块](stdlib.md)。`editor.py` 提供[格式化和语言服务](xyj-types.md)，`version.txt` 在构建时写入版本。
- [单文件示例](examples.md)适合跟踪一次编译和执行。[Ledger 示例](../examples/ledger/README.md)适合跟踪跨文件导入、CSV 处理和输出。
- `build.gradle.kts` 定义构建与发行任务。`tools/linux/` 检查 Linux 包，`tools/pack/` 创建含 Git 历史的私有工作区快照。二者分发对象不同。
- `tools/bench.sh` 与 Windows 入口 `tools/bench.ps1` 组织测量，`tools/benchJava/` 和 `tools/bench/` 提供负载。单独测量指令、宽帧与自动回收时可运行 [RuntimeBench](../tools/benchJava/RuntimeBench.java)。查看[基准报告](../tools/BENCHMARK.md)时，要区分进程墙钟时间与 VM 执行时间。

## 修改后如何验证

测试位于 `src/test/kotlin/cn/xingyeji/vm/`，方法转换夹具位于 `src/test/fixtures/`。在源码仓库根目录使用 JDK 17，例如运行 `sh gradlew test --tests cn.xingyeji.vm.FrameTest --max-workers=1`。Windows 将 `sh gradlew` 替换为 `.\gradlew.bat`。

| 改动 | 优先运行的测试 | 重点比较 |
| --- | --- | --- |
| 指令或编码 | `OpcodeTest`、`BytecodeTest`、`AssemblerTest`、`VmStackVerifierTest` | 操作数约束、序列化往返、栈效果 |
| 编译与模块 | `CompilerTest`、`OptimizerTest`、`StandardLibraryTest` | 两种优化级别的结果和错误位置 |
| 执行、帧与堆 | `ExecutionTest`、`FrameTest`、`HeapTest`、`ManagedVmsTest` | 普通执行与单步的结果、计数、故障快照和存活引用 |
| 命令行与调试 | `LinuxCliTest`、`VmSessionTest`、`DebugExpressionTest`、`DiagnosticsAndLoadTest` | 输入输出、暂停位置、错误诊断 |
| 方法转换与产物 | `MethodProtectionTest`、`ArtifactProtectionTest` | 转换前后行为、产物格式与错误处理 |
