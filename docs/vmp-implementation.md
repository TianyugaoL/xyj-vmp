# VMP 实现说明

本文说明 VMP 的整体实现，包括字节码格式、运行时、编译器流水线、调试器、报告、测试运行器、命令行和资源限制。语法细节见 [XYJ 语言](vms-language.md)，词法与语法分析细节见 [XYJ 前端](vms-frontend.md)。

## 1. 总体架构

VMP 把 XYJ 源代码、VMSASM 汇编文本和 VMP 二进制程序统一成同一种字节码程序 `VmProgram`，再由 `VmMachine` 创建 `VmSession` 执行。

```text
Main.kt
  └─ VmCli
       ├─ compile / check / verify / inspect / disassemble / stdlib
       ├─ assemble
       ├─ test ──> VmTestRunner
       ├─ run  ──> VmSession.finish() / finishWithCoverage()
       └─ debug ──> VmDebugger
                         ├─ VmDebugView
                         └─ VmDebugExpressions
```

主要功能包：

- `cn.xingyeji.vmp.cli`：命令行参数、子命令分发、测试运行器和会话执行。
- `cn.xingyeji.vmp.debug`：交互式调试器、变量/源码/内存查看、断点表达式。
- `cn.xingyeji.vmp.report`：失败信息、统计格式化、堆检查和代码覆盖率。
- `cn.xingyeji.vmp.vm.model`：指令、程序、构建器、汇编模型、运行快照和算术语义。
- `cn.xingyeji.vmp.vm.runtime`：解释器、会话、数组堆和宿主环境。
- `cn.xingyeji.vmp.vm.assembly`：VMSASM 汇编和反汇编。
- `cn.xingyeji.vmp.vm.source`：词法分析、模块加载、内置库访问和只读表达式。
- `cn.xingyeji.vmp.vm.compiler`：XYJ 语法分析、指令生成、常量解析、优化和测试套件绑定。

## 2. 字节码模型

### 2.1 指令格式

运行时保留变长指令正文，取指时解码当前指令。常用指令只需 1 字节，带变长操作数的普通指令占 2～6 字节。编译器、汇编器和构建器先按逻辑地址解析标签，再编码正文。直接加载 v2、v3 时复制正文并建立索引，无需创建完整的 `IntArray`。

索引按每 32 条指令分组。每组用一个 `Int` 保存正文起始偏移，组内每条指令用一个无符号字节保存相对偏移，最大为 `31 × 6 = 186`。第 `i` 条指令的字节位置为 `blocks[i / 32] + offsets[i]`。对于 `n` 条指令，索引有效载荷为 `n + 4 × ceil(n / 32)` 字节。执行跳转、单步和反汇编都可直接定位指令。

`words` 和 `open()` 按需返回兼容的逻辑字列表，每条指令展开为两个 `Int`。

```text
[opcode] [operand]
```

程序中的 `pc` 使用上述逻辑字下标，第 `i` 条指令的地址为 `2 × i`。跳转目标必须是合法的偶数地址。变长正文中的无操作数指令在展开时补零。

`VmCode` 枚举定义 112 条指令（`0x00`–`0x6F`），`Op` 提供解释器使用的整数常量。指令按功能分组如下：

| 操作码 | 指令 | 作用 |
| --- | --- | --- |
| `0x00` | `RET` | 返回调用处；最外层执行时弹出栈顶作为程序结果 |
| `0x01`–`0x08` | `ADD`、`MUL`、`PUSH`、`LOAD`、`STORE`、`SUB`、`DIV`、`MOD` | 算术、常量、局部变量读写 |
| `0x09`–`0x0B` | `JMP`、`JZ`、`CALL` | 无条件跳转、为零跳转、调用 |
| `0x0C`–`0x12` | `AND`、`OR`、`XOR`、`NOT`、`SHL`、`SHR`、`USHR` | 按位运算和移位 |
| `0x13`–`0x18` | `EQ`、`NE`、`LT`、`LE`、`GT`、`GE` | 比较，结果为 0 或 1 |
| `0x19` | `ENTER n` | 作为被调函数首条指令，接收 n 个参数并创建独立栈帧 |
| `0x1A`–`0x1E` | `ALLOC`、`FREE`、`LEN`、`AGET`、`ASET` | 数组分配、释放、长度和元素访问 |
| `0x1F`–`0x21` | `READLN`、`WRITELN`、`PRINT` | 文本输入、文本输出、整数输出 |
| `0x22` | `DUP` | 复制栈顶 |
| `0x23`–`0x24` | `GLOAD`、`GSTORE` | 全局槽位读写，范围 0–255 |
| `0x25`–`0x26` | `DUP2`、`DROP` | 复制两个栈顶值、丢弃栈顶 |
| `0x27` | `ASSERT` | 断言栈顶非零并弹出 |
| `0x28`–`0x29` | `ARGC`、`ARG` | 文本参数个数、按下标取得文本参数数组 |
| `0x2A`–`0x2C` | `ASSERT_EQ`、`ASSERT_NE`、`ASSERT_ARRAY_EQ` | 整数/数组断言 |
| `0x2D`–`0x32` | `POP2`、`SWAP`、`DUP_X1`、`DUP_X2`、`DUP2_X1`、`DUP2_X2` | 丢弃、交换、复制并插入单槽值 |
| `0x33`–`0x36` | `NEG`、`I2B`、`I2C`、`I2S` | 整数取负、窄化到 byte、char、short |
| `0x37`–`0x39` | `I2F`、`F2I`、`FNEG` | 整数与单精度浮点互转、浮点取负 |
| `0x3A`–`0x3E` | `FADD`、`FSUB`、`FMUL`、`FDIV`、`FREM` | 单精度浮点四则运算和取余 |
| `0x3F`–`0x40` | `FCMPL`、`FCMPG` | 单精度比较，遇到 NaN 分别返回 −1 和 1 |
| `0x41`–`0x43` | `FRAME n`、`MANAGE`、`CLEAR n` | 扩展局部帧、启动引用追踪、结束从 n 开始的局部引用 |
| `0x44`–`0x45` | `CONCAT`、`TEXT_EQ` | 拼接码点数组、按内容比较 |
| `0x46`–`0x53` | Long 和数值输出 | 装箱、算术、比较、转换及打印 |
| `0x54` | INVOKE | 检查入口为 ENTER n+1，把闭包环境作为第一个隐式参数 |
| `0x55`–`0x5B` | Long 位操作 | 与、或、异或、移位和取反 |
| `0x5C`–`0x5F` | I2TEXT、B2TEXT、L2TEXT、F2TEXT | 读取一个槽，按 Int、Bool、装箱 Long 或 Float 位模式生成码点数组，替换为新句柄 |
| `0x60` | `GETFIELD n` | 栈顶句柄替换为第 n 个字段的值，栈高不变 |
| `0x61` | `SETFIELD n` | 从栈底到栈顶依次消费句柄和值，栈高减 2 |
| `0x62` | `JNZ target` | 弹出栈顶整数，非零时跳转，零时顺序执行 |
| `0x63`、`0x64` | `JEQ`、`JNE` | 左值等于、不等于右值时跳转 |
| `0x65`、`0x66` | `JLT`、`JLE` | 左值小于、小于等于右值时跳转 |
| `0x67`、`0x68` | `JGT`、`JGE` | 左值大于、大于等于右值时跳转 |
| `0x69`、`0x6A` | `INC n`、`DEC n` | 将局部槽 n 加一或减一，操作数栈不变 |
| `0x6B`–`0x6D` | `ADDI k`、`SUBI k`、`MULI k` | 将栈顶 x 替换为 x + k、x − k 或 x × k，栈高不变 |
| `0x6E` | `NULL_REF` | 压入空引用，运行时值为 0，不分配堆槽 |
| `0x6F` | `SLICE n` | n 为 3 时取句柄、起点和终点，n 为 2 时省略终点，复制到末尾。压入左闭右开区间的浅拷贝句柄 |

`VmBuilder.pushNull()` 和汇编 `NULL_REF` 使用独立指令。引用检查将其视为可能缺失的句柄，仍拒绝将 `PUSH 0` 作为数组使用。引用检查不能代替源码的非空检查。旧文件仍可加载，含 `NULL_REF` 的新文件需要支持该指令的运行时。


文本转换指令没有立即数。布尔值以零为 `false`，其余为 `true`。浮点值沿用 `FPRINT` 的格式。分配成功后才替换栈顶，并在托管模式下标记引用。包含这些指令的文件需要支持它们的新版运行器。

字段编号从 0 开始，必须为非负整数。两个操作码都使用 v3 现有的无符号变长操作数编码。字段复用数组存储，运行时检查句柄和索引，不检查结构体名称。写入会保存值的引用标记，读取会恢复该标记。若句柄失效或编号越界，失败指令保留原操作数和字段内容。静态引用检查验证接收者，字段值按未知处理。

例如，以下汇编创建一个字段、写入 42 并读回。用 `vmp assemble field.vmasm field.vmp` 生成二进制，再用 `vmp run --verify-refs field.vmp` 执行。Kotlin 构建器提供 `getField(index)` 和 `setField(index)`。

```text
PUSH 1
ALLOC
DUP
PUSH 42
SETFIELD 0
GETFIELD 0
RET
```

`JNZ` 接受标签或偶数逻辑字地址，使用普通分支操作数编码。负数也会触发跳转。无论走哪条路径，栈高都减少 1。Kotlin 构建器使用 `jumpIfNonzero(name)`。例如下面的程序在第一个参数为 0 时返回 7，其他情况下返回 3。

```text
LOAD 0
JNZ nonzero
PUSH 7
RET
nonzero: PUSH 3
RET
```

比较跳转的操作数为目标地址或标签。栈顶是右值，次栈顶是左值。两者按有符号 32 位整数直接比较，不做减法，因此极值比较也不会因差值溢出而颠倒。两个分支都弹出两个值，不留下布尔结果。若当前帧不足两个值，失败时栈保持原样。Kotlin 构建器提供 `jumpIfEqual`、`jumpIfNotEqual`、`jumpIfLess`、`jumpIfLessOrEqual`、`jumpIfGreater` 和 `jumpIfGreaterOrEqual`。

下面的程序返回两个整数参数中的较大值。用 `vmp assemble max.vmasm max.vmp` 汇编，再运行 `vmp run --verify-refs max.vmp -7 4`，应返回 4。

```text
LOAD 0
LOAD 1
JGE left
LOAD 1
RET
left: LOAD 0
RET
```

`INC` 和 `DEC` 先读取当前帧的指定槽，再按 32 位整数回绕规则写回并清除该槽的引用标记。每条指令计一步。索引越界时不改变局部槽和栈。开启 `--assigned` 后，更新前必须已赋值。对应的 Kotlin 构建器方法为 `increment(index)` 和 `decrement(index)`。

以下汇编将第一个整数参数增加 1。若传入 2147483647，结果为 -2147483648。

```text
INC 0
LOAD 0
RET
```

立即数算术指令直接携带有符号 32 位整数 k。执行时至少需要一个栈值，结果按 32 位回绕并清除引用标记。Kotlin 构建器提供 `addImmediate`、`subtractImmediate` 和 `multiplyImmediate`。以下汇编计算 `(n + 5) * 10 - 3`，传入 7 时返回 117，全程只需一个栈槽。

```text
LOAD 0
ADDI 5
MULI 10
SUBI 3
RET
```

部署到不支持字段指令、条件跳转扩展、局部槽自增自减或立即数算术的旧版运行器时使用 `compile -O0`。主运行时仍可读取原有程序。JAR、DEX 使用的嵌入式解释器指令集保持不变。

栈重排只处理当前帧的 32 位槽。解释器在移动数据前检查输入数量和目标容量。浮点数按原始 32 位位模式保存，`LOAD`、`STORE` 和调试快照沿用整数槽。浮点比较认为正负零相等。各条指令的栈输入输出由 `VmStackVerifier` 检查，见[操作数栈验证](#23-操作数栈验证)。

`VmCode.checkOperand` 做静态操作数检查：

- 分支指令（`JMP`、`JZ`、`JNZ`、六条比较跳转、`CALL`）的目标必须在程序范围内且为偶数；
- `ENTER` 的参数个数不能为负；
- `GLOAD`/`GSTORE` 的索引必须在 `0..255`；
- `LOAD`、`STORE`、`INC`、`DEC` 的局部槽索引必须非负，运行时按当前帧宽度检查上界。

### 2.2 二进制格式 `VmProgram`

VMP v3 沿用 v1 和 v2 的 16 字节大端文件头。

```text
偏移   长度   字段
0      4      magic = 0x564D5000 ("VMP\0")
4      4      version = 3
8      4      解码后的 Int 个数（指令数 × 2）
12     4      正文字节的 CRC32
16     ...    变长指令序列
```

v3 为常见的指令和操作数组合分配了单字节编码。每个区间的首字节对应最小值，字节每增加 1，操作数或偏移也增加 1。跳转偏移以当前指令为原点，单位为指令，解码后的目标为 `pc + 2 × 偏移`。

| 字节范围 | 指令 | 操作数或偏移 |
| --- | --- | --- |
| 70–8F | JMP | −16～15 |
| 90–AF | JZ | 1～32 |
| B0–BF | LOAD | 0～15 |
| C0–CF | STORE | 0～15 |
| D0–DF | PUSH | −1～14 |
| E0–EF | CLEAR | 0～15 |
| F0–F7 | ENTER | 0～7 |
| F8–FF | FRAME | 0～7 |

其余指令沿用 v2 编码。每条指令以 1 字节操作码开头。`VmCode.hasOperand` 为假时指令到此结束，解码器补零。否则紧接 1～5 字节的无符号 LEB128，按低位到高位每次写 7 位，最高位为 1 表示后续还有字节。只接受最短编码，第 5 字节最多使用低 4 位。

`PUSH`、`ADDI`、`SUBI`、`MULI` 的变长操作数先做 32 位 ZigZag 映射，`-64..63` 均可用 1 字节保存。其他操作数直接编码原始 32 位值。跳转和调用仍使用解码后的 Int 下标。例如 `PUSH -1`、`PUSH 64`、`ADD`、`RET` 的 v2 正文为 `03 01 03 80 01 01 00`，v3 缩短为 `D0 03 80 01 01 00`。

读取 v1 时，正文按大端 Int 对解码。新文件统一写入 v3，无操作数指令的非零占位字在重写时丢弃。JAR/DEX 的独立整数解释器也读取 v3。

`VmProgram` 有两种来源：

- 通过 `VmBuilder`、`VmAssembler` 或 `VmCompiler` 构造时，会立即经过 `checked` 校验，并标记 `validated = true`；
- 通过 `constructor(words: ArrayList<Int>)` 直接构造时，可能包含畸形指令，标记 `validated = false`，执行时再校验操作数，以保留兼容的运行时诊断。

`toByteArray()` 会先确保程序经过校验，再写入头部和 CRC32；`fromByteArray()` 检查长度、签名、版本、word 数量、校验和、操作码和跳转目标。

`VmBuilder` 提供流式构建 API，支持 `label`、`jump`、`jumpIfZero`、`call`，构建时解析标签。若最后一条指令不是 `RET` 或末尾存在标签，会自动补一条 `RET`。构建成功后 `built = true`，再次使用会报错。

### 2.3 操作数栈验证

调用 `VmProgram.verifyStack()` 或运行 `vmp verify` 可显式检查操作数栈。验证器从逻辑地址 0、空栈开始，用队列将每条指令的输入高度传播到后继。仅验证栈高度时，每个可达地址只入队一次。遇到条件跳转时检查两个方向，遇到 `JMP` 时只检查目标。合流处的高度必须相同，循环回边也遵循这一规则。验证器不读取用户数据，不推断条件的值。

直接调用以目标的 `ENTER n` 为约定。调用方必须已有至少 n 个值，返回后用一个结果替换这些参数。被调函数从空操作数栈开始，参数由运行时移入局部槽。递归入口只分析一次。`RET` 至少需要一个返回值，普通跳转和顺序执行不能进入 `ENTER`。每条操作码的栈规则在 `VmStackVerifier` 中穷举，新增操作码时须同步定义。

成功返回 `VmStackInfo`。其中 `reachableInstructions` 为控制流可达的指令数，`maxFrameStack` 为各帧相对栈底的最大高度，单位为槽。它不包含暂停的调用方保留的值。即便每帧只需两个槽，递归也可能耗尽全局数据栈。

发现错误时 `VmVerificationException.pc` 提供逻辑地址。共享栈 `CALL` 和缺少候选入口信息的 `INVOKE` 会令 `unsupported` 为真。默认只检查栈高度与入口约定，不保证类型、堆句柄、索引、算术、资源或终止性。原始字数组在传播前先做结构校验。已有的加载、执行和调试入口不自动启用这项额外检查。`run --verify` 在打开程序输入输出前显式验证，只有通过验证的同一份程序才会交给执行器。

#### 局部槽边界检查

使用 `VmProgram.verifyLocals(argumentCount)` 或 `vmp verify --locals` 可同时检查栈和局部槽。省略参数个数时按 0 计算。`vmp run --verify-locals` 按实际整数参数个数检查，分隔符 `--` 后的文本不占用局部槽。

- 根帧初始宽度为 `max(10, argumentCount)`。直接调用和间接调用都以目标的 `ENTER n` 建立独立帧，初始宽度为 `max(10, n)`。返回后恢复调用方宽度。
- `FRAME n` 只扩展当前帧，`CLEAR` 只清除引用标记。分支汇合时取所有到达路径中最小的宽度。后到的路径若缩小可保证的范围，验证器会重新检查后继指令，统计可达指令数时仍只计一次。
- 例如 `LOAD 10` 访问第 11 个槽。入口没有整数参数时，必须在所有到达路径上先分配足够的槽，例如执行 `FRAME 11`。验证器不会推断分支条件，也不判断某个槽是否显式赋值或持有有效引用。

#### 检查局部槽是否已赋值

`VmProgram.verifyLocals(argumentCount, requireAssignment = true)`、`verify --assigned` 和 `run --verify-assigned` 同时检查栈、槽位边界及显式赋值。独立验证默认按零个整数实参分析。指定 `--args N` 或 `--args=N` 会启用局部槽检查，并将前 N 个槽作为已赋值的整数参数。N 是非负整数，表示调用方提供的数量，不校验函数声明的参数个数。运行前验证使用实际的整数参数数量。

| 汇编指令序列 | 默认行为 | 启用赋值检查 |
| --- | --- | --- |
| `LOAD 0` → `RET`，无入口参数 | 返回 0 | 报告第 0 槽可能在赋值前读取 |
| `LOAD 0` → `RET`，入口参数为 42 | 返回 42 | 通过 |
| `PUSH 0` → `STORE 0` → `LOAD 0` → `RET` | 返回 0 | 通过 |

验证器在入口将参数槽标为已赋值，闭包调用还包含环境槽。每次 `STORE` 更新当前帧的赋值状态，`FRAME` 扩容和 `CLEAR` 清除引用标记都不改变显式赋值状态。汇合时，只要有一条路径未赋值，该槽就仍需检查。循环回边与递归调用不会替首次进入的路径补上赋值。

这项检查针对字节码槽位。它不区分复用同一槽的不同源码变量，也不证明引用仍然有效。没有启用该选项时不分配赋值状态表。

#### 检查引用操作数

`vmp verify --refs`、`vmp run --verify-refs` 与 `VmProgram.verifyReferences()` 都会检查栈高度、局部槽边界和引用操作数。赋值检查可单独叠加，在 Kotlin 中使用 `verifyReferences(argumentCount = 0, requireAssignment = true)`。

例如，把下面三行汇编保存为 `bad.vmasm`，执行 `vmp verify --refs bad.vmasm`。

```text
PUSH 7
LEN
RET
```

验证器会在第 2 行报告 `pc=2 LEN expects a reference at stack depth 0, found scalar`。栈顶深度为 0。在 `LEN` 前插入 `ALLOC` 后，操作数变为数组句柄，检查通过。

- 分析从整数入口参数和补零槽开始，跟踪算术结果、局部读写、复制与交换操作。数组访问、字符串拼接、闭包调用和装箱 Long 运算会检查各自需要引用的位置。`TEXT_EQ` 允许 0 表示输入结束。只有两个操作数都确定非零时，验证器才会拒绝其中确定为标量的值。
- 仅当所有到达路径都给出标量时才报错。直接调用和间接调用均传递参数与返回值信息。间接调用把闭包放在槽 0，显式参数从槽 1 起按顺序排列。捕获字段、全局读取和数组元素读取仍按未知处理。检查器跟踪栈顶 256 个值和前 256 个局部槽，更深的位置按未知处理。
- 该检查不能证明句柄存活、引用种类正确或数组索引合法。运行时仍执行相应检查。显式构造整数句柄的旧汇编可继续使用普通 `verify`。

#### 直接调用的参数和返回值

下面的程序把整数 7 传给一个原样返回参数的函数，然后把结果当成数组使用。运行 `vmp verify --refs` 检查这个汇编文件时，验证器会在第 3 行的 `LEN` 报错。若在 `CALL` 之前插入 `ALLOC`，函数接收并返回数组句柄，检查通过。

```text
PUSH 7
CALL identity
LEN
RET
identity: ENTER 1
LOAD 0
RET
```

- `CALL` 按照 `ENTER` 的实参顺序，把栈上最深的实参映射到局部槽 0。多个调用点共享同一入口时，只有全部调用点都传入标量的槽才被视作确定的标量。
- `VmReturnFlow` 从 `RET` 逆向查找可能到达它的函数入口。分别跟踪返回值是否确定为标量、是否确定非零。若后来发现某个返回值可能是引用或可能为零，就重新分析受影响的调用点。已排队的指令直接使用最新的合并结果，无需重复排队。递归调用及共用返回代码的多个入口遵循相同规则。
- 如果函数既返回整数又可能返回数组，检查器不会据此拒绝调用方。没有可达返回指令的入口也不提供标量保证。此检查无需额外的二进制元数据。

### 2.4 内存函数表

`VmCompiler.compile` 返回的 `VmProgram.functions` 按逻辑入口地址排列。每个 `VmFunction` 记录名称、入口、类别、显式参数类型、返回类型及编译期局部槽峰值。类型使用 XYJ 的类型字符串，未知时为 `null`。闭包的 `argumentSlots` 额外计入一个环境槽，`maxLocals` 包含参数槽，不含解释器预留的空闲槽。

编译器分别记录主入口、普通函数的不同实参数量入口、匿名函数、函数引用包装和 `@tabulate` 辅助函数。发射器按可达性过滤入口，再用指令压缩时的地址表重定位。运行时默认参数的初始化代码可以共享函数正文，函数名断点保留在正文起点。

验证器在首次遇到可达的 `INVOKE` 时校验函数表的地址、参数槽数以及是否覆盖全部 `ENTER`。对 `INVOKE n`，按运行时的入口条件把所有带 `ENTER n+1` 的函数作为候选，按槽数合并所有调用点的参数信息。启用引用检查时，参数信息减弱会重新分析候选入口，返回值只保留所有候选共同保证的性质。无返回路径的候选按未知处理。分析包含同槽数的普通函数，统计的可达指令数可能大于某次实际调用所需的数量。验证不会推断具体闭包对象，实际执行仍会检查句柄和目标。

函数表不写入 v1、v2、v3 文件。从二进制或手写汇编加载的程序返回空表，此时验证器扫描全部 `ENTER`，按参数槽数保守分析间接调用，不推测具体函数类型。

## 3. 运行时

### 3.1 `VmMachine` 与 `VmSession`

命令行通过 `VmMachine.withLimits` 配置执行预算。普通模式没有步数限制，栈和帧按需增长至 JVM 内存或索引上限。`--sandbox` 默认限制为 10000000 步、65536 个数据栈槽和 8192 层调用。各项显式参数独立生效。Kotlin 的 `VmMachine()` 构造器保留原有默认值，步数和数据栈容量均为 20，调用深度默认跟随栈容量。

`VmStats.steps` 和 `VmSnapshot.steps` 使用 64 位计数，达到 `Long.MAX_VALUE` 后保持该值。无步数限制的会话仍可继续执行。覆盖率、调试和快速执行共享同一个会话计数器。

`VmMachine.run` 实际调用 `debug(...).finish()`；`debug` 创建 `VmSession`。一个会话包含：

- `locals`、`globals`（256 个槽位）、动态数据栈 `stack`、调用帧数组；
- `base`（当前帧栈底）、`sp`（栈顶）、`pc`、`steps` 和峰值统计；
- `VmHeap` 数组堆、`VmEnvironment` 宿主环境；
- 输出结果 `result`、暂停标记、可选断点过滤器和测试入口。

`VmSession` 的调试接口包括 `step()`、`stepOver()`、`stepOut()`、`stepLine()`、`resume()`、`snapshot()`、`backtrace()`、`stats()`、`inspectArray()`、`arrayLength()` 以及局部变量、全局变量和栈的检查方法。

### 3.2 执行循环和指令语义

`VmSession.execute()` 以整数操作码直接分派：

- 当前指令为 `RET` 且调用深度为 0 时，弹出栈顶作为 `result`，`pc` 保留在 `RET`；
- 非最外层 `RET` 恢复调用者的帧和 `pc`；
- `CALL` 保存返回地址，不改变局部变量，除非被调函数首条指令是 `ENTER`；
- `ENTER n` 取出栈顶的 n 个值作为新帧的参数，把 `base` 移到参数下方，并切换到新的局部变量数组；
- 二元运算直接把结果写回栈顶位置；
- `READLN` 遇到输入结尾压入 0，遇到空行压入一个长度为 0 的有效数组句柄；
- `WRITELN` 不释放数组，`FREE` 才释放；重复释放或访问已释放句柄会报错。

`pausedAtBreakpoint` 保证刚命中断点后继续执行时不会在同一条指令上立即再次暂停；步数和资源限制在暂停期间不重置。

普通执行路径 `finish()` 初始按需解码。对于最多 8,192 条指令的变长程序，执行步数达到 `max(256, 指令数 × 8)` 且仍未结束时，把操作码和操作数存入当前会话的 `IntArray`。数组有效载荷最多 64 KiB，后续取指和指令合并都复用它。较大程序继续按需解码。直接调试和覆盖率执行不会建立这份缓存。程序对象和文件编码保持不变。

在托管模式下，每个调用深度复用自己的引用标记位图。`ENTER` 清空上一轮标记，只复制当前实参区间中的引用位。`RET` 恢复调用者的位图。

普通执行与调试共用指令处理逻辑。常用的取值、存储、加减、数组访问和跳转在 `execute()` 中处理，其余指令交给 `executeOther()`。两条路径统一更新程序计数器、步数和断点状态。

`finish()` 使用 `batch = true`，在 `LOAD` 后尝试合并常见的四指令序列：

```text
LOAD left
PUSH right 或 LOAD right
ADD/SUB/MUL/AND/OR/XOR/SHL/SHR/USHR  或  LT/LE/GT/GE/EQ/NE
STORE dst 或 JZ target
```

安全访问在接收者上发出 `DUP → JZ`，多个失败分支共用同一个备用表达式。合并引用值时，`DUP → JNZ` 在有效句柄上跳过备用表达式。成功取得的标量直接跳到末尾，保留 0 和 false。

普通执行在已验证程序上合并 `DUP → JZ/JNZ`，保留栈顶值和引用标记，计入两步及复制时的临时栈峰值。剩余步数或栈空间不足时逐条执行。调试与覆盖率模式保留每个指令地址。

普通执行还会合并 `LOAD → ADDI/SUBI/MULI → STORE`，按三步和一个临时栈槽更新统计。若目标槽越界或资源不足则逐条执行。若第三条指令本身就是比较跳转，已校验程序还可直接比较前两个取值，按三步更新计数与栈峰值。

四指令序列命中时一次完成四步并更新 `steps` 和 `stackPeak`。对于已校验的定长指令或已有解码缓存的会话，若 `STORE` 后紧跟 `JMP`，且还可执行一步并且未收到取消请求，则顺带执行这条跳转并计入步数。若剩余步数不足、栈空间不足、局部变量/跳转目标可能越界或程序尚未静态校验（条件跳转的情况），则回退到逐条执行，以保证故障现场可观察。`step()`、调试单步和覆盖率统计不走这个快捷路径。

调用帧对象按实际到达的深度延迟创建并复用，`ENTER` 对实参数量不超过 256 的调用仅在目标长度相同时复用局部数组，避免较宽的旧帧改变新帧的索引范围或调试快照。

每个执行过扩容的独立调用深度缓存最近一次 `FRAME` 使用的数组，最多 256 个整数槽。会话另保留一个已被替换的数组，供连续扩到两种宽度的调用复用。例如，重复执行 `FRAME 32`、`FRAME 64` 时可以交替使用两个数组。只有长度完全匹配时才会复用，复制当前槽后清零新增区间。普通共享栈调用沿用最近的独立帧，扩容时同步更新中间调用的局部数组引用。暂停帧使用的数组不会进入备用缓存，根帧无需额外缓存。

### 3.3 栈与调用帧

- 数据栈在初始化时按 `min(64, stackCapacity)` 分配，必要时扩容，但绝不超过 `stackCapacity`；
- 每次压栈检查 `stack overflow`，每次弹出检查 `stack underflow`；
- 局部变量槽位至少 10 个，参数超过 10 个时按参数数量分配，XYJ 可用 `FRAME` 扩展至 256 槽。
- 只有 `ENTER` 会创建独立帧，普通 `CALL` 与调用者共享局部变量，适合手写汇编中的简单子程序；
- 最外层 `RET` 缺少返回值会触发栈下溢错误。

### 3.4 数组堆 `VmHeap`

数组值在运行时是正整数句柄，所有函数共享当前会话的堆：

- `allocate(length)` 分配独立句柄，从 1 开始递增且永不复用。非空数组各自分配 `IntArray`，空数组共用长度为零的底层存储；
- 每个数组占用 `length + 1` 个容量槽位（包含一个头部槽位），总占用量不得超过 `heapSize`；
- `array(handle)` 查找数组，最近访问的句柄有一个缓存；
- 文本和字符串使用码点数组表示：`fromText` 按 Unicode code point 拆分，`asText` 拒绝代理项和非法码点；
- `assertArrayEq` 比较长度和元素，失败时报告长度差异或第一个不同的下标。

托管回收时，运行时从活动栈、局部变量和全局变量的引用标记中读取句柄。找到有效句柄后立即标记对应的表槽，只有带子引用且首次发现的槽才进入待扫描的整数栈。共享引用和环不会产生重复的扫描任务。遍历完成前保持表槽稳定，清除不可达对象后再按需调整表大小。标记位图和待扫描栈由当前会话复用。

句柄表采用线性探测。在冲突链中间删除对象时保留删除标记，保证后续句柄仍能查到。删除链尾时，从尾部向前清理连续的删除标记，不移动其他表项。

托管回收根据清扫前的对象数量判断下轮可能需要的表容量。表长不超过 256 且清扫前至少四分之一的表槽存有对象时，本轮不缩表，避免临时对象反复触发扩容。如果下一轮清扫前对象已经很少，仍可缩表。超过 256 槽的表按存活量决定是否缩小。已扩到 32 槽的表在托管回收时至少保留 32 槽。没有标记到任何存活对象且表长不超过 256 时，直接清空并复用整张表，保留句柄序号和历史峰值。这些限制只影响索引表，不改变程序的堆配额。

普通模式下，默认堆上限按 JVM 最大堆的一半折算成 4 字节槽，最多 `Int.MAX_VALUE` 个槽。托管堆初始回收阈值为 65536 个槽或更低的堆上限。回收后计算存活量与本次请求量之和，再加上同等大小的增长余量。增长余量最多使用 JVM 当前剩余空间的一半，最终阈值限制在初始阈值和堆上限之间。

`--sandbox` 默认堆上限为 1048576 个槽。沙箱、显式指定 `--heap-size` 和直接使用 Kotlin API 时按固定上限触发回收。未启用 `MANAGE` 的程序仍需显式释放数组。

`readln()`、`arg(i)` 和字符串字面量都会创建数组句柄，新编译的 XYJ 由编译器和运行时协作管理，参见[帧和资源管理](vms-managed.md)。

### 3.5 运行快照和回溯

- `VmSnapshot` 包含 `pc`、`steps`、当前指令和操作数、栈、当前帧局部变量、返回地址列表及结果。`snapshot()` 不执行指令；
- `VmStackFrame` 包含入口地址、当前或挂起地址和局部变量副本；`backtrace()` 从最内层到主程序，挂起的调用者指向 CALL 指令；
- `VmStats` 包含执行步数、栈峰值、调用深度峰值、当前堆用量和堆峰值；
- `VmEnvironment` 提供文本参数列表、输入回调、输出回调和堆大小上限。`READLN` 在分配失败时不会提前消耗输入行：代码用 `pendingLine` 暂存已读取的行，重试时复用。

## 4. 编译器流水线

XYJ 源码到字节码的主要流程：

1. `sourceUnits` 读取入口文件和所有导入模块，入口单元在前，依赖单元按导入发现顺序排列；
2. `Compiler` 解析全局变量、顶层常量和函数声明；
3. 解析函数体，在 `VmsEmitter` 中记录指令、标签、栈/局部和源码位置；
4. `VmsEmitter.build` 解析标签、删除不可达代码、合并相邻地址、生成 `VmAssembly` 和最终 `VmProgram`；
5. `VmCli.load` 将结果放入 `VmAssembly`，供运行、调试、反汇编或覆盖率使用。

详见 [XYJ 前端](vms-frontend.md)。需要特别区分两个概念：

- `VmProgram` 持有字节码和地址索引。由 XYJ 编译器直接生成时还带有[内存函数表](#24-内存函数表)，写出 `.vmp` 时不保存该表。
- `VmAssembly` 在 `VmProgram` 之外记录标签、源码行和文件名，还可保存全局变量和常量映射、局部变量作用域及源码快照，供调试、错误定位和覆盖率使用。

`-O1` 通过 `VmsEmitter` 折叠常量和分支、删除不可达代码和无用写入，还会在满足条件时内联调用并改写直接尾递归。具体限制见[前端与优化器](vms-frontend.md)。`-O0` 保留更多逐语句指令，便于按源码行调试。`debug` 和带 `--coverage` 的 XYJ 执行默认使用 `-O0`，其他命令默认 `-O1`。

## 5. 汇编器与反汇编器

### 5.1 `VmAssembler`

- 每行一条指令，支持 `#` 和 `;` 行注释；
- 标签为 `name:`，也接受 `数字:` 形式的地址校验标签；
- 分支指令可使用标签或十进制地址；
- 缺少末尾 `RET` 时自动补齐；
- 记录每条指令对应的源码行，返回 `VmAssembly`；
- 校验指令名、操作数数量、数值范围、未定义/重复标签和分支目标。

### 5.2 `VmDisassembler`

从 `VmProgram` 输出 `地址: 指令 [操作数]` 文本。若程序包含未知操作码，输出 `UNKNOWN n`，便于调试。

`VmDisassembler.disassembleBytes(bytes)` 通过 `VmProgram.visitEncoded` 遍历原始文件两遍。第一遍校验文件并收集跳转和直接调用目标，第二遍按指令的起始位置和实际长度输出十六进制偏移、字节、逻辑地址和指令。两遍均按文件顺序解码，无需运行会话或整份解码数组。这样可以显示后向跳转的标签，同时保留 v1 的占位字和 v2、v3 文件实际使用的操作数编码。

命令行 `disassemble --bytes` 对源码输入使用生成的字节和已有符号表。XYJ 函数入口标为 `function`。缺少符号时按逻辑地址生成 `.L` 和 `.sub` 标签，后者标为 `call target`。仅凭裸文件中的 `CALL` 无法确定完整的函数范围或间接调用关系。

## 6. 调试器

`VmDebugger` 读取每行命令并驱动会话，`VmDebugView` 负责只读查看，`VmDebugExpressions` 负责断点条件、表达式和自动显示。

### 6.1 命令

| 类别 | 命令 |
| --- | --- |
| 执行 | `s`、`n`、`sl`、`nl`、`out`、`c` |
| 断点 | `b PC\|LABEL\|[FILE]:LINE [if EXPR]`、`bl`、`clear`、`until TARGET` |
| 调试信息 | `bt`、`functions`、`stats`、`list [RADIUS]`、`vars [FRAME]`、`p NAME [FRAME]`、`global NAME\|INDEX` |
| 内存 | `mem HANDLE\|NAME [OFFSET [COUNT]]`、`text HANDLE\|NAME [OFFSET [COUNT]]` |
| 表达式 | `eval EXPR`、`display [EXPR]`、`undisplay ID\|all` |
| 退出 | `q` |

断点支持地址、标签、`file:line`、`function [if EXPR]`。给函数设置条件断点时，断点会偏移到 `ENTER n` 之后，使参数已经进入局部变量槽。条件求值出错时输出提示并继续暂停。

`VmDebugView` 的 `vars` 按当前 `pc` 的局部变量作用域范围查找可见变量，优先级为局部变量覆盖全局变量和常量。`list` 使用加载时的源码快照，并移除 UTF-8 BOM；`mem` 和 `text` 支持用变量名或整数句柄访问数组，文本预览会转义控制字符。

调试器遇到运行时异常时会保存故障，允许用户在故障现场查看栈和变量；用户输入 `q` 或再次请求执行时重新抛出原始错误。

## 7. 报告、覆盖率和测试运行器

### 7.1 `VmReport`

`VmReport.kt` 中的扩展函数负责：

- `VmStats.format()`：生成 `steps=... stackPeak=...` 统计行；
- `VmSession.checkHeap()`：程序返回后堆中仍有占用则失败；
- `VmAssembly.failure(...)`：把异常转换为包含源码位置、`pc`、指令、步数和可选回溯的错误信息；
- `VmCoverage`（在 `VmCoverage.kt`）：记录执行到的指令 PC，按源文件和源码行汇总命中和未命中的行。它忽略 `std:` 库文件和测试入口的 `ENTER`，每个文件最多列出 50 个未命中行号。

### 7.2 `VmTestRunner`

测试通过 `test` 子命令运行：

- 只收集入口文件中的 `test_*` 函数，测试文件可以不写 `main`；
- 测试函数不能有参数，返回 0 表示成功，非零返回值或异常表示失败；
- 每个文件只在内存中编译一次；每个用例创建独立的会话、堆、全局初值、调用栈和执行预算；
- 输入通过 `--input` 为每个用例重新打开，默认 `readln()` 立即返回 EOF；
- 目录递归收集 `.xyj`，跳过内部符号链接，按路径排序，跨参数按规范路径去重。
- `--list` 和运行模式共用筛选逻辑。用 `--filter` 匹配子串或 `--exact` 匹配完整名称，再按 `--exclude` 排除子串。
- `--min-coverage N` 隐含 `--coverage`，默认使用 `-O0`。只统计选中用例的入口，逐份源码报告比较命中比例，低于下限时命令失败。
- 支持 `--fail-fast`、`--verbose`、`--stats` 和 `--check-heap`。
- 一个文件有错误仍继续检查其他文件，失败用例自动附带回溯。

`VmsSuite` 保存编译后的 `VmAssembly`、测试名集合和全局初值。测试会话通过 `startTest(entryPc, initialGlobals)` 跳过测试函数开头的零参数 `ENTER`，并将全局变量设为测试初始值。

## 8. 命令行和文件加载

`VmCli` 支持：

```text
vmp --version | -V
vmp pkg init | add NAME PATH.xyj | remove NAME | list | check | diff | graph ENTRY.xyj
vmp fmt [--check|--write] <file.xyj|->
vmp lsp
vmp stdlib [MODULE]
vmp stdlib --methods [String|Array|Array<Type>] [--find NAME] [--jsonl]
vmp stdlib --defaults
vmp stdlib --find NAME
vmp assemble <source.vmasm|-> <output.vmp>
vmp compile [-O0|-O1] [--source-map] <source.xyj|-> <output.vmp|app.xyjar>
vmp check [--jsonl] [-O0|-O1|--both] [--max-instructions=N] <file|-> ...
vmp verify [-O0|-O1] [--args N] [--locals] [--assigned] [--refs] <file|->
vmp opcodes [prefix|0xNN]
vmp inspect [--storage] <file.vmp|app.xyjar>
vmp protect <input.jar|input.dex> <output> 'pkg.Class#method(II)I' ...
vmp protect list <input.jar|input.dex> [pkg.Class]
vmp protect check|sign|verify|encrypt|decrypt ...
vmp disassemble [-O0|-O1] [--xyj] [--bytes] <file|->
vmp test [options] <file.xyj|dir|-> ...
vmp run [options] <file|-> [integers...] [-- text arguments...]
vmp debug [options] <file> [integers...] [-- text arguments...]
```

`VmOptions` 解析文件名前的选项，遇到第一个非选项后停止；`--` 之后的参数作为文本参数传给程序。`VmCli.load` 根据扩展名选择加载方式：

- `.xyj`：调用 `VmCompiler.compileWithSource`，可传 `debug` 控制是否保留源码；
- `.vmasm`：调用 `VmAssembler.assembleWithSource`；
- `.vmp`：调用 `VmProgram.fromByteArray`；
- `.xyjar` 通过 `VmArchive.read` 读取程序、函数和行号信息。
- `-`：根据命令决定读取 XYJ 还是汇编文本。

`inspect` 每次接受一个 `.vmp` 或 `.xyjar` 文件。读取可执行包时先显示入口、优化级别、函数数量和模块，再统计程序字节码，不计 ZIP 和符号表开销。读取裸程序时，`VmProgram.inspect` 校验文件头、CRC32、指令和操作数，无需分配展开后的指令数组。v1 每条指令固定占 8 字节，v2 和 v3 以实际编码长度为准。报告按字节数降序排列，同大小按操作码名称升序排列。失败时退出码为 1。

`run` 默认读取标准输入作为程序数据；如果输入本身就是源码（`run -`），程序数据读为 EOF；`debug` 始终从文件加载，因为标准输入用于调试命令。

`vmp check --both examples/input/main.xyj` 依次检查两个优化级别，只编译源码。可传多个路径或一次标准输入 `-`。`delta` 为 O1 指令数减去 O0 指令数，负值表示指令减少。

在 CI 中可用 `vmp check --both --max-instructions=200 examples/nullable/main.xyj` 限制每个程序的静态指令数。等于上限通过，超过时报告文件、实际数量和上限，继续检查其他文件，最后返回失败。双档只限制 O1，单档限制所选档位。上限为非负整数，不适用于 JAR 和 DEX，也不限制运行步数。

`vmp check --jsonl --both --max-instructions=1000 examples/windows/main.xyj examples/guards/main.xyj` 为每个输入按顺序向标准输出写一行 JSON。用 `vmp --diagnostics=jsonl check --jsonl ...` 可同时把标准错误转换为结构化诊断。选项放在文件之前。任一输入失败时仍检查剩余文件，最后返回非零退出码。

| 字段 | 含义 |
| --- | --- |
| `path`、`ok` | 输入路径和布尔结果，标准输入的路径是 `-` |
| `instructions`、`limit` | 成功取得的指令数和可选上限。双档使用 O1，超限也保留计数 |
| `o0`、`o1`、`delta` | 双档时已取得的计数及差值 |
| `artifact` | JAR、DEX 检查成功后的描述 |
| `error` | 本条失败的原因，失败前未取得的字段省略 |

`opcodes i2` 可以查看 Int 转换指令。`-O1` 将同一基本块中的 `x & 65535`、`(x << 24) >> 24`、`(x << 16) >> 16` 分别编译为 `I2C`、`I2B`、`I2S`。移位量按低五位比较。无符号右移和位数不匹配的表达式保留原操作。窄化转换支持常量折叠和连续相同转换去重，手写汇编保持原指令。

`inspect --storage` 按加载器实际采用的表示计算字节数。v1 逐条计算重新打包后的长度，v2 和 v3 保留输入正文的实际编码。每条指令占一个块内偏移字节，每 32 条另用一个四字节块地址，末尾不足 32 条也占一个块。按文件分别取整后再汇总。`decodedBytes` 是按每条两个 Int 完全展开时的对照大小。检查归档时直接统计经过校验的内嵌程序。

`run --verify` 在打开程序输入输出之前执行栈验证。`--stats` 把执行统计写到标准错误，`--trace` 在执行失败时附加调用栈。命令行支持 `--diagnostics=jsonl` 输出结构化错误，格式化逻辑位于 `report/VmDiagnostics.kt`。

### DEX 和 JAR 文件保护

选择器写法、工厂方法与实际实现的对应关系，以及可运行的验证示例见[《VMP 方法保护指南》](method-protection.md)。

`protect list` 按可选的完整类名筛选静态方法，使用与转换命令相同的翻译逻辑验证每个方法，按签名列出 `OK` 和 `SKIP`。试译时不执行用户代码，不生成输出文件，也不检查加入解释器后的整包容量。

`MethodProtection` 按类名、方法名和描述符匹配静态方法。构建检查通过后，`JarMethods` 通过 ASM 将 [JVM 指令](https://docs.oracle.com/javase/specs/jvms/se17/html/jvms-6.html)映射到 `VmBuilder`，保留局部槽编号。`DexMethods` 通过 dexlib2 读取 [DEX 指令](https://source.android.com/docs/core/runtime/dalvik-bytecode)，用局部槽表示寄存器，用指令地址标记跳转目标。DEX 参数写入原寄存器区末尾。遇到不支持的指令会终止整次转换。

JVM 的 `FCONST_0` 到 `FCONST_2`、浮点 `LDC`、`FLOAD` 和 `FSTORE` 复用常量及局部槽指令。栈重排按 [JVM 单槽形式](https://docs.oracle.com/javase/specs/jvms/se17/html/jvms-6.html#jvms-6.5.dup2_x2) 执行。DEX 的单精度运算支持三寄存器和双地址两种形式，比较指令 `cmpl-float` 和 `cmpg-float` 分别映射到 `FCMPL` 和 `FCMPG`，参见 [DEX 指令格式](https://source.android.com/docs/core/runtime/dalvik-bytecode)。

每个参数占一个 32 位槽，描述符允许 `Z B C S I F`，返回类型还允许 `V`。调用入口用 `Float.floatToRawIntBits` 保存浮点参数，`runFloat` 将结果还原成 `float`。布尔、字节、字符和短整数分别使用匹配返回类型的解释器入口。JVM 的 `IRETURN` 在辅助方法展开时也会执行相应窄化。无返回值方法在 `RET` 前压入占位值 0，`runVoid` 或展开后的调用方丢弃该值。

返回函数对象的工厂只参与目标选择。JAR 转换器识别直接返回 [LambdaMetafactory.metafactory](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/lang/invoke/LambdaMetafactory.html) 调用点结果的静态方法，读取指向同类静态方法的实现句柄。DEX 转换器识别创建并返回 D8 合成类实例的工厂，从该类唯一的虚方法定位静态调用。转发方法可以读取捕获字段，随后直接转交调用结果。两种转换器都保留创建对象和捕获变量的原始逻辑，按完整签名合并重复指向同一实现的选择。`protect list` 用 `工厂 -> 实现` 标出改写范围。

`HelperCalls` 追踪同类静态调用链并拒绝递归。每个辅助方法先翻译为独立的 `IntBody`，再由 `inlineBody` 重定位局部槽和分支目标，把返回改成跳到调用点的后续指令。JVM 调用先逆序保存栈顶参数，DEX 调用按寄存器顺序复制参数到辅助方法的参数区。不同层使用独立的局部槽，同级调用复用空间。JAR 先翻译同一类中所有选定的方法，再统一替换方法体。

`IntMath` 按完整类名、方法名和描述符匹配 `java.lang.Math` 的整数 `abs`、`min` 和 `max`，将其展开为比较、跳转和整数运算。JVM 参数按逆序出栈，暂存在额外的局部槽中。DEX 从调用指令指定的寄存器读取参数，仅在紧邻的 `move-result` 出现时写回结果。最小整数的绝对值按 Java 整数溢出语义仍为最小整数。

转换器通过 `jumpOnCase` 把整数分支表编译成依次比较键的 VMP 指令，多个键可以共用目标。JVM 的 `tableswitch` 和 `lookupswitch` 从栈顶取出选择值，暂存到一个额外的局部槽，未匹配时跳到默认标签。DEX 的 `packed-switch` 和 `sparse-switch` 直接读取寄存器。转换器按代码单元地址查找分支表，以 `switch` 指令地址为基准计算跳转目标，跳过表数据，未匹配时执行下一条指令。两种格式均保留分支体之间原有的控制流。

`IntMethodVm` 解码时识别对同一槽位连续执行的 `LOAD slot, PUSH key, NE, JZ target`。至少四组且键严格递增时，连续键按下标定位，稀疏键按有符号整数二分查找。未命中时继续执行该组之后的指令。短序列和零值的 `LOAD, JZ` 仍逐条执行。索引只修改缓存副本中的首条操作码和首条 `NE` 不读取的操作数字段，跳转地址与序列化格式保持不变。从中间进入时仍执行原有比较。测量见[整数分支基准](../tools/BENCHMARK.md#methodbench-switch-用例)。

每个方法的 `VmProgram.toByteArray()` 生成的 v3 文件按 ISO-8859-1 编码为一条字符串常量。改写后的方法把该常量、初始化后的局部槽和栈容量传给 `IntMethodVm` 对应返回类型的入口。解释器首次加载时检查 VMP 文件头和 CRC，再将指令解码为只读整数数组。整数运算在一次指令分发中直接更新操作数栈。该解释器只实现转换所需的指令，不使用 CLI 的步数和堆限制。构建时用 [D8](https://developer.android.com/tools/d8) 从同一份 Java 类生成解释器的 DEX 版本。转换时将解释器加入输出，检查临时文件后再移动到目标路径。可运行的示例见 [VMP 方法虚拟化](method-protection.md)。

同一类加载器下的 `IntMethodVm` 按完整程序字符串缓存解码结果。缓存同时限制在 64 个程序和 65,536 个整数以内，后者对应 256 KiB 的指令数据，另有字符串和容器开销。达到上限时按插入顺序淘汰。命中时不更新队列。并发首次加载同一程序可能重复解码，写入时再次检查，避免重复计入缓存。每次调用独立分配局部变量和操作数栈，异常和返回值不会进入缓存。性能测量见[保护方法基准](../tools/BENCHMARK.md#methodbench-默认用例)。

`VmCli.checkFiles` 将 DEX 和 JAR 交给 `ArtifactFormat`，其他程序文件按原方式加载。`protect check` 仅接受 DEX 和 JAR。两种入口都逐个报告失败，检查完成后统一返回状态码。命令示例见 [文件检查与交付](method-protection.md#文件检查与交付)。

`VmProtection` 负责密码输入和文件创建。`ArtifactSignature` 用 JDK 的 [Signature](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/security/Signature.html) 计算整个文件的独立签名。签名文件直接保存 `SHA256withECDSA` 或 `SHA256withRSA` 的结果。验签算法由单独传入的可信证书决定。

`ArtifactEncryption` 的 VME v1 文件头共 37 字节。前 4 字节为 `56 4d 45 01`，随后依次为 1 字节的类型（1 表示 DEX，2 表示 JAR）、8 字节大端原文长度、16 字节随机盐和 8 字节随机前缀。密钥派生使用 [PBKDF2-HMAC-SHA256，600,000 次迭代](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#pbkdf2)。每块最多包含 1 MiB 原文，使用 [AES-256-GCM](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/javax/crypto/Cipher.html)，附加 16 字节认证标签。每块的 IV 由随机前缀和从 0 开始的 4 字节大端块序号组成，附加认证数据为整个文件头。解密时先核对总长度，逐块认证后写入同目录临时文件，全部完成后再移动到目标路径。

## 9. 资源限制和错误模型

- 命令行可用 `--sandbox` 启用步数、栈、调用深度和堆配额。该选项不提供操作系统级隔离；
- 语法错误、编译期常量错误和模块导入错误通常以 `IllegalArgumentException` 报告，带文件、行、列；
- 运行时错误包括断言失败、除零、栈溢出/下溢、越界、非法句柄、非法 Unicode 和资源耗尽；
- CLI 在主入口捕获异常，输出 `vmp: ...` 到标准错误并返回状态码 1；
- 编译器和汇编器不会执行用户代码，但运行时仍可能因为动态数据触发错误。

## 10. 源码阅读顺序

建议按以下顺序阅读实现：

1. [VmCode.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/model/VmCode.kt)、[VmProgram.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/model/VmProgram.kt) 和 [VmBuilder.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/model/VmBuilder.kt)：先理解字节码模型。
2. [VmMachine.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/runtime/VmMachine.kt) 和 [VmSession.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/runtime/VmSession.kt)：理解执行与调试会话。
3. [VmsSource.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/source/VmsSource.kt)、[VmCompiler.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/compiler/VmCompiler.kt) 和 [VmsEmitter.kt](../src/main/kotlin/cn/xingyeji/vmp/vm/compiler/VmsEmitter.kt)：理解 XYJ 如何变成字节码。
4. [VmDebugger.kt](../src/main/kotlin/cn/xingyeji/vmp/debug/VmDebugger.kt)、[VmCli.kt](../src/main/kotlin/cn/xingyeji/vmp/cli/VmCli.kt) 和 [VmTestRunner.kt](../src/main/kotlin/cn/xingyeji/vmp/cli/VmTestRunner.kt)：理解工具层如何使用虚拟机。
