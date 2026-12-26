#!/usr/bin/env bash
#
# bench.sh - VMP 完整性能测试脚本
#
# 依次测量：
#   1. 解释器微基准（tools/benchJava/VmpBench.java：sum/calls/constants/arrays/shared/compile）
#   2. XYJ 程序端到端（tools/bench/*.xyj 预编译为 .vmp 后用 CLI 运行）
#   3. 执行模式开销（-O1 / -O0 / --coverage）
#   4. 方法虚拟化（JAR：protect 耗时、原始与保护后 MethodBench 对照、lambda 正确性）
#   5. 产物处理（VME 加密/解密、可选签名、可选 DEX 转换）
#
# 只读取源码和示例，构建产物写入 build/ 与临时目录，不会修改源文件。
# 结果保存为 Markdown 报告，默认位于 build/bench/<时间戳>/report.md。

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

export LC_NUMERIC=C
case "$OSTYPE" in
    msys*|cygwin*)
        for key in JAVA_HOME GRADLE_USER_HOME VMP D8_JAR; do
            if [[ -n "${!key:-}" ]]; then
                printf -v "$key" '%s' "$(cygpath -u "${!key}")"
            fi
        done
        ;;
esac
invocation=""
if (($#)); then printf -v invocation ' %q' "$@"; fi
RUNS=3
ONLY=all
WORKLOAD=""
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
Usage: bash tools/bench.sh [options]

Options:
  --runs N        每个测量重复的进程数，报告中取中位数（默认 3）
  --quick         等价于 --runs 1，保留 JVM 预热
  --only GROUP    all / micro / compile / xyj / modes / protect / artifacts
  --workload NAME 仅运行一个 XYJ 负载，例如 loop、gc、collections
  --cpu N         用 taskset 把 Java/VMP 进程固定到第 N 个 CPU（需要 taskset）
  --out DIR       报告输出目录（默认 build/bench/<时间戳>）
  --build         强制重新执行 sh gradlew installDist --offline --max-workers=1
  --no-build      禁止自动构建；启动器不存在时直接失败
  --skip-protect  跳过第 4 节的方法虚拟化基准（第 5 节仍会用到 Score JAR）
  --skip-crypto   跳过第 5 节的加密、签名和 DEX 转换
  -h, --help      显示本帮助

环境变量：
  VMP             启动器路径；默认 build/install/vmp/bin/vmp
  JAVA/JAVAC/JAR/KEYTOOL   指定 JDK 工具；默认使用 PATH 或 JAVA_HOME
  D8_JAR          指定 r8 jar 以运行 D8；默认查找 d8 命令或 Gradle 缓存

脚本需要 Bash、JDK 17（javac/java/jar）。Bash 5 以下需要 GNU date（%N）。
快速验证：bash tools/bench.sh --quick --workload loop
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --only|--workload)
            [[ $# -ge 2 && -n "$2" ]] || die "$1 requires a value"
            if [[ "$1" == --only ]]; then ONLY="$2"; else WORKLOAD="$2"; fi
            shift 2
            ;;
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

# All CLI cases return a deterministic Int, including signed 32-bit wraparound.
# name:input:heap slots:expected result
WORKLOADS="loop:2000000:65536:-1455759936
calls:500000:65536:1337595248
recursion:25:65536:75025
arrays:300000:1048576:2050177040
gc:300000:65536:2050777040
switch:500000:65536:900000
text:100000:65536:705471594
collections:50000:4194304:1250074998
types:300000:65536:300002
numeric:500000:65536:125007"

if [[ -n "$WORKLOAD" ]]; then
    found=0
    while IFS=: read -r name _; do
        if [[ "$name" == "$WORKLOAD" ]]; then found=1; break; fi
    done <<< "$WORKLOADS"
    ((found)) || die "unknown workload: $WORKLOAD"
    [[ "$ONLY" == all || "$ONLY" == xyj ]] || die "--workload requires --only xyj"
    ONLY=xyj
fi
case "$ONLY" in
    all|micro|compile|xyj|modes) ;;
    protect) [[ "$SKIP_PROTECT" == 0 ]] || die "conflicting --skip-protect" ;;
    artifacts) [[ "$SKIP_CRYPTO" == 0 ]] || die "conflicting --skip-crypto" ;;
    *) die "unknown group: $ONLY" ;;
esac
selected() { [[ "$ONLY" == all || "$ONLY" == "$1" ]]; }
if [[ -n "$CPU" ]]; then
    [[ "$CPU" =~ ^[0-9]+$ ]] || die "--cpu requires a CPU number"
    command -v taskset >/dev/null 2>&1 || die "--cpu requires taskset"
    taskset -c "$CPU" true || die "unavailable CPU: $CPU"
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

[[ -n "${EPOCHREALTIME:-}" || "$(date +%s%N)" =~ ^[0-9]{19}$ ]] || die "GNU date with nanoseconds required"
STAMP="$(date +%Y%m%d-%H%M%S)-$$"
if [[ -z "$OUT" ]]; then
    OUT="$ROOT/build/bench/$STAMP"
elif [[ "$OUT" =~ ^[A-Za-z]: ]] && command -v cygpath >/dev/null; then
    OUT="$(cygpath -u "$OUT")"
elif [[ "$OUT" != /* ]]; then
    OUT="$ROOT/$OUT"
fi
if [[ -e "$OUT/report.md" || -e "$OUT/samples.csv" ]]; then
    die "output already exists: $OUT"
fi
mkdir -p "$OUT"
mkdir "$OUT/logs" || die "use a new --out directory to keep prior samples"
LOGS="$OUT/logs"
REPORT="$OUT/report.md"
(set -C; : > "$REPORT") || die "report already exists: $REPORT"

say() {
    printf '%s\n' "$*"
    printf '%s\n' "$*" >>"$REPORT"
}

now_ms() {
    if [[ -n "${EPOCHREALTIME:-}" ]]; then
        local stamp="$EPOCHREALTIME"
        printf '%s' "${stamp:0:10}${stamp:11:3}"
        return
    fi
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

metric_median() {
    awk -v c="$2" -v key="$3" -v runs="$RUNS" '
        { sub(/\r$/, "") }
        $1 == c {
            for (i = 2; i <= NF; i++) {
                split($i, p, "=")
                if (p[1] != key) continue
                if (p[2] !~ /^[0-9]+([.][0-9]+)?$/) exit 1
                print p[2]
                count++
            }
        }
        END { if (count != runs) exit 1 }
    ' "$1" | median || die "invalid metric $2/$3 in $1"
}

# Require exactly one value per process; compare all runs, not just the last.
stable_field() {
    awk -v c="$2" -v key="$3" -v runs="$RUNS" '
        { sub(/\r$/, "") }
        $1 == c {
            for (i = 2; i <= NF; i++) {
                split($i, p, "=")
                if (p[1] != key) continue
                if (++count == 1) val = p[2]
                if ("x" val != "x" p[2]) bad = 1
            }
        }
        END {
            if (bad || count != runs || val == "") {
                print "Missing or inconsistent " c " " key > "/dev/stderr"
                exit 1
            }
            print val
        }' "$1"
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
        elif [[ ! -x "$VMP" || ! -d "$ROOT/build/install/vmp/lib" ]]; then
            needs_build=1
        elif find "$ROOT/src/main" "$ROOT/build.gradle.kts" "$ROOT/settings.gradle.kts" "$ROOT/gradle.properties" \
                -type f -newer "$VMP" -print -quit 2>/dev/null | grep -q .; then
            needs_build=1
        fi
        ;;
esac

if [[ "$needs_build" -eq 1 ]]; then
    say "构建启动器：sh gradlew installDist --offline --max-workers=1"
    if (cd "$ROOT" && sh gradlew installDist --offline --max-workers=1) >"$LOGS/build.log" 2>&1; then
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
VERSION="$("$VMP" --version)" || die "launcher failed; check JAVA_HOME (JDK 17)"
VERSION="${VERSION%$'\r'}"

# javac.exe does not consistently translate MSYS paths containing wildcards.
classpath() {
    case "$OSTYPE" in
        msys*|cygwin*) cygpath -mp "$1" ;;
        *) printf '%s' "$1" ;;
    esac
}

run_pinned() {
    if [[ -n "$CPU" ]]; then
        taskset -c "$CPU" "$@"
    else
        "$@"
    fi
}

WORK="$(mktemp -d)"
cleanup() {
    local status=$?
    if ((status != 0)); then
        printf '\n**测试未完成，退出码 %s。**\n' "$status" >>"$REPORT"
        printf 'Incomplete report: %s\n' "$REPORT" >&2
    fi
    rm -rf "$WORK"
}
trap cleanup EXIT

say "# VMP 基准测试报告"
say ""
say "- 命令：\`bash tools/bench.sh$invocation\`"
say "- 范围：$ONLY${WORKLOAD:+ / $WORKLOAD}"
if ((SKIP_PROTECT)); then say "- 已跳过 JAR 方法虚拟化"; fi
if ((SKIP_CRYPTO)); then say "- 已跳过产物处理"; fi
say "- 构建策略：$BUILD_MODE，本次构建：$needs_build"
say ""
say "- 时间：$(date '+%Y-%m-%d %H:%M:%S %z')"
say "- 主机：$(uname -srm)"
say "- Java：$("$JAVA" -version 2>&1 | head -n 1)"
say "- VMP：$VERSION（$VMP）"
say "- Git：$(git -C "$ROOT" describe --always --dirty 2>/dev/null || echo unknown)"
say "- 重复次数：$RUNS 个进程，报告取中位数。标注单次的转换除外。"
say "- CPU 绑定：${CPU:-未绑定}"
say ""

# ---------------------------------------------------------------------------
# 1. 解释器微基准
# ---------------------------------------------------------------------------

if selected micro; then
    say "## 1. 解释器微基准（tools/benchJava/VmpBench.java）"
    say ""
    mkdir -p "$WORK/vmpbench"
    "$JAVAC" -cp "$(classpath "$LIB/*")" -d "$WORK/vmpbench" "$ROOT/tools/benchJava/VmpBench.java" >"$LOGS/javac-vmpbench.log" 2>&1 \
        || die "failed to compile VmpBench.java (see $LOGS/javac-vmpbench.log)"
    VMPBENCH_RAW="$LOGS/vmpbench-raw.txt"
    : > "$VMPBENCH_RAW"
    for ((i=1; i<=RUNS; i++)); do
        run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$(classpath "$WORK/vmpbench:$LIB/*")" VmpBench \
            >>"$VMPBENCH_RAW" 2>"$LOGS/vmpbench-$i.err" \
            || { cat "$LOGS/vmpbench-$i.err" >&2; die "VmpBench failed in run $i"; }
    done
    say "| 用例 | 指令数 | 步数 | 单次中位 (µs) | ns/步 | 百万步/秒 |"
    say "| --- | ---: | ---: | ---: | ---: | ---: |"
    for case in sum calls constants arrays shared; do
        us="$(metric_median "$VMPBENCH_RAW" "$case" us)"
        instructions="$(stable_field "$VMPBENCH_RAW" "$case" instructions)"
        steps="$(stable_field "$VMPBENCH_RAW" "$case" steps)"
        ns_per_step="$(awk -v s="$steps" -v u="$us" 'BEGIN { if (s > 0) printf "%.2f", u * 1000 / s; else printf "NA" }')"
        msteps="$(awk -v s="$steps" -v u="$us" 'BEGIN { if (u > 0) printf "%.1f", s / u; else printf "NA" }')"
        say "| $case | $instructions | $steps | $(fmt1 "$us") | $ns_per_step | $msteps |"
    done
    compile_us="$(metric_median "$VMPBENCH_RAW" compile us)"
    say ""
    say "编译：**$(fmt1 "$compile_us") µs/次**（VmpBench 固定 N=30000，每个进程预热 10 组、取 11 组中位数，再对 $RUNS 个进程取中位数）。"
    say ""
fi

if selected compile; then
    say "## 重复编译 XYJ（同一 JVM 内复用编译器）"
    say ""
    mkdir -p "$WORK/compiler"
    "$JAVAC" -cp "$(classpath "$LIB/*")" -d "$WORK/compiler" "$ROOT/tools/benchJava/CompileBench.java" \
        >"$LOGS/javac-compilebench.log" 2>&1 || die "see $LOGS/javac-compilebench.log"
    raw="$LOGS/compilebench.txt"
    for ((i=1; i<=RUNS; i++)); do
        (cd "$ROOT" && run_pinned "$JAVA" -Xms256m -Xmx256m -cp "$(classpath "$WORK/compiler:$LIB/*")" CompileBench) \
            >>"$raw" 2>"$LOGS/compilebench-$i.err" || die "see $LOGS/compilebench-$i.err"
    done
    say "| 负载 | µs/次 | 线程分配 B/次 | 字节码哈希 |"
    say "| --- | ---: | ---: | --- |"
    for name in loop types text collections; do
        hash="$(stable_field "$raw" "$name" hash)"
        us="$(metric_median "$raw" "$name" us)"
        bytes="$(metric_median "$raw" "$name" bytes)"
        say "| $name | $(fmt1 "$us") | $(fmt1 "$bytes") | $hash |"
    done
    say ""
fi

# 2. XYJ 端到端工作负载
# ---------------------------------------------------------------------------

compile_xyj() {
    local name="$1" level="$2" log="$LOGS/compile-$1-$2.log"
    "$VMP" compile "-$level" "$ROOT/tools/bench/$name.xyj" "$WORK/compiled/$name-$level.vmp" \
        >"$log" 2>&1 || { cat "$log" >&2; die "compile failed: $name"; }
}

measure_cli() {
    local name="$1" n="$2" heap="$3" expected="$4"
    shift 4
    local i start end wall result err row steps stack calls peak elapsed first_steps=""
    local heap_peak=0 stack_peak=0 call_peak=0
    local wall_file="$LOGS/wall-$name.txt" stats_file="$LOGS/stats-$name.txt"
    for ((i=1; i<=RUNS; i++)); do
        err="$LOGS/$name-$i.err"
        start="$(now_ms)"
        run_pinned "$VMP" run --stats --max-steps 500000000 --stack-size 512 --heap-size "$heap" \
            "$@" "$n" >"$LOGS/$name-$i.out" 2>"$err" || { cat "$err" >&2; die "run failed: $name"; }
        end="$(now_ms)"
        wall=$((end - start))
        result="$(tr -d '\r' < "$LOGS/$name-$i.out")"
        [[ "$result" == "$expected" ]] || die "$name run $i: expected $expected, got $result"
        if [[ "$name" == coverage-O0 ]]; then
            grep -q '^COVERAGE ' "$err" || die "missing coverage report: $err"
        fi
        row="$(awk '/^steps=/ { sub(/\r$/, ""); print }' "$err")"
        [[ "$row" =~ ^steps=([0-9]+)\ stackPeak=([0-9]+)\ callPeak=([0-9]+)\ heapUsed=[0-9]+\ heapPeak=([0-9]+)\ elapsedNs=([0-9]+)$ ]] \
            || die "invalid stats: $err"
        steps="${BASH_REMATCH[1]}"; stack="${BASH_REMATCH[2]}"; calls="${BASH_REMATCH[3]}"
        peak="${BASH_REMATCH[4]}"; elapsed="${BASH_REMATCH[5]}"
        [[ "$elapsed" -gt 0 && "$wall" -ge 0 ]] || die "invalid timing: $err"
        [[ -z "$first_steps" || "$first_steps" == "$steps" ]] || die "$name: inconsistent steps"
        first_steps="$steps"
        if ((peak > heap_peak)); then heap_peak=$peak; fi
        if ((stack > stack_peak)); then stack_peak=$stack; fi
        if ((calls > call_peak)); then call_peak=$calls; fi
        printf '%s\n' "$row" >>"$stats_file"
        printf '%s\n' "$wall" >>"$wall_file"
        printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
            "$name" "$i" "$n" "$heap" "$result" "$steps" "$elapsed" "$wall" "$stack" "$calls" "$peak" >>"$OUT/samples.csv"
    done
    local ns vm_ms rate wall_ms
    ns="$(stat_value "$stats_file" elapsedNs | median)"
    vm_ms="$(awk -v ns="$ns" 'BEGIN { printf "%.3f", ns / 1000000 }')"
    rate="$(awk -v n="$ns" -v s="$steps" 'BEGIN { printf "%.2f", s * 1000 / n }')"
    wall_ms="$(median < "$wall_file")"
    say "| $name | $n | $result | $steps | $vm_ms | $(fmt1 "$wall_ms") | $rate | $heap_peak | $stack_peak | $call_peak |"
}

cli_table() {
    say ""
    say "| 负载 | N | 返回值 | 步数 | VM 中位 ms | 墙钟中位 ms | 百万步/秒 | 堆峰值 | 栈峰值 | 调用深度峰值 |"
    say "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
}

if selected xyj || selected modes; then
    mkdir -p "$WORK/compiled"
    echo 'case,run,n,heapLimit,result,steps,elapsedNs,wallMs,stackPeak,callPeak,heapPeak' > "$OUT/samples.csv"
    say "VM 时间来自 elapsedNs。墙钟含启动、加载与输出，源码运行还包含编译。各轮数据见 samples.csv。"
    say ""
fi
if selected xyj; then
    say "## 2. XYJ 预编译执行（-O1）"
    cli_table
    while IFS=: read -r name n heap expected; do
        [[ -z "$WORKLOAD" || "$name" == "$WORKLOAD" ]] || continue
        compile_xyj "$name" O1
        measure_cli "$name" "$n" "$heap" "$expected" "$WORK/compiled/$name-O1.vmp"
    done <<< "$WORKLOADS"
    say ""
fi

if selected modes; then
    say "## 3. 执行模式（loop）"
    say ""
    say "分别对比预编译文件的优化级别，以及同为 -O0 源码时开启覆盖率的影响。"
    cli_table
    for level in O1 O0; do
        program="$WORK/compiled/loop-$level.vmp"
        [[ -f "$program" ]] || compile_xyj loop "$level"
        measure_cli "binary-$level" 200000 65536 -1474936480 "$program"
    done
    measure_cli source-O0 200000 65536 -1474936480 -O0 "$ROOT/tools/bench/loop.xyj"
    measure_cli coverage-O0 200000 65536 -1474936480 -O0 --coverage "$ROOT/tools/bench/loop.xyj"
    say ""
    mode_ratio() {
        local base current
        base="$(stat_value "$LOGS/stats-$1.txt" elapsedNs | median)"
        current="$(stat_value "$LOGS/stats-$2.txt" elapsedNs | median)"
        awk -v b="$base" -v c="$current" 'BEGIN { printf "%.2fx", c / b }'
    }
    say "VM 中位耗时比：字节码 O0/O1 为 $(mode_ratio binary-O1 binary-O0)，源码覆盖率开启/关闭为 $(mode_ratio source-O0 coverage-O0)。"
    say ""
fi

# 4. 方法虚拟化
# ---------------------------------------------------------------------------

if { selected protect && [[ "$SKIP_PROTECT" == 0 ]]; } || { selected artifacts && [[ "$SKIP_CRYPTO" == 0 ]]; }; then
    mkdir -p "$WORK/java/score" "$WORK/java/functions" "$WORK/methodbench"
    "$JAVAC" -d "$WORK/java/score" "$ROOT/src/test/fixtures/Score.java" >"$LOGS/javac-score.log" 2>&1 \
        || die "failed to compile src/test/fixtures/Score.java"
    "$JAR" --create --file "$WORK/score.jar" --main-class demo.Score -C "$WORK/java/score" . >"$LOGS/jar-score.log" 2>&1 \
        || die "failed to create score.jar"
fi

if selected protect && [[ "$SKIP_PROTECT" == 0 ]]; then
    say "## 4. 方法虚拟化（JAR）"
    say ""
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
    for ((i=1; i<=RUNS; i++)); do
        output="$WORK/score-protected-$i.jar"
        start="$(now_ms)"
        run_pinned "$VMP" protect "$WORK/score.jar" "$output" "${SCORE_TARGETS[@]}" \
            >"$LOGS/protect-score-$i.log" 2>&1 \
            || { cat "$LOGS/protect-score-$i.log" >&2; die "protect Score failed"; }
        end="$(now_ms)"
        check_log="$LOGS/protect-check-score-$i.log"
        run_pinned "$VMP" protect check "$output" >"$check_log" 2>&1 \
            || { cat "$check_log" >&2; die "Score check failed in run $i"; }
        printf '%s\n' "$((end - start))" >> "$protect_wall"
    done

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
        die "Functions output mismatch"
    fi

    say "| 转换 | 中位耗时 (ms) | 输入字节 | 输出字节 |"
    say "| --- | ---: | ---: | ---: |"
    score_protect_med="$(median < "$protect_wall")"
    say "| Score JAR（6 个方法） | $(fmt1 "$score_protect_med") | $(wc -c < "$WORK/score.jar") | $(wc -c < "$WORK/score-protected-1.jar") |"
    say "| Functions JAR（4 个工厂/方法，单次） | $functions_protect_ms | $(wc -c < "$WORK/functions.jar") | $(wc -c < "$WORK/functions-protected.jar") |"
    say ""
    say "Functions 转换前后 \`java -jar ... 7\` 输出：**$functions_result**；每轮 Score 和单次 Functions 产物均通过 \`protect check\`。转换耗时包含 JVM 启动。"
    say ""

    "$JAVAC" -cp "$(classpath "$WORK/score.jar")" -d "$WORK/methodbench" "$ROOT/tools/benchJava/MethodBench.java" >"$LOGS/javac-methodbench.log" 2>&1 \
        || { cat "$LOGS/javac-methodbench.log" >&2; die "failed to compile MethodBench.java"; }

    for version in original protected; do
        for mode in default switch; do
            raw="$LOGS/method-$version-$mode.txt"
            : > "$raw"
            for ((i=1; i<=RUNS; i++)); do
                jar="$WORK/score.jar"
                if [[ "$version" == protected ]]; then jar="$WORK/score-protected-$i.jar"; fi
                if [[ "$mode" == "switch" ]]; then
                    run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$(classpath "$WORK/methodbench:$jar")" MethodBench switch \
                        >>"$raw" 2>>"$LOGS/method-$version-$mode.err" \
                        || { cat "$LOGS/method-$version-$mode.err" >&2; die "MethodBench failed ($version/$mode)"; }
                else
                    run_pinned "$JAVA" -Xms64m -Xmx64m -cp "$(classpath "$WORK/methodbench:$jar")" MethodBench \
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
            orig_ns="$(metric_median "$LOGS/method-original-$mode.txt" "$case" "ns/call")"
            prot_ns="$(metric_median "$LOGS/method-protected-$mode.txt" "$case" "ns/call")"
            orig_b="$(metric_median "$LOGS/method-original-$mode.txt" "$case" "B/call")"
            prot_b="$(metric_median "$LOGS/method-protected-$mode.txt" "$case" "B/call")"
            ratio="$(awk -v o="$orig_ns" -v p="$prot_ns" 'BEGIN { if (o > 0) printf "%.2fx", p / o; else printf "NA" }')"
            orig_sum="$(stable_field "$LOGS/method-original-$mode.txt" "$case" checksum)"
            prot_sum="$(stable_field "$LOGS/method-protected-$mode.txt" "$case" checksum)"
            if [[ -n "$orig_sum" && "$orig_sum" == "$prot_sum" ]]; then
                verdict="一致"
            else
                die "MethodBench checksum mismatch: $mode/$case"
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

if selected artifacts && [[ "$SKIP_CRYPTO" == 0 ]]; then
    say "## 5. 产物处理（VME 加密、签名、DEX 转换）"
    say ""
    PASSWORD="vmp-bench-password"
    enc_wall="$LOGS/crypto-encrypt-wall.txt"
    dec_wall="$LOGS/crypto-decrypt-wall.txt"
    : > "$enc_wall"
    : > "$dec_wall"
    roundtrip="一致"
    encrypted_size=0
    for ((i=1; i<=RUNS; i++)); do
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
            die "VME roundtrip mismatch in run $i"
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
            for ((i=1; i<=RUNS; i++)); do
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
                    die "signature verification failed: $LOGS/verify-$i.log"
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
            die "keytool failed: $LOGS/keytool-gen.log or $LOGS/keytool-export.log"
        fi
    else
        say "签名基准跳过：未找到 keytool。"
        say ""
    fi

    d8_jar="${D8_JAR:-}"
    d8_mode=""
    d8_path=""
    r8_cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/com.android.tools/r8"
    if [[ -n "$d8_jar" && ! -f "$d8_jar" ]]; then
        die "D8_JAR not found: $d8_jar"
    fi
    if [[ -z "$d8_jar" && -d "$r8_cache" ]]; then
        d8_jar="$(find "$r8_cache" -type f -name 'r8-[0-9]*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' | sort -V | tail -n 1)"
    fi
    if [[ -n "$d8_jar" && -f "$d8_jar" ]]; then
        d8_mode="jar"
    elif command -v d8 >/dev/null 2>&1; then
        d8_mode="cmd"
        d8_path="$(command -v d8)"
    fi
    if [[ -n "$d8_mode" ]]; then
        say "D8：${d8_jar:-$d8_path}"
        say ""
        mkdir -p "$WORK/dex"
        d8_ok=0
        if [[ "$d8_mode" == "jar" ]]; then
            if run_pinned "$JAVA" -cp "$(classpath "$d8_jar")" com.android.tools.r8.D8 --release --min-api 24 --thread-count 1 \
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
                    die "DEX check failed: $LOGS/protect-check-dex.log"
                fi
                say "| DEX 转换 | 耗时 (ms) | 输入字节 | 输出字节 | protect check |"
                say "| --- | ---: | ---: | ---: | --- |"
                say "| Score DEX（6 个方法，单次） | $dex_ms | $(wc -c < "$DEX_INPUT") | $(wc -c < "$WORK/score-protected.dex") | $dex_check |"
                say ""
                say "DEX 仅在本机做格式转换并检查结构；未在 Android ART 上运行，也没有 Android 运行时耗时数据。"
                say ""
            else
                die "DEX conversion failed: $LOGS/protect-dex.log"
            fi
        else
            die "D8 failed: $LOGS/d8.log"
        fi
    else
        say "DEX 基准跳过：未找到 d8 命令或 Gradle 缓存中的 r8 jar。可通过 D8_JAR 指定。"
        say ""
    fi
fi

say "## 说明"
say ""
say "- 本脚本测量 JVM 上的解释执行、托管堆、标准库、方法虚拟化与产物处理；不测量 Android ART 上的运行耗时。"
say "- VmpBench 的指令与步数、MethodBench 的校验值由工具自身输出；校验失败会终止测试并返回非零状态。"
say "- 机器负载、频率、温度和后台任务都会影响短时测量；需要对比两版代码时，请用相同参数分别运行并比较中位数。"
say "- 原始日志保存在 \`$LOGS\`；报告保存在 \`$REPORT\`。"
say ""

printf 'Report: %s\n' "$REPORT"
