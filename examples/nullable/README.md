# 可空联系人

在仓库根目录执行以下命令。第一行是姓名，第二行是可选备注。

```sh
vmp check --both examples/nullable/main.xyj
printf 'Li\n🌍\n' | vmp run --quiet examples/nullable/main.xyj
vmp compile examples/nullable/main.xyj contact.xyjar
printf 'Li\n🌍\n' | vmp run --quiet contact.xyjar
```

两次运行都输出 `Contact Li (1)`。括号里是备注的 Unicode 码点数。

| 输入 | 输出 |
| --- | --- |
| 直接结束 | `No contact` |
| `Li\n` | `Contact Li (-1)` |
| `Li\n\n` | `Contact Li (0)` |

`readlnOrNull()` 以 `null` 表示输入结束。检查只读参数 `contact` 后，非空分支可以读取字段。备注本身仍可为空，`contact.note?.length ?: -1` 只在备注缺失时返回 -1。详见[可空引用](../../docs/xyj-types.md#可空引用)。
