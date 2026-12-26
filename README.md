# VMP 与 XYJ

VMP 是 Kotlin/JVM 实现的栈式虚拟机。XYJ 源码使用 `.xyj` 扩展名，用 `fun` 声明函数。编译器自动检查类型，标准库按需加载。

## 准备运行环境

使用 JDK 17。在源码目录先执行一次 `installDist`，修改 Kotlin、Java 或打包资源后重新执行。根目录的 `vmp.bat` 会调用已安装的启动器。

| 环境 | 构建 | 查看版本 |
| --- | --- | --- |
| Windows PowerShell | `.\gradlew.bat installDist --max-workers=1` | `.\vmp.bat --version` |
| Linux 源码目录 | `sh gradlew installDist --max-workers=1` | `./build/install/vmp/bin/vmp --version` |
| Linux 发行包 | 解压后进入 `vmp/` | `./bin/vmp --version` |

下文 PowerShell 命令从仓库根目录运行。Linux 用户将 `.\vmp.bat` 换成表中的启动器。文档中的 `vmp` 简写假定启动器所在目录已加入 PATH。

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

## 多文件项目

[Ledger 账本](examples/ledger/README.md) 读取 CSV 交易，按月份和分类计算收支，并导出报表。入口使用 `import core.money` 引用金额模块。项目内的其他模块也可以直接使用相同路径。

```powershell
.\vmp.bat run --quiet --input examples/ledger/transactions.csv examples/ledger/main.xyj -- 2026-05
.\vmp.bat test --check-heap examples/ledger
```

## 查看字节码文件大小

```powershell
.\vmp.bat compile -O1 examples/main.xyj build/main.vmp
.\vmp.bat inspect build/main.vmp
.\vmp.bat verify build/main.vmp
.\vmp.bat disassemble --bytes build/main.vmp
.\vmp.bat run --verify build/main.vmp
```

`compile` 需要源文件和输出文件两个路径。`-O0` 关闭优化，`-O1` 开启优化。新文件统一写入 v3，常用指令采用单字节短码，其他指令按需携带变长操作数。可读取 v1 和 v2，重新写入时使用 v3。`disassemble --bytes` 直接解析文件，显示偏移、原始字节与逻辑地址。`run --trace` 在运行失败时附上调用栈。逐步查看执行过程请用 `debug`。

## 检查与排错

- `check` 加载并检查输入，`verify` 额外分析操作数栈高度与调用约定。`run --verify` 通过验证后才打开程序输入输出。
- `run --stats` 将执行计数写到标准错误。需要限制资源时使用 `run --sandbox`，默认上限为 1,000 万步、65,536 个栈槽、8,192 层调用和 1,048,576 个堆槽。该选项不提供进程隔离。
- `debug` 和开启覆盖率的源码运行默认用 `-O0`，其他源码命令默认用 `-O1`。已编译的 `.vmp` 保留生成时的优化结果。
- `test --check-heap examples` 递归运行成绩统计和账本共 7 个测试。`test --exact test_loops examples/main.xyj` 只执行循环测试。

## 常用工具

| 任务 | 命令 |
| --- | --- |
| 查看免导入函数 | `vmp stdlib --defaults` |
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

## 构建与验收

在 Linux 源码目录执行 `sh gradlew test --max-workers=1` 运行 JVM 回归测试。`sh gradlew linuxTar --max-workers=1` 在 `build/distributions/` 生成归档。需要连同测试、解包检查和校验和一起验收时，安装 Python 3 后执行 `sh gradlew verifyLinux --max-workers=1`。参见[项目结构](docs/PROJECT_STRUCTURE.md)。
