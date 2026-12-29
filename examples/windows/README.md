# 滑动窗口统计

程序从标准输入读取一行逗号分隔的 32 位整数，去掉每列两侧的空白，输出样本数、比前一项大的次数，以及连续三项的和。窗口每次向前移动一项。少于三项时只输出汇总。

```sh
vmp check --both examples/windows/main.xyj
printf '4, 8,3,9,10\n' | vmp run --quiet examples/windows/main.xyj
```

预期输出为

```text
samples=5 rises=3
window 1 sum=15
window 2 sum=20
window 3 sum=22
```

输入 `4,,3` 时程序输出 `Invalid column 2`。列号从 1 开始，空行和输入结束都按第 1 列无效处理。示例中的总和遵循 Int 溢出规则，适合数值较小的样本。

`windowed(3)` 每次复制三个元素。需要不重叠的分组且保留最后不足三项的一组时，可改用 `chunked(3)`。完整接口见[集合函数](../../docs/xyj-types.md#集合函数)。
