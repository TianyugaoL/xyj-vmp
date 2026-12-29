# 日志筛选与清洗

在仓库根目录运行以下命令。程序从标准输入逐行读取 `级别 | 消息`，支持 INFO、WARN 和 ERROR。

```sh
vmp check --both examples/logs/main.xyj
vmp run --quiet --input examples/logs/input.txt examples/logs/main.xyj
vmp compile examples/logs/main.xyj logs.xyjar
vmp run --quiet logs.xyjar < examples/logs/input.txt
```

两种运行方式的预期输出为

```text
WARN  | retry in 2s
ERROR | 服务 unavailable 🌍 | status=503
invalid line 5
WARN  | recovered
kept=3 errors=1 invalid=1
```

级别按 ASCII 忽略大小写。空行和以 `#` 开头的注释跳过，INFO 只校验不输出。只在第一个竖线处分隔，之后的竖线属于消息。程序用 `words().joinText(" ")` 将消息中的连续 ASCII 空白归并为一个空格。无效记录包括未知级别、缺少竖线和空消息，行号从 1 开始，包括被跳过的行。

这是清洗示例，无效行计入汇总后继续读取，入口返回 0。函数说明见[字符串方法](../../docs/xyj-types.md#字符串方法)。
