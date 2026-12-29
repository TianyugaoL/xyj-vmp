"""Inspect a Linux distribution on any host, or run the full Linux release checks."""
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import posixpath
import re
import stat
import subprocess
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile


def require(condition, message):
    if not condition:
        raise SystemExit(message)


SCORE_SOURCE = Path(__file__).resolve().parents[2] / "src/test/fixtures/Score.java"


def check_archive(archive):
    scripts = {"vmp/bin/vmp", "vmp/smoke-linux.sh"}
    required = scripts | {
        "vmp/README.md", "vmp/docs/README.md", "vmp/examples/main.xyj",
        "vmp/examples/ledger/main.xyj", "vmp/examples/ledger/transactions.csv",
        "vmp/examples/vmflow/main.xyj", "vmp/examples/vmflow/vmflow.xyjar",
        "vmp/examples/vmflow/sample.vmasm",
        "vmp/tools/BENCHMARK.md", "vmp/tools/benchJava/MethodBench.java",
        "vmp/tools/benchJava/VmpBench.java", "vmp/tools/benchJava/RuntimeBench.java",
    }
    seen = set()
    files = set()
    links = []
    headings = {}
    runtimes = []
    classpath = set()
    # Read members in order. Linux paths must remain case-sensitive on Windows.
    with tarfile.open(archive, "r:gz") as package:
        for member in package:
            path = PurePosixPath(member.name)
            require(path.parts[:1] == ("vmp",) and ".." not in path.parts
                    and str(path) == member.name and "\\" not in member.name, f"Invalid path {path}")
            require(member.isfile() or member.isdir(), f"Unexpected entry {path}")
            require(path not in seen, f"Duplicate entry {path}")
            seen.add(path)
            mode = 0o755 if member.isdir() or member.name in scripts else 0o644
            require(stat.S_IMODE(member.mode) == mode, f"Wrong permissions on {path}: {member.mode:o}")
            if member.isdir():
                continue
            files.add(member.name)
            if member.name in scripts:
                data = package.extractfile(member).read()
                require(data.startswith(b"#!") and b"\r" not in data, f"Invalid Unix script: {path}")
                if member.name == "vmp/bin/vmp":
                    # Parse Gradle's Unix launcher without evaluating any shell code.
                    entries = re.findall(r"^CLASSPATH=(.*)$", data.decode("utf-8"), re.MULTILINE)
                    require(len(entries) == 1, "Expected one launcher CLASSPATH")
                    for item in entries[0].split(":"):
                        require(re.fullmatch(r"\$APP_HOME/lib/[^/\s]+\.jar", item),
                                f"Invalid launcher classpath entry: {item}")
                        classpath.add("vmp/" + item.removeprefix("$APP_HOME/"))
            elif path.suffix == ".md":
                text = package.extractfile(member).read().decode("utf-8")
                headings[member.name] = {
                    re.sub(r"[^\w -]", "", title.lower()).replace(" ", "-")
                    for title in re.findall(r"^#{1,6} +(.+)$", text, re.MULTILINE)
                }
                for link in re.findall(r"\]\(([^)]*)\)", text):
                    require(link.strip(), f"Empty link in {path}")
                    if "://" not in link:
                        links.append((path, link))
            elif path.parent == PurePosixPath("vmp/lib") and path.match("vmp-*.jar"):
                runtimes.append(member.name)
                check_runtime(package.extractfile(member).read())
    require(required <= files, f"Missing package files: {sorted(required - files)}")
    require(len(runtimes) == 1, f"Expected one VMP runtime JAR, found {runtimes}")
    require(classpath <= files, f"Missing launcher dependencies: {sorted(classpath - files)}")
    require(runtimes[0] in classpath, "VMP runtime missing from launcher classpath")
    require(any(name.startswith("vmp/lib/kotlin-stdlib-") for name in classpath),
            "Kotlin standard library missing from launcher classpath")
    for doc, link in links:
        target, _, anchor = link.partition("#")
        resolved = posixpath.normpath(str(doc.parent / target)) if target else str(doc)
        require(resolved in files, f"Broken link in {doc}: {link}")
        if anchor and resolved in headings:
            require(anchor in headings[resolved], f"Missing heading in {doc}: {link}")
    print(f"PASS Linux archive: {len(files)} files, {len(links)} local links, script and JAR permissions")


def unpack(archive, work):
    check_archive(archive)
    subprocess.run(["tar", "-xzf", archive, "-C", work], check=True)
    return work / "vmp"


def check_runtime(data):
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        required = {"vmp/runtime/classes.dex", "vmp/editor.py", "vmp/version.txt",
                    "cn/xingyeji/vmp/MainKt.class"}
        required.update(f"vmp/stdlib/{name}.xyj" for name in
                        ("array", "csv", "deque", "functional", "map", "math", "text"))
        missing = required.difference(jar.namelist())
        require(not missing, f"Missing runtime entries: {sorted(missing)}")
        require(jar.testzip() is None, "Damaged runtime JAR")
        for entry in jar.infolist():
            mode = 0o755 if entry.is_dir() else 0o644
            require(stat.S_IMODE(entry.external_attr >> 16) == mode, f"Wrong mode in JAR: {entry.filename}")


def verify_editor(vm, work, run):
    source = work / "main.xyj"
    dep = work / "local module.xyj"
    dep.write_text("public fun value() = 42;", encoding="utf-8")
    run(vm, "pkg", "init")
    run(vm, "pkg", "add", "demo", dep.name)
    run(vm, "pkg", "check")
    source.write_text('import "pkg:demo" as lib;fun main(){/* { /* } */ */writeln("🌍;{}");return lib.value();}')
    require(run(vm, "pkg", "diff") == [], "Unmodified dependency differs")
    graph = run(vm, "pkg", "graph", source.name)
    require("main.xyj -> local module.xyj [pkg:demo]" in graph, graph)
    run(vm, "fmt", "--check", source, status=1, diagnostic="Formatting required")
    run(vm, "fmt", "--write", source)
    run(vm, "fmt", "--check", source)
    require(run(vm, "run", source) == ["🌍;{}", "42"], "Formatted source failed")

    guarded = work / "guarded.xyj"
    guarded.write_text('fun main():Int{val line=readln()?:"";return line?.length?:-1}', encoding="utf-8")
    run(vm, "fmt", "--write", guarded)
    run(vm, "fmt", "--check", guarded)
    formatted = guarded.read_text(encoding="utf-8")
    require('readln() ?: ""' in formatted and "line?.length ?: -1" in formatted, formatted)
    require(run(vm, "run", guarded) == ["0"], "Formatted fallback changed semantics")

    uri = source.as_uri()
    ref = {"uri": uri}
    doc = {"textDocument": ref}
    position = {**doc, "position": {"line": 0, "character": 5}}
    library = work / "numbers.xyj"
    library.write_text("private fun hidden() = 21\nfun value() = hidden() * 2\n", encoding="utf-8")
    nested = work / "views/report.xyj"
    nested.parent.mkdir()
    nested_source = "import numbers.value as answer\nfun show() = answer()\n"
    nested.write_text(nested_source, encoding="utf-8")
    project = "import numbers as math\nimport views.report\nfun main() = math.value()"
    nested_doc = {"textDocument": {"uri": nested.as_uri()}}
    call = {**nested_doc, "position": {"line": 1, "character": 15}}
    scoped = 'fun a() { val x = 1; return x }\nfun main() { println("\U0001f600"); val x = 2; return x }'
    second = scoped.splitlines()[1]
    def column(index):
        return len(second[:index].encode("utf-16-le")) // 2

    methods = 'fun main() {\nval s: String = "🌍 hi"\nval a: Array<String> = s.words()\nreturn a.joinText(",").length\n}'
    counter = "class C(var n: Int) {\nfun twice() = this.add(2)\nfun add(x: Int) = this.n + x\n}\nfun main() {\nval c = C(40)\nreturn c.twice()\n}"
    pattern = "fun main(): Int {\nval (left, _, right) = [3,4,5]\nreturn left + right\n}"
    messages = [
        ("initialize", {}),
        ("textDocument/didOpen", {"textDocument": {**ref, "text": "fun main() = false + 1;"}}),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": "fun main()=42;"}]}),
        ("textDocument/hover", position),
        ("textDocument/definition", position),
        ("textDocument/completion", position),
        ("textDocument/documentSymbol", doc),
        ("textDocument/formatting", doc),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": project}]}),
        ("textDocument/completion", {**doc, "position": {"line": 2, "character": 18}}),
        ("textDocument/definition", {**doc, "position": {"line": 2, "character": 19}}),
        ("textDocument/didOpen", {"textDocument": {"uri": nested.as_uri(), "text": nested_source}}),
        ("textDocument/definition", call),
        ("textDocument/hover", call),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": scoped}]}),
        ("textDocument/definition", {**doc, "position": {"line": 1, "character": column(second.rindex("x"))}}),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": methods}]}),
        ("textDocument/completion", {**doc, "position": {"line": 2, "character": methods.splitlines()[2].index("words")}}),
        ("textDocument/hover", {**doc, "position": {"line": 2, "character": methods.splitlines()[2].index("words") + 2}}),
        ("textDocument/completion", {**doc, "position": {"line": 3, "character": 9}}),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": pattern}]}),
        ("textDocument/definition", {**doc, "position": {"line": 2, "character": 15}}),
        ("textDocument/documentSymbol", doc),
        ("textDocument/didChange", {**doc, "contentChanges": [{"text": counter}]}),
        ("textDocument/completion", {**doc, "position": {"line": 6, "character": 9}}),
        ("textDocument/definition", {**doc, "position": {"line": 1, "character": 20}}),
        ("textDocument/hover", {**doc, "position": {"line": 6, "character": 11}}),
        ("shutdown", {}),
        ("exit", {}),
    ]
    frames = bytearray()
    for i, (method, params) in enumerate(messages):
        packet = {"jsonrpc": "2.0", "method": method, "params": params}
        if method not in ("textDocument/didOpen", "textDocument/didChange", "exit"):
            packet["id"] = i
        data = json.dumps(packet).encode()
        frames.extend(f"Content-Length: {len(data)}\r\n\r\n".encode() + data)
    output = subprocess.run([vm, "lsp"], cwd=work, input=frames, capture_output=True, check=True, timeout=60)
    stream = io.BytesIO(output.stdout)
    replies = []
    while header := stream.readline():
        size = int(header.split(b":")[1])
        require(stream.readline() == b"\r\n", "Bad LSP header")
        replies.append(json.loads(stream.read(size)))
    require(len(replies) == len(messages) - 1 and replies[1]["params"]["diagnostics"] and
            not replies[2]["params"]["diagnostics"] and "main" in replies[3]["result"]["contents"]["value"]
            and replies[4]["result"]["uri"] == uri and {"label": "main"} in replies[5]["result"]
            and replies[6]["result"][0]["name"] == "main" and replies[7]["result"][0]["newText"].endswith("\n"),
            replies)
    require(not replies[8]["params"]["diagnostics"] and replies[9]["result"] == [{"label": "value"}]
            and not replies[11]["params"]["diagnostics"] and replies[10]["result"] == replies[12]["result"]
            and replies[12]["result"]["uri"] == library.as_uri()
            and replies[12]["result"]["range"]["start"] == {"line": 1, "character": 4}
            and "fun value()" in replies[13]["result"]["contents"]["value"], replies[8:])
    require(not replies[14]["params"]["diagnostics"] and
            replies[15]["result"]["range"]["start"] == {"line": 1, "character": column(second.index("x"))},
            replies[14:])
    text_methods = {item["label"] for item in replies[17]["result"]}
    array_methods = {item["label"] for item in replies[19]["result"]}
    require(not replies[16]["params"]["diagnostics"] and "splitText" in text_methods and "chunked" not in text_methods
            and "String.words(): Array<String>" in replies[18]["result"]["contents"]["value"]
            and "joinText" in array_methods and "sum" not in array_methods and "trim" not in array_methods, replies[16:])
    details = {item["label"]: item["detail"] for item in replies[19]["result"]}
    require("sorted" not in details and "Array<String>.sortedBy(key: (String) -> Int)" in details["sortedBy"], details)
    require(not replies[20]["params"]["diagnostics"] and
            replies[21]["result"]["range"]["start"] == {"line": 1, "character": pattern.splitlines()[1].index("right")}
            and [item["name"] for item in replies[22]["result"]] == ["main", "left", "right"], replies[20:])
    require(not replies[23]["params"]["diagnostics"] and
            [item["label"] for item in replies[24]["result"]] == ["twice", "add"]
            and replies[25]["result"]["range"]["start"] == {"line": 2, "character": 4}
            and "fun twice()" in replies[26]["result"]["contents"]["value"], replies[23:])
    dep.write_text("public fun value() = 0;")
    diff = run(vm, "pkg", "diff", status=1, diagnostic="differ from xyj.lock")
    require(len(diff) == 1 and "actual=" in diff[0], diff)
    run(vm, "pkg", "check", status=1, diagnostic="checksum mismatch")
    run(vm, "check", source, status=1, diagnostic="checksum mismatch")
    run(vm, "pkg", "remove", "demo")
    run(vm, "check", source, status=1, diagnostic="Unknown package")
    print("PASS local package checksums, formatter idempotence and LSP stdio session")


def verify_source_map(vm, work, run):
    source = work / "scopes.xyj"
    source.write_text("""fun main() {
    let x = 4;
    if (x > 0) {
        let x = 8;
        print(x);
    }
    if (x > 1) {
        let y = 3;
        print(y);
    }
    return x;
}
""", encoding="utf-8")
    binary = work / "scopes.vmp"
    run(vm, "compile", "-O0", "--source-map", source, binary)
    source.unlink()
    commands = "until :5\np x\nuntil :9\np y\np x\nuntil :11\np y\nq\n"
    debug = run(vm, "debug", "--source-map", binary, stdin=commands)
    require([line for line in debug if line.startswith(("x=", "y=", "Unknown variable"))] ==
            ["x=8", "y=3", "x=4", "Unknown variable 'y' in frame #0"], debug)
    print("PASS external source map, shadowing and slot reuse without source files")


def verify_compatibility(vm, work, run):
    # Independent golden bytes from BytecodeTest: PUSH -1, PUSH 64, ADD, RET.
    images = [
        "564d500000000001000000083843884500000003ffffffff000000030000004000000001000000000000000000000000",
        "564d50000000000200000008d5f881db03010380010100",
        "564d5000000000030000000811dc2a11d00380010100",
    ]
    for version, image in enumerate(images, 1):
        binary = work / f"兼容 v{version}.vmp"
        binary.write_bytes(bytes.fromhex(image))
        for mode in ([], ["--sandbox"]):
            require(run(vm, "run", *mode, binary) == ["63"], f"Bad v{version} result")
    future = work / "future.vmp"
    future.write_bytes(bytes.fromhex(images[-1].replace("00000003", "00000004", 1)))
    run(vm, "run", future, status=1, diagnostic="Unsupported VMP version")

    source = Path(__file__).resolve().parents[2] / "src/test/fixtures/recursive-sum.vmasm"
    for heap in ("32m", "128m"):
        env = dict(os.environ, JAVA_OPTS=f"-Xmx{heap}")
        for mode in ([], ["--sandbox"]):
            args = [vm, "run", "--diagnostics=jsonl", *mode]
            result = subprocess.run([*args, source, "10000"], env=env, cwd=work, timeout=30,
                                    capture_output=True, encoding="utf-8")
            if mode:
                require(result.returncode == 1 and not result.stdout, result.stderr)
                fault = json.loads(result.stderr)
                require(fault["resource"] == "callDepth" and fault["limit"] == fault["used"] == 8192
                        and fault["source"] == "sandbox" and fault["requested"] == 1, fault)
            else:
                require(result.returncode == 0 and result.stdout.strip() == "50005000", result.stderr)
        override = subprocess.check_output([vm, "run", "--sandbox", "--max-depth=10001", source, "10000"],
                                           env=env, cwd=work, timeout=30, encoding="utf-8")
        require(override.strip() == "50005000", override)
    print("PASS v1/v2/v3, unsupported version, ordinary/sandbox/override at 32 and 128 MiB")


def verify(root, work, d8):
    def run(*args, status=0, diagnostic=None, stdin=""):
        result = subprocess.run(args, cwd=work, input=stdin, capture_output=True, encoding="utf-8", timeout=120)
        require(result.returncode == status and (not diagnostic or diagnostic in result.stderr),
                f"Unexpected result for {args} (exit {result.returncode})\n{result.stdout}\n{result.stderr}")
        return result.stdout.splitlines()

    vm = root / "bin/vmp"
    examples = root / "examples"
    verify_compatibility(vm, work, run)
    verify_source_map(vm, work, run)
    smoke = run(root / "smoke-linux.sh")
    require(smoke and smoke[-1] == "VMP smoke test passed", smoke)
    flow = examples / "vmflow"
    listing = run(vm, "disassemble", flow / "sample.vmasm")
    analysis = run(vm, "run", "--quiet", flow / "vmflow.xyjar", stdin="\n".join(listing))
    require(analysis and analysis[-1] == "unreachable pc=10..10", analysis)
    ranking = examples / "ranking/main.xyj"
    run(vm, "fmt", "--check", ranking)
    entry = run(vm, "stdlib", "--methods", "Array<Player>", "--find", "maxBy", "--jsonl")
    require(json.loads(entry[0])["signature"] == "Array<Player>.maxBy(key: (Player) -> Int): Player", entry)
    logs = examples / "logs/main.xyj"
    log_input = (logs.parent / "input.txt").read_text(encoding="utf-8")
    log_output = ["WARN  | retry in 2s", "ERROR | 服务 unavailable 🌍 | status=503", "invalid line 5",
                  "WARN  | recovered", "kept=3 errors=1 invalid=1"]
    run(vm, "fmt", "--check", logs)
    methods = [json.loads(row) for row in run(vm, "stdlib", "--methods", "String", "--find", "split", "--jsonl")]
    require([item["name"] for item in methods] == ["split", "splitText"], methods)
    windows = examples / "windows/main.xyj"
    run(vm, "fmt", "--check", windows)
    rows = run(vm, "check", "--jsonl", "--both", "--max-instructions=10", windows, "-",
               stdin="fun main() = 1", status=1, diagnostic="1 of 2 checks failed")
    large, small = map(json.loads, rows)
    require(large["path"] == str(windows) and not large["ok"] and large["instructions"] == large["o1"]
            and large["delta"] == large["o1"] - large["o0"] and large["limit"] == 10 and large["error"], large)
    require(small["ok"] and small["path"] == "-" and small["instructions"] <= 10, small)
    formatted = run(vm, "fmt", "-", stdin="fun main(): Int = [1,2,3][1 : ].size")
    require(formatted == ["fun main(): Int = [1, 2, 3][1:].size"], formatted)
    guards = examples / "guards/main.xyj"
    run(vm, "fmt", "--check", guards)
    run(vm, "check", "--both", "--max-instructions=130", guards)
    nullable = examples / "nullable/main.xyj"
    run(vm, "fmt", "--check", nullable)
    report = run(vm, "check", "--both", nullable)
    require(any("O0=" in row and "O1=" in row and "delta=" in row for row in report), report)
    for level in ("-O0", "-O1"):
        results = run(vm, "test", level, "--check-heap", examples)
        require(results and results[-1] == "Tests: passed=10 failed=0 errors=0", results)
        for data, expected in (("Li\n山\n", "Li 山 (3)"), ("Li\n", "Missing name"), ("\n山\n", "Missing name")):
            output = run(vm, "run", level, "--quiet", "--verify-refs", "--verify-assigned", guards, stdin=data)
            require(output == [expected], output)
        ranking_app = work / f"ranking{level}.xyjar"
        run(vm, "compile", level, ranking, ranking_app)
        for program, flags in ((ranking, [level]), (ranking_app, [])):
            for args, expected in (
                (["甲=93", "Ada=100", "Bob=100", "Kei=-8"], ["range=-8..100 leaders=Ada, Bob", "1. Ada 100",
                    "2. Bob 100", "3. 甲 93", "4. Kei -8", "others=2"]),
                ([], ["No players"]),
                (["Ada=20", "Bob=oops"], ["Invalid entry 2"]),
            ):
                output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", "--check-heap",
                             program, "--", *args)
                require(output == expected, output)
        log_app = work / f"logs{level}.xyjar"
        run(vm, "compile", level, logs, log_app)
        for program, flags in ((logs, [level]), (log_app, [])):
            output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", program, stdin=log_input)
            require(output == log_output, output)
        window_app = work / f"windows{level}.xyjar"
        run(vm, "compile", level, windows, window_app)
        info = json.loads(run(vm, "check", "--jsonl", window_app)[0])
        require(info["ok"] and info["instructions"] > 0, info)
        for program, flags in ((windows, [level]), (window_app, [])):
            for data, expected in (
                ("4, 8,3,9,10\n", ["samples=5 rises=3", "window 1 sum=15", "window 2 sum=20", "window 3 sum=22"]),
                ("-2147483648,2147483647\n", ["samples=2 rises=1"]),
                ("4,,3\n", ["Invalid column 2"]),
            ):
                output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", program, stdin=data)
                require(output == expected, output)
        archive = work / f"nullable{level}.xyjar"
        run(vm, "compile", level, nullable, archive)
        for program, flags in ((nullable, [level]), (archive, [])):
            for data, expected in (("", "No contact"), ("Li\n", "Contact Li (-1)"),
                                   ("Li\n\n", "Contact Li (0)"), ("Li\n🌍\n", "Contact Li (1)")):
                output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", program, stdin=data)
                require(output == [expected], output)
        lines = examples / "input/main.xyj"
        run(vm, "fmt", "--check", lines)
        binary = work / f"input{level}.vmp"
        run(vm, "compile", level, lines, binary)
        for program, flags in ((lines, [level]), (binary, [])):
            for data, expected in (("", "guest length=-1"), ("Amy\n\n", "Amy length=0"), ("Amy\n🌍\n", "Amy length=1")):
                output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", program, stdin=data)
                require(output == [f"name={expected}"], output)
        cart = examples / "cart/main.xyj"
        package = work / f"cart{level}.xyjar"
        run(vm, "compile", level, cart, package)
        for program, flags in ((cart, [level]), (package, [])):
            output = run(vm, "run", *flags, "--quiet", "--check-heap", "--verify-refs", "--verify-assigned", program)
            require(output == ["Ada", "3150"], output)
        named = examples / "named/main.xyj"
        receipt = work / f"receipt{level}.xyjar"
        run(vm, "compile", level, named, receipt)
        for program, flags in ((named, [level]), (receipt, [])):
            output = run(vm, "run", *flags, "--quiet", "--verify-refs", "--verify-assigned", program)
            require(output == ["total=720"], output)
        grades = examples / "grades"
        source = grades / "main.xyj"
        binary = work / f"grades{level}.vmp"
        run(vm, "compile", level, source, binary)
        data = (grades / "scores.csv").read_text(encoding="utf-8")
        for program, flags in ((source, [level]), (binary, [])):
            report = run(vm, "run", *flags, "--quiet", program, stdin=data)
            require(report == ["students=3 total=270"], report)
            malformed = data.replace('",92', '"x,92')
            error = run(vm, "run", *flags, "--quiet", program, stdin=malformed)
            require(error == ["Malformed CSV at lines 3-4"], error)
        ledger = examples / "ledger"
        report = run(vm, "run", level, "--quiet", "--verify", "--input", ledger / "transactions.csv",
                     ledger / "main.xyj", "--", "2026-05")
        require(report == [
            "type,category,transactions,income,expense,net",
            "category,Salary,1,5200.00,0.00,5200.00",
            'category,"Food, groceries",2,2.10,82.35,-80.25',
            "category,Transit,2,0.00,24.50,-24.50",
            "total,,5,5202.10,106.85,5095.25",
        ], f"Unexpected ledger report at {level}: {report}")
    run(vm, "test", "--min-coverage", "70", examples / "main.xyj")
    run(vm, "test", "--exact", "test_loops", "--min-coverage", "100", examples / "main.xyj",
        status=1, diagnostic="LOW COVERAGE")
    print("PASS Linux smoke test, both optimization levels and coverage checks")

    verify_editor(vm, work, run)
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
    run(jdk / "javac", "-encoding", "UTF-8", "-d", "classes", SCORE_SOURCE)
    run(jdk / "jar", "--create", "--file", "score.jar", "--main-class", "demo.Score", "-C", "classes", ".")
    run(jdk / "java", "-cp", d8, "com.android.tools.r8.D8", "--release", "--min-api", "21",
        "--thread-count", "1", "--output", ".", "score.jar")
    methods = [f"demo.Score#{name}(II)I" for name in ("total", "distance", "percent", "adjust", "reward")]
    for source, output in (("score.jar", "protected.jar"), ("classes.dex", "protected.dex")):
        listing = run(vm, "protect", "list", source, "demo.Score")
        require(all(f"OK {name}" in listing for name in methods), listing)
        run(vm, "protect", source, output, *methods)
        run(vm, "protect", "check", output)
        original = (work / output).read_bytes()
        require(original != (work / source).read_bytes(), f"Unchanged {output}")
        run(vm, "protect", source, output, *methods, status=1, diagnostic="Output already exists")
        require(original == (work / output).read_bytes(), f"Overwrote {output}")
    for args in (("7", "6"), ("3", "4", "float"), ("-1024", "6", "switch")):
        expected = run(jdk / "java", "-jar", "score.jar", *args)
        actual = run(jdk / "java", "-jar", "protected.jar", *args)
        require(actual == expected and actual, f"{args}: expected {expected}, got {actual}")
    run(vm, "protect", "score.jar", "invalid.jar", "demo.Score#checkedSum(II)I", status=1)
    require(not (work / "invalid.jar").exists() and not list(work.glob(".vmp-*")), "Partial output left behind")
    print("PASS standalone JAR execution, DEX transformation, validation and failure cleanup")


def main(archive, d8, reports):
    checksum = archive.with_name(archive.name + ".sha256")
    checksum.unlink(missing_ok=True)
    suites = [ET.parse(path).getroot() for path in reports.glob("TEST-*.xml")]
    count = sum(int(suite.attrib["tests"]) for suite in suites)
    require(count > 0, "Missing JUnit test results")
    for suite in suites:
        for key in ("skipped", "errors", "failures"):
            require(int(suite.attrib[key]) == 0, f"{suite.attrib['name']} has {key}")
    print(f"PASS {count} JVM tests in {len(suites)} suites")
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    with tempfile.TemporaryDirectory(prefix="vmp release ") as directory:
        work = Path(directory).resolve()
        verify(unpack(archive, work), work, d8)
    require(hashlib.sha256(archive.read_bytes()).hexdigest() == digest, "Archive changed during verification")
    checksum.write_text(f"{digest}  {archive.name}\n", encoding="utf-8")
    print(f"SHA-256 {digest}  {archive.name}")


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--archive-only":
        check_archive(Path(sys.argv[2]))
    elif len(sys.argv) == 4:
        main(Path(sys.argv[1]).resolve(), sys.argv[2], Path(sys.argv[3]))
    else:
        raise SystemExit("Usage: verify-linux.py --archive-only ARCHIVE | ARCHIVE D8_CLASSPATH REPORTS")
