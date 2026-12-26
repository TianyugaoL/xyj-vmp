# XYJ 可执行包

编译器从入口解析 import，静态链接依赖和需要的标准库函数。分发时只需一个 `.xyjar` 文件和兼容的 VMP 运行器。用 VMP 启动，不能用 `java -jar`。只需字节码时仍可输出 `.vmp`。

```sh
vmp compile examples/main.xyj app.xyjar
vmp inspect app.xyjar
vmp verify app.xyjar
vmp disassemble --bytes app.xyjar
vmp run app.xyjar
```

输出路径须不存在。普通编译和源码运行默认 `-O1`。源码调试和源码覆盖率默认 `-O0`。包的优化等级在编译时确定，要保留更多可执行行可使用 `vmp compile -O0 examples/main.xyj debug.xyjar`，再运行 `vmp run --coverage debug.xyjar`。包内没有源码正文和局部变量名。需要查看源代码时请保留原项目。

调试包时，`b :12` 和 `until :12` 指向入口文件的第 12 行，也可写出文件名，如 `b main.xyj:12`。依赖模块使用完整模块名，如 `b core/book.xyj:12`。行号必须对应编译后保留的指令。

## v1 布局

ZIP 固定包含三个条目。读取时校验条目长度与 CRC32，不解压到文件系统。普通读取限制压缩文件和解压后总量各 64 MiB，沙箱各 16 MiB，另限制解码后最多 2097152 个字。CRC 只用于检查损坏，不能证明来源可信。

| 条目 | 内容 |
| --- | --- |
| META-INF/MANIFEST.MF | 按顺序写入 Manifest-Version 1.0、XYJ-Version 1、XYJ-Entry main、XYJ-Code classes/main.vmp、XYJ-Optimization -O0 或 -O1。每项用冒号和空格分隔键值，CRLF 换行，最后一个空行 |
| classes/main.vmp | 含启动代码的完整 VMP 程序，执行从 pc 0 开始 |
| classes/main.sym | 代码 CRC32、模块表、函数表、每条指令的行号映射 |

函数名必须唯一。程序从 pc 0 进入 main，或者通过首条 JMP 跳过排在 main 前面的函数。读取时检查跳转地址与 main 的符号地址一致。

符号文件使用大端 32 位整数和 Java DataOutput.writeUTF 字符串。模块表先写数量，再写入口文件名和映射涉及的模块名。函数表先写数量，再按地址升序写名称、种类、入口 pc、局部槽宽、返回类型、形参数量及类型列表。空类型串表示未指定。最后按指令顺序写从零开始的模块索引与源码行号，每条占 8 字节。pc 以字为单位，每条指令占两个字。
