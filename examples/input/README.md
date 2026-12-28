# 区分空行和输入结束

在仓库根目录或 Linux 发行包根目录运行以下命令。

```sh
printf 'Amy\n\n' | vmp run --quiet examples/input/main.xyj
printf 'Amy\n🌍\n' | vmp run --quiet examples/input/main.xyj
vmp run --quiet examples/input/main.xyj </dev/null
```

第一条输出 `name=Amy length=0`，空行是有效字符串。第二条输出 `name=Amy length=1`，长度按 Unicode 码点计算。最后一条输出 `name=guest length=-1`，两个 `readln()` 都遇到了输入结束。
