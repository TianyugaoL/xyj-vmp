# 同分保序排行榜

在仓库根目录运行以下命令。每个命令行参数是一个 `姓名=分数`，分数必须是有符号 32 位整数。带空格的姓名需要用引号括住。

```sh
vmp check --both examples/ranking/main.xyj
vmp run --quiet examples/ranking/main.xyj -- 甲=93 Ada=100 Bob=100 Kei=-8
vmp compile examples/ranking/main.xyj ranking.xyjar
vmp run --quiet ranking.xyjar -- 甲=93 Ada=100 Bob=100 Kei=-8
```

两种运行方式应输出相同的内容。

```text
range=-8..100 leaders=Ada, Bob
1. Ada 100
2. Bob 100
3. 甲 93
4. Kei -8
others=2
```

`sortedByDescending` 按分数降序，Ada 和 Bob 同分，仍保持参数顺序。序号表示输出位置。`minMaxOf` 返回两个极值，`span` 按最高分切分前缀，`val (name, score) = player` 按字段顺序提取姓名和分数。

没有参数时输出 `No players`。空姓名、额外的等号、非整数或溢出会在排名前报告第一个无效参数，例如 `Ada=20 Bob=oops` 输出 `Invalid entry 2`，程序返回值为 1。去掉 `--quiet` 可查看入口返回值。

详见[局部解构](../../docs/xyj-types.md#局部解构声明)和[排序与分组](../../docs/xyj-types.md#排序与分组)。
