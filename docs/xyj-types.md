# XYJ 类型与开发工具

每个 `.xyj` 文件都会自动检查类型。以下函数直接使用默认标准库。更多用法见 [main.xyj](../examples/main.xyj)。

```kotlin
fun <T> first(items: Array<T>): T = items[0]

fun main() {
    val offset = 40
    val add: (Int) -> Int = { it + offset }
    val values = map(arrayOf(2, 3), add)
    return first(values)
}
```

将上面的代码保存为 `first.xyj`，执行 `vmp check first.xyj` 检查类型，再用 `vmp run --verify first.xyj` 运行，预期返回 `42`。`verify` 检查字节码的栈高度与调用约定，源码类型错误在编译阶段报告。

## 编译期检查

- 局部声明从初值推导类型，后续赋值保持相同类型。条件和断言使用 Bool，下标、范围端点和步长使用 Int。三元表达式两臂和函数各条返回路径必须一致。裸 return 返回整数 0。
- 未标注的普通形参从实参或默认表达式推导，各次调用共享一种签名。没有足够信息时请标注。函数结果可以前向推导，递归环需要显式结果类型。推导最多深入 64 个函数。main 接收 Int，返回 Int 或 Bool。
- 旧式标准库的部分接口保留动态槽。编译器检查已知类型，下标越界、除零和资源配额仍由运行时检查。
- 顶层常量和全局初值继续采用整数常量表达式，同时检查 Bool 和 Int。请把 Long、浮点字面量、闭包和引用对象的初始化放在函数内。一般使用 `val` 或 `var`，需要显式清理资源时可以使用 `using`。托管堆规则见 [资源管理](vms-managed.md)。

## 可空引用

`String?`、`Array<Int>?` 和 `Contact?` 允许保存 `null`。问号的位置决定哪一层可以为空。例如 `Array<String?>` 的元素可为空，数组本身必须存在。单独用 `null` 初始化变量时需标注类型。暂不支持 `Int?`、可空函数类型或无约束的 `T?`。

```kotlin
fun size(const line: String?): Int {
    if (line == null) { return -1 }
    return line.length
}

fun main(): Int = size(readlnOrNull())
```

- `readlnOrNull()` 在输入结束时返回 `null`，读到空行时返回空字符串。旧的 `readln()` 保持原有类型和零句柄约定。
- 局部 `val`、`const` 和只读参数可以通过 `x != null` 或 `null == x` 等简单比较收窄类型。编译器检查 `if` 分支、三元表达式、`while` 循环体和 `&&`、`||` 的右侧。空值分支提前返回后，当前块剩余语句也能使用非空类型。可变变量和字段请先读入局部 `val`。
- 直接读取可空引用的字段、长度或下标会报编译错误。用 `line ?: "guest"` 提供默认值，或用 `line?.length ?: -1` 安全访问。安全访问链末尾必须有 `?:`。后缀 `!!` 只求值一次，空值会在断言所在行触发运行时错误。
- `null` 成为保留字，旧源码中同名标识符需要更名。含 `NULL_REF` 的程序需要支持该指令的新版虚拟机。新版仍可运行旧字节码。

复合条件支持括号、取反和短路求值。编译器只保留所有可达路径都能保证的非空信息。例如 `a != null || b != null` 成立时，无法确定哪一个值存在。下面的提前返回则能同时排除两个空值。

```kotlin
fun total(const a: String?, const b: String?): Int {
    if (a == null || b == null) { return -1 }
    return a.length + b.length
}
```

完整示例见[联合判空和指令预算](../examples/guards/README.md)和[可空联系人](../examples/nullable/README.md)。

## 泛型和枚举

```text
enum State { Ready, Done }
struct Pair<A, B> { first: A, second: B }
fun <T> choose(useFirst: Bool, a: T, b: T): T = useFirst ? a : b;
fun main() {
    let record: Pair<State, Int> = Pair(State.Ready, 42);
    switch (record.first) {
        case State.Ready: return choose(true, record.second, 0);
        default: return 0;
    }
}
```

调用和构造时由实参绑定类型变量，重复类型变量要求一致。泛型采用擦除实现，函数体只能使用类型已知的操作，不支持约束、显式调用类型实参或专门化。枚举是具名无载荷成员，序号从 0 开始。不同枚举不能直接比较。switch 尚不做穷尽性推断，需要返回值的分支建议写 default。

## 数组、闭包和高阶函数

调用泛型函数时，前面的实参可以为尾随 Lambda 提供类型。这里 `map` 从数组推导出 `it` 为 `Int`，`fold` 从初值和数组推导出两个参数都是 `Int`。程序输出 `sum=14, count=3`，返回 14。

```kotlin
import "std:functional" as seq
fun main() {
    val squares = seq.map([1, 2, 3]) { it * it }
    val total = seq.fold(squares, 0) { sum, n -> sum + n }
    println("sum=$total, count=${squares.size}")
    return total
}
```

```text
fun main() {
    let rows = 2;
    let grid: Array<Array<Int>> = tabulate(rows, lambda(i: Int) =>
        tabulate(3, lambda(j: Int) => 10 * i + j));
    grid[0][1] = 31;
    return grid[0][1] + grid[1][1];
}
```

`Array<T>` 可逐层嵌套，行长可不同。每一行可以独立创建或共享引用。非空字面量从元素推导，空数组使用 `let empty: Array<Int> = [];` 或 `tabulate(0, ...)`。alloc(n) 创建零填充的 Array<Int>。tabulate(n, f) 依次调用 f(0) 到 f(n-1)，每次生成一个元素。

`(A, B) -> R` 表示两个参数和一个结果，`() -> R` 表示无参数。也可以写成 `Fn<A,B,R>` 和 `Fn<R>`。lambda 使用表达式体。直接赋给带函数类型标注的局部变量时可以省略形参类型。闭包按创建时的值捕获局部变量，后续重新绑定不影响捕获值，引用指向的对象仍共享。全局变量在执行时读取。普通具体函数可以按名称传递，作为函数值调用时必须传齐全部参数。闭包环境占一个额外参数槽。泛型函数本身不能直接作为函数值传递。

## 数字

- Int 是有符号 32 位整数，Long 是有符号 64 位整数，十进制字面量带大写 L，例如 `4000000000L`。Long 按补码回绕，支持四则、取余、比较、位运算及移位。移位量是 Int，仅用低 6 位。每个装箱的 Long 消耗 3 个堆槽，包含头部。
- Float 使用 IEEE 754 单精度，支持 `3.5`、`2f` 和 `1.5e-2`。除以零可得到无穷大或 NaN。NaN 与自身不相等，正负零相等。暂不提供 Double。
- 不自动混合数值类型。用 Int(x)、Long(x)、Float(x) 显式转换。Long 转 Int 保留低 32 位。浮点转整数向零截断，超出范围时饱和，NaN 转 0。print 按数值类型输出。新操作码需要新版 VM，旧版字节码仍可读取。
- 已知类型为 Int、Long、Float 的表达式支持无参方法 `toInt()`、`toLong()`、`toFloat()`，规则与函数式转换一致。例如 `3.75.toLong().toInt()` 得到 3。
- Int 还可使用 `toByte()` 和 `toShort()` 将低 8 位或 16 位按有符号数扩展，`toUShort()` 则将低 16 位按无符号数扩展。三者都返回 Int。例如 `255.toByte()` 得到 −1，`(-1).toUShort()` 得到 65535。负数接收者请加括号，方法调用优先于一元负号。

## 可见性和离线依赖

顶层声明前可写 public 或 private，未标记的声明默认公开。private 名称只在本文件可用。别名导入通过模块名访问，普通导入仍共享公开名称。可见性用于源码名称解析，不能充当数据隔离机制。

将 vmp 加入 PATH，在入口文件所在目录执行。示例的本地依赖保存在项目内部。

```sh
mkdir -p lib
printf '%s\n' 'private fun base() = 40; public fun answer() = base() + 2;' > lib/demo.xyj
vmp pkg init
vmp pkg add demo lib/demo.xyj
vmp pkg list
vmp pkg check
printf '%s\n' 'import "pkg:demo" as d; fun main() = d.answer();' > main.xyj
vmp run main.xyj
```

在项目入口目录运行 `vmp pkg graph main.xyj` 查看显式导入的直接边与传递边。输出区分普通本地路径、内置模块和 `pkg:名称`，不列自动引入的默认模块。出现循环会报告导入链。使用 `vmp pkg diff` 只读比较锁定摘要与磁盘文件，逐项列出变化和缺失，存在差异时返回非零。不会把未锁定的普通导入纳入摘要校验。

用 `vmp pkg list` 查看登记项。提交模块源码及 `xyj.lock`。add 锁定相对路径和该文件的 SHA-256，文件改变后需要再次 add。remove NAME 只删除记录。pkg 导入按锁文件校验实际读取的字节。普通相对导入不使用锁文件，传递依赖需分别登记并通过 pkg 引用。没有远程仓库、版本求解或自动下载。

## 格式化和编辑器

fmt 与 lsp 需要 PATH 中的 Python 3.9 或更高版本，只使用标准库。编译和执行程序仍只需 JDK 17。

```sh
vmp fmt main.xyj
vmp fmt --write main.xyj
vmp fmt --check main.xyj
vmp lsp
```

fmt 默认输出到标准输出，支持用 - 读取标准输入。--write 原子替换单个文件，--check 遇到格式差异返回非零状态。处理缩进、语句分行和常用运算符间距，保留字符串、字符和注释内容。格式化不能替代编译检查。

在[账本示例](../examples/ledger/README.md)中，入口为 `examples/ledger/main.xyj`，金额模块为 `core/money.xyj`。将编辑器的 LSP 启动命令设为 `vmp lsp`，使用标准输入输出、文件 URI、UTF-16 位置和全文同步。打开和修改文档时对内存中的文本执行编译检查，依赖从磁盘读取。每次检查启动一个短生命周期 JVM，最多等待 20 秒，报告首个错误。声明与块边界来自同一次编译检查的词法单元，导入位置沿用编译器的可见性和别名解析。编辑器通过 JSONL 读取错误编号和行列。词法分析失败时可能暂时没有文件符号。

先打开项目入口，再打开其直接引用的模块，编辑器将沿用入口目录。输入 `money.` 可以补全该模块的公开成员。对按名导入的函数或别名可悬停查看声明、跳转到定义。文档符号列表只列出当前文件的声明。修改依赖后请先保存，再重新检查引用方。局部同名遮蔽仍可能影响跳转结果。调试器表达式仍按 32 位槽读取。

## 标准库调用边界

`startsWith`、`endsWith` 的两个参数及 `csvValid` 的输入要求字符串，返回 `Bool`。`binarySearch(a: Array, value: Int)` 和 `csvColumn(header: Array, name: String)` 返回 `Int`。数组形参保留未标注元素的空数组和动态 CSV 行的兼容性，调用方应分别提供已排序整数和字符串字段。已知的标量误用会在调用点报错。CSV 流式处理见 `examples/ledger/main.xyj`，记录可跨物理行。

文本查找、比较、替换、大小写变换、整数解析和 CSV 编解码也会检查已知的参数类型。下表列出容易混淆的调用，完整签名可用 `vmp stdlib text`、`vmp stdlib csv` 等命令查看。默认导入与显式别名使用同一份声明。

| 用法 | 类型约定 |
| --- | --- |
| `findFrom("火🌍", "🌍", 1)` | 起点是 Unicode 码点下标，类型为 Int |
| `split("a,b", ',')`、`join(parts, ',')` | 分隔符是单个码点，用单引号字符或 Int |
| `csvParse(line)`、`csvWrite(row)` | 解析接收 String，写出接收字段数组 |
| `slice(a, begin, end)`、`copyInto(dst, offset, src, begin, end)` | 下标与偏移均为 Int，保留文本和数组共享缓冲区的用法 |
| `dequeNew(capacity)`、`dequeGet(q, index)` | 容量和下标为 Int，队列句柄按 Array 传递 |

旧模块的动态值和 EOF 仍在运行时处理。Array 参数只约束外层数组，不能证明每个元素的类型，也不能区分队列与映射的内部布局。

## 数组与字符串切片

`items[start:end]` 复制从 start 到 end 之前的元素。省略起点从 0 开始，省略终点复制到末尾。起点和终点按书写顺序各求值一次，类型均为 Int。要求 `0 <= start <= end <= items.size`，越界或逆序会在运行时失败。

```kotlin
val values = [10, 20, 30, 40]
val middle = values[1:3]
val prefix = values[:2]
val tail = values[2:]
val copy = values[:]
val icon: String = "a🌍b"[1:2]
```

结果保留原类型，字符串按 Unicode 码点计数。每次切片都会分配新的外层数组，即使区间为空。嵌套元素仍共享引用。切片不能直接作为赋值目标。可空引用需要先判空。新编译的切片和调用新版标准库 `slice` 的程序需要支持 `SLICE` 的虚拟机。旧字节码仍可运行。

### 切片步数对照

Linux JDK 17 下以 `vmp run --stats -O1` 分别执行以下两个独立程序。两者都返回 800，堆峰值均为 1802 个槽，逐元素循环使用 10427 个 VM 步骤，切片使用 10 个。原生复制仍需与区间长度成正比的时间，步数不能用作耗时加速比。宿主限制资源时还应设置堆上限。

```kotlin
fun old(a: Array<Int>, begin: Int, end: Int): Array<Int> {
    val result = alloc(end - begin)
    for (i in begin ..< end) { result[i - begin] = a[i] }
    return result
}
fun main(): Int { val a = alloc(1000); return old(a, 100, 900).size }
```

```kotlin
fun main(): Int { val a = alloc(1000); return a[100:900].size }
```

## 集合函数

`std:functional` 提供以下泛型操作，支持直接调用和数组方法调用。两种写法如 `take(values, 3)` 与 `values.take(3)` 等价。返回的新数组只复制外层，元素保持原类型。查看[滑动窗口统计](../examples/windows/README.md)了解完整输入处理。

| 数组方法 | 行为 |
| --- | --- |
| `take(n)`、`drop(n)` | 保留或跳过前 n 项，n 超过长度时按长度处理 |
| `takeLast(n)`、`dropLast(n)` | 从末尾保留或去掉 n 项，保持原顺序。四个计数方法都拒绝负数 |
| `reversed()` | 返回逆序副本 |
| `takeWhile { ... }`、`dropWhile { ... }` | 保留或跳过满足条件的连续前缀，在首次不满足时停止 |
| `indexOfFirst { ... }`、`indexOfLast { ... }` | 分别从头、从尾查找，命中立即停止，未命中返回 -1 |
| `none { ... }` | 无元素满足谓词时为真，空数组也为真 |
| `filterNot { ... }`、`filterIndexed { i, x -> ... }` | 前者保留谓词为假的元素，后者按索引和值筛选，索引从 0 开始 |
| `foldIndexed(seed) { i, acc, x -> ... }` | 从初值依次累积，空数组返回初值 |
| `reduce { acc, x -> ... }` | 首元素作为初值，空数组触发断言 |
| `zipWith(other) { x, y -> ... }` | 按位置组合两个数组，长度取较小值，输入和结果元素可为不同类型 |
| `chunked(size)` | 不重叠分组，保留不足一组的末尾元素 |
| `windowed(size, step = 1)` | 只保留完整窗口。窗口大小、步长和分组大小必须为正数 |

窗口会一次性分配各组副本。处理大数组时应考虑窗口数量与大小的乘积。筛选和分组使用原生切片，需要支持 `SLICE` 的运行时。

## 字符串方法

`"20, 22".split(',').map { it.trim().parseInt() }.sum()` 返回 42。`split` 接收一个码点，返回 `Array<String>`。字符串方法自动引用 `std:text` 的函数，普通同名函数不影响方法解析。可空输入可用 `readlnOrNull()?.trim()?.lowerAscii() ?: ""`。

`part in text`、`text.contains(part)` 和 `contains(text, part)` 都支持子串搜索。下标以 Unicode 码点为单位，从 0 开始，不做规范化。空模式在 `findFrom` 的合法起点立即匹配。非空模式先比较首尾，再检查内部，不需要分配临时切片。

### 搜索步数对照

在 Linux JDK 17 下对改动前后的 `fun main(): Int = find(arg(0), arg(1))` 使用相同的 `run -O1 --stats`。第一个参数为 1024 个 a 加一个 b，第二个参数为 63 个 a 加一个 b。返回下标均为 961，堆峰值均为 1091 个槽，解释器步数由 1056314 降至 19331。此例多数候选的末字符不同，首尾均相同时仍可能需要逐个比较内部字符。步数不代表实际耗时。

### 分隔、清洗与组合

下列函数可以使用方法形式，也可把接收者作为首个参数直接调用。默认无需导入。如果显式导入整个 `std:text` 后出现同名冲突，可以使用 `import "std:text" as txt`。完整示例见[日志清洗](../examples/logs/README.md)。

| 调用 | 返回与边界 |
| --- | --- |
| `s.isBlank()`、`s.isNotBlank()` | 空串视为空白。空白包括空格以及码点 9 到 13 |
| `s.trimStart()`、`s.trimEnd()` | 只去掉一端的 ASCII 空白 |
| `s.removePrefix(p)`、`s.removeSuffix(p)` | 最多去掉一次。未命中时仍返回副本 |
| `s.findLast(p)` | 返回最后一次匹配的码点下标，可以重叠。未找到返回 -1，空模式返回长度 |
| `s.substringBefore(d)`、`s.substringAfter(d)` | 返回首个分隔符之前或之后的内容，找不到时返回全文副本 |
| `s.substringBeforeLast(d)`、`s.substringAfterLast(d)` | 同上，选取最后一次匹配。空分隔符首次匹配在开头，末次在结尾 |
| `s.replaceFirst(p, r)` | 只替换第一处，模式不能为空 |
| `s.parseIntOr(fallback)` | 允许正负号，非法整数及 32 位溢出返回备用值。参数按普通调用求值 |
| `s.reversedText()` | 按 Unicode 码点逆序，不识别组合字素 |
| `s.padStart(width, fillChar)`、`s.padEnd(width, fillChar)` | 用单个码点从左或右补齐，默认空格。宽度非负，不截断原文 |
| `s.splitText(d)` | 按非空字符串从左向右不重叠分割，保留首尾和相邻空字段 |
| `s.words()` | 按连续 ASCII 空白分词，忽略空字段 |
| `s.lines()` | 识别 LF、CR 和 CRLF，保留末尾空行。空串得到一个空行 |
| `parts.joinText(separator)` | 将 `Array<String>` 用字符串连接，空数组得到空串 |

### 查询方法与编辑器提示

在仓库根目录或已解压发行包中运行下列命令。接收者和搜索词都不区分大小写。搜索按方法名做子串匹配，没有匹配结果时命令返回非零退出码。

```sh
vmp stdlib --methods String --find split
vmp stdlib --methods Array --find count
vmp stdlib --methods 'Array<Player>' --find sorted
vmp stdlib --methods 'Array<Int>' --jsonl
vmp stdlib --methods --jsonl
```

`Array` 列出所有数组方法。`Array<Type>` 可填一个简单类型名，按元素类型筛选方法并替换签名中的 T。例如 `Array<Player>` 的结果包括 `sortedBy(key: (Player) -> Int)`，不包含只适用于整数数组的 `sorted()`。尖括号在 shell 中需要加引号。类型名区分大小写，命令不会加载项目或检查自定义类型是否存在，也不解析嵌套类型参数。LSP 对显式标注的数组也会显示代入元素类型后的签名。

目录包括标准库扩展和内置的 `count()`、`isEmpty()`、`isNotEmpty()`。每条 JSON 记录包含 `receiver`、`name`、`module` 和 `signature`。重载分开列出，例如数组可以调用无参 `count()` 或传入谓词。

LSP 使用同一份目录为字符串字面量、简单字符串绑定以及显式标注 `String` 或 `Array<T>` 的局部变量提供方法补全和悬浮签名。数组元素类型会影响 `sum` 和 `joinText` 的提示。复杂表达式仍使用通用补全，最终类型以编译器检查为准。

## 局部解构声明

在函数体中，`val` 和 `const` 创建只读绑定，`var` 和 `let` 创建可重新赋值的绑定。右侧表达式只计算一次，之后才引入新名字。下例返回 21。

```kotlin
class Entry<T>(val name: String, val value: T, val rank: Int)
fun main(): Int {
    val (title, values, _) = Entry("XYJ", [5, 8, 13], 2)
    var (a, _, b) = values
    a += b
    val (_, c) = "x🌍"
    assertEq(c, '🌍')
    return title.length + a
}
```

- 记录按声明顺序读取字段，泛型字段会代入实际类型。过多位置在编译时报错。可以只读取前几项。
- 数组按下标读取，字符串按 Unicode 码点读取并产生 Int。长度不足在声明处触发断言，检查发生在写入绑定之前。多余元素忽略。
- `_` 跳过一个位置，不会创建变量。至少一个位置需要有名字。可以给整个模式标注类型，例如 `val (a, b): Array<String?> = [null, "x"]`。
- 可空容器需要先判空。当前支持单层局部声明，未支持嵌套模式、剩余元素绑定或解构赋值。对象按引用读取，重新绑定局部变量不会改写原容器。

## 排序与分组

下列操作均可用方法或免导入函数形式调用。所有排序方法都返回新的外层数组，记录等引用元素仍然共享。完整程序见[排行榜](../examples/ranking/README.md)。

| 方法 | 行为 |
| --- | --- |
| `sorted()`、`sortedDescending()` | 对 Int 数组升序或降序排序 |
| `sortedBy { it.score }`、`sortedByDescending { it.score }` | 按 Int 键稳定排序。相等时保持原顺序，降序同样适用 |
| `isSortedBy { it.score }` | 检查键是否非递减，首次逆序立即停止。空数组为真 |
| `lowerBound(x)`、`upperBound(x)` | 在升序 Int 数组中分别找首个大于等于 x 和首个大于 x 的下标，不存在则返回长度 |
| `lowerBoundBy(x) { it.score }`、`upperBoundBy(x) { it.score }` | 按升序 Int 键二分查找。要求输入已排好序，调用期间键值稳定 |
| `minMaxOf { it.score }` | 一次遍历返回 `[最小键, 最大键]`，可直接解构 |
| `minBy { it.score }`、`maxBy { it.score }` | 返回首个达到极值的元素。三种极值方法在空数组上触发断言 |
| `getOr(i, fallback)`、`firstOr(fallback)`、`lastOr(fallback)` | 无相应元素时返回同类型备用值。备用值作为普通实参总会求值 |
| `splitAt(i)` | 分成 `[:i]` 和 `[i:]`，允许 0 和数组长度，越界触发断言 |
| `span { ... }` | 按连续满足谓词的前缀切分，首次失败即停止测试 |
| `partition { ... }` | 每个元素判断一次，返回满足条件和不满足条件的两个数组，各组顺序不变 |

排序先保存浅拷贝，按原顺序为每个元素计算一次键。已有序时直接返回副本，时间复杂度为 O(n)。其他输入以迭代归并排列索引，时间复杂度为 O(n log n)，额外空间为 O(n)。比较使用关系运算，避免整数相减溢出。二分查找不检查有序性，查找复杂度为 O(log n)。
