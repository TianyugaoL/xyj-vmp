# XYJ 语言参考

XYJ 是 VMP 的高层源语言，最终编译为 VMP 字节码。本文列出当前版本支持的词法、数据类型、声明、语句、表达式、函数、模块、测试和限制。实现细节见 [XYJ 前端](vms-frontend.md)，标准库见 [标准库](stdlib.md)。

所有源码使用 `.xyj`，函数统一用 `fun`。编译器默认推导类型。详见[类型与开发工具](xyj-types.md)。

## 1. 源文件和词法

- 源文件编码为 UTF-8，可带 BOM；
- 标识符只能由 ASCII 英文字母、数字和下划线组成，不能以数字开头，区分大小写；
- 空白用于分隔 Token；换行不是独立 Token，词法阶段记录行列号；
- `//` 和 `#` 开始行注释；
- `/* ... */` 是块注释，可以跨行和嵌套；
- 字符串和字符字面量不跨行。

### 1.1 关键字和上下文名称

保留字固定包括：

```text
import global fun let return if else while for break continue true false null
```

`print`、`writeln`、`free`、`alloc`、`len`、`readln` 也不能作为普通标识符使用。

以下名称按上下文识别，在相应语法位置之外仍可作为变量/函数名，但作为语言特性时含义如下：

| 名称 | 触发上下文 |
| --- | --- |
| `const` | 后跟标识符时声明常量 |
| `using` | 后跟标识符时声明自动释放变量 |
| `switch` | 后跟 `( ... ) {` 时进入多分支语句 |
| `when` | 在表达式中后跟 `{` 或 `( ... ) {` 时按分支取值 |
| `do` | 后跟 `{` 时进入后测循环 |
| `in`、`!in`、`step` | `in` 和 `!in` 做成员判断，`for (... in ...)` 遍历区间或集合，`step` 指定循环步长 |
| `case`、`default` | `switch` 分支 |
| `with` | `using` 声明后的清理函数 |

`main` 是特殊函数名，不能作为被调用函数；普通测试文件中可以没有 `main`。

### 1.2 字面量

| 形式 | 说明 |
| --- | --- |
| `123` | 十进制有符号 32 位整数 |
| `4000000000L` | 带大写 `L` 的十进制 64 位整数 |
| `3.5`、`2f`、`1.5e-2` | 单精度浮点数 |
| `0b1010_0101` | 二进制，支持下划线，允许完整 32 位位型 |
| `0xFFFF_FFFF` | 十六进制，支持下划线，结果为 −1 |
| `'A'`、`'🌍'` | 单个 Unicode 码点；支持转义 |
| `"文本"` | 字符串字面量，编译后是码点数组 |
| `true`、`false` | 1、0 |
| `[1, 2, 3]` | 数组字面量，支持空数组和末尾逗号 |

整数允许用单个 `_` 分隔，但不能以下划线开头、结尾或出现 `__`。十进制负数通过一元 `-` 表示；`-2147483648` 会被特殊处理为最小 Int，避免中间结果溢出。

字符和字符串支持以下转义：

```text
\n  换行       \r  回车       \t  制表符
\0  空字符     \\  反斜杠     \"  双引号
\'  单引号
```

字符字面量必须是恰好一个 Unicode 码点，不能是代理项。字符串中的 `#` 和 `//` 不会开始注释。

#### 字符串模板

```kotlin
fun main() {
    val name = "Ada"
    val scores = [70, 90]
    writeln("$name: ${scores.size} scores, total ${scores[0] + scores[1]}")
}
```

使用 `run --quiet` 输出 `Ada: 2 scores, total 160`。普通双引号字符串直接支持插值，也兼容紧贴双引号的 `f` 前缀。模板中的 `$name` 读取一个标识符，属性、下标、调用和计算写在 `${...}` 里。各项从左向右求值一次，可使用 `String`、`Int`、`Bool`、`Long`、`Float`。数组和结构体需要先选择要显示的值。布尔值显示为 `true` 或 `false`。用 `"\$name"` 输出字面文本 `$name`。整个模板须在同一行内。

### 1.3 运算符和标点

```text
+  -  *  /  %  &  |  ^  ~  !  <<  >>  >>>
==  !=  <  <=  >  >=  &&  ||
=  +=  -=  *=  /=  %=  &=  |=  ^=  <<=  >>=  >>>=
++  --  .  ..  ..<  ->  ?.  ?:  ?  :  ;  ,  (  )  {  }  [  ]
```

## 2. 程序结构

### Kotlin 风格的声明

泛型函数可以写成 `fun <T> first(items: Array<T>): T = items[0]`。函数类型可以写成 `(Int) -> Int`。普通字符串支持 `"$name"` 和 `"${value + 1}"`，字面美元符号写成 `\$`。

`for (i in items.indices)` 遍历有效下标。`0 until n` 不含上界，`n downTo 1 step 2` 递减并包含可达的下界。`until` 和 `downTo` 的显式步长必须是正数。

| 写法 | 原有等价写法 | 作用 |
| --- | --- | --- |
| `fun twice(x: Int) = x * 2` | `fun twice(x: Int) = x * 2;` | 返回表达式的值 |
| `val x = readln()` | `const x = readln();` | 局部只读绑定，允许在运行时求值 |
| `var i = 0` | `let i = 0;` | 局部可变绑定 |
| 顶层 `val LIMIT = 10` | `const LIMIT = 10;` | 编译期常量 |
| 顶层 `var count = 0` | `global count = 0;` | 全局槽，初值必须符合全局初始化规则 |

这些写法可在同一文件中混用。顶层变量和常量仍须写在函数之前。`val` 禁止重新绑定，数组元素和结构体字段仍可修改。`fun` 是保留字。`val`、`var` 在声明位置识别。

### 语句结束与换行

完整语句在换行、`}` 前或文件结尾可省略分号，适用于导入、变量声明、表达式函数和普通语句。解析器先读完整表达式，再判断换行。运算符、参数列表、下标和调用可以跨行。`return` 后换行仍可接返回值，空返回建议写 `return;`。同一行相邻的普通语句、三段式 `for` 的两个分隔位置仍需要分号。

### 顶层声明

一个文件由一个或多个顶层声明组成：

```text
import "...";          // 必须位于函数和顶层声明之前
global name;           // 或 global name = 常量表达式;
const NAME = 1;        // 顶层常量，编译时求值
fun name(p1, p2) { ... }
fun twice(const x) = x * 2;
```

普通程序必须定义唯一的 `main` 作为入口；测试文件可以只包含 `test_*` 函数。没有显式返回类型且没有返回语句的块函数默认返回 0。函数可以先使用后声明，编译器根据预先收集的签名校验调用。递归和相互递归的函数应显式标注返回类型。不能调用 `main`。`return;` 等价于 `return 0;`。

函数参数和局部变量共用槽位，每个函数同时最多 256 个活动局部变量槽位（含参数）。离开块后槽位可以复用。

`main` 的整数参数来自命令行文件名后的整数参数；缺少的参数补 0。文本参数不占整数局部槽，通过 `argc()`/`arg(i)` 读取。

## 3. 值、数组和所有权

### 类型与结构体

`Int`、`Long`、`Float`、`Bool`、`String`、`Array<T>`、函数类型、枚举和结构体名可用于形参、返回值及局部声明的类型标注。普通整数与引用仍各占一个 32 位槽。编译器会检查已知类型之间的赋值、传参、返回和字段访问。未标注的函数结果由编译器推导，部分旧式库接口保留动态槽。数值类型之间需要[显式转换](xyj-types.md#数字)。命令行 `main` 的形参只接受整数。全局引用可以先声明为 `global current: User;`，再在函数内赋值。

```text
import "std:text" as text;
struct User { name: String, visits: Int }
fun greet(u: User, prefix: String = "Hi "): String {
    u.visits++;
    return prefix + text.trim(u.name);
}
fun main() {
    let u = User(" Ada ", 0);
    assert(greet(u) == "Hi Ada");
    return u.visits;
}
```

结构体在函数前声明。构造时按字段顺序传入全部值。赋值与传参共享同一实例，`const` 限制名称重新绑定，仍可写字段。字符串使用 Unicode 码点数组，`+` 拼接并创建新字符串，`+=` 重新绑定。两个 `String` 之间，或一个 `String` 与动态值之间， `==`、`!=`、`assertEq`、`assertNe` 按内容比较。两侧类型都未知时仅比较槽值。动态数组请用 `assertArrayEq` 或 `arrayEquals`。字符串输入的 EOF 仍为 0。

### 自动回收

普通 XYJ 代码无需写 `free` 或 `using`。变量退出作用域后，编译器结束相应局部引用。分配空间不足时，运行时追踪存活的引用，回收不可达数组、临时字符串、结构体和引用环。外层仍保留的别名、调用者的参数、全局变量与容器中的引用会保活对象。所有存活对象及正在构造的结果须能同时放入堆中。

根入口正常返回后清空会话堆，返回给宿主的结果应为整数。故障时保留现场供调试。旧字节码和未启用 `MANAGE` 的汇编保留显式释放语义。请勿用整数运算伪造句柄。

- `alloc(n)` 分配长度为 n 的全零数组，返回句柄；
- `len(a)` 返回数组长度；
- `a.size` 返回数组元素数，`text.length` 返回字符串的 Unicode 码点数，例如 `"A🌍".length` 为 2。两者只读。类型未知时可用 `len`。结构体同名字段仍按字段定义读写。
- `a[i]` 读取元素，`a[i] = value;` 写入元素；
- `free(a);` 释放数组；
- `readlnOrNull()` 返回 `String?`，输入结束返回 `null`，空行返回空字符串。参见[可空引用](xyj-types.md#可空引用)。
- `readln()` 读取一行，返回码点数组句柄；输入结束返回 0，空行返回长度为 0 的有效数组；
- `writeln(a);` 按 Unicode 码点输出文本，`print(n);` 输出整数；
- 字符串字面量一般创建新的托管码点数组；
- 数组元素保存整数或数组句柄，`free` 只释放外层数组，不会递归释放嵌套数组。

如果选择显式提前释放，请遵守以下规则。

- 一个数组应只释放一次；
- `free(0)` 会报错，表示 EOF 的 0 不应交给 `free`；
- 使用 `using` 可以自动释放本作用域拥有的句柄；
- `using` 声明的名称只读（不能重新赋值），但元素仍可修改；
- `using` 只释放自己拥有的外层数组，不处理经其他名称传递的句柄。

## 4. 声明和赋值

### 4.1 局部变量

```text
let x = 1;             // 可修改的块级变量
const y = x + 1;       // 局部只读变量，可用运行时表达式初始化
using line = readln(); // 只读并自动释放的变量
```

同一条局部声明可以用逗号分隔多项，每项必须有初值。从左到右求值，后项可以使用前项。独立的 `{ ... }` 可用于缩短变量的生存期。

```text
let start = 1, end = start + 4;
{
    using left = [start], right = [end];
    print(right[0] - left[0]);
} // 先释放 right，再释放 left
```

每个 `using` 项可单独指定 `with`。整个声明组遵守相同的作用域和槽位上限。

变量作用域为块级，内层允许同名遮蔽。局部 `const` 与顶层 `const` 不同：局部 `const` 在运行时求值，占一个局部槽位；顶层 `const` 在编译时求值，不占全局槽位。

`using` 可以在声明末尾指定清理函数：

```text
using x = expr with cleanupFn;
```

离开作用域、`return`、`break` 或 `continue` 时，编译器按逆序释放本次退出的作用域中的 `using` 变量。清理函数接收被管理的句柄这一个参数，返回值被丢弃；可省略，未指定时使用 `FREE`。

### 4.2 全局变量

```text
global calls;
global offset = -1;
```

`global` 和顶层 `const` 必须位于 `import` 之后、函数之前。所有模块合计最多 256 个全局槽位。未指定初值时为 0；显式初值必须是编译期常量表达式。每次运行和每个测试用例都会重新初始化全局变量。

### 4.3 顶层常量

```text
const WIDTH = 8;
const MASK = (1 << WIDTH) - 1;
```

顶层常量在编译时求值，可以引用后面声明或从其他模块导入的常量；循环引用、除零和未知名称会报错。常量在引用处直接折叠成 `PUSH`，不占全局槽位。

### 4.4 赋值和复合赋值

局部变量、全局变量和数组元素支持：

```text
x = expr;
x += expr;  x -= expr;  x *= expr;  x /= expr;  x %= expr;
x &= expr;  x |= expr;  x ^= expr;  x <<= expr; x >>= expr; x >>>= expr;
x++;        x--;
```

复合赋值和自增/自减只作为语句或 `for` 更新部分使用，不产生表达式结果。数组元素的复合赋值会保留原句柄和下标，即使右侧调用函数：

```text
values[next()] += compute();
```

`next()` 只调用一次，读取旧元素后求值右侧并写回原位置。

## 5. 表达式

### 5.1 优先级和结合性

从高到低：

| 优先级 | 运算符 | 结合性/说明 |
| --- | --- | --- |
| 1 | `()`、`a[i]`、函数调用 | 后缀 |
| 2 | `-`、`!`、`~` | 一元前缀，从右向左 |
| 3 | `*`、`/`、`%` | 左到右 |
| 4 | `+`、`-` | 左到右 |
| 5 | `<<`、`>>`、`>>>` | 左到右 |
| 6 | `<`、`<=`、`>`、`>=`、`in`、`!in` | 左到右，结果为 Bool |
| 7 | `==`、`!=` | 左到右，结果为 0/1 |
| 8 | `&` | 左到右 |
| 9 | `^` | 左到右 |
| 10 | `\|` | 左到右 |
| 11 | `&&` | 左到右，短路 |
| 12 | `\|\|` | 左到右，短路 |
| 13 | `value ?: fallback` | 右结合，引用缺失时才计算备用值 |
| 13 | `cond ? a : b` | 右结合，只求值选中的分支 |

`!` 和 `~` 作用在一元操作数上，`-` 会特殊处理 `-2147483648`。`&&`、`||` 短路并返回 0/1。`a || b ? x : y` 解释为 `(a || b) ? x : y`。

#### 安全访问和空值合并

```kotlin
val name = readln() ?: "guest"
val line = readln()
val length = line?.length ?: -1
val hasText = line?.isNotEmpty() ?: false
```

- `?:` 左侧支持 String、数组和记录类型，按句柄是否为 0 判断。空字符串和空数组都有有效句柄。整数 0 和布尔值 false 不能直接用作合并条件。
- `?.` 在访问前检查接收者。可以连续使用，例如 `box?.text?.length ?: -1`。任一受保护的接收者缺失时跳过后续访问。普通点号仍要求有效接收者，数组越界等错误照常报告。
- 安全访问链末尾必须写 `?:` 和同类型备用表达式。若最终结果本身是零句柄，也会使用备用值。有效的标量结果 0 和 false 会保留。
- 左侧只求值一次。备用表达式只在缺失时执行，连续合并从右侧结合。参与其他计算时可用括号明确范围，例如 `(line?.length ?: 0) + 1`。详见[输入示例](../examples/input/README.md)。

#### 范围和成员判断

```kotlin
fun main() {
    val values = arrayOf(3, 5, 8)
    val index = 2
    if (index in values.indices) { println(values[index]) }
    assert(5 in values && 6 !in values)
    assert("Ada" in arrayOf("Lin", "Ada"))
    assert('🌍' in "A🌍")
    assert('7' in '0'..'9')
    assert(9 in 10 downTo 1 && 10 !in 0 until 10)
}
```

- `a..b` 包含两端，`a..<b` 和 `a until b` 不含上界，`a downTo b` 递减且包含两端。表达式中的空区间不包含任何值。区间判断使用 Int 比较，不构造数组。步长 `step` 只用于循环。
- 左侧值、起点和终点按顺序各计算一次。可用 `&&` 和 `||` 短路跳过整个判断。
- `i in a.indices` 判断下标是否有效，适用于数组和字符串。字符串按 Unicode 码点计数。
- `x in items` 按顺序查找数组元素，遇到首个相等值就停止，比较规则与 `==` 相同。字符串既支持单个码点判断，也支持子串判断。例如 `'🌍' in text`、`"🌍abc" !in text` 和 `when (part) { in text -> 1; else -> 0 }`。空串是任何字符串的子串，两个操作数从左到右各求值一次。
- 顶层常量和调试器的只读表达式支持整数区间，调试器还可以检查已分配对象的 `.indices`。

### 5.2 整数运算

所有整数按有符号 32 位处理，溢出按二进制补码回绕：

- `/` 向零截断，`%` 余数符号随被除数；
- 除数为 0 时抛出运行时错误；
- 移位量取低 5 位；
- `>>>` 是无符号右移；
- 比较运算按有符号整数比较，结果为 1 或 0；
- 条件表达式使用 `Bool`。整数请显式比较，例如 `n != 0`。

### 5.3 特殊表达式

- `len("文本")` 在编译时折叠为码点数量；
- `writeln("文本")` 会创建临时数组，输出后由编译器释放；
- `readln()`、`argc()`、`arg(i)` 是内置输入/参数函数；
- `assert`、`assertEq`、`assertNe`、`assertArrayEq` 用于断言；
- 用户函数和标准库函数可以自由调用；有返回值的调用若作为独立语句，返回值会被丢弃。

## 6. 控制流

### 6.1 条件

```text
if (condition) { ... } else if (other) { ... } else { ... }
```

条件语句必须写花括号，`else` 可省略。条件作为值使用时，两边各写一个表达式，必须提供 `else`。只求值被选中的一侧。要求条件为 `Bool`，两个分支的值类型一致。

```kotlin
fun divide(n: Int, d: Int) = if (d == 0) 0 else n / d
fun sign(n: Int) = if (n < 0) -1 else if (n > 0) 1 else 0
```

#### 用 `when` 选择一个值

```kotlin
fun points(letter: String) = when (letter) {
    "S", "A" -> 3
    "B" -> 2
    "C" -> 1
    else -> 0
}

fun sign(n: Int) = when {
    n < 0 -> -1
    n > 0 -> 1
    else -> 0
}
```

- `when (x)` 只计算一次 `x`。按书写顺序用 `==` 的规则匹配各个值，字符串按内容比较。逗号分隔的值共享同一个结果。命中后跳过后续匹配和其他结果。
- 分支可写 `in 1..limit`、`!in values.indices` 或 `in arrayOf(4, 5)`。支持运行时边界，重叠时采用第一个匹配项。编译器会报告可静态确定的空整数区间，例如 `in 2..<2`。
- `when { ... }` 按顺序检查条件，要求每个条件为 `Bool`。适合动态边界或组合条件。
- 每个 `->` 后接一个表达式。分支用换行或分号分隔，最后必须写 `else -> 值`。要求各分支结果类型一致。需要执行多条语句时可用 `switch`。

完整示例见 [main.xyj](../examples/main.xyj)。

### 6.2 循环

传统 `for` 的初始化区可以写一组声明或一组赋值，更新区可以写多条赋值或自增、自减。各项从左到右执行。`continue` 进入更新区，`break` 跳过更新区。

```text
for (let i = 0, j = 9; i < j; i++, j--) { print(j - i); }
```

```text
while (condition) { ... }

do {
    ...
} while (condition);

for (let i = 0; i < n; i++) { ... }
for (; condition; ) { ... }
for (item in array) { ... }
for ((index, item) in array) { ... }
for (i in 1..10 step 2) { ... }
for (const item in array) { ... }
for (let item in text) { ... }
for (const index, item in array) { ... }
for (const i in 1 .. 10) { ... }
for (const i in 0 ..< 10) { ... }
for (const i in 10 .. 1 step -2) { ... }
```

- `while` 先判断后执行，`do ... while` 至少执行一次。两者的循环体均使用花括号。
- 省略遍历声明关键字时，元素和下标都只读。`for ((i, x) in a)` 与 `for (const i, x in a)` 等价。需要修改元素副本时写 `for (var x in a)`。
- 三段的 `for` 中初始化、条件、更新都可以省略；初始化可以声明变量或赋值；`continue` 会先执行更新再判断条件；
- 区间 `a .. b` 是闭区间，`a ..< b` 是左闭右开区间；边界和步长从左到右各计算一次；方向不匹配时循环为空，步长为 0 会断言失败，跨 32 位溢出时停止；
- `for (const item in expr)` 只在进入时求值一次表达式，之后每轮读取当前元素；字符串按 Unicode 码点遍历；`let item` 修改的是元素副本；`const index, item` 提供从 0 开始的下标。

`break` 退出最近的循环或 `switch`；`continue` 进入最近的循环下一轮。经过 `using` 作用域时，离开路径上的数组会自动释放。

### 6.3 `switch`

```text
switch (n) {
    case -1, 0 ..< 10: return 10;
    case 10 .. 19:
    case 99: return 20;
    default: return -1;
}
```

- 选择表达式只求值一次；
- 每个分支可以混用单值标签和区间标签，用逗号分隔，也可以连续写多个 `case` 共享分支；
- `a .. b` 匹配 `a <= n && n <= b`，`a ..< b` 匹配 `a <= n && n < b`。按有符号 32 位整数比较，字符按 Unicode 码点匹配；
- 单值和区间端点必须是编译期常量表达式，可以使用顶层常量、整数、字符、布尔值、`len("...")` 和常量运算。区间不接受 `step`；
- 闭区间要求 `a <= b`，左闭右开区间要求 `a < b`。`3 .. 3` 只匹配 3，`3 ..< 3` 会报错；
- 同一 `switch` 内每个值只能被一个标签覆盖，即使标签共享分支也一样。`case 0 ..< 10, 10:` 合法，`case 0 .. 10, 10:` 会报重复值 10；
- 每个分支有独立作用域，执行完自动退出，不会隐式贯穿到下一个分支；
- `default` 可选，必须是最后一个分支；
- 带 `default` 且所有分支都返回、没有 `break` 的 `switch` 可以让所在函数满足返回检查。

## 7. 函数和模块

### 7.1 函数

`fun greet(name: String) = "Hi " + name` 这样的表达式函数可以在省略返回标注时推导结果类型。调用者即使写在函数定义之前，`println(greet("Ada"))` 也会输出文本。若块体函数返回文本，建议显式标注 `: String`。

Lambda 可以用花括号包住单个表达式。形参类型可由 `Fn` 或 `tabulate` 推导。单参数类型已知时可用 `it`，也可用 `->` 自行命名。

```kotlin
fun transform(x: Int, f: Fn<Int, Int>) = f(x)
fun main() {
    val add: Fn<Int, Int, Int> = { a, b -> a + b }
    val twice = { x: Int -> x * 2 }
    val values = tabulate(3) { i -> twice(i) }
    return transform(values[2]) { add(it, 38) }
}
```

声明的最后一个参数为 `Fn` 时，Lambda 可紧接在调用的右括号后，左花括号与右括号写在同一行。只有一个函数参数时可写成 `call { 42 }`。显式无参写法为 `{ -> 42 }`。捕获规则与原先的 `lambda(x: Int) => x * 2` 相同，见[类型检查与闭包](xyj-types.md#数组闭包和高阶函数)。

```text
fun add(a, b) {
    return a + b;
}
```

显式标注结果类型或有返回值的块函数须保证每条路径都返回。只计算一个表达式时可以用 `= 表达式;` 作为函数体，等价于在块中返回该表达式。两种形式都支持递归、前向调用和跨模块调用。

```text
const FACTOR = 2;
fun scale(const x, factor = FACTOR, offset = 0,) = x * factor + offset;

fun main() {
    assertEq(14, scale(7));
    assertEq(21, scale(7, 3));
    assertEq(15, scale(7, offset = 1));
    return scale(offset = 1, x = 7, factor = 3,);
}
```

- 参数默认可修改。写成 `const x` 后不能给名称赋值或自增，但仍可修改数组元素。
- 从第一个默认参数起，后续参数都必须有默认值。纯位置调用只能从末尾省略。用 `scale(7, offset = 1)` 可以跳过中间的默认值。不能用空项跳过参数。
- 普通函数、泛型函数、导入的函数以及 `class` 和 `struct` 构造调用都支持 `名称 = 表达式`。位置实参必须放在命名实参之前，最后一个函数参数仍可使用尾随闭包。每个必填项都要提供，同一参数不能重复指定。构造时所有字段都要提供。函数值的 `Fn` 类型不保存形参名称，请按位置调用。
- 显式实参按调用处的书写顺序各求值一次，然后依次求出省略的默认值。形参改名时，按名称调用该函数的源码也需要更新。参见[收据示例](../examples/named/README.md)。
- 默认值可以使用前面的形参、全局值、函数调用、数组与字符串。调用时只对省略的项从左到右求值，每次调用重新创建数组。例子 `fun next(x, y=x+1)=y;`。不能读取调用方的局部变量。简单常量仍可在编译期折叠。
- 非空参数列表可以有一个尾逗号，包括函数声明、调用和内置命令。`f(,)` 和 `f(x,,)` 都不合法。
- `main` 不能被调用、不能出现在导入模块中，也不能声明默认参数。测试入口仍须无参。`using ... with` 清理函数必须恰好声明一个参数。
- [成绩统计](../examples/main.xyj) 同时演示默认参数、泛型和表达式函数体。

### 7.2 导入

源码扩展名为 `.xyj`。直接调用标准库公开函数时，编译器按需加载模块。已有同名声明优先，显式别名可以指定要使用的库函数。

点分路径从入口文件所在目录解析。即使导入语句写在 [Ledger](../examples/ledger/README.md) 的 `io/report.xyj`，解析基准仍是 `ledger/`。

| 导入 | 在当前文件中使用 |
| --- | --- |
| `import core.money` | `money.parse("12.34")` |
| `import core.money as cash` | `cash.format(1234L)` |
| `import core.calendar.validDate` | `validDate("2026-05-01")` |
| `import core.money.format as formatMoney` | `formatMoney(1234L)` |
| `import core.book.Totals` | `val totals: Totals = Totals(0L, 0L, 0)` |

完整的模块文件优先。例如 `import core.money.format` 先查找 `core/money/format.xyj`，找不到时再从 `core/money.xyj` 导入公开成员 `format`。如果两者都存在，可用 `import core.money` 后调用 `money.format(...)`。按名导入支持函数、结构体、枚举、常量和全局变量，遇到同名导入或本文件同名顶层声明时请用 `as` 改名。多个路径指向同一实际文件时，编译器只加载一次，别名仅在导入方有效。循环引用的诊断会显示从入口开始的引用链。

```kotlin
fun main() {
    val numbers = arrayOf(1, 2, 3)
    val doubled = map(numbers) { it * 2 }
    println(sum(doubled))
    return doubled.size
}
```

`arrayOf(1, 2, 3)` 和 `[1, 2, 3]` 等价。`val` 和 `var` 也会保留可推导的数组元素类型，供后续 Lambda 使用。`println()` 输出空行，`println(value)` 支持 String、Bool、Int、Long 和 Float。旧式函数的动态返回值默认按整数输出，输出动态文本时可以使用 `writeln`。

```text
import "std:array";
import "lib/numbers.xyj";
```

- `import` 必须位于文件最前面；
- 引号包围的本地路径相对于当前文件解析，目标必须是以 `.xyj` 结尾的普通文件，并且位于入口文件所在目录或其子目录内；
- 允许嵌套导入，同一文件只加载一次；
- 循环导入、超过嵌套限制、非法路径和同名函数会报错；
- `import "lib/a.xyj" as a;` 通过 `a.run()`、`a.LIMIT` 或 `a.Point` 访问模块成员。别名在导入文件内有效。同一文件可用多个别名，共享同一份全局状态。未取别名的导入仍会把名称加入共享空间，包括依赖中的普通导入。只有入口文件可以声明 `main`。
- `import "pkg:demo" as d` 从入口目录的 `xyj.lock` 解析本地依赖并核对内容，详见[离线依赖](xyj-types.md#可见性和离线依赖)。
- 内置模块使用 `std:` 前缀，从运行包资源 `/vmp/stdlib/` 加载；字符串编译和标准输入不接受本地磁盘导入；
- 编译后的 `.vmp` 已包含所有导入模块的指令，运行时不依赖源码。

## 8. 测试函数

以 `test_` 开头且位于入口文件中的函数会被 `vmp test` 收集：

```text
fun test_add() {
    assertEq(42, 20 + 22);
    return;
}
```

测试函数不能带参数，名称 `test_` 后至少还有一个字符。测试文件可以没有 `main`。返回 0 表示成功，非零返回值或运行时异常表示失败。测试用例在独立会话中运行，每个用例重新初始化全局变量、堆和执行预算。

用 `vmp test --list examples` 查看入口，`vmp test --exact test_grades examples/main.xyj` 按名称执行单个测试。`debug --test` 也接受测试名。参见[完整示例](examples.md)。

## 9. 当前实现限制

| 项目 | 限制 |
| --- | --- |
| 局部变量槽位 | 每个函数最多 256 个活动槽位，包含参数 |
| 全局槽位 | 256 个，索引 0–255 |
| 常量表达式嵌套深度 | 128 |
| 语法嵌套深度 | 128 |
| 导入嵌套深度 | 128 层活动导入 |
| 数组长度/堆 | 由运行时的 `--heap-size` / `heapSize` 限制；每个数组占用长度 + 1 个槽位 |
| 执行步数 | 由 `--max-steps` / `maxSteps` 限制 |
| 数据栈 | 由 `--stack-size` / `stackCapacity` 限制 |
| 调用深度 | 由 `--max-depth` / `maxCallDepth` 限制 |

语法错误通常带源文件、行号和列号；运行时错误包括断言失败、除零、栈溢出/下溢、局部变量越界、数组句柄无效、下标越界、非法 Unicode 和资源耗尽。

## 带构造参数的数据类

在函数之前声明数据类，参数按声明顺序传入。字段必须标注类型和 `val` 或 `var`。末尾可保留逗号。

```xyj
class Counter<T>(val key: T, var count: Int)
class Group(val item: Counter<Int>)

fun main() {
    val group = Group(Counter(7, 1))
    group.item.count += 34
    return group.item.key + group.item.count
}
```

结果为 42。`val` 只禁止重新绑定字段，引用对象内部的可写字段和数组元素仍能修改。`group.item = ...` 和 `group.item.key++` 在编译期报错。类可以从其他文件导入，支持泛型，沿用结构体的字段布局和句柄语义。现有 `struct` 字段仍然可写。类可以在主构造参数之后声明实例方法。

### 实例方法和绑定方法引用

```xyj
class Meter(var value: Int) {
    fun add(amount: Int = 1): Meter {
        this.value += amount
        return this
    }

    fun double(): Meter = this.add(this.value)
    fun read(): Int = this.value
}

fun main(): Int {
    var meter = Meter(20)
    val read = meter.read
    meter.add().double()
    meter = Meter(0)
    return read()
}
```

结果为 42。取出 `meter.read` 时只计算一次接收者，并保留这个实例。之后修改该实例的字段会反映在回调结果里，重新绑定变量不会改变回调指向。函数值按完整位置参数列表调用，省略默认参数或使用具名参数时请直接调用方法。

- 方法体用 `this.field` 和 `this.method()` 访问当前实例。不能给 `this` 重新赋值。可以写块体或表达式体，递归方法需声明返回类型。
- 编译器按接收者的静态类型解析方法。不同类可以使用同名方法，同一类的方法名须唯一且不能与字段重名。当前不支持继承、重载和自动生成的值相等比较。
- 类的类型参数在方法内有效。方法可以用 `fun map<R>(f: (T) -> R): R = f(this.item)` 引入额外类型参数。直接调用时先根据实例确定类参数，再从实参推断其余参数。取绑定引用时，所有类型参数都必须能从实例确定。
- 可空对象可以用 `meter?.read() ?: 0`。接收者为空时跳过调用和实参求值。跨模块导入类后即可调用方法，见[购物车](../examples/cart/README.md)。
- 直接调用复用现有函数调用指令，实例占首个参数槽。只有取出绑定方法引用时才为它分配闭包。原有类字段布局和字节码格式不变。
