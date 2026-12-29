# XYJ VMP

Kotlin/JVM implementation of the XYJ programming language and its optimized integer stack virtual machine.

> Suggested GitHub repository name: **`xyj-vmp`**

XYJ VMP is a compact language toolchain for writing typed, multi-file programs, compiling them to verified bytecode, and distributing them as self-contained `.xyjar` applications. The runtime, compiler, debugger, standard library, and binary format are implemented in Kotlin.

[中文文档](docs/README.md) · [XYJ language reference](docs/vms-language.md) · [VMFlow example](examples/vmflow/README.md) · [Executable archive format](docs/xyjar.md)

## Highlights

- Kotlin-like XYJ syntax with functions, generics, enums, classes with instance methods and bound callbacks, `val` and `var` fields, closures, arrays, and string interpolation
- Optimizing compiler enabled by default with `-O1`, while `-O0` remains available for compatibility and source-level debugging
- 110 VM instructions covering integer, long, float, text, arrays, fields, calls, frames, and managed references
- Multi-file imports with static linking and reproducible `.xyjar` packages containing code, function metadata, and source locations
- Debugger, stack and reference verification, coverage reports, heap limits, disassembly, formatter, LSP support, and JAR/DEX method protection
- VMFlow, a real XYJ control-flow analyzer that reads VMP disassembly, finds unreachable blocks, reports paths, and exports Graphviz DOT

## A small XYJ program

```xyj
fun main() {
    val scores = arrayOf(93, 58, 44)
    for (score in scores) {
        if (score >= 60) { println("Passed: $score") }
    }
}
```

VMP 是 Kotlin/JVM 实现的栈式虚拟机。XYJ 源码使用 `.xyj` 扩展名，用 `fun` 声明函数。编译器自动检查类型，标准库按需加载。

多文件应用可用 `vmp compile examples/ledger/main.xyj ledger.xyjar` 打成[可执行包](docs/xyjar.md)，默认使用 `-O1`。

想看 XYJ 如何和 Kotlin 工具链配合，可以用 [VMFlow](examples/vmflow/README.md) 分析字节码的可达性、查找路径、生成控制流图。

## 准备运行环境

使用 JDK 17。在源码目录先执行一次 `installDist`，修改 Kotlin、Java 或打包资源后重新执行。根目录的 `vmp.bat` 会调用已安装的启动器。

| 环境 | 构建 | 查看版本 |
| --- | --- | --- |
| Windows PowerShell | `.\gradlew.bat installDist --max-workers=1` | `.\vmp.bat --version` |
| Linux 源码目录 | `sh gradlew installDist --max-workers=1` | `./build/install/vmp/bin/vmp --version` |
| Linux 发行包 | 解压后进入 `vmp/` | `./bin/vmp --version` |

下文 PowerShell 命令从仓库根目录运行。Linux 用户将 `.\vmp.bat` 换成表中的启动器。文档中的 `vmp` 简写假定启动器所在目录已加入 PATH。

不带参数运行 `vmp` 时，虚拟机会执行内置示例 `(1 + 2) * 3` 并输出 `9`。

## 给字节码附带源码位置

```sh
vmp compile -O1 --source-map examples/main.xyj demo.vmp
vmp debug --source-map demo.vmp
vmp run --source-map --coverage demo.vmp
```

编译会额外创建 `demo.vmp.map`，记录格式版本、优化级别、字节码 SHA-256、模块相对名称、行号与局部槽作用区间。两份文件都不能已存在。映射不含源码正文，调试器不会根据映射读取磁盘上的源码。优化可能消除局部写入，需要完整变量值时使用 `-O0`。同一字节码可能对应不同源码，分发时请保留同次构建的文件对。

只有显式指定 `--source-map` 才会加载旁置文件。文件缺失、损坏或摘要不匹配时提示原因并回退到指令地址。覆盖率仍要求有效行号。映射上限 16 MiB，仅应加载可信构建生成的映射。

## 从一个文件开始

[examples/main.xyj](examples/main.xyj) 包含成绩统计程序和四个测试。

```powershell
.\vmp.bat check examples/main.xyj
.\vmp.bat run --verify examples/main.xyj
.\vmp.bat test --check-heap examples/main.xyj
```

运行示例会列出三名学生的成绩，最后两行是 `Passed: 2/3` 和返回值 `2`。四个测试可以单独执行，下面是一段可另存为 `.xyj` 的简化程序。

```kotlin
fun main() {
    val scores = arrayOf(93, 58, 44)
    val adjusted = scores.map { clamp(it + 2, 0, 100) }
    for (score in adjusted) {
        if (score in 60..100) { println("Passed: $score") }
    }
}
```

`val` 绑定只读，`var` 可重新赋值。普通双引号字符串支持变量和表达式插值。没有返回语句的块函数默认返回 0。命令行会打印入口结果，使用 `run --quiet` 可只看程序输出。

## 实例方法、解构与排行榜

[泛型购物车](examples/cart/README.md)把状态和行为放在同一个类中。用 `cart.add(500).discount(10)` 连续调用方法，或用 `val owner = cart.owner` 把绑定当前实例的方法传给其他函数。

[同分保序排行榜](examples/ranking/README.md)展示如何用 `sortedByDescending` 稳定排序，用 `val (low, high) = players.minMaxOf { it.score }` 提取最低分和最高分。支持按记录类型查询可用的数组方法。

```powershell
.\vmp.bat stdlib --methods 'Array<Player>' --find sorted
.\vmp.bat run --quiet examples/ranking/main.xyj -- 甲=93 Ada=100 Bob=100 Kei=-8
```

## 字符串和日志处理

[日志清洗示例](examples/logs/README.md)用 `"|" in line` 检查分隔符，用 `line.substringAfter("|").words().joinText(" ")` 合并消息里的连续空白。支持子串匹配、分词、按行分割和整数解析。详见[字符串方法](docs/xyj-types.md#字符串方法)。

## 切片与滑动窗口

[滑动窗口示例](examples/windows/README.md)读取一行整数，统计相邻上升次数与连续三项的和。可用 `items[1:4]` 提取一段数据，用 `items.windowed(3)` 生成完整窗口。更多用法见[集合函数](docs/xyj-types.md#集合函数)。

```powershell
"4,8,3,9,10" | .\vmp.bat run --quiet examples/windows/main.xyj
.\vmp.bat check --jsonl --both --max-instructions=1000 examples/windows/main.xyj
```

## 多文件项目

[Ledger 账本](examples/ledger/README.md) 读取 CSV 交易，按月份和分类计算收支，并导出报表。入口使用 `import core.money` 引用金额模块。项目内的其他模块也可以直接使用相同路径。

```powershell
.\vmp.bat run --quiet --input examples/ledger/transactions.csv examples/ledger/main.xyj -- 2026-05
.\vmp.bat test --check-heap examples/ledger
```

## 查看字节码文件大小

```powershell
.\vmp.bat compile -O1 examples/main.xyj build/main.vmp
.\vmp.bat check --both examples/input/main.xyj
.\vmp.bat opcodes i2
.\vmp.bat opcodes 0x35
.\vmp.bat inspect --storage build/main.vmp
.\vmp.bat verify build/main.vmp
.\vmp.bat disassemble --bytes build/main.vmp
.\vmp.bat run --verify build/main.vmp
```

`opcodes` 按编号列出逻辑指令及操作数类型。可按助记符前缀查询，忽略大小写，也可用十六进制编号精确查找。编号不包含 v3 文件专用的短码。

`inspect --storage` 在原有统计中增加运行时指令正文 `runtimeBodyBytes`、偏移索引 `indexBytes` 和两者之和 `storageBytes`，也可用于 `.xyjar` 中的主程序。统计只包含这三组数组的有效载荷，不含 JVM 对象头、加载时临时副本、调试信息或会话缓存。省略选项可沿用原有输出格式。

`compile` 需要源文件和输出文件两个路径。`-O0` 关闭优化，`-O1` 开启优化。新文件统一写入 v3，常用指令采用单字节短码，其他指令按需携带变长操作数。可读取 v1 和 v2，重新写入时使用 v3。`disassemble --bytes` 直接解析文件，显示偏移、原始字节与逻辑地址。`run --trace` 在运行失败时附上调用栈。逐步查看执行过程请用 `debug`。

## 检查与排错

- `check` 加载并检查输入，`verify` 额外分析操作数栈高度与调用约定。`run --verify` 通过验证后才打开程序输入输出。
- `verify --locals` 还会检查每条可达路径上的局部槽读写，默认按入口没有整数参数计算。用 `vmp verify --args 1 --assigned --refs examples/narrow/main.xyj` 可以在不执行程序时指定整数参数数量。运行时用 `run --verify-locals` 按实际整数参数个数检查。它包含栈验证，失败时不会打开程序的输入输出文件。
- `verify --refs` 和 `run --verify-refs` 会检查局部槽边界，并拒绝把明确的整数等标量用作堆引用。检查会沿直接调用追踪参数和返回值。可与赋值检查组合，例如 `vmp verify --refs --assigned examples/main.xyj`。
- `verify --assigned` 和 `run --verify-assigned` 在边界检查基础上，要求每次读取局部槽之前，所有可达路径都已通过参数或 `STORE` 写入该槽。程序有意依赖默认零值时，继续使用 `--locals` 或 `--verify-locals`。
- `vmp test --coverage-detail examples/main.xyj` 或 `vmp run --coverage-detail examples/main.xyj` 保留原行覆盖报告，另列函数入口和条件边。函数不计标准库、测试入口和内部辅助函数，缺函数表时显示 `unknown`。分支按实际生成的条件跳转地址和不同后继地址计数，短路表达式、同一行的多个判断和 `switch` 按各自生成的边累计。最多列出 50 条未命中边。`--min-coverage` 仍只看行覆盖。
- `run`、`debug` 和 `test` 都支持 `--timeout-ms 5000`。每个会话或测试独立累计执行时间，断点等待期间暂停计时。每次恢复执行及随后约每 256 条指令检查一次，合并执行最多延后 4 条。阻塞输入和宿主回调要等返回后才能检查超时。
- `vmp run --stats-detail examples/main.xyj` 在原统计后追加累计分配槽数 `allocatedSlots`、回收次数 `collections`、回收槽数 `reclaimedSlots`、回收后存活对象数量峰值 `liveObjectsPeak` 和回收耗时 `collectionNs`。显式释放和退出清空不计入回收。`heapPeak` 包括尚未回收的槽。调试和测试也可使用此选项。
- 用 `vmp run --diagnostics=jsonl --max-steps 1 examples/main.xyj` 查看结构化故障。配额错误含 `code=VMP_RESOURCE`、资源、已用量、请求量、上限、单位、来源和可调整选项。显式参数优先于沙箱默认值。程序输出仍走标准输出。
- `run --stats` 将执行计数写到标准错误。需要限制资源时使用 `run --sandbox`，默认上限为 1,000 万步、65,536 个栈槽、8,192 层调用和 1,048,576 个堆槽。该选项不提供进程隔离。
- `debug` 和开启覆盖率的源码运行默认用 `-O0`，其他源码命令默认用 `-O1`。已编译的 `.vmp` 保留生成时的优化结果。
- `test --check-heap examples` 递归运行成绩统计和账本共 7 个测试。`test --exact test_loops examples/main.xyj` 只执行循环测试。

## 常用工具

| 任务 | 命令 |
| --- | --- |
| 查看免导入函数 | `vmp stdlib --defaults` |
| 查询字符串方法 | `vmp stdlib --methods String --find split` |
| 导出数组方法 | `vmp stdlib --methods Array --jsonl` |
| 搜索标准库 | `vmp stdlib --find map` |
| 检查格式 | `vmp fmt --check examples/main.xyj` |
| 源码调试 | `vmp debug examples/main.xyj` |
| 运行测试并查看覆盖率 | `vmp test --coverage examples/main.xyj` |
| 从标准输入读源码 | `vmp run --xyj -` |
| 汇编文本 | `vmp assemble input.vmasm output.vmp` |
| 列出 JAR 或 DEX 可转换方法 | `vmp protect list input.jar` |
| 查看本地依赖 | `vmp pkg list` |
| 完整帮助 | `vmp --help` |

格式化和 LSP 需要 Python 3.9 或更高版本。迁移旧源码时，将源文件和导入路径统一改为 `.xyj`，移除文件开头的类型检查指令，函数声明使用 `fun`。递归函数请显式写出返回类型。详见[单文件教程](docs/examples.md)、[类型与工具](docs/xyj-types.md)、[标准库](docs/stdlib.md)、[方法保护](docs/method-protection.md)和[完整文档](docs/README.md)。

## 打包源码和 Git 仓库

在源码仓库中准备 Git 和 Python 3.9 或更高版本。打包时暂停提交、切换分支和文件编辑。脚本无需 Gradle 或 JDK。

**Windows PowerShell**

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\tools\pack\pack.ps1
```

**Linux**

```sh
bash tools/pack/pack.sh
```

两端也可直接用 Python 3 运行 `tools/pack/pack.py`。输出位于 `build/pack/`，包括一个带时间戳的 `.tar.gz` 和对应的 `-MANIFEST.txt` 文件。清单列出每个文件的 SHA-256，放在归档旁边，避免改变解压后的工作区。

- 包内保留项目顶层目录、已跟踪文件、未提交的修改、未忽略的新文件及 `.git`，包括索引、分支和历史。跳过未跟踪的构建目录、IDE 配置和 `.vmp` 产物，以及 Git 文件监视器的临时目录。已删除的文件维持删除状态。
- **只交给可信接收者。** 本地 Git 配置、历史记录、钩子和未跟踪文件可能包含私密信息。脚本只在归档副本中关闭 Git 的文件模式检查和文件监视器，并固定当前换行转换设置。
- 请使用独立的完整仓库。遇到符号链接、Windows 重解析点、子模块、关联工作树、外部对象库或不兼容的文件名时，脚本会停止并报告原因。归档只含普通文件和目录，硬链接拆成独立文件。

用普通用户在新的空目录解压。Windows 使用 `tar.exe -xzf <归档路径>`，Linux 使用 `tar --no-same-owner -xzf <归档路径>`，将占位符替换为实际文件名。Linux 下建议使用支持执行权限的本地文件系统。目录、`gradlew` 和 Shell 脚本带有执行位，若解压工具未保留权限，可用 `sh gradlew` 或 `bash tools/pack/pack.sh` 启动。

Linux 下可先在解压目录执行 `sha256sum -c <清单路径>`。然后进入项目目录执行 `git fsck --full --no-dangling` 和 `git status --short`。先校验文件再运行 Git，因为 Git 可能刷新索引。

## 构建与验收

在仓库根目录使用 JDK 17。Windows 使用 `.\gradlew.bat`，Linux 使用 `sh gradlew`。以下任务都可以追加 `--max-workers=1` 限制并发。

| 任务 | 检查范围 |
| --- | --- |
| `test` | 运行 JVM 回归测试 |
| `linuxTar` | 在 `build/distributions/` 生成 Linux 发行包 |
| `checkLinuxArchive` | 生成并检查归档的文件、权限、脚本换行、启动器依赖、运行时资源和文档链接。可在 Windows 上运行 |
| `verifyLinux` | 在 Linux 上执行全量测试、归档检查、解包运行、编辑器和方法转换验收，通过后生成 SHA-256 校验文件 |

后两项需要 Python 3.9 或更高版本。已有发行包可直接运行 `python tools/linux/verify-linux.py --archive-only <归档路径>`，Linux 下使用 `python3`。此检查不解压文件，也不运行包内程序。发行包用户可在解压目录运行 `./smoke-linux.sh` 做快速自检。

## 基准测试

在源码目录使用 JDK 17。Windows 需要 Git Bash，可在 PowerShell 中运行 `.\tools\bench.ps1 --quick --workload loop`。Linux 使用 `bash tools/bench.sh --quick --workload loop`。省略 `--workload loop` 可运行全部组。用 `--only compile --runs 3` 单独比较三轮重复编译，`--help` 列出其他选项。

每次运行在 `build/bench/` 下创建独立目录，保留报告与原始日志。XYJ 和执行模式组还会输出 `samples.csv`。首次运行前先完成 `installDist`，脚本自动构建时使用离线缓存。

结构体字段读写在 `-O1` 下使用 `GETFIELD` 和 `SETFIELD`。整数条件分支可生成 `JNZ` 或 `JEQ`、`JNE`、`JLT`、`JLE`、`JGT`、`JGE`。局部整数加一或减一可生成 `INC` 或 `DEC`。整数与右侧常量的加、减、乘可生成 `ADDI`、`SUBI`、`MULI`。面向不支持这些指令的旧版运行器时，可用 `vmp compile -O0` 保留原有指令序列。详见[指令说明](docs/vmp-implementation.md)。

参见[各模块介绍](docs/MODULES.md)、[项目结构](docs/PROJECT_STRUCTURE.md)和[基准测试报告](tools/BENCHMARK.md)。
