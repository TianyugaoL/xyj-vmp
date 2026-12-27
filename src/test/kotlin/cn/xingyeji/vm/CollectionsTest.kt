package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.random.Random
import kotlin.test.*

class CollectionsTest {
    private val vm = VmMachine(maxSteps = 500_000)

    private fun both(source: String, verify: (VmProgram) -> Unit) {
        for (mode in listOf(false, true)) {
            val bytes = VmCompiler(mode).compile(source).toByteArray()
            verify(VmProgram.fromByteArray(bytes))
        }
    }

    @Test fun catalogSearchAndBundledSuites() {
        val lines = mutableListOf<String>()
        val cli = VmCli({ null }) { lines.add(it) }
        cli.execute(listOf("stdlib"))
        for (name in listOf("deque", "map", "csv")) assertContains(lines, "import \"std:$name\";")
        cli.execute(listOf("stdlib", "map"))
        assertContains(lines, "fun mapAdd(m, key, delta)")
        assertFalse(lines.any { "fun _" in it })
        cli.execute(listOf("stdlib", "--find", "cSvReAd"))
        assertEquals("std:csv fun csvRead()", lines.last())
        assertFailsWith<IllegalArgumentException> { cli.execute(listOf("stdlib", "--find", "_mapSlot")) }
        for (level in listOf("-O0", "-O1")) {
            cli.execute(listOf("test", level, "--check-heap", "--max-steps=30000",
                "src/test/fixtures/tests/collections.xyj", "src/test/fixtures/tests/csv.xyj"))
            assertEquals("Tests: passed=10 failed=0 errors=0", lines.last())
        }
    }

    @Test fun customCleanupUnwindsInReverseOrderWithoutClobberingResults() {
        both("""
            global log;
            fun main() {
                using eof = readln() with dispose;
                const answer = inner();
                for (const i in 3 .. 6) {
                    using a = [i] with dispose;
                    if (i == 3) {continue;}
                    if (i == 5) {break;}
                }
                assertEq(21345, log);
                return answer;
            }
            fun inner() {
                using a = [1] with dispose;
                if (len(a) > 0) {
                    using b = [2] with dispose;
                    return a[0] + b[0];
                }
                return 0;
            }
            fun dispose(a) {
                log = log * 10 + a[0];
                free(a);
                return 999;
            }
        """) {
            val session = vm.debug(it, environment = VmEnvironment(4))
            assertEquals(3, session.finish())
            assertEquals(21345, session.inspectGlobal(0))
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun customCleanupRequiresAUnaryFunctionAndRejectsDoubleRelease() {
        for (statement in listOf(
            "using a=[] with missing;", "using a=[] with main;", "using a=[] with bad;",
            "using a=[] with clean();", "using a=[] with clean;clean(a);", "using a=[] with clean;free(a);",
            "using a=[] with clean;let n=clean(a);", "const a=[] with clean;", "using a=[] with clean;a=0;"
        )) {
            val source = "fun main(){$statement return;} fun bad(){return;} fun clean(a){free(a);return;}"
            assertContains(assertFailsWith<IllegalArgumentException> { VmCompiler().compile(source) }
                .message.orEmpty(), "column")
        }
        assertEquals(7, vm.run(VmCompiler().compile("fun main(){let with=7;return with;}")))
    }

    @Test fun probingAndQueueWraparoundMatchReferenceCollections() {
        val random = Random(710)
        val expected = mutableMapOf<Int, Int>()
        val queue = ArrayDeque<Int>()
        val source = buildString {
            appendLine("""import "std:deque"; import "std:map";""")
            appendLine("fun main(){using m=mapNew() with mapFree;using q=dequeNew(3) with dequeFree;")
            repeat(120) {
                val key = random.nextInt(-8, 8) * 16
                val value = random.nextInt(-50, 50)
                when (random.nextInt(4)) {
                    0 -> {
                        val removed = expected.remove(key) != null
                        appendLine("assertEq($removed,mapRemove(m,$key));")
                    }
                    1 -> {
                        expected[key] = value
                        appendLine("mapPut(m,$key,$value);")
                    }
                    else -> {
                        expected[key] = (expected[key] ?: 0) + value
                        appendLine("assertEq(${expected[key]},mapAdd(m,$key,$value));")
                    }
                }
                if (queue.isEmpty() || random.nextBoolean()) {
                    if (random.nextBoolean()) {
                        queue.addFirst(value)
                        appendLine("dequePushFront(q,$value);")
                    } else {
                        queue.addLast(value)
                        appendLine("dequePushBack(q,$value);")
                    }
                } else if (random.nextBoolean()) {
                    appendLine("assertEq(${queue.removeFirst()},dequePopFront(q));")
                } else {
                    appendLine("assertEq(${queue.removeLast()},dequePopBack(q));")
                }
            }
            for ((key, value) in expected) appendLine("assertEq($value,mapGet(m,$key,999));")
            appendLine("assertEq(${expected.size},mapSize(m));")
            appendLine("using snapshot=dequeToArray(q);using expected=${queue.toList()};")
            appendLine("assertArrayEq(expected,snapshot);return;}")
        }
        both(source) {
            val session = vm.debug(it)
            assertEquals(0, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun deletedSlotsCanBeCompactedWithoutGrowingTheTable() {
        both("""
            import "std:map";
            fun main() {
                using m=mapNew() with mapFree;
                mapPut(m,0,11);mapPut(m,1,22);mapPut(m,2,33);
                mapRemove(m,0);mapRemove(m,1);
                mapPut(m,3,44);
                return mapGet(m,2,0) + mapGet(m,3,0);
            }
        """) {
            // Room for two four-slot tables and one map descriptor.
            val session = vm.debug(it, environment = VmEnvironment(31))
            assertEquals(77, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun emptyDequeAndBadIndicesFailBeforeChangingContents() {
        for (operation in listOf("dequePopFront(q)", "dequePopBack(q)", "dequeGet(q,-1)", "dequeSet(q,0,1)")) {
            val source = """import "std:deque"; fun main(){using q=dequeNew(0) with dequeFree; $operation;return;}"""
            val suite = VmCompiler().compileWithSource(source)
            val session = vm.debug(suite.program)
            assertFailsWith<IllegalStateException> { session.finish() }
            val fault = session.snapshot()
            assertEquals(VmCode.ASSERT, fault.instruction)
            assertEquals("std:deque", suite.sourceFiles[fault.pc / 2])
        }
    }

    @Test fun csvBatchStopsOnMalformedInputAndTracksPhysicalLines() {
        both("""
            fun main() {
                using c = csvCursor();
                assertEq(0, csvStartLine(c));
                using first = csvBatch(c, 2) with csvFreeBatch;
                assertEq(2, len(first));
                assertEq(0, len(first[0][0]));
                assert(arrayEquals(first[1][0], "🌍\n文\"字"));
                assertEq(2, csvStartLine(c));
                assertEq(3, csvEndLine(c));
                using bad = csvBatch(c, 99) with csvFreeBatch;
                assertEq(2, len(bad));
                assertEq(0, len(bad[1]));
                assertEq(5, csvStartLine(c));
                assertEq(6, csvEndLine(c));
                using next = csvNext(c) with freeParts;
                assert(arrayEquals(next[0], "ok"));
                using tail = csvBatch(c, 1) with csvFreeBatch;
                assertEq(0, len(tail[0]));
                using eof = csvBatch(c, 1) with csvFreeBatch;
                assertEq(0, len(eof));
                assertEq(8, csvStartLine(c));
                return csvEndLine(c);
            }
        """) {
            val lines = ArrayDeque(listOf(",a", "\"🌍", "文\"\"字\",", "", "\"bad", "end\"x", "ok", "\"open", "end"))
            val env = VmEnvironment(emptyList(), 256, { lines.removeFirstOrNull() }, {})
            val session = vm.debug(it, environment = env)
            assertEquals(9, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun csvBatchReusesSmallHeapAndRejectsNonpositiveLimitsBeforeReading() {
        both("""
            fun main() {
                using c = csvCursor();
                while (true) {
                    using batch = csvBatch(c, 3) with csvFreeBatch;
                    if (len(batch) == 0) { break; }
                    assert(len(batch) <= 3);
                }
                return csvEndLine(c);
            }
        """) {
            var remaining = 301
            val env = VmEnvironment(emptyList(), 64, { if (remaining-- > 0) "a,b" else null }, {})
            val session = VmMachine(maxSteps = 2_000_000).debug(it, environment = env)
            assertEquals(301, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
        for (limit in listOf(0, -1)) {
            both("fun main() { using c = csvCursor(); return len(csvBatch(c, $limit)); }") {
                val env = VmEnvironment(emptyList(), 64, { fail("Unexpected read") }, {})
                assertFailsWith<IllegalStateException> { vm.debug(it, environment = env).finish() }
            }
        }
    }

    @Test fun streamingAndCalculatorExamplesCleanUpTheirData() {
        fun example(name: String, data: List<String>, text: List<String>, expected: Int, output: List<String>) {
            val lines = ArrayDeque(data)
            val out = mutableListOf<String>()
            val env = VmEnvironment(text, 96, { lines.removeFirstOrNull() }, { out.add(it) })
            val session = vm.debug(VmCompiler().compile(File("src/test/fixtures/$name.xyj")), intArrayOf(3), env)
            assertEquals(expected, session.finish())
            assertEquals(output, out)
            assertEquals(0, session.stats().heapUsed)
        }
        example("tail", List(100) { "old" } + listOf("🌍", "", "tail"), emptyList(), 3, listOf("🌍", "", "tail"))
        example("unique", listOf("FB", "Ea", "FB", "", "🌍", "Ea", ""), emptyList(), 4, listOf("FB", "Ea", "", "🌍"))
        example("rpn", emptyList(), listOf("7", "2", "-", "3", "*", "-1", "+"), 14, emptyList())
    }
}
