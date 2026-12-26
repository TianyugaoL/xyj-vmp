package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class VmsSuiteTest {
    private class Console(source: String = "") {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        private val lines = source.lineSequence().iterator()
        private val cli = VmCli({ if (lines.hasNext()) lines.next() else null }, { out.add(it) }, { err.add(it) })
        fun run(vararg args: String) = cli.execute(args.toList())
    }

    private fun files(action: (File) -> Unit) {
        val dir = createTempDirectory("vmp-suites").toFile()
        try { action(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun eachCaseStartsAtItsOwnRootWithFreshGlobalsAndHeap() {
        val source = """
            global total = START + 1;
            const START = 6;
            fun helper() { total++; return total; }
            fun test_one() { assertEq(8, helper()); using a=[1]; assertEq(1,a); return; }
            fun main() { assert(false); return; }
            fun test_two() { assertEq(7,total); using a=[]; assertEq(1,a); return; }
        """
        for (mode in listOf(false, true)) {
            val suite = VmCompiler(mode).compileTests(source)
            assertEquals(listOf("test_one", "test_two"), suite.names.toList())
            if (mode) assertFalse("main" in suite.code.labels)
            for (name in suite.names) {
                val session = suite.session(name, VmMachine(100), VmEnvironment(2))
                assertEquals(suite.code.labels.getValue(name), session.backtrace().single().entryPc)
                assertEquals(7, session.inspectGlobal(0))
                assertEquals(0, session.finish())
                assertEquals(0, session.stats().heapUsed)
            }
        }
    }

    @Test fun examplesWorkWithAndWithoutMainAtBothLevels() {
        for (level in listOf("-O0", "-O1")) {
            val console = Console()
            console.run("test", level, "--check-heap", "--stats", "src/test/fixtures/streak.xyj", "src/test/fixtures/tests/text.xyj")
            assertEquals("Tests: passed=5 failed=0 errors=0", console.out.last())
            assertEquals(5, console.err.count { "heapUsed=0" in it })
            console.run("run", level, "--check-heap", "src/test/fixtures/streak.xyj", "--", "🌍a中中中")
            assertEquals("3", console.out.last())
        }
    }

    @Test fun entryFileAloneDefinesTestsAndInputRestartsForEachCase() = files { dir ->
        dir.resolve("lib.xyj").writeText("fun test_hidden(){return 1;} fun inc(v){return v+1;}")
        val file = dir.resolve("entry.xyj")
        file.writeText("""
            import "lib.xyj";
            fun test_line() {using text=readln(); writeln(text); assertEq(2, len(text)); return;}
            fun test_first() {using text=readln(); assertEq('🌍',text[0]); assertEq(2,inc(1)); return;}
        """)
        val data = dir.resolve("input.txt").apply { writeText("🌍x\nsecond\n") }
        val console = Console()
        console.run("test", "--input", data.path, "--verbose", "--check-heap", file.path)
        assertContains(console.out, "OUT ${file.path}::test_line 🌍x")
        assertEquals("Tests: passed=2 failed=0 errors=0", console.out.last())
        assertTrue(console.err.isEmpty())
    }

    @Test fun listingAndFilteringDoNotExecuteExcludedCases() {
        val source = "fun test_fail(){assert(false);return;} fun test_ok(){print(42);return;}"
        val listing = Console(source)
        listing.run("test", "--list", "-")
        assertEquals(listOf("-::test_fail", "-::test_ok"), listing.out)
        val filtered = Console(source)
        filtered.run("test", "--filter=ok", "-")
        assertEquals(listOf("PASS -::test_ok", "Tests: passed=1 failed=0 errors=0"), filtered.out)
        assertContains(assertFails { Console(source).run("test", "--filter", "absent", "-") }.message.orEmpty(),
            "No tests matched")
    }

    @Test fun directorySuitesAreSortedRecursiveAndRunOnce() = files { dir ->
        val last = dir.resolve("z.xyj").apply { writeText("fun test_z(){return;}") }
        val nested = dir.resolve("a").apply { mkdir() }
        val first = nested.resolve("one.XYJ").apply { writeText("fun test_a(){return;}") }
        dir.resolve("ignore.txt").writeText("invalid")
        val helper = nested.resolve("helper.xyj").apply { writeText("// fun test_comment()\nfun value() = 42") }
        assertFailsWith<IllegalArgumentException> { Console().run("test", helper.path) }
        val console = Console()
        console.run("test", "--list", dir.path, nested.path, last.path)
        assertEquals(listOf("${first.path}::test_a", "${last.path}::test_z"), console.out)
        val empty = dir.resolve("empty").apply { mkdir() }
        val run = Console()
        assertFails { run.run("test", empty.path, dir.path, first.path) }
        assertEquals("Tests: passed=2 failed=0 errors=1", run.out.last())
        assertContains(run.err.single(), "No .xyj files")
    }

    @Test fun exactAndExclusionApplyToListingAndExecution() {
        val source = "fun test_ok(){return;} fun test_ok_slow(){return 1;}"
        for (selection in listOf(listOf("--exact=test_ok"), listOf("--filter=ok", "--exclude", "slow"))) {
            val listing = Console(source)
            listing.run("test", "--list", *selection.toTypedArray(), "-")
            assertEquals(listOf("-::test_ok"), listing.out)
            val run = Console(source)
            run.run("test", *selection.toTypedArray(), "-")
            assertEquals("Tests: passed=1 failed=0 errors=0", run.out.last())
        }
        for (args in listOf(
            listOf("--exact=test_ok", "--filter=ok"), listOf("--min-coverage=101"),
            listOf("--min-coverage=-1"), listOf("--min-coverage=1.5"), listOf("--list", "--min-coverage=0")
        )) assertFailsWith<IllegalArgumentException> { Console(source).run("test", *args.toTypedArray(), "-") }
    }

    @Test fun failuresReportBothStackFramesAndDoNotPreventLaterTests() = files { dir ->
        val helper = dir.resolve("lib.xyj")
        helper.writeText("fun check(x) {\n    assertEq(2, x);\n    return;\n}")
        val suite = dir.resolve("suite.xyj")
        suite.writeText("""
            import "lib.xyj";
            fun test_mismatch(){check(3);return;}
            fun test_exit(){return 7;}
            fun test_last(){return;}
        """.trimIndent())
        val all = Console()
        assertFailsWith<IllegalArgumentException> { all.run("test", dir.resolve("absent.xyj").path, suite.path) }
        assertEquals("Tests: passed=1 failed=2 errors=1", all.out.last())
        val mismatch = all.err.single { "::test_mismatch" in it }
        assertContains(mismatch, "Expected 2, got 3")
        assertContains(mismatch, "at check (lib.xyj:2")
        assertContains(mismatch, "at test_mismatch (${suite.path}:2")
        assertTrue(all.err.any { "Test returned 7" in it })
        val first = Console()
        assertFails { first.run("test", "--fail-fast", suite.path, "missing.xyj") }
        assertEquals("Tests: passed=0 failed=1 errors=0", first.out.single())
        assertEquals(1, first.err.size)
    }

    @Test fun noTestsInvalidSignaturesAndBadOptionsFail() {
        for (text in listOf(
            "fun main(){return;}", "fun test_(){return;}", "fun test_x(n){return n;}",
            "fun test_x(){return missing;}", "fun test_x(){return;} fun test_x(){return;}",
            """import "lib.xyj";fun test_x(){return;}"""
        )) {
            val console = Console(text)
            assertFailsWith<IllegalArgumentException>(text) { console.run("test", "-") }
            assertContains(console.err.single(), "ERROR -:")
        }
        for (args in listOf(
            listOf("test"), listOf("test", "-", "-"), listOf("test", "--stats", "--stats", "-"),
            listOf("test", "--max-steps=0", "-"), listOf("run", "--filter=x", "-"),
            listOf("test", "--output", "out", "-"), listOf("debug", "--test", "bad", "src/test/fixtures/streak.xyj")
        )) assertFailsWith<IllegalArgumentException> { Console().run(*args.toTypedArray()) }
    }

    @Test fun testsCanUseTheAutomaticHeapWithoutOptions() {
        val console = Console("fun test_large(){let a=alloc(70000);assertEq(70000,len(a));return;}")
        console.run("test", "-")
        assertContains(console.out, "PASS -::test_large")
    }

    @Test fun sandboxAppliesToEachTestAndAllowsExplicitOverrides() {
        val source = "fun test_large(){let a=alloc(1048576);assertEq(1048576,len(a));return;}"
        val limited = Console(source)
        assertFails { limited.run("test", "--sandbox", "-") }
        assertContains(limited.err.single(), "Heap limit")
        val expanded = Console(source)
        expanded.run("test", "--sandbox", "--heap-size=1048577", "-")
        assertContains(expanded.out, "PASS -::test_large")
    }

    @Test fun heapAndStepChecksArePerCase() {
        val console = Console("""
            fun test_loop(){while(true){}return;}
            fun test_managed(){const a=alloc(2);return;}
            fun test_limit(){const a=alloc(65536);return;}
            fun test_ok(){return;}
        """)
        assertFails { console.run("test", "--check-heap", "--max-steps=20", "--heap-size=65536", "-") }
        assertTrue(console.err.any { "::test_loop" in it && "steps limit" in it })
        assertContains(console.out, "PASS -::test_managed")
        assertTrue(console.err.any { "::test_limit" in it && "Heap limit" in it })
        assertContains(console.out, "PASS -::test_ok")
        val run = Console("PUSH 1\nALLOC\nRET")
        val message = assertFails { run.run("run", "--check-heap", "-") }.message.orEmpty()
        assertContains(message, "2 slots")
        assertContains(message, "handle=1 length=1 pc=2 line=2")
        assertTrue(run.out.isEmpty())
    }

    @Test fun coverageUnionsSourceLinesAcrossCasesAndSeparatesModules() = files { dir ->
        dir.resolve("helper.xyj").writeText("""
            fun signOf(x) {
                if (x < 0) {
                    return -1;
                }
                return 1;
            }
        """.trimIndent())
        val file = dir.resolve("cases.xyj").apply { writeText("""
            import "helper.xyj";
            import "std:math";
            fun test_pos(){assertEq(1, signOf(abs(-4)));return;}
            fun test_neg(){assertEq(-1, signOf(-5));return;}
        """) }
        val both = Console()
        both.run("test", "--coverage", file.path)
        assertContains(both.err, "COVERAGE helper.xyj lines=4/4 missed=-")
        assertEquals(2, both.err.size)
        val partial = Console()
        partial.run("test", "--coverage", "--filter=pos", file.path)
        assertContains(partial.err, "COVERAGE helper.xyj lines=3/4 missed=3")
    }

    @Test fun coverageMinimumChecksEachFileAndSkipsUnselectedSuites() = files { dir ->
        val helper = dir.resolve("helper.xyj")
        helper.writeText("fun sign(x){\nif(x<0){\nreturn -1;\n}\nreturn 1;\n}")
        val suite = dir.resolve("suite.xyj")
        suite.writeText("""import "helper.xyj"; fun test_sign(){assertEq(1,sign(1));return;}""")
        val other = dir.resolve("other.xyj").apply { writeText("fun test_other(){return;}") }
        val pass = Console()
        pass.run("test", "--min-coverage", "75", "--exact=test_sign", other.path, suite.path)
        assertEquals(2, pass.err.size)
        assertContains(pass.err, "COVERAGE helper.xyj lines=3/4 missed=3")
        val low = Console()
        val error = assertFails { low.run("test", "--fail-fast", "--min-coverage=76", suite.path, other.path) }
        assertContains(error.message.orEmpty(), "below 76%")
        assertContains(low.err, "LOW COVERAGE helper.xyj lines=3/4 required=76%")
        assertEquals("Tests: passed=1 failed=0 errors=0", low.out.last())
    }

    @Test fun assemblyCoverageAndTracesKeepStdoutClean() {
        val asm = "PUSH 0\nJZ skip\nPUSH 1\nskip: PUSH 2\nRET"
        val console = Console(asm)
        console.run("run", "--coverage", "-")
        assertEquals(listOf("2"), console.out)
        assertEquals(listOf("COVERAGE - lines=4/5 missed=3"), console.err)
        val nested = Console("fun main(){return f(0);}\nfun f(n){return 1/n;}")
        val failure = assertFails { nested.run("run", "--xyj", "--trace", "-") }.message.orEmpty()
        assertContains(failure, "at f (-:2")
        assertContains(failure, "at main (-:1")
    }

    @Test fun lineRecordingKeepsCountersAndFaultSitesIdentical() {
        for (mode in listOf(false, true)) {
            val code = VmCompiler(mode).compile("fun main(n){while(n>0){n--;}return 42;}")
            for (limit in listOf(10, 1000)) {
                val vm = VmMachine(limit)
                val fast = vm.debug(code, intArrayOf(8))
                val covered = vm.debug(code, intArrayOf(8))
                val hits = BooleanArray(code.size / 2)
                val a = runCatching { fast.finish() }
                val b = runCatching { covered.finishWithCoverage(hits) }
                assertEquals(a.exceptionOrNull()?.message, b.exceptionOrNull()?.message)
                assertEquals(a.getOrNull(), b.getOrNull())
                assertTrue(hits.any { it })
                assertEquals(fast.snapshot(), covered.snapshot())
                assertEquals(fast.stats(), covered.stats())
            }
        }
    }
}
