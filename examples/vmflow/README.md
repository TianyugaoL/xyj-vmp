# VMFlow

VMFlow 是用 XYJ 编写的静态控制流分析器。Kotlin 端负责解码字节码，XYJ 端从标准输入读取反汇编清单，检查格式、划分基本块、查找不可达代码，并能导出 Graphviz DOT。分析过程不执行目标程序。

## Windows 快速开始

在仓库根目录用 JDK 17 和 PowerShell 执行以下命令。

```powershell
.\gradlew.bat installDist vmflow --max-workers=1
$vm = ".\build\install\vmp\bin\vmp.bat"
$app = "build/distributions/vmflow.xyjar"
$sample = "examples/vmflow/sample.vmasm"
& $vm disassemble $sample | & $vm run --quiet $app
& $vm disassemble $sample | & $vm run --quiet $app -- path 12
& $vm disassemble $sample | & $vm run --quiet $app -- dot | Set-Content -Encoding ascii flow.dot
```

第一条分析命令应输出

```text
instructions=7 blocks=5 reachable=6 unreachable=1
branches=2 backward=1 calls=0 indirect=0
opcodes=6 mostFrequent=PUSH count=2
unreachable pc=10..10
```

样例在 pc 8 无条件跳回 pc 2，跳过了 pc 10 的 `PUSH 99`。第二条命令给出到 pc 12 的最短静态路径 `0 → 2 → 4 → 12`。第三条写出控制流图。已安装 Graphviz 时可用 `dot -Tsvg flow.dot -o flow.svg` 渲染，灰色表示不可达块，虚线表示间接调用关系。

## Linux 发行包

在解压出的 vmp 目录直接使用随包提供的程序。以下命令依次分析账本、分析 VMFlow 自己，以及执行 XYJ 测试。

```sh
app=examples/vmflow/vmflow.xyjar
bin/vmp disassemble examples/ledger/main.xyj | bin/vmp run --quiet "$app"
bin/vmp disassemble "$app" | bin/vmp run --quiet "$app"
bin/vmp test --check-heap examples/vmflow/main.xyj
```

自行构建可用 `bin/vmp compile examples/vmflow/main.xyj myflow.xyjar`，输出文件须不存在。把左侧目标替换成自己的 `.xyj`、`.vmasm`、`.vmp` 或 `.xyjar` 即可。要比较优化效果，可分别用 `disassemble -O0` 和 `disassemble -O1` 读取同一个源码入口。

## 分析规则

- [入口](main.xyj) 接受默认的 `report`、`path PC` 或 `dot`。使用普通 `disassemble`，不要传 `--bytes`。输入从 pc 0 开始，每条占两个字，字段之间一个空格。出错时打印原因并返回 VM 值 -1。`--quiet` 隐藏这个返回值。
- [解析器](core/parser.xyj) 使用[操作码表](core/catalog.xyj)检查指令名称、操作数个数、整数格式、索引和参数数量边界。读取完整清单后检查跳转目标和地址对齐。完整栈检查请用 `vmp verify`。
- [控制流分析](core/graph.xyj) 使用队列广度优先遍历，第一次到达时记录前驱。直接调用同时保留被调入口和返回后的下一条指令。间接调用按参数数目加一个闭包环境槽匹配所有候选 ENTER。每组候选只展开一次。
- [报告](report.xyj) 按整份清单统计静态频次和向低地址或自身跳转的分支。条件跳转保留两条边，不求解条件值。路径按指令边数最短，可能包含实际运行中不会走到的分支。频次不代表运行时耗时。

## 更新指令表

在源码仓库修改 Kotlin 的 `VmCode` 后，运行 `.\gradlew.bat updateVmflowCatalog --max-workers=1` 重新生成 `core/catalog.xyj`，Linux 下使用 `sh gradlew updateVmflowCatalog --max-workers=1`。将生成文件随指令定义一起提交。测试会比较生成结果与仓库内容。新增控制流指令时还需核对解析器中的边和基本块规则。
