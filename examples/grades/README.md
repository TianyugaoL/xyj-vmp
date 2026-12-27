# 分批统计成绩

在项目或发行包根目录执行以下命令。输入文件没有表头，每条记录由姓名和 0 到 100 的整数成绩组成。

```sh
vmp run --quiet --input examples/grades/scores.csv examples/grades/main.xyj
vmp compile examples/grades/main.xyj grades.vmp
vmp run --quiet --input examples/grades/scores.csv grades.vmp
```

两种方式均输出 `students=3 total=270`。每批最多读取 32 条记录，处理完就释放整批字段。姓名可以包含逗号、双引号和换行。

把示例末行的 `同学",92` 改成 `同学"x,92`，程序会输出 `Malformed CSV at lines 3-4` 并返回 −1。CSV 语法错误按物理行定位，成绩错误按记录编号定位。两种编号都从 1 开始。
