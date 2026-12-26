# 用一个文件验证 XYJ

打开 [main.xyj](../examples/main.xyj)。它包含数据定义、可执行入口和四个测试，无需导入其他文件。以下命令假设 `vmp` 已在 PATH 中。Windows 项目根目录可改用 `.\vmp.bat`。

```sh
vmp run --verify examples/main.xyj
```

```text
Results
Ada: 95 (A)
Lin: 60 (B)
Kai: 46 (C)
Passed: 2/3
2
```

`students.map { adjust(it.score) }` 给每名学生加两分，`clamp` 限制成绩范围，`scores.count { it >= PASS }` 统计及格人数。`for ((i, student) in students)` 同时拿到下标和值。最后一行是 `main` 返回的及格人数。

## 一次运行全部测试

```sh
vmp test --check-heap examples/main.xyj
```

| 测试 | 验证内容 |
| --- | --- |
| `test_grades` | 枚举、`when` 的区间边界、默认参数、免导入数学函数 |
| `test_loops` | 数组与区间的 `in`、`!in` 判断，`indices`、`until`、`downTo`、`step`、泛型和递归 |
| `test_closures` | 捕获外部值、尾随 Lambda、`filter`、`mapIndexed`、`fold`、`sumOf` 和空数组 |
| `test_text_and_numbers` | Unicode 码点、字符串模板、Long 和 Float 转换 |

每个 `test_` 函数独立执行。只检查循环时使用 `vmp test --exact test_loops examples/main.xyj`。

只列出测试可用 `vmp test --list examples/main.xyj`。要从某个用例开始单步调试，运行 `vmp debug --test test_loops examples/main.xyj`。查看源码行覆盖情况可用 `vmp test --coverage examples/main.xyj`。

## 核对编译结果

```sh
vmp compile -O0 examples/main.xyj plain.vmp
vmp compile -O1 examples/main.xyj optimized.vmp
vmp inspect optimized.vmp
vmp run --verify plain.vmp
vmp run --verify optimized.vmp
```

两次运行的输出应与直接运行源码相同。用 `vmp disassemble --bytes optimized.vmp` 查看实际的变长编码和跳转目标。

## 继续练习多文件导入

[Ledger 账本](../examples/ledger/README.md) 演示从入口目录加载模块和从 CSV 读取数据。[VMFlow](../examples/vmflow/README.md) 分析 Kotlin 反汇编器的输出。在示例目录的上一级执行 `vmp test --check-heap examples`，应看到 `Tests: passed=10 failed=0 errors=0`。其中 4 项来自成绩统计，3 项来自账本，3 项来自 VMFlow。
