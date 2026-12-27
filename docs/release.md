# Linux 候选包与迁移

## 验收和复现

在 JDK 17、Python 3.9 以上的 Linux 检出中执行以下命令。保留原始测试 XML、依赖清单、平台信息、提交号、CSV、归档和校验文件。持续集成配置位于 `.github/workflows/linux.yml`。

```sh
sh gradlew --max-workers=3 installDist verifyLinux
python3 tools/linux/size-report.py > build/size-report.csv
cp build/distributions/*.sha256 build/first.sha256
sh gradlew --max-workers=3 --rerun-tasks linuxTar
(cd build/distributions && sha256sum -c ../first.sha256)
```

体积脚本逐个编译 `tools/bench` 的十个输入，记录文件摘要和两个优化级别。当前样本的 `-O0` 为 4673 条指令、5265 字节，`-O1` 为 1170 条、1573 字节。两组各含 160 字节文件头。历史 23 个示例另见[路线图](roadmap.md)，样本集不同，不能直接用两个总数计算版本间收益。

## 主机应用升级

当前快照使用 64 位成功指令计数。旧 JVM 客户端若按 `getSteps()I` 链接，无法解析新签名 `getSteps()J`。同时更新编译和运行时依赖，重新编译所有使用 `VmStats`、`VmSnapshot` 的客户端。Java 用 `long steps = session.stats().getSteps();`。Kotlin 构造、复制时传入 `0L` 等 Long 值，解构时 `VmStats` 第一项和 `VmSnapshot` 第二项均为 Long。不要直接窄化为 Int。旧客户端二进制仍需用对应的旧 SDK 实测。

Java 和 Kotlin 都可以通过 `VmMachine.withLimits(3_000_000_000L, 1024, 256)` 设置步数、栈槽与调用深度。传入 `null` 表示不设置该项宿主限制。用 `VmEnvironment` 的 `heapSize` 控制堆，创建会话前用 `timeoutMs` 设置正整数毫秒数。通过 `session.cancel()` 请求取消，捕获 `VmLimitExceeded` 读取步数、栈、深度或堆配额的 `resource`、`used`、`requested` 和 `limit`。示例见 `JavaHostTest` 与 `VmSessionTest`。

CLI 普通模式按需增长，`--sandbox` 有默认配额，显式参数覆盖对应单项。宿主端 `VmMachine()` 保留原构造默认值，不等同于 Java 和 Kotlin 都可以通过 `VmMachine.withLimits(3_000_000_000L, 1024, 256)` 设置步数、栈槽与调用深度。传入 `null` 表示不设置该项宿主限制。用 `VmEnvironment` 的 `heapSize` 控制堆，创建会话前用 `timeoutMs` 设置正整数毫秒数。通过 `session.cancel()` 请求取消，捕获 `VmLimitExceeded` 读取步数、栈、深度或堆配额的 `resource`、`used`、`requested` 和 `limit`。示例见 `JavaHostTest` 与 `VmSessionTest`。

CLI 普通模式。多个会话使用独立堆和帧，输入输出由宿主分别提供。取消是协作式的，不能打断阻塞回调。

## 发布与回退

1. 保存上一版启动器、运行库、源码、锁文件、编译选项、测试输入和匹配的二进制。先升级读取端，在临时目录验证 v1、v2、v3 和未知版本的拒绝行为，再启用 v3 写入。旧读端若仅支持 v1/v2，不能读取 v3。
2. 解包后核对校验和、普通与沙箱执行结果、入口、资源和测试日志。发布前由维护者确认许可证、依赖声明及目标平台。Linux 验收不涵盖 Windows 启动器、Android ART 或发布签名。
3. 发现兼容问题时停止分发，恢复上版运行器和成套输入，或用保留的工具链从源码重建。禁止只改文件头版本。映射文件随对应字节码一并回退。
