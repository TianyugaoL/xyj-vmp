package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.model.VmArchive
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.model.VmSourceMap
import cn.xingyeji.vmp.vm.model.VmCode
import java.nio.ByteBuffer
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LinuxCliTest {
    @Test fun checkBothReadsStdinOnceAndNeverRunsMain() {
        val code = "fun main() { return 40 + 2 }"
        fun count(level: String) = invoke("check", level, "-", stdin = code).single().substringAfter("=").toInt()
        val plain = count("-O0")
        val fast = count("-O1")
        assertTrue(fast < plain)
        assertEquals(listOf("OK - instructions O0=$plain O1=$fast delta=${fast - plain}"),
            invoke("check", "--both", "-", stdin = code))
        assertEquals(2, invoke("check", "--both", "examples/input/main.xyj", "-",
            stdin = "fun main() = 1 / 0").size)
        for (option in listOf("-O0", "-O1", "--both")) {
            assertFailsWith<IllegalArgumentException> { invoke("check", "--both", option, "-") }
        }
    }

    @Test fun instructionBudgetIsInclusiveAndUsesOptimizedCountForBoth() {
        val code = "fun main() = 40 + 2"
        val n = invoke("check", "-O1", "-", stdin = code).single().substringAfter("=").toInt()
        val limit = "--max-instructions=$n"
        assertContains(invoke("check", limit, "--both", "-", stdin = code).single(), "O1=$n ")
        assertEquals(invoke("check", "-", stdin = code), invoke("check", "-O1", limit, "-", stdin = code))
        assertFailsWith<IllegalArgumentException> { invoke("check", "-O0", limit, "-", stdin = code) }
        assertFailsWith<IllegalArgumentException> { invoke("check", limit, limit, "-", stdin = code) }
        for (value in listOf("0", "-1", "", "99999999999", "NaN")) {
            assertFailsWith<IllegalArgumentException> { invoke("check", "--max-instructions=$value", "-", stdin = code) }
        }
    }

    @Test fun checkJsonLinesIncludeFailuresCountsAndEscapedPathsInOrder() {
        val rows = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val input = listOf("fun main() = 1").iterator()
        val cli = VmCli({ if (input.hasNext()) input.next() else null }, { rows += it }, { diagnostics += it })
        val result = cli.executeForProcess(listOf("--diagnostics=jsonl", "check", "--both", "--jsonl",
            "--max-instructions=10", "bad\"\n.xyj", "examples/windows/main.xyj", "-"))
        assertEquals(1, result)
        assertEquals(3, rows.size)
        assertTrue(rows.none { '\n' in it })
        assertContains(rows[0], """"path":"bad\"\n.xyj","ok":false""")
        assertContains(rows[1], """"ok":false,"limit":10,"instructions":""")
        assertContains(rows[1], """"delta":""")
        assertContains(rows[1], """"error":""")
        assertContains(rows[2], """"path":"-","ok":true""")
        assertEquals(3, diagnostics.size)
        assertTrue(diagnostics.all { it.startsWith("{") })
        assertFailsWith<IllegalArgumentException> { invoke("check", "--jsonl", "--jsonl", "-") }
        assertFailsWith<IllegalArgumentException> { invoke("check", "-", "--jsonl") }
    }

    @Test fun verifyAcceptsExplicitIntegerEntryCountWithoutRunning() {
        val program = "LOAD 10\nRET"
        assertFailsWith<IllegalArgumentException> { invoke("verify", "--args=10", "-", stdin = program) }
        assertTrue(invoke("verify", "--args", "11", "--assigned", "--refs", "-", stdin = program)
            .single().startsWith("OK - "))
        for (level in listOf("-O0", "-O1")) {
            val path = "examples/narrow/main.xyj"
            assertFailsWith<IllegalArgumentException> { invoke("verify", level, "--assigned", path) }
            assertTrue(invoke("verify", level, "--refs", "--args=1", "--assigned", path)
                .single().startsWith("OK $path "))
        }
        for (bad in listOf("--args", "--args=-1", "--args=", "--args=2147483648", "--args=hello")) {
            assertFailsWith<IllegalArgumentException> { invoke("verify", bad, "-", stdin = "PUSH 0") }
        }
        assertFailsWith<IllegalArgumentException> {
            invoke("verify", "--args=1", "--args", "1", "-", stdin = "PUSH 0")
        }
    }

    @Test fun opcodeCatalogUsesLogicalCodesAndOperandRules() {
        val all = invoke("opcodes")
        assertEquals(VmCode.entries.size, all.distinct().size)
        assertEquals("0x00 RET operand=none", all.first())
        assertEquals(listOf("0x34 I2B operand=none"), invoke("opcodes", "0x34"))
        assertEquals(listOf("0x6B ADDI operand=signed"), invoke("opcodes", "0X6b"))
        assertEquals(all.filter { " I2" in it }, invoke("opcodes", "i2"))
        assertFailsWith<IllegalArgumentException> { invoke("opcodes", "0xff") }
        assertFailsWith<IllegalArgumentException> { invoke("opcodes", "LOAD", "STORE") }
    }

    @Test fun linkedArchiveRunsWithoutSourcesAndDefaultsToOptimizedCode() {
        val dir = createTempDirectory("xyjar").toFile()
        try {
            val entry = dir.resolve("app.xyj")
            val lib = dir.resolve("math.xyj")
            lib.writeText("fun add(n: Int): Int { return n + 5 }")
            entry.writeText("import math\nfun main() { return math.add(37) }")
            for (suffix in listOf("xyjar", "vmp")) {
                val default = dir.resolve("default.$suffix")
                val explicit = dir.resolve("explicit.$suffix")
                invoke("compile", entry.path, default.path)
                invoke("compile", "-O1", entry.path, explicit.path)
                assertContentEquals(explicit.readBytes(), default.readBytes())
                assertContains(invoke("disassemble", default.path).single(), "ADDI 5")
            }
            val plain = dir.resolve("plain.xyjar")
            invoke("compile", "-O0", entry.path, plain.path)
            assertTrue(entry.delete() && lib.delete())
            val file = dir.resolve("default.xyjar")
            for (app in listOf(file, plain)) {
                val info = invoke("inspect", app.path)
                assertContains(info.first(), if (app == plain) "-O0" else "-O1")
                assertContains(info, "module math.xyj")
                val detailed = invoke("inspect", "--storage", app.path)
                assertEquals(info, detailed.filterNot { it.startsWith("runtimeBodyBytes=") })
                assertEquals(1, detailed.count { it.startsWith("runtimeBodyBytes=") })
                assertContains(invoke("disassemble", "--bytes", app.path).single(), "add")
                invoke("verify", app.path)
                assertEquals(listOf("42"), invoke("run", "--sandbox", app.path))
            }
            assertFailsWith<IllegalArgumentException> { VmArchive.read(file, maxWords = 1) }
            assertFailsWith<IllegalArgumentException> { VmArchive.read(file, maxBytes = 1) }
            for (member in listOf("META-INF/MANIFEST.MF", "classes/main.sym", "classes/main.vmp")) {
                val bad = dir.resolve("bad.xyjar")
                ZipFile(file).use { zip ->
                    ZipOutputStream(bad.outputStream()).use { out ->
                        for (item in zip.entries()) {
                            val bytes = zip.getInputStream(item).use { it.readBytes() }
                            if (item.name == member) bytes[0] = 0x55
                            out.putNextEntry(ZipEntry(item.name))
                            out.write(bytes)
                            out.closeEntry()
                        }
                    }
                }
                assertFailsWith<IllegalArgumentException> { invoke("run", bad.path) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun sidecarsKeepBytecodeStableAndRejectStaleOrDamagedLocations() {
        val dir = createTempDirectory("map").toFile()
        try {
            val demo = dir.resolve("demo.vmp")
            invoke("compile", "--source-map", "examples/main.xyj", demo.path)
            assertEquals("2", invoke("run", "--source-map", demo.path).last())
            val entry = dir.resolve("start.xyj")
            entry.writeText("import lib\nfun main(): Int {\n val n = lib.more(41)\n return n\n}")
            dir.resolve("lib.xyj").writeText("\nfun more(n: Int) = n + 1")
            for (level in listOf("-O0", "-O1")) {
                val binary = dir.resolve("mapped$level.vmp")
                val plain = dir.resolve("plain$level.vmp")
                val map = dir.resolve(binary.name + ".map")
                invoke("compile", level, "--source-map", entry.path, binary.path)
                invoke("compile", level, entry.path, plain.path)
                assertContentEquals(plain.readBytes(), binary.readBytes())
                val bytes = binary.readBytes()
                val assembly = VmSourceMap.read(map, bytes, VmProgram.fromByteArray(bytes))
                assertEquals("start.xyj", assembly.entryFile)
                assertTrue(assembly.locals.any { it.name == "n" })
                assertFalse(map.readText().contains(dir.absolutePath))
                assertFalse(map.readText().contains("fun main"))
                assertEquals(listOf("42"), invoke("run", "--source-map", binary.path))
                if (level == "-O0") {
                    val debug = invoke("debug", "--source-map", binary.path, stdin = "b :3\nb lib.xyj:2\nq")
                    assertEquals(2, debug.count { it.startsWith("breakpoints=[") })
                }
                val warnings = mutableListOf<String>()
                val output = mutableListOf<String>()
                val cli = VmCli({ null }, { output.add(it) }, { warnings.add(it) })
                val run = listOf("run", "--source-map", binary.path)
                binary.writeBytes(VmBuilder().push(17).build().toByteArray())
                cli.execute(run)
                assertContains(warnings.single(), "does not match")
                map.writeBytes(map.readBytes().dropLast(1).toByteArray())
                cli.execute(run)
                assertContains(warnings.last(), "Corrupt")
                assertTrue(map.delete())
                cli.execute(run)
                assertContains(warnings.last(), "Missing")
                assertEquals(listOf("17", "17", "17"), output)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun archiveValidatesSymbolsAndResolvesEntryBreakpoints() {
        val dir = createTempDirectory("symbols").toFile()
        try {
            val lib = dir.resolve("lib.xyj")
            lib.writeText("\nfun more(n: Int) = n + 1")
            val entry = dir.resolve("start.xyj")
            entry.writeText("import lib\nfun main() = lib.more(41)")
            val app = dir.resolve("app.xyjar")
            invoke("compile", "-O0", entry.path, app.path)
            val assembly = VmArchive.read(app).assembly
            val pc = assembly.sourceFiles.indices.first { assembly.sourceFiles[it] == "start.xyj" &&
                assembly.sourceLines[it] == 2 } * 2
            val debug = invoke("debug", app.path, stdin = "b :2\nb start.xyj:2\nb lib.xyj:2\nq")
            assertContains(debug, "breakpoints=[$pc]")
            assertContains(debug, "breakpoints=[]")
            assertFalse(debug.contains("Invalid breakpoint"))
            val bad = dir.resolve("bad.xyjar")
            fun reject(transform: (ByteArray) -> ByteArray): String {
                ZipFile(app).use { zip ->
                    ZipOutputStream(bad.outputStream()).use { out ->
                        for (item in zip.entries()) {
                            val bytes = zip.getInputStream(item).use { it.readBytes() }
                            out.putNextEntry(ZipEntry(item.name))
                            out.write(if (item.name.endsWith(".sym")) transform(bytes) else bytes)
                            out.closeEntry()
                        }
                    }
                }
                return assertFailsWith<IllegalArgumentException> { invoke("run", bad.path) }.message.orEmpty()
            }
            assertContains(reject { it.copyOf(5) }, "classes/main.sym module table at byte 5")
            assertContains(reject { bytes ->
                val offset = bytes.toString(Charsets.ISO_8859_1).indexOf("MAIN") + 4
                val buffer = ByteBuffer.wrap(bytes)
                buffer.putInt(offset, buffer.getInt(offset) + 2)
                bytes
            }, "Invalid XYJ main entry")
            invoke("compile", "-", dir.resolve("simple.xyjar").path, stdin = "fun main() = 42")
            assertEquals(listOf("42"), invoke("run", dir.resolve("simple.xyjar").path))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun vmflowConsumesKotlinDisassemblyAndRecognizesEveryOpcode() {
        val dir = createTempDirectory("vmflow").toFile()
        try {
            val sample = invoke("disassemble", "examples/vmflow/sample.vmasm").single()
            val catalog = VmCode.entries.mapIndexed { i, op ->
                (2 * i).toString() + ": $op" + if (op.hasOperand) " ${op.operandKind.range?.first ?: 0}" else ""
            }.joinToString("\n")
            for (level in listOf("-O0", "-O1")) {
                val app = dir.resolve("flow$level.xyjar").path
                invoke("compile", level, "examples/vmflow/main.xyj", app)
                fun analyze(input: String, vararg options: String) =
                    invoke("run", "--quiet", app, "--", *options, stdin = input)
                assertContains(analyze(catalog).first(), "instructions=" + VmCode.entries.size)
                assertEquals(listOf("instruction 1: invalid operand -1 for LOAD"), analyze("0: LOAD -1"))
                assertEquals(listOf("instruction 1: invalid operand 0 for SLICE"), analyze("0: SLICE 0"))
                val boundaries = listOf(
                    "FRAME 256", "CLEAR 256", "INVOKE 255", "GLOAD 255", "GSTORE 255",
                    "PUSH -2147483648", "ADDI -1", "LOAD 2147483647", "RET"
                ).mapIndexed { i, op -> (2 * i).toString() + ": $op" }.joinToString("\n")
                assertContains(analyze(boundaries).first(), "instructions=9")
                val report = analyze(sample)
                assertEquals("instructions=7 blocks=5 reachable=6 unreachable=1", report.first())
                assertEquals("unreachable pc=10..10", report.last())
                assertContains(analyze(sample, "dot"), "  b6 -> b2 [label=JMP];")
                assertEquals(
                    listOf("target=12 edges=3", "0: PUSH", "2: DUP", "4: JZ", "12: RET"),
                    analyze(sample, "path", "12")
                )
                assertEquals(listOf("invalid target 6 at pc 0"), analyze("0: JMP 6"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private val source = "src/test/fixtures/recursive-sum.vmasm"
    private val reverse = "src/test/fixtures/reverse.vmasm"

    @Test fun edgeCoverageDistinguishesBranchesOnOneLineAndMergesTestSessions() {
        val messages = mutableListOf<String>()
        val source = """
            fun choose(n: Int): Int { if (n < 0) { return 1; } if (n == 0) { return 2; } return 3; }
            fun test_negative() { assertEq(1, choose(-1)) }
            fun test_zero() { assertEq(2, choose(0)) }
            fun test_positive() { assertEq(3, choose(1)) }
        """.trimIndent()
        fun report(vararg args: String): List<String> {
            messages.clear()
            val input = source.lineSequence().iterator()
            VmCli({ if (input.hasNext()) input.next() else null }, {}, { messages.add(it) })
                .execute(listOf("test", *args, "-"))
            return messages.toList()
        }
        val ordinary = report("--coverage")
        val full = report("--coverage-detail")
        assertEquals(ordinary, full.dropLast(1))
        assertContains(full.last(), "functions=1/1 branches=4/4 missedEdges=-")
        val subset = report("--coverage-detail", "--exact", "test_negative")
        assertContains(subset.last(), "branches=1/4")
        assertContains(subset.last(), "->")
    }

    @Test fun detailedStatsCountCollectionsAndPreserveOrdinaryCounters() {
        val log = mutableListOf<String>()
        val cli = VmCli({ null }, {}, { log.add(it) })
        val dir = createTempDirectory("counters").toFile()
        try {
            val source = dir.resolve("heap.vmasm")
            source.writeText("MANAGE\nPUSH 1\nALLOC\nPUSH 1\nALLOC\nDROP\nPUSH 1\nALLOC\nDROP\nLEN\nRET")
            cli.execute(listOf("run", "--timeout-ms=10000", "--stats-detail", "--heap-size=4", source.path))
            assertContains(log.single(), "heapPeak=4 elapsedNs=")
            assertContains(log.single(), "allocatedSlots=6 collections=1 reclaimedSlots=2 liveObjectsPeak=1 collectionNs=")
            assertFailsWith<IllegalArgumentException> { invoke("run", "--timeout-ms=0", source.path) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun filterOutputAndDiagnosticsUseDifferentStreams() {
        val data = ArrayDeque(listOf("abc", "", "🪐火"))
        val output = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val cli = VmCli({ data.removeFirstOrNull() }, { output.add(it) }, { diagnostics.add(it) })
        cli.execute(listOf("run", "--stats", "--quiet", "--heap-size=8", reverse))
        assertEquals(listOf("cba", "", "火🪐"), output)
        assertContains(diagnostics.single(), "heapUsed=0 heapPeak=8 elapsedNs=")
        assertEquals(listOf("cba", "1"), invoke("run", reverse, stdin = "abc"))
        assertFailsWith<IllegalArgumentException> { invoke("run", "--heap-size=0", reverse) }
        assertFailsWith<IllegalArgumentException> { invoke("run", "--quiet=true", reverse) }
    }

    @Test fun debugReadsDataFromFileAndCommandsFromStdin() {
        val dir = createTempDirectory("vmp-data").toFile()
        val data = dir.resolve("test input.txt")
        try {
            data.writeText("A中\n")
            val trace = invoke("debug", "--input", data.path, reverse, stdin = "s\nmem 1\nstats\nc")
            assertContains(trace, "array=1 length=2 [65, 20013]")
            assertContains(trace, "steps=1 stackPeak=1 callPeak=0 heapUsed=3 heapPeak=3")
            assertContains(trace, "中A")
            assertEquals("result=1", trace.last())
            val sourceText = "READLN\nLEN"
            assertEquals(listOf("2"), invoke("run", "--input", data.path, "-", stdin = sourceText))
            assertEquals("result=0", invoke("debug", reverse, stdin = "c").last())
        } finally {
            data.delete()
            dir.delete()
        }
    }

    private fun invoke(vararg args: String, stdin: String = ""): List<String> {
        val input = stdin.lineSequence().iterator()
        val lines = mutableListOf<String>()
        VmCli({ if (input.hasNext()) input.next() else null }, { lines.add(it) }).execute(args.toList())
        return lines
    }

    @Test fun inputPipesAndNegativeArguments() {
        assertEquals(listOf("-12"), invoke("run", "-", "-4", stdin = "LOAD 0\nPUSH 3\nMUL"))
        val listing = invoke("disassemble", "-", stdin = "PUSH 42").single()
        assertEquals(listOf("42"), invoke("run", "-", stdin = listing))
        assertFailsWith<IllegalArgumentException> { invoke("debug", "-") }
    }

    @Test fun assembleFromStdinAndRunBinary() {
        val dir = createTempDirectory("vmp-cli").toFile()
        val file = dir.resolve("answer.vmp")
        try {
            invoke("assemble", "-", file.path, stdin = "PUSH 42")
            assertEquals(listOf("42"), invoke("run", file.path))
            val trace = invoke("debug", file.path, stdin = "sl\nnl\nb missing\nb 2\nc\nc")
            assertEquals(2, trace.count { it == "No source lines available. Use s or n." })
            assertTrue(trace.filter { it.startsWith("pc=") }.take(3).all { "steps=0 " in it })
            assertContains(trace, "Invalid breakpoint")
            assertEquals("result=42", trace.last())
        } finally {
            file.delete()
            dir.delete()
        }
    }

    @Test fun compileExplainsIncorrectArgumentsWithoutDumpingGlobalHelp() {
        fun reject(vararg args: String, expected: String) {
            val error = assertFailsWith<IllegalArgumentException> { invoke("compile", *args) }
            val message = error.message.orEmpty()
            assertContains(message, expected)
            assertFalse(message.contains("vmp debug"))
        }
        reject("src/test/fixtures/sum.xyj", expected = "<output.vmp>")
        reject("-O0", source, "out.vmp", expected = "vmp assemble")
        reject("src/test/fixtures/sum.xyj", "out.txt", expected = ".vmp output")
    }

    @Test fun disassembleBytesKeepsSourceLabelsAndHonorsOptimization() {
        val text = "start: JMP start\nunused: PUSH 999\nRET"
        val listing = invoke("disassemble", "--bytes", "-", stdin = text).single()
        assertContains(listing, "start:\n00000010  80")
        assertContains(listing, "0: JMP start")
        assertContains(listing, "unused:\n00000011  03 CE 0F")
        assertEquals("0: JMP 0\n2: PUSH 999\n4: RET", invoke("disassemble", "-", stdin = text).single())
        val vms = "fun main(){ return 6 * 7; }"
        val unoptimized = invoke("disassemble", "--bytes", "--xyj", "-O0", "-", stdin = vms).single()
        assertContains(unoptimized, "main:  ; function")
        assertContains(unoptimized, "00000010  D7")
        assertContains(unoptimized, "4: MUL")
        val optimized = invoke("disassemble", "-O1", "--xyj", "--bytes", "-", stdin = vms).single()
        assertContains(optimized, "0: PUSH 42")
        val recursive = invoke("disassemble", "--bytes", "src/test/fixtures/factorial.xyj").single()
        assertContains(recursive, "CALL factorial")
        assertContains(recursive, "factorial:  ; function")
        assertFailsWith<IllegalArgumentException> { invoke("disassemble", "--bytes", "--bytes", "-") }
        assertFailsWith<IllegalArgumentException> { invoke("disassemble", "--bytes", "-O0", "-O1", "-") }
        assertFailsWith<IllegalArgumentException> { invoke("disassemble", "--bytes", "--xyj", source) }
    }

    @Test fun sourceFunctionsShareSignaturesAndBreakpointsWithTheVerifier() {
        val path = "src/test/fixtures/typed.xyj"
        val functions = invoke("debug", path, stdin = "functions\nq")
        val closure = functions.first { " @lambda" in it && "(Long) -> Long" in it }
        assertContains(closure, "slots=2 maxLocals=2")
        val name = closure.substringAfter(' ').substringBefore('(')
        val trace = invoke("debug", path, stdin = "b $name\nc\nbt\nq")
        assertTrue(trace.any { it.startsWith("#0 $name pc=") })
        val listing = invoke("disassemble", "--bytes", "-O0", path).single()
        assertContains(listing, "$name:  ; function $name(Long) -> Long")
        assertTrue(invoke("verify", path).single().startsWith("OK "))
        assertEquals(listOf("4000000042", "3.5", "42"), invoke("run", "--verify", path))
        assertTrue(invoke("debug", source, stdin = "functions\nq").any { it.startsWith("No function metadata") })
    }

    @Test fun inspectReportsOnlyValidatedFileBytesWithoutReencodingOrRunning() {
        val dir = createTempDirectory("vmp-inspect").toFile()
        val file = dir.resolve("mixed forms.VMP")
        try {
            // PUSH -1 is short, PUSH 1 deliberately uses a full operand.
            val bytes = HexFormat.of().parseHex("564d5000000000030000000847fdc285d003020100")
            file.writeBytes(bytes)
            val listing = invoke("disassemble", "--bytes", file.path).single()
            assertContains(listing, "00000011  03 02")
            assertContains(listing, "00000013  01")
            assertFailsWith<IllegalArgumentException> { invoke("disassemble", "--bytes", "-O1", file.path) }
            assertEquals(listOf(
                "format=v3 fileBytes=21 headerBytes=16 bodyBytes=5",
                "instructions=4 decodedBytes=32 shortForms=1",
                "opcode=PUSH count=2 bytes=3 shortForms=1",
                "opcode=ADD count=1 bytes=1 shortForms=0",
                "opcode=RET count=1 bytes=1 shortForms=0"
            ), invoke("inspect", file.path))
            assertContains(invoke("inspect", "--storage", file.path),
                "runtimeBodyBytes=5 indexBytes=8 storageBytes=13")
            assertContentEquals(bytes, file.readBytes())
            file.writeBytes(bytes.copyOf().also { it[16] = 0 })
            val lines = mutableListOf<String>()
            val cli = VmCli({ error("unexpected input") }, lines::add)
            val error = assertFailsWith<IllegalArgumentException> { cli.execute(listOf("inspect", file.path)) }
            assertContains(error.message.orEmpty(), "checksum")
            assertFailsWith<IllegalArgumentException> { cli.execute(listOf("disassemble", "--bytes", file.path)) }
            assertTrue(lines.isEmpty())
            assertFailsWith<IllegalArgumentException> { invoke("inspect") }
            assertFailsWith<IllegalArgumentException> { invoke("inspect", "-") }
            assertFailsWith<IllegalArgumentException> { invoke("inspect", source) }
            assertFailsWith<IllegalArgumentException> { invoke("inspect", file.path, file.path) }
        } finally {
            file.delete()
            dir.delete()
        }
    }

    @Test fun lineStepsEnterAndSkipRecursiveCalls() {
        val file = "src/test/fixtures/factorial.xyj"
        val enter = invoke("debug", file, "3", stdin = "b :10\nc\nsl\nbt")
        assertTrue(enter.any { it.startsWith("#0 factorial ") && it.endsWith(" line=6") })
        assertTrue(enter.any { it.startsWith("#1 factorial ") && it.endsWith(" line=10") })

        val over = invoke("debug", file, "3", stdin = "b :10\nc\nb :10\nnl\nc")
        val afterCall = over.filter { it.startsWith("pc=") }.takeLast(2).first()
        assertContains(afterCall, "locals=[3, 2,")
        assertTrue(afterCall.endsWith(" line=11"))
        assertEquals("result=6", over.last())
    }

    @Test fun nextLineHonorsModuleBreakpointsAndResumesOnce() {
        val trace = invoke("debug", "src/test/fixtures/modules.xyj", "3",
            stdin = "b :5\nc\nb lib/numbers.xyj:2\nnl\nbt\nc")
        assertTrue(trace.any { it.startsWith("#0 sumOdd ") && it.endsWith(" file=lib/numbers.xyj line=2") })
        assertTrue(trace.any { it.startsWith("#1 main ") && it.endsWith(" line=5") })
        assertEquals("result=4", trace.last())
    }

    @Test fun lineStepsRespectInstructionBudget() {
        val fault = assertFailsWith<IllegalStateException> {
            invoke("debug", "--max-steps=1", "src/test/fixtures/factorial.xyj", "3", stdin = "nl")
        }
        assertContains(fault.message.orEmpty(), "steps limit")
    }

    @Test fun labelStopsAndTrace() {
        val lines = invoke("debug", "--max-depth", "5", source, "3", stdin = "b body\nc\nc\nbt\nb body\nc")
        assertTrue(lines.any { it.startsWith("#0 sum pc=8 locals=[2,") })
        assertTrue(lines.any { it.startsWith("#1 sum pc=22 locals=[3,") })
        assertTrue(lines.any { it.startsWith("#2 main pc=2 locals=[3,") })
        assertEquals("result=6", lines.last())
    }

    @Test fun automaticLimitsHandleDeepCallsLargeStacksAndCompiledFiles() {
        val dir = createTempDirectory("vmp-auto").toFile()
        try {
            val binary = dir.resolve("sum.vmp").path
            invoke("assemble", source, binary)
            for (file in listOf(source, binary)) {
                assertEquals(listOf("500500"), invoke("run", file, "1000"))
                assertEquals(listOf("5050"), invoke("run", "--stack-size=2", file, "100"))
                assertEquals("result=5050", invoke("debug", file, "100", stdin = "c").last())
            }
        } finally {
            dir.deleteRecursively()
        }
        val pushes = "PUSH 1\n".repeat(300) + "ADD\n".repeat(299)
        assertEquals(listOf("300"), invoke("run", "-", stdin = pushes))
        val error = assertFails { invoke("run", "--stack-size=256", "-", stdin = pushes) }
        assertContains(error.message.orEmpty(), "stack overflow")
    }

    @Test fun automaticHeapGrowsForLiveArraysAndHonorsExplicitLimits() {
        val program = "fun main(){let a=alloc(40000);a[0]=7;let b=alloc(70000);return a[0]+len(b);}"
        assertEquals(listOf("70007"), invoke("run", "--xyj", "-", stdin = program))
        val error = assertFails { invoke("run", "--xyj", "--heap-size=100000", "-", stdin = program) }
        assertContains(error.message.orEmpty(), "Heap limit")
    }

    @Test fun onlySandboxImposesTheDefaultInstructionBudget() {
        val loop = """
            loop: LOAD 0
                  PUSH 1
                  SUB
                  STORE 0
                  LOAD 0
                  JZ done
                  JMP loop
            done: LOAD 0
                  RET
        """.trimIndent()
        assertEquals(listOf("0"), invoke("run", "-", "1500000", stdin = loop))
        val fault = assertFails { invoke("run", "--sandbox", "-", "1500000", stdin = loop) }
        assertContains(fault.message.orEmpty(), "steps=10000000: steps limit")
        assertEquals(listOf("0"), invoke("run", "--max-steps=2147483648", "--sandbox", "-", "2", stdin = loop))
    }

    @Test fun sandboxBoundsStackFramesAndHeapIndependently() {
        val stack = """
            loop: PUSH 1
                  LOAD 0
                  PUSH 1
                  SUB
                  DUP
                  STORE 0
                  JZ done
                  JMP loop
            done: RET
        """.trimIndent()
        assertEquals(listOf("1"), invoke("run", "-", "65537", stdin = stack))
        val overflow = assertFails { invoke("run", "--sandbox", "-", "65537", stdin = stack) }
        assertContains(overflow.message.orEmpty(), "stack overflow")
        assertEquals(listOf("33558528"), invoke("run", source, "8192"))
        val depth = assertFails { invoke("run", "--sandbox", source, "8192") }
        assertContains(depth.message.orEmpty(), "call stack overflow")
        assertEquals("result=6", invoke("debug", "--sandbox", source, "3", stdin = "c").last())

        val heap = "PUSH 1048576\nALLOC\nLEN\nRET"
        assertEquals(listOf("1048576"), invoke("run", "-", stdin = heap))
        val limit = assertFails { invoke("run", "--sandbox", "-", stdin = heap) }
        assertContains(limit.message.orEmpty(), "Heap limit")
        assertEquals(listOf("1048576"), invoke("run", "--sandbox", "--heap-size=1048577", "-", stdin = heap))
    }

    @Test fun independentLimitsAndSourceDiagnostics() {
        val options = arrayOf("--stack-size", "2", "--max-depth=101")
        assertEquals(listOf("5050"), invoke("run", *options, source, "100"))
        val fault = assertFailsWith<IllegalStateException> {
            invoke("run", "--max-steps", "2", source, "3")
        }
        assertContains(fault.message.orEmpty(), "$source:6 pc=6 ENTER steps=2")
        assertContains(fault.message.orEmpty(), "steps limit")
        val overflow = assertFailsWith<IllegalStateException> {
            invoke("debug", "--max-depth=1", source, "3", stdin = "c")
        }
        assertContains(overflow.message.orEmpty(), "call stack overflow")
    }

    @Test fun invalidLimitsFailBeforeExecution() {
        for (option in listOf("--max-steps=0", "--max-steps=9223372036854775808", "--sandbox=true", "--max-depth=-1", "--stack-size=2147483648", "--unknown")) {
            assertFailsWith<IllegalArgumentException> { invoke("run", option, source, "3") }
        }
        assertFailsWith<IllegalArgumentException> { invoke("run", "--max-steps=10", "--max-steps=3", source) }
        assertFailsWith<IllegalArgumentException> { invoke("run", "--stack-size") }
    }
}
