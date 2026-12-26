# VMP 性能评估报告

> 评估对象：`cn.xingyeji.vmp`（Kotlin/JVM 实现的整数栈式虚拟机）

## 阅读与复查

开头几节按改动分组，每组使用各自的前后版本。文件字节数、VM 步数、调用深度和 JVM 耗时分别记录。跨组对比前先确认输入、优化级别、JDK、预热和资源参数一致。

在 Linux 源码目录准备 JDK 17。已生成的启动器可以直接用于观察单次执行。以下两条命令使用相同输入，仅切换优化级别。

```sh
vm=./build/install/vmp/bin/vmp
"$vm" run -O0 --stats tools/bench/calls.xyj 100
"$vm" run -O1 --stats tools/bench/calls.xyj 100
```

两次入口结果应同为 `14950`。在 `e85d318` 的启动器上，`-O0` 为 2,310 步、调用深度峰值 1，`-O1` 为 1,710 步、调用深度峰值 0。这里比较的是源码优化级别，下一节表格比较的是两个版本各自的 `-O1`。发行包只附带本报告和部分 Java 基准，复现全部负载需要源码仓库。

## 局部写入、循环与尾递归优化

使用 JDK 17 对比本轮改动前后的 `-O1`。下表各用例的入口参数均为 100。将结果序列化为 v3 后重新读取并验证栈，在调试会话中运行到返回。表中记录的是指令步数和最大调用深度，不是墙钟耗时。

| 用例 | v3 字节数 | 执行步数 | 最大调用深度 | 返回值 |
| --- | ---: | ---: | ---: | ---: |
| 删除未读的常量写入 | 28 → 21 | 10 → 4 | 0 → 0 | 142 |
| 循环内折叠只读常量 | 37 → 36 | 1,510 → 1,310 | 0 → 0 | 2,100 |
| `tools/bench/calls.xyj` | 44 → 39 | 2,110 → 1,710 | 1 → 0 | 14,950 |
| 尾递归求和 | 37 → 38 | 1,312 → 1,312 | 101 → 1 | 5,050 |

其余 9 个 `tools/bench` 用例的步数与结果未变，递归用例使用输入 10，其余使用 100。所有 13 个程序的 `-O0` 文件均与修改前逐字节一致。尾递归求和增加了写回参数的指令，收益体现在调用栈空间。

以下三行是表中另外三个用例的独立源码，每行单独编译。

```kotlin
fun main(n){var x=1; x=42; val y=8; return x+n}
fun main(n){val scale=7; var sum=0; while(n>0){sum+=scale*3; n--;} return sum;}
fun main(n)=sum(n,0); fun sum(n: Int,acc: Int): Int = n==0 ? acc : sum(n-1,acc+n);
```

## 分支优化后的指令数与执行步数

使用 JDK 17 对比本次修改前后的 `-O1`。三个用例取自 `OptimizerTest`，入口参数均为 100。将程序写成 v3 后重新加载并验证栈，用调试会话运行到返回。静态指令数包含所有可达分支，执行步数只统计给定输入的实际路径。

| 用例 | 静态指令数 | v3 字节数 | 执行步数 | 返回值 |
| --- | ---: | ---: | ---: | ---: |
| 多分支给出相同常量并调用函数 | 42 → 32 | 66 → 56 | 32 → 26 | 41 |
| 自赋值、重复赋值和不同分支值 | 23 → 17 | 39 → 33 | 19 → 13 | 7 |
| 带 continue 和 break 的循环 | 21 → 19 | 38 → 36 | 1,292 → 1,288 | 2 |

另测 `tools/bench` 中的 10 个程序，递归用例输入 10，其他输入 100。执行步数和结果均未变化。collections 的 v3 文件从 829 增至 831 字节。原来的 `354: JZ 360` 指向 `360: JMP 250`，优化后直接跳至 250。这个向后跳转无法使用仅支持向前跳转的 `JZ` 单字节短码。13 个程序的 `-O0` 字节码逐字节一致。以上数字不代表实际运行耗时。

## 循环执行与托管堆回收

本轮将常用指令放在较小的分发函数内，热循环直接读取会话解码缓存，合并局部更新后紧接的跳转。托管堆标记共享对象时按表槽去重，复用整数栈。以下数据比较整组改动，无法单独归因于某一项。

在 Windows 上使用 Amazon Corretto 17.0.4.1 和同一份 `tools/VmpBench.java`。每版各启动 6 个独立 JVM，前 3 对先测基线，后 3 对先测新版。每个用例输入 30,000，每批执行 3 次，预热 10 批后测量 11 批，先取每个 JVM 的批次中位数再取 6 个进程的中位数。步数来自逐条执行的调试会话，两个版本一致。耗时包含新建会话和执行，负值表示降低。

| 用例 | 步数 | 原耗时 μs | 新耗时 μs | 耗时变化 |
| --- | ---: | ---: | ---: | ---: |
| sum | 390,008 | 1,967.6 | 1,986.0 | +0.9% |
| calls | 570,010 | 7,026.2 | 6,097.0 | -13.2% |
| constants | 450,010 | 4,351.1 | 3,019.2 | -30.6% |
| arrays | 570,017 | 9,292.9 | 6,953.4 | -25.2% |
| shared | 990,051 | 22,213.3 | 19,172.9 | -13.7% |

sum 用例的新版单进程中位数在 1,482.0 至 2,657.9 μs 之间波动，汇总差异很小，不能据此认定有稳定改善。arrays 的基线有一次达到 19,079.8 μs，表中仍保留全部样本计算中位数。

新增的 shared 用例让 8 个数组元素引用同一子数组，堆限额为 64 个槽，循环中反复分配短命数组。计时后用 `ThreadMXBean` 测量当前线程再执行 10 次的平均分配量，按 6 个进程取中位数，每次由 3,316,068 B 降至 3,030,160 B，降低 8.6%。这个数字包括会话、程序数组和回收器的分配，不能用于估计峰值或常驻内存。

从源码仓库根目录用 JDK 17 编译一次基准，分别对两个版本的安装目录执行。以下命令适用于 Windows PowerShell。

```powershell
javac -cp "build/install/vmp/lib/*" -d build tools/VmpBench.java
java -Xms256m -Xmx256m -cp "build;build/install/vmp/lib/*" VmpBench
```

## 重复编译 XYJ 源码

标准库的源码、公开签名和分词结果在同一个 JVM 中按需复用。缓存限于随程序打包的七个模块。每次编译独立解析导入别名和声明，重新读取本地文件。无类型参数的调用省去了部分类型解析和集合分配。

在 Windows 上使用 Amazon Corretto 17.0.4.1，分别用修改前后的安装包交替运行 3 个独立 JVM。每个程序预热 10 批，测量 11 批，取每个进程的批次中位数，再取 3 个进程的中位数。loop 和 types 每批编译 200 次，text 和 collections 每批 20 次。下表为每次编译的耗时和当前线程分配的字节数。负值表示降低。

| 用例 | 原耗时 μs | 新耗时 μs | 耗时变化 | 原分配 B | 新分配 B | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| loop | 175.9 | 170.9 | -2.8% | 27,280 | 24,544 | -10.0% |
| types | 373.6 | 372.4 | -0.3% | 67,152 | 58,312 | -13.2% |
| text | 6,550.0 | 4,323.9 | -34.0% | 893,567 | 345,308 | -61.4% |
| collections | 6,681.7 | 4,442.4 | -33.5% | 1,427,234 | 470,977 | -67.0% |

在两个版本分别执行 `installDist`，从源码仓库根目录使用同一份 `tools/CompileBench.java` 进行测量。

```powershell
java -Xms256m -Xmx256m -cp "build/install/vmp/lib/*" tools/CompileBench.java
```

入口源码在计时前读入。这个基准适合评估长驻 JVM 里重复调用编译器的开销，不包含 JVM 启动和程序执行。分配量由 JDK 的 `ThreadMXBean` 统计，无法据此推算峰值或常驻内存。标准库首次加载后会保留已使用的资源。短程序耗时容易受 JIT 和系统负载影响。另对 `tools/bench` 的 10 个程序与两个示例入口比较了 `-O0` 和 `-O1` 的输出，24 份字节码均与优化前逐字节一致。

## XYJ 运行时解码与调用帧复用

在 Windows 上用 Amazon Corretto 17.0.4.1 测量同一份 `tools/VmpBench.java`。基线为本轮修改前的安装包，新版启用会话内解码缓存并按调用深度复用局部变量的引用标记。两版交替运行各 3 个独立 JVM。每个用例预热 10 批，测量 11 批，每批执行 3 次，先取批次中位数再取三个进程的中位数。下表给出单次运行的微秒数，输入为 30,000。

| 用例 | 步数（两版相同） | 基线 μs | 新版 μs | 耗时降低 |
| --- | ---: | ---: | ---: | ---: |
| sum | 390,008 | 3,653.9 | 1,961.7 | 46.3% |
| calls | 570,010 | 9,928.6 | 6,944.1 | 30.1% |
| constants | 450,010 | 6,144.1 | 4,016.9 | 34.6% |
| arrays | 570,017 | 11,409.0 | 8,545.9 | 25.1% |

在每个版本执行 `installDist` 后，从仓库根目录运行以下命令。

```powershell
java -Xms256m -Xmx256m -cp "build/install/vmp/lib/*" tools/VmpBench.java
```

每次运行都新建会话，计时包括缓存构建。四个程序只有 17 至 32 条指令，主要工作都在循环内完成。结果仅反映这台机器上的小型循环程序，无法据此预测大程序、冷启动或 Android 上的性能。

## 历史基线说明

以下记录来自启用 VMS 托管堆和宽帧之前的 JVM 测试。整数分支与保护方法使用独立解释器，数据不能用于推断 VMS 资源回收的开销。当前版本未重新测量吞吐量或 Android ART 性能。

## 自动完整基准

从仓库根目录执行。脚本需要调用 `./gradlew` 构建时，请先确认该文件有执行权限。`tools/bench.sh` 自动测量当前版本：解释器微基准（§7 的 `VmpBench.java`）、`tools/bench/*.xyj` 提供的端到端工作负载、`-O1`/`-O0`/`--coverage` 执行开销、JAR 方法虚拟化的转换与运行对照、Functions Lambda 的正确性，以及 VME 加密/解密、可选签名和可选 DEX 转换。它不修改源码，只读取 `src/` 与示例，临时文件放在系统临时目录，报告写入 `build/bench/<时间戳>/report.md`。

```sh
bash tools/bench.sh                 # 每个测量重复 3 个进程并取中位数
bash tools/bench.sh --quick         # 等价于 --runs 1
bash tools/bench.sh --runs 5 --cpu 7
bash tools/bench.sh --help
```

报告中的 JVM 数据仍只代表本机、预热后的表现；DEX 部分只做格式转换和 `protect check`，不包含 Android ART 运行耗时。下方各节保留历史测量，用于对照当时的改动。

## 整数分支基准

比较上一版已缓存指令的解释器和本次增加分支索引的解释器。两次转换使用相同的输入 JAR 和方法列表。输出中的 `demo/Score.class` 逐字节相同，所有用例的结果校验值均与原始 JAR 一致。

| 方法和输入 | 旧版 ns/次 | 新版 ns/次 | 两版分配 B/次 |
| --- | ---: | ---: | ---: |
| monthDays，连续键 | 84.4 | 23.3 | 64 |
| adjust，带缺口的键 | 91.1 | 60.4 | 72 |
| reward，稀疏键混合命中和未命中 | 88.9 | 28.6 | 64 |
| reward，仅默认分支 | 115.4 | 31.8 | 64 |
| distance，普通条件分支对照 | 25.8 | 25.4 | 56 |
| total，循环对照 | 376.5 | 357.5 | 72 |

ARM64 OpenJDK 17.0.21.1，固定核心 7，堆 64 MiB。每个进程预热 10 组，取 11 组中位数，按 AB、BA、AB、BA、AB 顺序交替启动两版，再分别取 5 个进程的中位数。除 total 每组 20,000 次外，其余每组 100,000 次。每次调用的分配量来自当前线程的 `ThreadMXBean` 计数。两个对照组的耗时区间重叠。数据只反映这些 JVM 输入的预热后表现，未测首次解码开销和 Android ART 性能。

在仓库根目录把 `old` 和 `new` 设为两版启动器路径，按本机情况调整 CPU 编号。使用附带的对照文件时可直接从编译 `MethodBench.java` 开始，在示例目录中去掉 `tools/` 前缀。

```sh
javac -d classes src/test/fixtures/Score.java
jar --create --file score.jar --main-class demo.Score -C classes .
set -- 'demo.Score#monthDays(II)I' 'demo.Score#adjust(II)I' 'demo.Score#reward(II)I' 'demo.Score#distance(II)I' 'demo.Score#total(II)I'
"$old" protect score.jar before.jar "$@"
"$new" protect score.jar optimized.jar "$@"
javac -cp score.jar -d bench tools/MethodBench.java
for version in score before optimized optimized before before optimized optimized before before optimized; do
    echo "$version"
    taskset -c 7 java -Xms64m -Xmx64m -cp "bench:$version.jar" MethodBench switch
done
```

## 保护方法基准

在同一份 `src/test/fixtures/Score.java` 编译得到的 JAR 上，用两版 `protect` 分别处理 `distance(II)I`、`nested(II)I` 和 `total(II)I`。两份输出中的 `demo/Score.class` 逐字节相同。旧版每次调用都检查 CRC 并通过 `IntBuffer` 读取指令，新版复用已校验的解码结果，并在一次分发中完成二元运算。

| 方法 | 旧版 ns/次 | 新版 ns/次 | 旧版分配 B/次 | 新版分配 B/次 |
| --- | ---: | ---: | ---: | ---: |
| distance | 38.6 | 23.9 | 240 | 56 |
| nested | 297.8 | 177.0 | 1120 | 136 |
| total | 412.5 | 320.2 | 432 | 72 |

本次在 ARM64 OpenJDK 17.0.21.1 上固定核心 7，使用 64 MiB 堆。每个进程预热 10 组后测量 11 组，按方法分别取中位数。按 AB、BA、AB、BA、AB 交替启动两版，各取 5 个进程的中位数。`distance` 每组 100,000 次，`nested` 每组 30,000 次，`total` 每组 20,000 次。用 `ThreadMXBean` 记录当前线程分配量。三组校验结果均与未保护的 JAR 一致。

旧版短方法 `distance` 的进程中位数在 38.2 到 78.4 ns 间波动，新版在 23.2 到 24.1 ns 间波动。数据仅反映这三个 JVM 用例预热后反复命中缓存的表现。首次调用、频繁淘汰、并发负载和 Android ART 的性能未测量。

用 JDK 17 复测时，先从同一份 `score.jar` 生成 `before.jar` 和 `optimized.jar`。将 `old` 和 `new` 指向两版启动器，选择本机可用的 CPU 编号。

```sh
javac -d classes src/test/fixtures/Score.java
jar --create --file score.jar --main-class demo.Score -C classes .
"$old" protect score.jar before.jar 'demo.Score#distance(II)I' 'demo.Score#nested(II)I' 'demo.Score#total(II)I'
"$new" protect score.jar optimized.jar 'demo.Score#distance(II)I' 'demo.Score#nested(II)I' 'demo.Score#total(II)I'
javac -cp score.jar -d bench tools/MethodBench.java
for version in score before optimized optimized before before optimized optimized before before optimized; do
    echo "$version"
    taskset -c 7 java -Xms64m -Xmx64m -cp "bench:$version.jar" MethodBench
done
```

## 第二轮复测：合并执行循环中的常见指令

以第一轮优化后的源码为基线，用 Gradle 8.10.2 分别编译两版。按下节相同的固定核心、五轮交替方法复测。两轮测试的设备负载不同，请在同一张表内比较。

| 用例 | 本轮改动前 µs | 本轮改动后 µs | 耗时变化 |
| --- | ---: | ---: | ---: |
| sum | 3044.6 | 1198.8 | -60.6% |
| calls | 4670.1 | 4237.2 | -9.3% |
| constants | 3477.0 | 2373.3 | -31.7% |
| arrays | 4761.9 | 4282.9 | -10.1% |
| compile | 150.6 | 144.3 | -4.2% |

普通运行时，解释器识别以 `LOAD` 开始的四条连续指令。第二条可以是 `LOAD` 或 `PUSH`，随后执行加减并写入局部变量，或执行比较并按结果跳转。这样可以省去中间的压栈、出栈和重复分发。循环求和的条件、累加、递减都能命中，收益最大。编译器没有改动，compile 的差异按测量波动看待。

字节码和地址保持不变。每组合并操作仍计四步，并记录两次压栈产生的峰值。调试、剩余步数不足、栈空间不足或操作数可能越界时逐条执行。`ExecutionTest` 对照普通运行与调试器的结果、统计和错误现场。

## 第一轮复测：指令分发、校验、调用帧和堆访问

下方第 1–6 节保留优化前的分析与估算。本次只比较同机、同批次运行的结果。负值表示耗时下降。

| 用例 | 改动前 µs | 改动后 µs | 耗时变化 |
| --- | ---: | ---: | ---: |
| sum | 4345.1 | 3220.7 | -25.9% |
| calls | 7109.4 | 4787.8 | -32.7% |
| constants | 4973.7 | 3552.2 | -28.6% |
| arrays | 6989.2 | 5383.8 | -23.0% |
| compile | 162.4 | 159.8 | -1.6% |

在 ARM64、OpenJDK 17、Kotlin 2.1.20 下使用原版 `tools/VmpBench.java`。通过 `taskset -c 7` 固定到同一核心，两版各启动 5 个独立 JVM，按 AB、BA、AB、BA、AB 顺序运行。每个进程预热 10 组，取 11 组中位数，表中再取 5 个进程的中位数。四个程序的返回值、指令数和执行步数均保持一致。个别进程耗时波动较大，尤其是 calls 和 arrays，百分比仅代表本批次中位数。compile 测量 VMS 编译耗时，与解释执行分开统计。

### 本轮改动

- P0 用整数操作码直接分发，二元运算在对应分支内读写栈。常量折叠与运行时运算由 `OptimizerTest` 对照验证。
- P1 对编译、汇编、构建器和二进制加载产生的程序做静态校验。直接用原始指令列表构造的程序仍在执行时校验。所有路径保留步数、栈、调用深度、局部变量和堆边界检查。
- P2 按实际到达的调用深度复用帧，保留到会话结束。栈回溯只读取活动帧。
- P3 缓存最近访问的数组，释放时清除对应缓存。其余句柄仍通过映射表查询，避免频繁分配和释放时按历史句柄总数扩容。

本轮保留按需扩容的数据栈，避免大容量参数触发大块预分配。没有引入 JIT 或 AOT。表中数据反映整组改动的效果，无法由此拆分各项贡献。

## 1. 结论摘要

这是一个**「朴素 switch 分发 + IntArray 栈」的栈式解释器**。实测单条虚拟机指令约 **7–8 ns**，执行吞吐约 **1.2–1.4 亿步/秒**，编译一次约 **83 µs**。

- 定位：在"未做 JIT/AOT、纯解释"的同类实现里属于**中上水平**；比 CPython 这类通用解释器快约一个数量级。
- 主瓶颈：每条指令的**操作码反查 + 双层 when 分发 + 全量运行时安全检查**，以及**函数调用帧的装箱管理**。
- 结论：作为教学/脚本型整数 VM，当前效率够用；若要对标 LuaJIT / WASM 那类通用嵌入 VM，缺的是「直接 int 码分发、trusted 快速路径、以及 JIT/预编译」这三层。

## 2. 测试方法与环境

| 项 | 值 |
| --- | --- |
| 基准工具 | `tools/VmpBench.java`（仓库自带，未改动） |
| 环境 | JDK 17（OpenJDK ARM64），运行于手机 Ubuntu 环境 |
| 规模 | 每个用例 N = 30_000 |
| 采样 | 预热 10 次后，取 11 组耗时的**中位数**（`medianMicros`） |
| 口径 | `us` = 单次运行耗时微秒；`steps` = 成功执行的指令数；`instructions` = 程序正文指令条数（正文长度/2） |

## 3. 实测数据

| 用例 | 指令数 | 执行步数 | 耗时(µs) | ns/步 | 吞吐(步/秒) |
| --- | ---: | ---: | ---: | ---: | ---: |
| sum | 17 | 390008 | 2725.9 | 6.99 | ~143M |
| calls | 25 | 570010 | 4608.2 | 8.08 | ~124M |
| constants | 21 | 450010 | 3243.0 | 7.21 | ~139M |
| arrays | 30 | 570015 | 4229.7 | 7.42 | ~135M |

编译耗时：`compile us=83.1`（约 0.083 ms/次）。

### 读数要点

- `sum` 每次循环约 13 步（390008 / 30000），符合 `while(n>0){s+=n;n--}` 的典型步数，指令编排合理。
- `calls`（8.08 ns/步）与 `arrays`（7.42 ns/步）明显慢于 `sum`（6.99 ns/步），说明**调用帧管理与堆访问**是相对更贵的部分，印证了第 6 节的判断。
- `constants` 用例只编译出 21 条指令，说明编译器常量折叠（`foldBinary`）确实生效，不是纯原样翻译。

## 4. 效率定位（横向参考）

以下为经验量级，用于定位，**非本机同环境实测**：

| 实现 | 量级 | 说明 |
| --- | --- | --- |
| CPython 字节码解释器 | 数十 ns/条 | VMP 约快一个数量级 |
| 朴素 switch 解释器（Java/JVM） | 个位数 ns/条 | VMP 正处于这一档 |
| 带 JIT 的解释器（LuaJIT / WASM） | 热点循环 <1 ns/操作 | VMP 与之有数量级差距 |

同类算术（求 1..30000 和），原生编译循环约在微秒级，VMP 为 2.7 ms——**约慢 100 倍**，这是纯解释执行的固有代价，属设计取舍而非缺陷。

## 5. 架构上的优点

1. **数据结构紧凑**：栈 / locals / globals 都是 `IntArray`，直接下标访问、零装箱（`VmMachine.kt`）。
2. **调用帧复用**：`spareCall` 复用上一个已完成的调用帧；`ENTER` 对 ≤10 局部变量的情况复用 `buffer`，减少 GC 压力。
3. **编译器有优化**：默认 `optimize=true`，`VmsEmitter` 做了常量折叠、`PUSH` 传播、`JZ` 常量折叠、死代码/不可达代码消除、连续跳转折叠。
4. **统计 O(1)**：步数、栈峰值、深度峰值、堆用量均为递增维护，无事后遍历。

## 6. 问题与改进清单

按「预计收益 ÷ 改动成本」排序。收益为**估算**，需在改动后重新跑 `tools/VmpBench.java` 验证。

### P0 — 操作码双层分发（收益大、成本低）

- **位置**：`VmMachine.execute()` 中的 `VmCode.fromCode(rawCode)` + `when (vmCode)`，以及二元运算内部再走一层 `evaluateBinary(...)` 的 `when`。
- **现状**：每条指令先 `fromCode` 查表返回枚举对象，再 `when (vmCode)` 分发；二元运算还要再进一次 `evaluateBinary` 的 `when`，等于热点路径上叠了两层 switch。
- **改进**：把 `when` 直接建在 `rawCode`（int）上，跳过枚举对象；把二元运算的取值与写回**内联**进各分支，避免二次函数调用与二次 switch。
- **预期**：可压低 `sum` 的 ns/步，是最直接的热点优化。

### P1 — 全量运行时安全检查（收益大、需设计取舍）

- **位置**：`VmMachine.execute()` 每步的 `check(steps < maxSteps)`、`check(pc in 0 until code.size)`、LOAD/STORE 的 `require(operand in locals.indices)`，以及 `VmCode.checkOperand`（分支/ENTER/GLOAD/GSTORE）。
- **现状**：纯 `run()` 路径也全量承担调试语义下的安全检查，而这些检查大多在装载 `.vmp` 时已可静态验证（跳转目标、操作码合法性已在 `VmProgram.fromByteArray` 校验过）。
- **改进**：增加「trusted 快速模式」——加载时完成一次静态校验并标记程序可信，运行路径跳过可静态验证的检查，仅保留栈溢出/步数上限这类动态必要检查。
- **预期**：估算可再提升 20–40%，但需要仔细区分哪些检查是动态必需的，避免引入漏洞。

### P2 — 调用帧装箱管理（收益中、成本中）

- **位置**：`VmSession` 用 `ArrayDeque<Call>` 保存调用帧，`Call` 含 `lateinit callerLocals`、可空 `buffer`；`call()`/`returnToCaller()` 做 add/remove，`enter()` 做 `fill()` + `copyInto()`。
- **现状**：`calls` 用例每步 8.08 ns 明显高于 `sum` 的 6.99 ns，说明调用路径是相对热点。`spareCall` 已缓解一部分分配，但 `ArrayDeque` 的增删与 `Call` 对象字段访问仍有开销。
- **改进**：改为**定长 `Call[]` 帧池**（复用与容量预分配），把 `callerLocals` 存成索引而非整数组引用；对 ≤10 局部变量帧走专用紧凑路径。
- **预期**：降低 `calls` 类用例的每步开销，使函数调用接近纯算术循环。

### P3 — 堆访问的两层索引（收益中、成本低）

- **位置**：`VmHeap` 用 `mutableMapOf<Int, IntArray>` 存数组，`get/set` 先 `array(handle)` 查 map，再 `checkedArray` 越界检查后下标访问。
- **现状**：`arrays` 用例 7.42 ns/步，`AGET/ASET` 每条要走 map 查找 + 边界检查 + 数组访问三段。
- **改进**：句柄已是从 1 递增、不重复使用的整数，可用**可增长的直接数组表**（`IntArray[]`，句柄直接当索引）替代 HashMap，省去哈希查找；越界检查合并为一次。
- **预期**：降低数组类用例开销，同时减少装箱。

### P4 — 栈容量动态增长策略（收益低、成本低）

- **位置**：`VmSession` 初始栈为 `IntArray(minOf(64, stackCapacity))`，`push()` 在满时 `copyOf` 扩容。
- **现状**：基准中 stackCapacity=64，初始即满容量，无扩容；但小容量场景每次扩容都有一次复制。
- **改进**：按 `stackCapacity` 直接一次性分配目标容量（或按程序静态分析出的栈峰值预分配），避免运行时多次 `copyOf`。
- **预期**：消除扩容抖动，属顺手优化。

### P5 — 无 JIT / AOT 编译（收益巨大、成本巨大）

- **位置**：全项目，当前只有解释执行。
- **现状**：热点循环永远按"取指—查表—分发—执行"解释执行，与原生循环差约两个数量级。
- **改进**：作为长期方向，可考虑（按投入递增）：
  1. **预解码字节码**：装载时把 `Int[]` 转为紧凑的结构体/分派表，消除每步的取指与校验；
  2. **模板化/线程化解释**：JVM 上可尝试 tableswitch 直接跳转；
  3. **字节码 → Java/Kotlin 预编译**：把 `.vmp` 翻译成 JVM 字节码或源码再执行；
  4. **完整 JIT**：热点路径编译到本地码。
- **预期**：取决于投入深度，从数倍到两个数量级的提升，但实现复杂度与维护成本显著上升，需按实际用途评估是否值得。

## 7. 复现方式

使用 JDK 17，先生成包含 Kotlin 运行时的安装目录。比较两个版本时，分别构建并保存各自的 lib 目录，使用同一份基准代码。

```sh
sh gradlew installDist --max-workers=1
lib='build/install/vmp/lib/*'
out=$(mktemp -d)
javac -cp "$lib" -d "$out" tools/VmpBench.java
java -cp "$out:$lib" VmpBench
```

Linux 上可在 java 命令前加 `taskset -c 7`，将 7 替换为本机可用的核心编号。温度、频率和后台任务均会影响短时测量，建议交替测试两版并比较多次运行的中位数。
