# 泛型购物车

从仓库或发行包根目录运行。金额单位为分。

```sh
vmp check --both examples/cart/main.xyj
vmp run examples/cart/main.xyj
vmp compile examples/cart/main.xyj cart.xyjar
vmp verify cart.xyjar
vmp run cart.xyjar
```

[入口](main.xyj)以别名导入[模型](model.xyj)。Ada 买两件单价 1500 的商品和一件 500 的商品，打九折后输出两行。

```text
Ada
3150
```

`add` 和 `discount` 修改当前实例并返回 `this`，连续调用共享余额。`Cart<T>` 保存客户信息，`checkout<R>` 让调用者决定结算结果类型。将入口中的结算表达式换成 `cart.discount(10).checkout { name, cents -> "$name pays $cents" }` 可以得到字符串，此时入口最后应返回整数，例如 `return 0`。

金额使用 32 位整数。示例用于演示语言特性，没有处理大额乘法溢出或财务舍入规则。
