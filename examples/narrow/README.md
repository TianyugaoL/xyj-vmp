# 整数窄化

从仓库根目录运行以下命令。参数是循环次数，100000 次的结果是 -1071010800，累加时按 Int 回绕。

```sh
vmp verify --args 1 --assigned --refs examples/narrow/main.xyj
vmp run -O1 --stats examples/narrow/main.xyj 100000
vmp disassemble -O0 examples/narrow/main.xyj
vmp disassemble -O1 examples/narrow/main.xyj
vmp opcodes i2
```

循环中的三项依次等价于 `i.toUShort()`、`i.toByte()` 和 `i.toShort()`。比较两份反汇编可以看到掩码和符号扩展被替换为单条转换指令。
