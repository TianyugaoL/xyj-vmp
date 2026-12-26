# Ledger · 月度收支账本

这是一个完全用 XYJ 编写的命令行工具。它逐条读取 CSV，按分类首次出现的顺序汇总交易次数、收入、支出和净额。所有交易应使用同一种货币。运行命令时以 VMP 仓库根目录为当前目录，Linux 发行包用户将 `.\vmp.bat` 换成 `./bin/vmp`。

## 查看五月报表

```powershell
.\vmp.bat run --quiet --verify --input examples/ledger/transactions.csv examples/ledger/main.xyj -- 2026-05
```

```csv
type,category,transactions,income,expense,net
category,Salary,1,5200.00,0.00,5200.00
category,"Food, groceries",2,2.10,82.35,-80.25
category,Transit,2,0.00,24.50,-24.50
total,,5,5202.10,106.85,5095.25
```

去掉末尾的 `-- 2026-05` 即可汇总全部月份。去掉 `--input` 及文件路径可以从标准输入读取。保留 `--quiet` 可避免在控制台报表末尾额外打印入口函数的返回值。

用 `.\vmp.bat test --list examples/ledger` 查看三个测试。`test_money` 检查金额，`test_calendar` 检查日期，`test_book` 检查分类汇总。核对完整报表时，运行上面的命令并比较 CSV 内容，尤其是带逗号的分类和最后一行合计。

## 使用自己的账单

参考 [transactions.csv](transactions.csv)，准备 UTF-8 无 BOM 的 CSV 文件。表头必须各有一个 `date`、`category` 和 `amount`，顺序不限，其他列会被忽略。

- 日期采用公历 `YYYY-MM-DD`。分类两端空白会被清理，不能为空。含逗号、双引号或换行的字段按 CSV 规则加引号。
- 正数计入收入，负数的绝对值计入支出，零金额也计一笔。退款作为正数录入。单笔最多两位小数，绝对值上限为 21,474,836.47，录入时不要写千位分隔符或货币符号。
- 单笔按整数分解析，汇总用 64 位整数分。月份筛选前会核验所有记录。无匹配交易时仅输出表头和零值合计。
- 发现错误时停止读取，输出首个错误及 CSV 记录号，表头为第 1 条。含换行的字段仍属于同一条记录。程序返回 -1，成功时返回计入报表的笔数。VMP 的程序返回值不会自动变成进程退出码。使用 `--output` 时错误文本也会写入目标文件，在自动化中应检查首行是否是报表表头。

## 编译、导出与测试

```powershell
.\vmp.bat compile -O1 examples/ledger/main.xyj ledger.vmp
.\vmp.bat run --verify --quiet --input examples/ledger/transactions.csv --output may.csv ledger.vmp -- 2026-05
.\vmp.bat test --check-heap examples/ledger
```

输出文件名请使用新路径。`--input` 与 `--output` 放在程序路径之前，月份作为文本参数放在 `--` 之后。编译会把所有依赖编进一个 v3 文件，运行时只需要 VMP、该文件和交易数据。

## 代码分工

| 文件 | 职责 |
| --- | --- |
| [main.xyj](main.xyj) | 参数、表头、记录校验、月份选择和三个自测 |
| [core/calendar.xyj](core/calendar.xyj) | 月份、日期、闰年校验 |
| [core/money.xyj](core/money.xyj) | 十进制金额解析和格式化 |
| [core/book.xyj](core/book.xyj) | 分类索引、首次出现顺序和合计 |
| [io/report.xyj](io/report.xyj) | 格式化并输出 CSV |

入口通过 `import core.money` 使用整个金额模块，并用 `import core.calendar.validDate` 直接导入日期校验函数。报表只导入用到的类型和函数。

```kotlin
import core.book.Ledger
import core.book.Totals
import core.book.lookup
import core.money.format as formatMoney
```

`formatMoney(1234L)` 和入口中的 `money.format(1234L)` 都返回 `"12.34"`，共用同一份实现。使用 LSP 时先打开入口，再打开报表，即可从 `formatMoney` 跳转到金额模块中的 `format` 声明。

更多示例见[单文件教程](../../docs/examples.md)。模块解析和编辑器设置分别见[语言参考](../../docs/vms-language.md)和[开发工具](../../docs/xyj-types.md)。
