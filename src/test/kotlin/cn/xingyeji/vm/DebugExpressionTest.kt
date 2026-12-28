package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class DebugExpressionTest {
    private fun debug(commands: String, vararg args: String, trace: MutableList<String> = mutableListOf()): List<String> {
        val lines = commands.lineSequence().iterator()
        VmCli({ if (lines.hasNext()) lines.next() else null }) { trace.add(it) }
            .execute(listOf("debug") + args)
        return trace
    }

    private fun withSource(text: String, block: (String) -> Unit) {
        val dir = createTempDirectory("vmp-debug").toFile()
        try {
            val file = dir.resolve("main.xyj").apply { writeText(text.trimIndent()) }
            block(file.path)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun debuggerRecognizesNullInWatchesAndBreakpointConditions() = withSource("""
        fun main() {
            val s: String? = null
            return s?.length ?: 42
        }
    """) { file ->
        for (level in listOf("-O0", "-O1")) {
            val lines = debug("b :3 if s == null\nc\neval s != null\nc", level, file)
            assertContains(lines, "s != null = 0")
            assertEquals("result=42", lines.last())
        }
    }

    @Test fun heapCommandShowsLiveAllocationsWithSourceLocations() = withSource("""
        fun main(){
            let a=[42];
            free(a);
            return;
        }
    """) { file ->
        val lines = debug("until :3\nheap\nuntil :4\nheap\nc", file)
        assertTrue(lines.any { it.startsWith("handle=1 length=1 pc=") && it.endsWith(" line=2") })
        assertContains(lines, "No live allocations")
        assertEquals("result=0", lines.last())
    }

    @Test fun wideFramesAndDefaultsAreVisibleAtFunctionBreakpoints() {
        val variables = (0..39).joinToString("") { "let n$it=$it;" }
        withSource("""
            fun main()=wide(6);
            fun wide(x){ $variables return f(x,n39); }
            fun f(x,y,z=x+y)=z;
        """) { file ->
            for (level in listOf("-O0", "-O1")) {
                val lines = debug("b wide if x == 6\nb f\nc\np x\nc\np z\np n39 1\nc", level, file)
                assertContains(lines, "x=6")
                assertContains(lines, "z=45")
                assertContains(lines, "n39=39")
                assertEquals("result=45", lines.last())
            }
        }
    }

    @Test fun expressionBodyExposesDefaultArgumentsAfterFrameEntry() = withSource("""
        fun main() = scale(7);
        fun scale(const value, factor = 6,) =
            value * factor;
    """) { file ->
        for (level in listOf("-O0", "-O1")) {
            val lines = debug("b :3\nc\neval factor + local(0,)\nc", level, file)
            assertContains(lines, "factor + local(0,) = 13")
            assertEquals("result=42", lines.last())
        }
    }

    @Test fun conditionalBreakpointsWorkWhileSteppingOverAndShowArguments() {
        for (level in listOf("-O0", "-O1")) {
            val lines = debug("b factorial if n == 2\nbl\nuntil :3\nnl\neval n * 10\nbt\nclear\nc",
                level, "src/test/fixtures/factorial.xyj", "4")
            assertTrue(lines.any { it.startsWith("breakpoint pc=") && it.endsWith(" if n == 2") })
            assertContains(lines, "n * 10 = 20")
            assertTrue(lines.any { it.startsWith("#0 factorial ") && "locals=[2," in it })
            assertEquals("result=24", lines.last())
        }
    }

    @Test fun membershipGuardsAndIndexChecksDoNotChangePausedExecution() = withSource("""
        fun main() {
            val values = arrayOf(7, 8, 9)
            var i = 0
            while (i in values.indices) {
                i++
            }
            return i
        }
    """) { file ->
        for (level in listOf("-O0", "-O1")) {
            val lines = debug("""
                b :5 if i in 1 until 2
                c
                stats
                eval i in values.indices
                eval 3 !in values.indices
                eval values[i] in 9 downTo 8
                eval true || 3 in missing.indices
                stats
                clear
                c
            """.trimIndent(), level, file)
            assertContains(lines, "i in values.indices = 1")
            assertContains(lines, "3 !in values.indices = 1")
            assertContains(lines, "values[i] in 9 downTo 8 = 1")
            assertContains(lines, "true || 3 in missing.indices = 1")
            val stats = lines.filter { it.startsWith("steps=") }
            assertEquals(2, stats.size)
            assertEquals(stats.first(), stats.last())
            assertEquals("result=3", lines.last())
        }
    }

    @Test fun testsCanBeDebuggedWithLiveArrayExpressionsAndDisplays() {
        for (level in listOf("-O0", "-O1")) {
            val lines = debug("""
                b :12 if i == 2 && c == '🌍'
                c
                eval len(text)
                display i + run
                eval text[i] == text[i - 1]
                bt
                nl
                undisplay 1
                c
            """.trimIndent(), level, "--test", "test_repeated", "src/test/fixtures/streak.xyj")
            assertContains(lines, "len(text) = 6")
            assertContains(lines, "text[i] == text[i - 1] = 1")
            assertTrue(lines.any { it.startsWith("#1 test_repeated ") })
            assertEquals(2, lines.count { it == "display #1 i + run = 3" })
            assertContains(lines, "displays=[]")
            assertEquals("result=0", lines.last())
        }
    }

    @Test fun expressionReadsAreLazyRespectShadowingAndDoNotChangeState() = withSource("""
        const MASK = 0xff;
        global n = 5;
        fun main() {
            let n = 7;
            using row = [3,4];
            using data = [row];
            return n;
        }
    """) { file ->
        val out = debug("""
            until :7
            stats
            eval n + global(0) + local(0)
            eval (data[0][1] << 1) & MASK
            eval len("中🌍")
            eval true ? 12 : data[10]
            eval 0 && missing
            eval 1 || 3 / 0
            eval 1 / 0
            eval data[2]
            eval local(-1)
            eval readln()
            eval n = 52
            eval 1 +
            eval len(
            stats
            c
        """.trimIndent(), file)
        assertContains(out, "n + global(0) + local(0) = 19")
        assertContains(out, "(data[0][1] << 1) & MASK = 8")
        assertContains(out, "len(\"中🌍\") = 2")
        assertContains(out, "true ? 12 : data[10] = 12")
        assertContains(out, "0 && missing = 0")
        assertContains(out, "1 || 3 / 0 = 1")
        assertEquals(7, out.count { it.startsWith("Expression error:") })
        val stats = out.filter { it.startsWith("steps=") }
        assertEquals(2, stats.size)
        assertEquals(stats.first(), stats.last())
        assertEquals("result=7", out.last())
    }

    @Test fun temporaryBreakpointsOverrideConditionsAndErrorsStopSafely() = withSource("""
        fun main() {
            let i = 0;
            while (i < 4) {
                i++;
            }
            return i;
        }
    """) { file ->
        val out = debug("""
            b :4 if i == 2
            b :4 if i +
            until :4
            p i
            c
            p i
            b :4 if missing == 2
            c
            p i
            clear
            c
        """.trimIndent(), file)
        assertTrue(out.any { it.startsWith("Expression error:") })
        assertContains(out, "i=0")
        assertContains(out, "i=2")
        assertTrue(out.any { it.startsWith("Condition error at pc=") })
        assertContains(out, "i=3")
        assertEquals("result=4", out.last())
    }

    @Test fun failedAssertionKeepsBothOperandsAndCallerVisibleUntilQuit() = withSource("""
        fun main(){check(5);return;}
        fun check(n){
            assertEq(4, n);
            return;
        }
    """) { file ->
        val trace = mutableListOf<String>()
        val failed = assertFailsWith<IllegalStateException> {
            debug("c\nlist 0\nbt\neval stack(1) - stack(0)\np n\nq", "--trace", file, trace = trace)
        }
        assertTrue(trace.any { it.startsWith("Fault: Expected 4, got 5") })
        assertContains(trace, "> 3 |     assertEq(4, n);")
        assertTrue(trace.any { it.startsWith("#1 main ") })
        assertContains(trace, "stack(1) - stack(0) = -1")
        assertContains(trace, "n=5")
        assertContains(failed.message.orEmpty(), "at check ($file:3")
    }

    @Test fun rawSlotsAreAvailableWithoutSourceMetadata() {
        val dir = createTempDirectory("vmp-debug-bin").toFile()
        try {
            val binary = dir.resolve("program.vmp")
            binary.writeBytes(VmBuilder().load(0).push(3).mul().build().toByteArray())
            val lines = debug("b 4 if stack(0) == 3\nc\neval stack(1) + local(0)\nc", binary.path, "6")
            assertContains(lines, "stack(1) + local(0) = 12")
            assertEquals("result=18", lines.last())
            val error = assertFails { VmCli({ null }) {}.execute(listOf("run", "--coverage", binary.path)) }
            assertContains(error.message.orEmpty(), "requires source lines")
        } finally {
            dir.deleteRecursively()
        }
    }
}
