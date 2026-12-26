#!/usr/bin/env bash
#
# bench.sh - VMP 完整性能测试脚本
#
# 依次测量：
#   1. 解释器微基准（tools/VmpBench.java：sum/calls/constants/arrays/shared/compile）
#   2. VMS 程序端到端（tools/bench/*.xyj 预编译为 .vmp 后用 CLI 运行）
#   3. 执行模式开销（-O1 / -O0 / --coverage）
#   4. 方法虚拟化（JAR：protect 耗时、原始与保护后 MethodBench 对照、lambda 正确性）
#   5. 产物处理（VME 加密/解密、可选签名、可选 DEX 转换）
#
# 只读取源码和示例，构建产物写入 build/ 与临时目录，不会修改源文件。
# 结果保存为 Markdown 报告，默认位于 build/bench/<时间戳>/report.md。

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

RUNS=3
CPU=""
OUT=""
BUILD_MODE="auto"
SKIP_PROTECT=0
SKIP_CRYPTO=0

die() {
    printf 'bench: %s\n' "$*" >&2
    exit 1
}

usage() {
    cat <<'EOF'
Usage: tools/bench.sh [options]

Options:
  --runs N        每个测量重复的进程数，报告中取中位数（默认 3）
  --quick         等价于 --runs 1
  --cpu N         用 taskset 把 Java/VMP 进程固定到第 N 个 CPU（需要 taskset）
  --out DIR       报告输出目录（默认 build/bench/<时间戳>）
  --build         强制重新执行 ./gradlew installDist --offline --max-workers=1
  --no-build      禁止自动构建；启动器不存在时直接失败
  --skip-protect  跳过第 4 节的方法虚拟化基准（第 5 节仍会用到 Score JAR）
  --skip-crypto   跳过第 5 节的加密、签名和 DEX 转换
  -h, --help      显示本帮助

环境变量：
  VMP             启动器路径；默认 build/install/vmp/bin/vmp
  JAVA/JAVAC/JAR/KEYTOOL   指定 JDK 工具；默认使用 PATH 或 JAVA_HOME
  D8_JAR          指定 r8 jar 以运行 D8；默认查找 d8 命令或 Gradle 缓存

脚本需要 bash、JDK 17（javac/java/jar）、GNU date（%N）。
快速验证：tools/bench.sh --quick --out build/bench-manual
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --runs)
            [[ $# -ge 2 ]] || die "--runs requires a value"
            RUNS="$2"
            shift 2
            ;;
        --runs=*)
            RUNS="${1#*=}"
            shift
            ;;
        --quick)
            RUNS=1
            shift
            ;;
        --cpu)
            [[ $# -ge 2 ]] || die "--cpu requires a value"
            CPU="$2"
            shift 2
            ;;
        --cpu=*)
            CPU="${1#*=}"
            shift
            ;;
        --out)
            [[ $# -ge 2 ]] || die "--out requires a directory"
            OUT="$2"
            shift 2
            ;;
        --out=*)
            OUT="${1#*=}"
            shift
            ;;
        --build)
            BUILD_MODE="always"
            shift
            ;;
        --no-build)
            BUILD_MODE="never"
            shift
            ;;
        --skip-protect)
            SKIP_PROTECT=1
            shift
            ;;
        --skip-crypto)
            SKIP_CRYPTO=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            printf 'bench: unknown option: %s\n' "$1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

[[ "$RUNS" =~ ^[1-9][0-9]*$ ]] || die "--runs must be a positive integer"

if [[ -n "$CPU" ]]; then
    command -v taskset >/dev/null 2>&1 || die "--cpu requires taskset"
fi

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
    JAVA="${JAVA:-$JAVA_HOME/bin/java}"
    JAVAC="${JAVAC:-$JAVA_HOME/bin/javac}"
    JAR="${JAR:-$JAVA_HOME/bin/jar}"
    KEYTOOL="${KEYTOOL:-$JAVA_HOME/bin/keytool}"
else
    JAVA="${JAVA:-java}"
    JAVAC="${JAVAC:-javac}"
    JAR="${JAR:-jar}"
    KEYTOOL="${KEYTOOL:-keytool}"
fi
command -v "$JAVA" >/dev/null 2>&1 || die "java not found; set JAVA or JAVA_HOME"
command -v "$JAVAC" >/dev/null 2>&1 || die "javac not found; set JAVAC or JAVA_HOME"
command -v "$JAR" >/dev/null 2>&1 || die "jar not found; set JAR or JAVA_HOME"

STAMP="$(date +%Y%m%d-%H%M%S)"
if [[ -z "$OUT" ]]; then
    OUT="$ROOT/build/bench/$STAMP"
elif [[ "$OUT" != /* ]]; then
    OUT="$ROOT/$OUT"
fi
mkdir -p "$OUT/logs"
LOGS="$OUT/logs"
REPORT="$OUT/report.md"
: > "$REPORT"

say() {
    printf '%s\n' "$*" | tee -a "$REPORT"
}

now_ms() {
    local ns
    ns="$(date +%s%N)"
    printf '%s' "$((ns / 1000000))"
}

median() {
    sort -n | awk '
        { value[NR] = $1 }
        END {
            if (NR == 0) { print "NA"; exit 0 }
            if (NR % 2 == 1) printf "%.4f\n", value[(NR + 1) / 2]
            else printf "%.4f\n", (value[NR / 2] + value[NR / 2 + 1]) / 2
        }'
}

fmt1() {
    awk -v v="${1:-NA}" 'BEGIN { if (v == "NA") print "NA"; else printf "%.1f", v }'
}

stat_value() {
    # $1 = stats file, $2 = key
    awk -v key="$2" '
        { for (i = 1; i <= NF; i++) { split($i, part, "="); if (part[1] == key) print part[2] } }
    ' "$1"
}

method_metric() {
    # $1 = MethodBench output file, $2 = case, $3 = key (ns/call or B/call)
    awk -v c="$2" -v key="$3" '
        $1 == c { for (i = 2; i <= NF; i++) { split($i, part, "="); if (part[1] == key) print part[2] } }
    ' "$1" | median
}

method_checksum() {
    awk -v c="$2" '
        $1 == c { for (i = 2; i <= NF; i++) { split($i, part, "="); if (part[1] == "checksum") print part[2] } }
    ' "$1" | tail -n 1
}

# ---------------------------------------------------------------------------
# 启动器与构建
# ---------------------------------------------------------------------------

VMP_WAS_SET=0
if [[ -z "${VMP:-}" ]]; then
    VMP="$ROOT/build/install/vmp/bin/vmp"
else
    VMP_WAS_SET=1
fi

needs_build=0
case "$BUILD_MODE" in
    always)
        needs_build=1
        ;;
    never)
        [[ -x "$VMP" ]] || die "launcher not executable: $VMP (--no-build)"
        ;;
    auto)
        if [[ "$VMP_WAS_SET" -eq 1 ]]; then
            [[ -x "$VMP" ]] || die "launcher not executable: $VMP (use --build to build the repository launcher)"
        elif [[ ! -x "$VMP" ]]; then
            needs_build=1
        elif find "$ROOT/src/main" "$ROOT/build.gradle.kts" "$ROOT/settings.gradle.kts" "$ROOT/gradle.properties" \
                -type f -newer "$VMP" -print -quit 2>/dev/null | grep -q .; then
            needs_build=1
        fi
        ;;
esac

if [[ "$needs_build" -eq 1 ]]; then
    say "构建启动器：./gradlew installDist --offline --max-workers=1"
    if (cd "$ROOT" && ./gradlew installDist --offline --max-workers=1) >"$LOGS/build.log" 2>&1; then
        VMP="$ROOT/build/install/vmp/bin/vmp"
    else
        tail -n 40 "$LOGS/build.log" >&2
        die "build failed; see $LOGS/build.log"
    fi
fi

[[ -x "$VMP" ]] || die "launcher not executable: $VMP"
VMP="$(cd "$(dirname "$VMP")" && pwd)/$(basename "$VMP")"
DIST="$(cd "$(dirname "$VMP")/.." && pwd)"
LIB="$DIST/lib"
[[ -d "$LIB" ]] || die "expected launcher libraries at $LIB"
VERSION="$("$VMP" --version 2>/dev/null || echo unknown)"

run_pinned() {
    if [[ -n "$CPU" ]]; then
        taskset -c "$CPU" "$@"
    else
        "$@"
    fi
}

WORK="$(mktemp -d)"
cleanup() {
    rm -rf "$WORK"
}
trap cleanup EXIT

say "# VMP 完整性能测试报告"
say ""
say "- 时间：$(date '+%Y-%m-%d %H:%M:%S %z')"
say "- 主机：$(uname -srm)"
say "- Java：$("$JAVA" -version 2>&1 | head -n 1)"
say "- VMP：$VERSION（$VMP）"
say "- Git：$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
say "- 重复次数：$RUNS 个进程，报告取中位数"
say "- CPU 绑定：${CPU:-未绑定}"
say ""

# ---------------------------------------------------------------------------
# 1. 解释器微基准
# ---------------------------------------------------------------------------

say "## 1. 解释器微基准（tools/VmpBench.java）"
say ""
mkdir -p "$WORK/vmpbench"
"$JAVAC" -cp "$LIB/*" -d "$WORK/vmpbench" "$ROOT/tools/benchJava/VmpBench.java" >"$LOGS/javac-vmpbench.log" 2>&1 \
    || die "failed to compile VmpBench.java (see $LOGS/javac-vmpbench.log)"
VMPBENCH_RAW="$LOGS/vmpbench-raw.txt"
: > "$VMPBENCH_RAW"
for i in $(seq 1 "$RUNS"); do
    run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$WORK/vmpbench:$LIB/*" VmpBench \
        >>"$VMPBENCH_RAW" 2>"$LOGS/vmpbench-$i.err" \
        || { cat "$LOGS/vmpbench-$i.err" >&2; die "VmpBench failed in run $i"; }
done
say "| 用例 | 指令数 | 步数 | 单次中位 (µs) | ns/步 | 百万步/秒 |"
say "| --- | ---: | ---: | ---: | ---: | ---: |"
for case in sum calls constants arrays shared; do
    us="$(awk -v c="$case" '$1 == c { for (i = 1; i <= NF; i++) { split($i, p, "="); if (p[1] == "us") print p[2] } }' "$VMPBENCH_RAW" | median)"
    instructions="$(awk -v c="$case" '$1 == c { for (i = 1; i <= NF; i++) { split($i, p, "="); if (p[1] == "instructions") { print p[2]; exit } } }' "$VMPBENCH_RAW")"
    steps="$(awk -v c="$case" '$1 == c { for (i = 1; i <= NF; i++) { split($i, p, "="); if (p[1] == "steps") { print p[2]; exit } } }' "$VMPBENCH_RAW")"
    ns_per_step="$(awk -v s="$steps" -v u="$us" 'BEGIN { if (s > 0) printf "%.2f", u * 1000 / s; else printf "NA" }')"
    msteps="$(awk -v s="$steps" -v u="$us" 'BEGIN { if (u > 0) printf "%.1f", s / u; else printf "NA" }')"
    say "| $case | $instructions | $steps | $(fmt1 "$us") | $ns_per_step | $msteps |"
done
compile_us="$(awk '$1 == "compile" { for (i = 1; i <= NF; i++) { split($i, p, "="); if (p[1] == "us") print p[2] } }' "$VMPBENCH_RAW" | median)"
say ""
say "编译：**$(fmt1 "$compile_us") µs/次**（VmpBench 固定 N=30000，每个进程预热 10 组、取 11 组中位数，再对 $RUNS 个进程取中位数）。"
say ""

# ---------------------------------------------------------------------------
# 2. VMS 端到端工作负载
# ---------------------------------------------------------------------------

say "## 2. VMS 程序端到端（预编译 .vmp，-O1）"
say ""
say "每个用例先用 \`vmp compile\` 生成 .vmp，再用 \`vmp run --quiet --stats\` 执行。"
say "VM 时间取自 stderr 统计的 elapsedNs；墙钟包含进程启动、读入与编译产物加载。"
say ""
say "| 用例 | N | 步数 | VM 中位 (ms) | 墙钟中位 (ms) | 百万步/秒 (VM) | heapPeak | stackPeak |"
say "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
mkdir -p "$WORK/compiled"
WORKLOADS="loop:2000000:65536
calls:500000:65536
recursion:25:65536
arrays:300000:1048576
gc:300000:65536
switch:500000:65536
text:100000:65536
collections:50000:4194304
types:300000:65536
numeric:500000:65536"
while IFS=: read -r name n heap; do
    [[ -n "$name" ]] || continue
    source_file="$ROOT/tools/bench/$name.xyj"
    [[ -f "$source_file" ]] || die "missing workload: $source_file"
    program="$WORK/compiled/$name.vmp"
    "$VMP" compile "$source_file" "$program" >"$LOGS/compile-$name.log" 2>&1 \
        || { cat "$LOGS/compile-$name.log" >&2; die "compile failed: $name"; }
    wall_file="$LOGS/wall-$name.txt"
    stats_file="$LOGS/stats-$name.txt"
    : > "$wall_file"
    : > "$stats_file"
    for i in $(seq 1 "$RUNS"); do
        start="$(now_ms)"
        run_pinned "$VMP" run --quiet --stats --max-steps 500000000 --stack-size 512 --heap-size "$heap" \
            "$program" "$n" >"$WORK/$name.out" 2>"$WORK/$name.err" \
            || { cat "$WORK/$name.err" >&2; die "run failed: $name (see $WORK/$name.err)"; }
        end="$(now_ms)"
        printf '%s\n' "$((end - start))" >> "$wall_file"
        grep '^steps=' "$WORK/$name.err" >> "$stats_file" || die "missing stats line for $name"
    done
    wall_med="$(median < "$wall_file")"
    steps="$(stat_value "$stats_file" steps | head -n 1)"
    elapsed_ns="$(stat_value "$stats_file" elapsedNs | median)"
    vm_ms="$(awk -v ns="$elapsed_ns" 'BEGIN { printf "%.2f", ns / 1000000 }')"
    msteps="$(awk -v s="$steps" -v ms="$vm_ms" 'BEGIN { if (ms > 0) printf "%.1f", s / ms / 1000; else printf "NA" }')"
    heap_peak="$(stat_value "$stats_file" heapPeak | sort -n | tail -n 1)"
    stack_peak="$(stat_value "$stats_file" stackPeak | sort -n | tail -n 1)"
    say "| $name | $n | $steps | $vm_ms | $(fmt1 "$wall_med") | $msteps | $heap_peak | $stack_peak |"
done <<< "$WORKLOADS"
say ""

# ---------------------------------------------------------------------------
# 3. 执行模式开销
# ---------------------------------------------------------------------------

say "## 3. 执行模式开销（tools/bench/loop.xyj）"
say ""
"$VMP" compile -O0 "$ROOT/tools/bench/loop.xyj" "$WORK/compiled/loop-o0.vmp" >"$LOGS/compile-loop-o0.log" 2>&1 \
    || die "compile -O0 failed"
MODE_N=200000
for mode in o1 o0 coverage; do
    wall_file="$LOGS/mode-$mode-wall.txt"
    stats_file="$LOGS/mode-$mode-stats.txt"
    : > "$wall_file"
    : > "$stats_file"
    for i in $(seq 1 "$RUNS"); do
        case "$mode" in
            o1)
                cmd=("$VMP" run --quiet --stats --max-steps 500000000 --stack-size 512 --heap-size 65536 \
                    "$WORK/compiled/loop.vmp" "$MODE_N")
                ;;
            o0)
                cmd=("$VMP" run --quiet --stats --max-steps 500000000 --stack-size 512 --heap-size 65536 \
                    "$WORK/compiled/loop-o0.vmp" "$MODE_N")
                ;;
            coverage)
                cmd=("$VMP" run --quiet --stats --coverage --max-steps 500000000 --stack-size 512 --heap-size 65536 \
                    "$ROOT/tools/bench/loop.xyj" "$MODE_N")
                ;;
        esac
        start="$(now_ms)"
        run_pinned "${cmd[@]}" >"$WORK/mode-$mode.out" 2>"$WORK/mode-$mode.err" \
            || { cat "$WORK/mode-$mode.err" >&2; die "mode run failed: $mode"; }
        end="$(now_ms)"
        printf '%s\n' "$((end - start))" >> "$wall_file"
        grep '^steps=' "$WORK/mode-$mode.err" >> "$stats_file" || die "missing stats for mode $mode"
    done
done
o1_vm_ms="$(awk -v ns="$(stat_value "$LOGS/mode-o1-stats.txt" elapsedNs | median)" 'BEGIN { printf "%.3f", ns / 1000000 }')"
say "| 模式 | 步数 | VM 中位 (ms) | 相对 -O1 | 墙钟中位 (ms) |"
say "| --- | ---: | ---: | ---: | ---: |"
for mode in o1 o0 coverage; do
    steps="$(stat_value "$LOGS/mode-$mode-stats.txt" steps | head -n 1)"
    vm_ms="$(awk -v ns="$(stat_value "$LOGS/mode-$mode-stats.txt" elapsedNs | median)" 'BEGIN { printf "%.3f", ns / 1000000 }')"
    relative="$(awk -v base="$o1_vm_ms" -v cur="$vm_ms" 'BEGIN { if (base > 0) printf "%.2fx", cur / base; else printf "NA" }')"
    wall="$(median < "$LOGS/mode-$mode-wall.txt")"
    label="$mode"
    [[ "$mode" == "o1" ]] && label="-O1 .vmp"
    [[ "$mode" == "o0" ]] && label="-O0 .vmp"
    [[ "$mode" == "coverage" ]] && label="--coverage .xyj"
    say "| $label | $steps | $vm_ms | $relative | $(fmt1 "$wall") |"
done
say ""
say "\`--coverage\` 会强制 VMS 按 -O0 逐条统计，输出源码命中报告；这里只看耗时开销。"
say ""

# ---------------------------------------------------------------------------
# 4. 方法虚拟化
# ---------------------------------------------------------------------------

say "## 4. 方法虚拟化（JAR）"
say ""
mkdir -p "$WORK/java/score" "$WORK/java/functions" "$WORK/methodbench"
"$JAVAC" -d "$WORK/java/score" "$ROOT/src/test/fixtures/Score.java" >"$LOGS/javac-score.log" 2>&1 \
    || die "failed to compile src/test/fixtures/Score.java"
"$JAR" --create --file "$WORK/score.jar" --main-class demo.Score -C "$WORK/java/score" . >"$LOGS/jar-score.log" 2>&1 \
    || die "failed to create score.jar"

if [[ "$SKIP_PROTECT" -eq 1 ]]; then
    say "已跳过（--skip-protect）。"
    say ""
else
    "$JAVAC" -d "$WORK/java/functions" "$ROOT/src/test/fixtures/Functions.java" >"$LOGS/javac-functions.log" 2>&1 \
        || die "failed to compile src/test/fixtures/Functions.java"
    "$JAR" --create --file "$WORK/functions.jar" --main-class demo.Functions -C "$WORK/java/functions" . \
        >"$LOGS/jar-functions.log" 2>&1 || die "failed to create functions.jar"

    run_pinned "$VMP" protect list "$WORK/score.jar" >"$LOGS/protect-list-score.log" 2>&1 \
        || { cat "$LOGS/protect-list-score.log" >&2; die "protect list failed"; }
    ok_score="$(grep -c '^OK ' "$LOGS/protect-list-score.log" || true)"
    skip_score="$(grep -c '^SKIP ' "$LOGS/protect-list-score.log" || true)"
    say "Score JAR 的 \`protect list\`：OK=$ok_score，SKIP=$skip_score。"
    say ""

    SCORE_TARGETS=(
        'demo.Score#distance(II)I'
        'demo.Score#nested(II)I'
        'demo.Score#total(II)I'
        'demo.Score#monthDays(II)I'
        'demo.Score#adjust(II)I'
        'demo.Score#reward(II)I'
    )
    protect_wall="$LOGS/protect-score-wall.txt"
    : > "$protect_wall"
    for i in $(seq 1 "$RUNS"); do
        output="$WORK/score-protected-$i.jar"
        start="$(now_ms)"
        run_pinned "$VMP" protect "$WORK/score.jar" "$output" "${SCORE_TARGETS[@]}" \
            >"$LOGS/protect-score-$i.log" 2>&1 \
            || { cat "$LOGS/protect-score-$i.log" >&2; die "protect Score failed"; }
        end="$(now_ms)"
        printf '%s\n' "$((end - start))" >> "$protect_wall"
    done
    PROTECTED_SCORE="$WORK/score-protected-1.jar"
    run_pinned "$VMP" protect check "$PROTECTED_SCORE" >"$LOGS/protect-check-score.log" 2>&1 \
        || { cat "$LOGS/protect-check-score.log" >&2; die "protect check failed"; }

    FUNC_TARGETS=(
        'demo.Functions#doubler()Ljava/util/function/IntUnaryOperator;'
        'demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator;'
        'demo.Functions#above(I)Ljava/util/function/IntPredicate;'
        'demo.Functions#half(F)F'
    )
    start="$(now_ms)"
    run_pinned "$VMP" protect "$WORK/functions.jar" "$WORK/functions-protected.jar" "${FUNC_TARGETS[@]}" \
        >"$LOGS/protect-functions.log" 2>&1 \
        || { cat "$LOGS/protect-functions.log" >&2; die "protect Functions failed"; }
    end="$(now_ms)"
    functions_protect_ms="$((end - start))"
    run_pinned "$VMP" protect check "$WORK/functions-protected.jar" >"$LOGS/protect-check-functions.log" 2>&1 \
        || { cat "$LOGS/protect-check-functions.log" >&2; die "protect check functions failed"; }
    run_pinned "$JAVA" -Xverify:all -jar "$WORK/functions.jar" 7 >"$WORK/functions-original.txt" 2>"$LOGS/functions-original.err" \
        || { cat "$LOGS/functions-original.err" >&2; die "original Functions jar failed"; }
    run_pinned "$JAVA" -Xverify:all -jar "$WORK/functions-protected.jar" 7 >"$WORK/functions-protected.txt" 2>"$LOGS/functions-protected.err" \
        || { cat "$LOGS/functions-protected.err" >&2; die "protected Functions jar failed"; }
    if cmp -s "$WORK/functions-original.txt" "$WORK/functions-protected.txt"; then
        functions_result="一致"
    else
        functions_result="不一致"
    fi

    say "| 转换 | 中位耗时 (ms) | 输入字节 | 输出字节 |"
    say "| --- | ---: | ---: | ---: |"
    score_protect_med="$(median < "$protect_wall")"
    say "| Score JAR（6 个方法） | $(fmt1 "$score_protect_med") | $(wc -c < "$WORK/score.jar") | $(wc -c < "$PROTECTED_SCORE") |"
    say "| Functions JAR（4 个工厂/方法） | $functions_protect_ms | $(wc -c < "$WORK/functions.jar") | $(wc -c < "$WORK/functions-protected.jar") |"
    say ""
    say "Functions 转换前后 \`java -jar ... 7\` 输出：**$functions_result**；两个输出文件均通过 \`protect check\`。转换耗时包含 JVM 启动。"
    say ""

    "$JAVAC" -cp "$WORK/score.jar" -d "$WORK/methodbench" "$ROOT/tools/MethodBench.java" >"$LOGS/javac-methodbench.log" 2>&1 \
        || { cat "$LOGS/javac-methodbench.log" >&2; die "failed to compile MethodBench.java"; }

    for version in original protected; do
        if [[ "$version" == "original" ]]; then
            jar="$WORK/score.jar"
        else
            jar="$PROTECTED_SCORE"
        fi
        for mode in default switch; do
            raw="$LOGS/method-$version-$mode.txt"
            : > "$raw"
            for i in $(seq 1 "$RUNS"); do
                if [[ "$mode" == "switch" ]]; then
                    run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$WORK/methodbench:$jar" MethodBench switch \
                        >>"$raw" 2>>"$LOGS/method-$version-$mode.err" \
                        || { cat "$LOGS/method-$version-$mode.err" >&2; die "MethodBench failed ($version/$mode)"; }
                else
                    run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$WORK/methodbench:$jar" MethodBench \
                        >>"$raw" 2>>"$LOGS/method-$version-$mode.err" \
                        || { cat "$LOGS/method-$version-$mode.err" >&2; die "MethodBench failed ($version/$mode)"; }
                fi
            done
        done
    done

    method_table() {
        # $1 = mode, $2.. = case list
        mode="$1"
        shift
        say "| 用例 | 原始 ns/次 | 保护后 ns/次 | 保护/原始 | 原始 B/次 | 保护后 B/次 | 校验值 |"
        say "| --- | ---: | ---: | ---: | ---: | ---: | --- |"
        for case in "$@"; do
            orig_ns="$(method_metric "$LOGS/method-original-$mode.txt" "$case" "ns/call")"
            prot_ns="$(method_metric "$LOGS/method-protected-$mode.txt" "$case" "ns/call")"
            orig_b="$(method_metric "$LOGS/method-original-$mode.txt" "$case" "B/call")"
            prot_b="$(method_metric "$LOGS/method-protected-$mode.txt" "$case" "B/call")"
            ratio="$(awk -v o="$orig_ns" -v p="$prot_ns" 'BEGIN { if (o > 0) printf "%.2fx", p / o; else printf "NA" }')"
            orig_sum="$(method_checksum "$LOGS/method-original-$mode.txt" "$case" "$mode")"
            prot_sum="$(method_checksum "$LOGS/method-protected-$mode.txt" "$case" "$mode")"
            if [[ -n "$orig_sum" && "$orig_sum" == "$prot_sum" ]]; then
                verdict="一致"
            else
                verdict="**不一致**"
            fi
            say "| $case | $(fmt1 "$orig_ns") | $(fmt1 "$prot_ns") | $ratio | $(fmt1 "$orig_b") | $(fmt1 "$prot_b") | $verdict |"
        done
        say ""
    }

    say "### MethodBench 默认用例"
    method_table default distance nested total
    say "### MethodBench switch 用例"
    method_table switch monthDays adjust reward default distance total
    say "MethodBench 只反映 JVM 预热后重复命中的表现（每组预热 10 轮、取 11 轮中位数）；未包含首次解码、缓存淘汰、并发负载和 Android ART。"
    say ""
fi

# ---------------------------------------------------------------------------
# 5. 产物加密、签名与 DEX
# ---------------------------------------------------------------------------

say "## 5. 产物处理（VME 加密、签名、DEX 转换）"
say ""
if [[ "$SKIP_CRYPTO" -eq 1 ]]; then
    say "已跳过（--skip-crypto）。"
    say ""
else
    PASSWORD="vmp-bench-password"
    enc_wall="$LOGS/crypto-encrypt-wall.txt"
    dec_wall="$LOGS/crypto-decrypt-wall.txt"
    : > "$enc_wall"
    : > "$dec_wall"
    roundtrip="一致"
    encrypted_size=0
    for i in $(seq 1 "$RUNS"); do
        encrypted="$WORK/encrypted-$i.vme"
        decrypted="$WORK/decrypted-$i.jar"
        start="$(now_ms)"
        if ! printf '%s\n' "$PASSWORD" | run_pinned "$VMP" protect encrypt --password-stdin \
                "$WORK/score.jar" "$encrypted" >"$LOGS/encrypt-$i.log" 2>&1; then
            cat "$LOGS/encrypt-$i.log" >&2
            die "encrypt failed"
        fi
        end="$(now_ms)"
        printf '%s\n' "$((end - start))" >> "$enc_wall"
        encrypted_size="$(wc -c < "$encrypted")"
        start="$(now_ms)"
        if ! printf '%s\n' "$PASSWORD" | run_pinned "$VMP" protect decrypt --password-stdin \
                "$encrypted" "$decrypted" >"$LOGS/decrypt-$i.log" 2>&1; then
            cat "$LOGS/decrypt-$i.log" >&2
            die "decrypt failed"
        fi
        end="$(now_ms)"
        printf '%s\n' "$((end - start))" >> "$dec_wall"
        if ! cmp -s "$WORK/score.jar" "$decrypted"; then
            roundtrip="失败"
        fi
    done
    say "| 操作 | 中位耗时 (ms) | 说明 |"
    say "| --- | ---: | --- |"
    say "| encrypt VME | $(fmt1 "$(median < "$enc_wall")") | 原文 $(wc -c < "$WORK/score.jar") 字节，密文 $encrypted_size 字节 |"
    say "| decrypt VME | $(fmt1 "$(median < "$dec_wall")") | 解密结果与原文：**$roundtrip** |"
    say ""
    say "加密耗时包含 JVM 启动与 PBKDF2-HMAC-SHA256 600000 次派生；不同设备差异较大。"
    say ""

    if command -v "$KEYTOOL" >/dev/null 2>&1; then
        keystore="$WORK/bench.p12"
        certificate="$WORK/bench.cer"
        if "$KEYTOOL" -genkeypair -alias bench -keyalg RSA -keysize 2048 -sigalg SHA256withRSA \
                -dname "CN=VMP Benchmark" -validity 3650 -keystore "$keystore" -storetype PKCS12 \
                -storepass "$PASSWORD" -keypass "$PASSWORD" -ext "keyUsage=digitalSignature" -noprompt \
                >"$LOGS/keytool-gen.log" 2>&1 \
            && "$KEYTOOL" -exportcert -rfc -alias bench -keystore "$keystore" -storepass "$PASSWORD" \
                -file "$certificate" >"$LOGS/keytool-export.log" 2>&1; then
            sign_wall="$LOGS/crypto-sign-wall.txt"
            verify_wall="$LOGS/crypto-verify-wall.txt"
            : > "$sign_wall"
            : > "$verify_wall"
            verify_ok="通过"
            for i in $(seq 1 "$RUNS"); do
                signature="$WORK/score.jar.sig-$i"
                start="$(now_ms)"
                if ! printf '%s\n' "$PASSWORD" | run_pinned "$VMP" protect sign --password-stdin \
                        "$keystore" bench "$WORK/score.jar" "$signature" >"$LOGS/sign-$i.log" 2>&1; then
                    cat "$LOGS/sign-$i.log" >&2
                    die "sign failed"
                fi
                end="$(now_ms)"
                printf '%s\n' "$((end - start))" >> "$sign_wall"
                start="$(now_ms)"
                if ! run_pinned "$VMP" protect verify "$certificate" "$WORK/score.jar" "$signature" \
                        >"$LOGS/verify-$i.log" 2>&1; then
                    verify_ok="失败"
                fi
                end="$(now_ms)"
                printf '%s\n' "$((end - start))" >> "$verify_wall"
            done
            say "| 签名操作 | 中位耗时 (ms) | 说明 |"
            say "| --- | ---: | --- |"
            say "| sign（PKCS12 + SHA256withRSA） | $(fmt1 "$(median < "$sign_wall")") | 每次生成独立 .sig |"
            say "| verify | $(fmt1 "$(median < "$verify_wall")") | 验签：**$verify_ok** |"
            say ""
        else
            say "签名基准跳过：keytool 生成或导出密钥失败（见 $LOGS/keytool-gen.log）。"
            say ""
        fi
    else
        say "签名基准跳过：未找到 keytool。"
        say ""
    fi

    d8_jar="${D8_JAR:-}"
    d8_mode=""
    d8_path=""
    if [[ -z "$d8_jar" && -n "${HOME:-}" && -d "$HOME/.gradle/caches/modules-2/files-2.1/com.android.tools/r8" ]]; then
        d8_jar="$(find "$HOME/.gradle/caches/modules-2/files-2.1/com.android.tools/r8" -type f -name 'r8-*.jar' 2>/dev/null | sort | tail -n 1 || true)"
    fi
    if [[ -n "$d8_jar" && -f "$d8_jar" ]]; then
        d8_mode="jar"
    elif command -v d8 >/dev/null 2>&1; then
        d8_mode="cmd"
        d8_path="$(command -v d8)"
    fi
    if [[ -n "$d8_mode" ]]; then
        mkdir -p "$WORK/dex"
        d8_ok=0
        if [[ "$d8_mode" == "jar" ]]; then
            if run_pinned "$JAVA" -cp "$d8_jar" com.android.tools.r8.D8 --release --min-api 24 --thread-count 1 \
                    --output "$WORK/dex" "$WORK/score.jar" >"$LOGS/d8.log" 2>&1; then
                d8_ok=1
            fi
        else
            if run_pinned "$d8_path" --release --min-api 24 --thread-count 1 \
                    --output "$WORK/dex" "$WORK/score.jar" >"$LOGS/d8.log" 2>&1; then
                d8_ok=1
            fi
        fi
        if [[ "$d8_ok" -eq 1 && -f "$WORK/dex/classes.dex" ]]; then
            DEX_INPUT="$WORK/dex/classes.dex"
            DEX_TARGETS=(
                'demo.Score#distance(II)I'
                'demo.Score#nested(II)I'
                'demo.Score#total(II)I'
                'demo.Score#monthDays(II)I'
                'demo.Score#adjust(II)I'
                'demo.Score#reward(II)I'
            )
            start="$(now_ms)"
            if run_pinned "$VMP" protect "$DEX_INPUT" "$WORK/score-protected.dex" "${DEX_TARGETS[@]}" \
                    >"$LOGS/protect-dex.log" 2>&1; then
                end="$(now_ms)"
                dex_ms="$((end - start))"
                if run_pinned "$VMP" protect check "$WORK/score-protected.dex" >"$LOGS/protect-check-dex.log" 2>&1; then
                    dex_check="通过"
                else
                    dex_check="失败"
                fi
                say "| DEX 转换 | 耗时 (ms) | 输入字节 | 输出字节 | protect check |"
                say "| --- | ---: | ---: | ---: | --- |"
                say "| Score DEX（6 个方法） | $dex_ms | $(wc -c < "$DEX_INPUT") | $(wc -c < "$WORK/score-protected.dex") | $dex_check |"
                say ""
                say "DEX 仅在本机做格式转换并检查结构；未在 Android ART 上运行，也没有 Android 运行时耗时数据。"
                say ""
            else
                say "DEX 转换失败，已跳过（见 $LOGS/protect-dex.log）。"
                say ""
            fi
        else
            say "DEX 基准跳过：未找到可用的 d8 或 D8 转换失败（见 $LOGS/d8.log）。可通过 D8_JAR 指定 r8 jar。"
            say ""
        fi
    else
        say "DEX 基准跳过：未找到 d8 命令或 Gradle 缓存中的 r8 jar。可通过 D8_JAR 指定。"
        say ""
    fi
fi

say "## 说明"
say ""
say "- 本脚本测量 JVM 上的解释执行、托管堆、标准库、方法虚拟化与产物处理；不测量 Android ART 上的运行耗时。"
say "- VmpBench 的指令与步数、MethodBench 的校验值由工具自身输出；两个版本校验值不一致时会在表中标出。"
say "- 机器负载、频率、温度和后台任务都会影响短时测量；需要对比两版代码时，请用相同参数分别运行并比较中位数。"
say "- 原始日志保存在 \`$LOGS\`；报告保存在 \`$REPORT\`。"
say ""

printf 'Report: %s\n' "$REPORT"
