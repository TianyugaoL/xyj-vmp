# 命名实参和默认值

在项目或发行包根目录运行以下命令。

```sh
vmp run --quiet examples/named/main.xyj
vmp compile examples/named/main.xyj receipt.xyjar
vmp run --quiet receipt.xyjar
```

两种方式都输出 `total=720`，单位是分。第一笔只指定折扣，数量默认为 1。第二笔先写数量再写商品，折扣默认为 0。构造商品时可以先给价格再给名称。
