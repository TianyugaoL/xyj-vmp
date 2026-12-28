# 联合判空和指令预算

在仓库根目录运行下列命令。

```sh
vmp check --both --max-instructions=130 examples/guards/main.xyj
printf 'Li\n山\n' | vmp run --quiet examples/guards/main.xyj
```

两行输入都存在且非空时，输出 `Li 山 (3)`。括号内是姓名的 Unicode 码点总数，不计分隔空格。缺行或任一行为空时，输出 `Missing name`。

前两个判空条件均为假时，才会执行后面的空字符串检查。失败分支直接返回，因此在计算长度时，两行都已确定非空。

`check --both` 不执行程序。示例把 O1 的静态指令数限制在 130 条以内。可以把上限改为 1 来测试 CI 的失败路径。
