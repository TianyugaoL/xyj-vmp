# VMP 方法保护指南

用 `vmp protect` 可以把 JAR 或单个 DEX 中选定的静态方法编译成 VMP 指令。输出文件保留原方法签名，调用方继续按原方式调用。本文用 `src/test/fixtures/Functions.java` 演示基本类型返回值、方法引用和捕获变量的 Lambda。

**已有文件时，先运行 `vmp protect list 文件名`。** 找到目标方法后，复制 `OK` 后面的完整签名。遇到箭头时，左边是可以选择的工厂方法，右边是实际改写的实现方法。

## 能力边界和调试信息

虚拟化增加了直接阅读原方法的难度。转换后的文件同时携带程序和解释器，具备分析能力的人仍可提取并还原程序。字节码 CRC 用于发现损坏。发布验签和整包加密各自独立，不能阻止运行环境观察解码后的逻辑。

改写方法体会丢失原始行号和局部变量调试信息。定位异常时请保留相同构建的原始文件及符号。XYJ 的托管堆和结构体不会改变 Java/DEX 方法的支持范围。

## 1. 运行第一个 JAR 示例

本节使用仓库中的 `src/test/fixtures/Functions.java`。请准备 JDK 17，在 Linux 或 macOS 的同一个终端里从仓库根目录执行。Linux 发行包提供 `./bin/vmp`，未附带 Java 测试夹具。使用发行包处理自己的 JAR 时，可直接从 `protect list` 开始。

```sh
vm=./bin/vmp
if [ ! -x "$vm" ]; then
    vm=./build/install/vmp/bin/vmp
fi
"$vm" protect --help
work=$(mktemp -d)
echo "$work"
```

如果源码目录里还没有启动器，先在仓库根目录运行 `sh gradlew installDist --max-workers=1`。每次重做示例都创建新的临时目录，VMP 会拒绝覆盖已有文件。

### 编译并查看可选方法

```sh
javac -d "$work/classes" src/test/fixtures/Functions.java
jar --create --file "$work/functions.jar" \
    --main-class demo.Functions -C "$work/classes" .
"$vm" protect list "$work/functions.jar" demo.Functions
```

下面是 JDK 17 编译示例后的一部分输出。不同编译器生成的 `lambda$…` 名字可能不同。

```text
OK demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator; -> demo.Functions#lambda$adder$0(II)I
OK demo.Functions#doubler()Ljava/util/function/IntUnaryOperator; -> demo.Functions#twice(I)I
OK demo.Functions#half(F)F
SKIP demo.Functions#text()Ljava/lang/String; Expected a direct lambda or method reference
```

`protect list` 会试译匹配签名的静态方法，既不执行输入代码，也不写入文件。省略 `demo.Functions` 可以扫描整个文件。`SKIP` 后面说明当前方法无法转换的原因，其他 `OK` 方法仍可单独选择。

### 生成并验证保护后的 JAR

```sh
"$vm" protect "$work/functions.jar" "$work/protected.jar" \
    'demo.Functions#doubler()Ljava/util/function/IntUnaryOperator;' \
    'demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator;' \
    'demo.Functions#above(I)Ljava/util/function/IntPredicate;' \
    'demo.Functions#half(F)F'
"$vm" protect check "$work/protected.jar"
java -Xverify:all -jar "$work/functions.jar" 7 > "$work/before.txt"
java -Xverify:all -jar "$work/protected.jar" 7 > "$work/after.txt"
diff -u "$work/before.txt" "$work/after.txt"
cat "$work/after.txt"
```

两次运行的输出一致时，`diff` 没有输出。最后四行依次对应 `7 × 2`、`7 + 5`、`7 > 3` 和 `7 ÷ 2.0f`。

```text
14
12
true
3.5
```

## 2. 按签名选择方法

选择器格式为 `完整类名#方法名(参数描述符)返回描述符`。参数按声明顺序连写，无参时保留 `()`。类名用点分隔，返回接口的描述符内部用斜杠分隔，并保留末尾的分号。Shell 中给整个选择器加单引号，避免括号、分号和 `$` 被解释。

| Java 类型 | 描述符 | 示例中的完整选择器 |
| --- | --- | --- |
| `boolean` | `Z` | `demo.Functions#positive(I)Z` |
| `byte` | `B` | `demo.Functions#low(I)B` |
| `char` | `C` | `demo.Functions#symbol(I)C` |
| `short` | `S` | `demo.Functions#narrow(I)S` |
| `int` | `I` | `demo.Functions#select(ZBCS)I` |
| `float` | `F` | `demo.Functions#blend(FI)F` |
| `void` | `V` | `demo.Functions#check(I)V` |

前六种类型都可以用作参数和返回值。`V` 只能用于返回值。`select(ZBCS)I` 的四个参数分别是 `boolean`、`byte`、`char` 和 `short`，最后返回 `int`。同名重载需要分别指定签名。

看不准签名时，可以检查编译后的类。`-p` 会列出私有方法，`-s` 会显示描述符。

```sh
javap -classpath "$work/functions.jar" -p -s demo.Functions
```

## 3. 返回方法引用和 Lambda

返回函数对象的静态方法称为工厂方法。下面是示例类中的四种写法。

```java
public static IntUnaryOperator doubler() { return Functions::twice; }
public static IntUnaryOperator adder(int offset) { return x -> x + offset; }
public static IntPredicate above(int limit) { return x -> x > limit; }
public static Runnable validator(int x) { return () -> check(x); }
```

| 选择的工厂 | 调用示例 | 实际执行的逻辑 |
| --- | --- | --- |
| `doubler()` | `doubler().applyAsInt(7)` | 同类静态方法 `twice(7)` 返回 `14` |
| `adder(5)` | `adder(5).applyAsInt(7)` | 捕获 `5`，再加上调用时传入的 `7`，返回 `12` |
| `above(3)` | `above(3).test(7)` | 比较 `7 > 3`，返回 `true` |
| `validator(0)` | `validator(0).run()` | 调用 `check(0)`，在 `run()` 时抛出 `ArithmeticException` |

**工厂保留函数对象的创建和变量捕获，VMP 改写箭头右侧的方法。** 因此 `adder(5)` 和 `adder(3)` 可以各自保留偏移量。若选择 `doubler`，程序中直接调用 `twice` 的地方也会使用 VMP。一次同时选择工厂和对应实现时，同一个实现只改写一次。

可以用下面的独立示例验证两个 Lambda 互不影响，并检查无返回值函数的异常时机。它使用第一节生成的原始 JAR。

```sh
"$vm" protect "$work/functions.jar" "$work/callbacks.jar" \
    'demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator;' \
    'demo.Functions#validator(I)Ljava/lang/Runnable;'
cat > "$work/Callbacks.java" <<'JAVA'
import demo.Functions;

class Callbacks {
    public static void main(String[] args) {
        var addFive = Functions.adder(5);
        var addThree = Functions.adder(3);
        System.out.println(addFive.applyAsInt(7));
        System.out.println(addThree.applyAsInt(7));

        Runnable validate = Functions.validator(0);
        try {
            validate.run();
            throw new AssertionError("Expected ArithmeticException");
        } catch (ArithmeticException expected) {
            System.out.println("ArithmeticException");
        }
    }
}
JAVA
java -cp "$work/callbacks.jar" "$work/Callbacks.java"
```

预期依次输出 `12`、`10` 和 `ArithmeticException`。这里返回的是可以调用的函数对象。反射对象 `java.lang.reflect.Method`、普通字符串和任意对象返回值暂不支持。

## 4. 处理 Android DEX

已有 `classes.dex` 时，在打包 APK 前运行 `"$vm" protect list classes.dex`，从当前 DEX 的输出中选择签名。JAR 和 DEX 的编译结果可能不同，尤其是编译器生成的转发方法。

从第一节复现实验时，需要把 Android SDK Build Tools 的 `d8` 加入 `PATH`。以下命令从原始 JAR 创建 DEX，示例使用 `java.util.function`，因此指定 `--min-api 24`。如果已有包含 `demo.Functions` 的原始 DEX，可以跳过生成步骤，直接设置 `dex` 为它的路径。

```sh
mkdir -p "$work/dex"
d8 --release --min-api 24 --thread-count 1 \
    --output "$work/dex" "$work/functions.jar"
dex="$work/dex/classes.dex"
```

```sh
"$vm" protect list "$dex" demo.Functions
"$vm" protect "$dex" "$work/protected.dex" \
    'demo.Functions#doubler()Ljava/util/function/IntUnaryOperator;' \
    'demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator;' \
    'demo.Functions#above(I)Ljava/util/function/IntPredicate;' \
    'demo.Functions#half(F)F'
"$vm" protect check "$work/protected.dex"
```

单个 DEX 检查成功时会显示 `OK …/protected.dex DEX headers=1`。`protect check` 只检查文件结构。发布前仍要把结果放回应用构建流程，在目标 Android 设备或模拟器上运行相关功能，核对返回值和异常。

- 方法转换支持 DEX 035、037、038 和 039。格式检查还支持 040 和 041。
- 每份保护结果都会包含同名的 `IntMethodVm` 类。请避免把多份分别转换的结果合并进同一个应用。
- JAR 和 DEX 两条路径都从原始文件开始。更新选择范围或更换解释器版本时，重新运行一次完整的转换命令。

## 5. 可转换范围

**静态计算方法**支持整数和单精度浮点运算、位运算、条件跳转、循环、整数 `switch`、可展开的同类静态调用，以及 `Math.abs(int)`、`Math.min(int,int)`、`Math.max(int,int)`。同类辅助方法会展开到调用方，除非也选中辅助方法，否则其原方法体保留。调用链最多 32 层，递归和同步辅助方法会被拒绝。

**函数工厂**需要直接返回函数对象，并且能定位到同类静态实现。JAR 支持普通 `LambdaMetafactory.metafactory` 调用点，DEX 支持 D8 生成的简单合成转发类。实例方法引用、捕获对象以及 DEX `invoke-custom` 暂不支持。其他编译器生成的 Lambda 要以实际文件的 `protect list` 结果为准。

**当前限制**包括 `long`、`double`、对象参数、数组操作、普通字段访问及带异常处理表的方法。运算本身仍可能抛异常，例如整数除零。VMP 只转换选定的逻辑，文件中的资源、字符串和未改写的方法仍可读取。

## 文件检查与交付

沿用第一节的 `vm` 和 `work` 变量。下面两条命令分别检查转换前后的文件，并列出交付工具的参数。

```sh
"$vm" protect check "$work/functions.jar" "$work/protected.jar"
"$vm" protect --help
```

| 命令 | 用途 |
| --- | --- |
| `protect list` | 逐方法试译，查看 `OK` 和 `SKIP` 原因 |
| `protect check` | 检查一个或多个 JAR、DEX 文件的结构 |
| `protect sign`、`protect verify` | 生成和验证独立签名，默认签名文件名为 `<file>.sig` |
| `protect encrypt`、`protect decrypt` | 在 JAR、DEX 与 `.vme` 容器之间转换 |

`protect verify` 需要受信任的证书和待验文件。普通 `vmp verify` 用于检查 VM 程序的操作数栈。发布前仍需运行原始包与转换包的对照测试，并按目标平台的流程完成签名。

## 6. 常见问题

| 现象或提示 | 处理方式 |
| --- | --- |
| 列表里找不到目标方法 | 先核对类名和静态修饰符，再用 `javap -p -s` 查看签名。实例方法或不匹配的签名可能直接被过滤。 |
| `Expected a direct lambda or method reference` | 检查工厂是否直接返回函数对象。示例中的 `text()` 返回字符串，会显示 `SKIP`。 |
| `Expected a same-class static lambda implementation` | 查看引用的目标。示例中的 `Integer::bitCount` 指向其他类。若有同类静态计算方法，可单独试译它。 |
| `unsupported JVM opcode` 或 `unsupported DEX opcode` | 根据报错中的方法名、指令位置和调用目标检查方法体及其辅助方法。 |
| `Transform the unsigned JAR before signing` | 使用签名前的原始 JAR，完成转换后再进行发布签名。 |
| `VMP runtime already present` | 改用原始输入，将所有要保护的方法放在同一条命令里。 |
| `Output already exists` | 指定新的输出文件名，确认父目录已经存在，输入和输出扩展名相同。 |
| 列表显示 `OK`，写出时仍失败 | 检查完整错误。试译只验证单个方法，整包还可能超过单个 DEX 的容量限制。 |

同一条命令中不要重复填写完全相同的签名。只要有一个选中的方法无法转换，整次操作就会取消，不会发布部分转换的文件。
