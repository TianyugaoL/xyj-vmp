# 标准库说明

XYJ 提供 7 个内置模块，源码位于 `src/main/resources/vmp/stdlib/`，运行时被打包进 JAR。公开函数可直接调用，编译器按需加载模块及其依赖。标准库代码与用户脚本使用相同的步数、栈和堆配额。

运行 `vmp stdlib --defaults` 查看默认可用的名称。可以直接写 `map(arrayOf(1, 2, 3)) { it * it }` 或 `println(max(10, 20))`。自己声明的同名函数优先。需要同时使用库函数时，写 `import "std:math" as math` 后调用 `math.max(10, 20)`。下划线开头的内部函数不参与自动导入。部分底层接口保留动态类型。

标准库不会自动释放调用者传入的数组（`freeParts` 是显式释放辅助函数）。在新编译的 XYJ 中，返回的新数组、嵌套数组和集合都由托管堆回收，普通调用无需配对释放。显式清理函数适用于需要提前释放的旧代码。`std:text` 会导入 `std:array`；`std:csv` 会导入 `std:text` 和 `std:deque`。

## 查询函数签名

```sh
vmp stdlib
vmp stdlib --defaults
vmp stdlib std:functional
vmp stdlib --find count
```

按顺序可以列出内置模块、免导入名称、指定模块的公开签名，再跨模块搜索。搜索 `count` 会同时找到 `std:array` 的 `count(a, value)` 和 `std:functional` 的 `countWhere`。前者按值比较，后者接收判断函数。两种调用的区别见下表。

## `std:functional`

在已知元素类型的数组上，可以连续调用 `map`、`mapIndexed`、`filter`、`fold`、`any`、`all`、`count` 和 `sumOf`。`Array<Int>` 还支持 `sum()`。每次点调用只计算一次左边的表达式。点调用使用标准库函数，普通函数调用优先使用自己声明的同名函数。

```kotlin
fun main() {
    val scores = arrayOf(45, 60, 90)
    val passing = scores.filter { it >= 60 }
    assertEq(2, passing.count())
    assertEq(150, passing.sumOf { it })
    assertArrayEq(arrayOf(60, 91), passing.mapIndexed { i, n -> n + i })
}
```

`filter` 按原顺序返回新数组，每个元素只判断一次。`mapIndexed` 的两个参数依次是从零开始的下标和元素。`sumOf` 要求选择函数返回 `Int`，空数组的结果是 0。

| 写法 | 含义 |
| --- | --- |
| `scores.count()` | 数组长度。字符串按 Unicode 码点计数 |
| `scores.count { it >= 60 }` | 统计满足条件的元素个数，等价于 `countWhere(scores) { it >= 60 }` |
| `count(scores, 60)` | 统计值 60 出现的次数 |
| `scores.isEmpty()`、`scores.isNotEmpty()` | 判断数组或字符串是否为空、是否非空 |

`map(items, transform)` 按顺序构造新数组，`fold(items, initial, combine)` 从左到右累积。`any(items, predicate)` 遇到真即返回真，空数组为假。`all(items, predicate)` 遇到假即返回假，空数组为真。参见 [main.xyj](../examples/main.xyj)。

## 1. `std:math`

纯整数运算模块，不分配数组。

| 函数 | 行为 |
| --- | --- |
| `min(a, b)`、`max(a, b)` | 返回较小值或较大值 |
| `clamp(x, low, high)` | 把 `x` 限制到 `[low, high]`；`low > high` 断言失败 |
| `sign(x)` | 返回 −1、0 或 1 |
| `abs(x)` | 返回绝对值；`Int.MIN_VALUE` 无法在 32 位有符号整数中取正，断言失败 |
| `gcd(a, b)` | 返回非负最大公约数，负数按绝对值处理 |
| `pow(base, exponent)` | 非负整数次幂，采用平方求幂，溢出按 32 位回绕；负指数断言失败 |
| `intSqrt(x)` | 非负整数的平方根向下取整 |
| `popcount(x)` | 返回 32 位二进制中 1 的个数 |

## 2. `std:array`

数组操作模块。数组是句柄，以下函数中“复制”都是浅复制（元素若是句柄，仍然指向同一对象）。

| 函数 | 行为与限制 |
| --- | --- |
| `slice(a, begin, end)` | 返回 `[begin, end)` 的新数组；要求 `0 <= begin <= end <= len(a)` |
| `copy(a)` | 返回 `slice(a, 0, len(a))` |
| `copyInto(dst, offset, src, begin, end)` | 将 `src[begin, end)` 复制到 `dst[offset..]` 并返回 `dst`；允许同一数组内重叠复制 |
| `concat(a, b)` | 返回拼接后的新数组 |
| `sum(a)` | 返回全部元素之和，按 32 位回绕 |
| `count(a, value)` | 统计值出现的次数 |
| `indexOf(a, value)` | 返回首次出现的下标，找不到返回 −1 |
| `arrayEquals(a, b)` | 长度和所有对应元素都相等返回 1/真，否则 0/假 |
| `fill(a, value)` | 原地填充并返回 `a` |
| `reverseInPlace(a)` | 原地反转并返回 `a` |
| `sort(a)` | 原地按有符号整数升序排序并返回 `a`；实现为迭代堆排序 |
| `binarySearch(a, value)` | 在升序数组中返回首次匹配下标，找不到返回 −1；要求数组已经升序 |

`copyInto` 先检查源区间、目标偏移和容量；当 `dst == src` 且目标区间和源区间重叠时，按从右向左的方向复制，避免覆盖尚未读取的源元素。

## 3. `std:text`

Unicode 文本处理模块，导入 `std:array`。所有索引都是 Unicode 码点下标，不进行规范化。文本本质上是码点数组，因此内容比较使用 `arrayEquals`，而不是 `==`（`==` 比较的是整数句柄）。

| 函数 | 行为与限制 |
| --- | --- |
| `startsWith(text, prefix)`、`endsWith(text, suffix)` | 按码点比较前后缀，成立返回 1/真 |
| `find(text, part)` | 返回首次出现的码点下标；空串返回 0，找不到返回 −1 |
| `findFrom(text, part, start)` | 从 `start` 开始查找，返回原文本下标；`start` 必须在 `0..len(text)`，找不到返回 −1 |
| `contains(text, part)` | `find(text, part) >= 0` |
| `countMatches(text, part)` | 从左到右统计非重叠匹配次数；`part` 不能为空 |
| `replaceAll(text, part, replacement)` | 返回新文本；从左到右替换非重叠匹配，`part` 不能为空，`replacement` 可以为空 |
| `repeatText(text, times)` | 返回重复指定次数的新文本；次数不能为负，注意结果长度和堆上限 |
| `compareText(left, right)` | 按码点字典序比较，返回 −1、0 或 1 |
| `trim(text)` | 返回去掉两端 ASCII 空白的新文本 |
| `upperAscii(text)`、`lowerAscii(text)` | 只转换 ASCII 字母，其他码点保持不变，返回新文本 |
| `isInt(text)` | 判断是否为带可选正负号的完整十进制 32 位整数；不跳过空白 |
| `parseInt(text)` | 解析带可选正负号的十进制 Int；非法或越界时断言失败 |
| `toText(value)` | 把整数格式化为新文本，包含 `Int.MIN_VALUE` 等边界 |
| `split(text, separator)` | 按单个码点分隔符切分，返回字段数组；保留首尾空字段 |
| `join(parts, separator)` | 用单个码点分隔符把字段连接成新文本 |
| `freeParts(parts)` | 释放每个字段以及字段外层数组；不能传入重复句柄或已释放字段 |

注意 `split` 返回的每个字段都是独立数组，不能用一次 `free` 代替 `freeParts`。

## 4. `std:deque`

双端队列模块。队列对象本身是一个三元素数组：

```text
q = [buffer, head, size]
```

`buffer` 是实际存储数组，`head` 是逻辑队首在 buffer 中的下标，`size` 是当前元素数。元素可以是整数或数组句柄，队列只借用这些值，不负责释放元素指向的数组。

| 函数 | 行为 |
| --- | --- |
| `dequeNew(capacity)` | 创建指定初始容量（要求 `0..0x4000_0000`）的新队列；容量 0 时首次 push 分配 4 个槽位 |
| `dequeSize(q)`、`dequeCapacity(q)` | 当前元素数、缓冲区容量 |
| `dequeGet(q, index)` | 读取逻辑下标；越界断言失败 |
| `dequeSet(q, index, value)` | 写入并返回旧值 |
| `dequeFirst(q)`、`dequeLast(q)` | 读取队首/队尾，不改变队列 |
| `dequeReserve(q, capacity)` | 容量不足时按逻辑顺序复制到新缓冲区并释放旧缓冲区，返回新容量；不会缩小 |
| `dequePushBack(q, value)` | 队尾入队，返回新大小；满时按 `size * 2`（空时为 4）扩容 |
| `dequePushFront(q, value)` | 队首入队，返回新大小；同样按需扩容 |
| `dequePopFront(q)`、`dequePopBack(q)` | 弹出并返回队首/队尾；空队列断言失败 |
| `dequeToArray(q)` | 按逻辑顺序复制为新数组 |
| `dequeClear(q)` | 清空逻辑元素，保留缓冲区容量 |
| `dequeFree(q)` | 释放缓冲区和队列对象本身 |

队列通过取模运算在缓冲区中循环移动 `head`；扩容时先按逻辑顺序复制，再释放旧 buffer，避免下标错位。`std:csv` 也使用此队列。

## 5. `std:map`

整数/文本键映射模块，导入 `std:text`。映射对象是四元素数组：

```text
m = [table, liveCount, textKeys, occupiedSlots]
```

`table` 是一个扁平的整数数组，每个槽位占三个 word：

```text
table[slot*3 + 0] = state     // 0 空，1 占用，-1 已删除
table[slot*3 + 1] = key
table[slot*3 + 2] = value
```

- `mapNew()` 创建整数键映射；`textMapNew()` 创建文本键映射；
- 键表初始为 12 个 word（4 个槽位）；
- 整数键直接作为哈希，再与自身右移 16 位异或；文本键用 `hash = hash * 31 + codePoint`，文本比较使用 `arrayEquals`；
- 冲突使用线性探测；删除槽位写入 −1，探测时记录第一个可复用槽位，但不提前停止，保证删除后的冲突链仍然可查；
- 插入新键时，如果占用槽位数达到槽位容量的约 3/4（代码按 `len(table) / 4` 判断，其中 `len(table)` 是 word 数），触发重建；存活条目达到一半槽位时容量翻倍，否则只压缩删除槽位；
- 文本键在插入时由映射复制，删除/清空/销毁映射时释放。

| 函数 | 行为 |
| --- | --- |
| `mapSize(m)` | 存活条目数 |
| `mapHas(m, key)`、`mapGet(m, key, fallback)` | 存在性检查、读取（不存在返回 fallback） |
| `mapPut(m, key, value)` | 写入并返回写入的值 |
| `mapAdd(m, key, delta)` | 已存在则加上 delta，不存在则插入 delta，返回最终值 |
| `mapRemove(m, key)` | 删除条目；成功返回真，文本键会被释放 |
| `mapKeys(m)` | 返回键的快照数组；文本键会复制，快照在映射修改/销毁后仍有效 |
| `mapClear(m)` | 清空所有条目，保留表容量；文本键被释放 |
| `mapFree(m)` | 清空文本键（如有）并释放表和映射对象 |

`src/test/fixtures/unique.xyj` 使用文本键去重；`src/test/fixtures/csv-sum.xyj` 使用文本键累加并按首次出现顺序输出；`src/test/fixtures/tests/collections.xyj` 覆盖冲突、删除、扩容和键复制。

## 6. `std:csv`

CSV 解析与格式化模块，导入 `std:text` 和 `std:deque`。实现支持逗号分隔、双引号字段、双引号内双写 `""` 转义、字段内逗号和 CR/LF 换行；不支持 CSV 的其他扩展方言。

| 函数 | 行为 |
| --- | --- |
| `csvValid(text)` | 检查单条记录（可以包含引号字段）格式是否合法 |
| `csvParse(text)` | 解析单条完整记录，返回字段数组；空输入返回一个空字段，非法记录返回零长度数组 |
| `csvRead()` | 从标准输入读取一条记录，支持跨物理行的引号字段；EOF 返回 0，非法记录返回零长度数组 |
| `csvCursor()` | 新建行号游标。用 `using cursor = csvCursor();` 管理 |
| `csvNext(cursor)` | 同 `csvRead()`，同时更新游标 |
| `csvStartLine(cursor)` / `csvEndLine(cursor)` | 最近一条记录的起止物理行号，从 1 开始。初始为 0，EOF 保留上一次位置 |
| `csvBatch(cursor, limit)` | 读取至多 limit 条记录，要求正整数。遇到格式错误时把零字段行放在批末并立即返回。EOF 且无记录时返回空批次 |
| `csvFreeBatch(rows)` | 释放整批记录及字段，适合 `using rows = csvBatch(cursor, 32) with csvFreeBatch;` |
| `csvColumn(header, name)` | 在表头数组中按内容查找列下标；找不到返回 −1 |
| `csvQuote(text)` | 需要时返回加引号并转义后的新字段文本；不需要时返回副本 |
| `csvFormat(row)` | 把字段数组格式化成一条 CSV 文本；要求至少一个字段 |
| `csvWrite(row)` | 使用 `csvFormat` 格式化并写入标准输出 |

内部实现要点：

- 同一输入流从第一行开始使用同一个游标。若穿插 `readln()` 或 `csvRead()`，游标不会统计这些行。批次限制记录数，单条跨行记录仍须完整存入堆。批末格式错误可通过游标定位，若要逐条检查业务字段并获取行号，请用 `csvNext`。参见[成绩统计示例](../examples/grades/README.md)。
- `_csvScan(text, quoted)` 返回正数表示字段数，0 表示格式错误，−1 表示引号尚未闭合，允许继续读取下一行；
- `_csvDecode` 根据已校验的扫描结果构建字段数组，逐字段处理双引号转义；
- `_csvReadRest` 用双端队列保存第一行和后续行，直到引号闭合，再用 `join(..., '\n')` 拼接成完整记录；
- `csvParse` / `csvRead` 返回的字段和行数组归调用者所有，通常用 `using row = csvRead() with freeParts;` 管理；
- `csvFormat` 内部使用 `freeParts` 释放临时字段数组，返回字符串由托管堆管理。

`src/test/fixtures/csv-sum.xyj`、`src/test/fixtures/csv-select.xyj` 和 `src/test/fixtures/tests/csv.xyj` 展示列名查找、投影、汇总、引号往返、多行字段和非法记录处理。
