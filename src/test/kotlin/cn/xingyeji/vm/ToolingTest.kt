package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ToolingTest {
    @Test fun typedArrayCatalogFiltersAndSpecializesMethods() {
        val names = runCli("stdlib", "--methods", "Array<String>")
        assertContains(names, "std:text Array<String>.joinText(separator: String): String")
        assertContains(names, "std:functional Array<String>.partition(predicate: (String) -> Bool): Array<Array<String>>")
        assertTrue(names.none { ".sorted()" in it || ".sum()" in it })
        val numbers = runCli("stdlib", "--methods", "Array<Int>")
        assertContains(numbers, "std:functional Array<Int>.sorted(): Array<Int>")
        assertContains(numbers, "builtin Array<Int>.count(): Int")
        assertTrue(numbers.none { "joinText" in it })
        val custom = runCli("stdlib", "--methods", "Array<Player>", "--find", "minBy", "--jsonl").single()
        assertContains(custom, "Array<Player>.minBy(key: (Player) -> Int): Player")
        for (bad in listOf("Array<>", "Array<A,B>", "Array<Int", "Array<A>suffix")) {
            assertFailsWith<IllegalArgumentException> { runCli("stdlib", "--methods", bad) }
        }
    }

    @Test fun methodCatalogMatchesCompilerNamesAndPreservesOverloads() {
        val strings = runCli("stdlib", "--methods", "String")
        assertContains(strings, "std:text String.splitText(delimiter: String): Array<String>")
        assertContains(strings, "std:text String.padEnd(width: Int, fillChar: Int = 32): String")
        assertTrue(strings.none { "Array<T>." in it || "_space" in it })
        val overloads = runCli("stdlib", "--methods", "array", "--find", "count")
        assertEquals(2, overloads.size)
        assertContains(overloads, "builtin Array.count(): Int")
        assertContains(overloads, "std:functional Array<T>.count(predicate: (T) -> Bool): Int")
        val item = runCli("stdlib", "--methods", "--jsonl", "--find", "JOINtext").single()
        assertContains(item, "Array<String>.joinText(separator: String): String")
        for (invalid in listOf(listOf("Int"), listOf("Array", "String"), listOf("--jsonl", "--jsonl"),
            listOf("--find"), listOf("--find", "notAMethod"))) {
            assertFailsWith<IllegalArgumentException> { runCli("stdlib", "--methods", *invalid.toTypedArray()) }
        }
    }

    @Test fun editorUsesPublicDeclarationLocationsAndTheEntryDirectory() = inTempDir { dir ->
        val lib = dir.resolve("core").apply { mkdir() }.resolve("math.xyj")
        lib.writeText("private fun hidden() = 20\nfun value() = hidden() + 1")
        val entry = dir.resolve("io").apply { mkdir() }.resolve("report.xyj")
        val buffer = "import core.math.value as score\nimport core.math as calc\nfun main() = score() + calc.value()"
        val lines = runCli("check-buffer", entry.path, "--imports", dir.path, input = buffer)
        val location = "\t${lib.toPath().toUri().toASCIIString()}\t2\t5\tvalue"
        assertEquals(listOf("score$location", "calc.value$location"), lines)
        assertFailsWith<IllegalArgumentException> {
            runCli("check-buffer", entry.path, "--imports", lib.parent, input = buffer)
        }
    }

    @Test fun editorSymbolsUseCompilerColumnsAndSkipCommentAndStringContents() = inTempDir { dir ->
        val entry = dir.resolve("main.xyj")
        val buffer = """
            /* fun hidden() {} */
            fun <T> identity(x: T): T = x
            fun main() { println("🌍 val fake"); val n = 7; return identity(n) }
        """.trimIndent()
        val lines = runCli("check-buffer", entry.path, "--symbols", dir.path, input = buffer)
        val row = buffer.lines().last()
        assertEquals(listOf("identity", "main", "{", "n", "}"), lines.map { it.substringAfterLast('\t') })
        assertContains(lines, "@\tval\t3\t" + (row.indexOf("val n") + 1) + "\t3\t" + (row.indexOf("n =") + 1) + "\tn")
    }

    @Test fun xyjSourcesCompileAndOldExtensionsRequireMigration() = inTempDir { dir ->
        val file = dir.resolve("main.xyj")
        val module = dir.resolve("math.XYJ")
        module.writeText("fun answer() = max(35, 42)")
        file.writeText("import \"math.XYJ\"\nfun main() = answer()")
        val target = dir.resolve("answer.vmp")
        runCli("compile", file.path, target.path)
        assertEquals(listOf("42"), runCli("run", "--verify", target.path))
        assertEquals(listOf("42"), runCli("run", "-O0", file.path))
        assertContains(runCli("disassemble", file.path).single(), "CALL")
        val old = dir.resolve("old.vms").apply { writeText("fun main() = 0") }
        assertFailsWith<IllegalArgumentException> { runCli("run", old.path) }
        file.writeText("import \"old.vms\"\nfun main() = 0")
        assertFailsWith<IllegalArgumentException> { runCli("run", file.path) }
    }

    private fun runCli(vararg args: String, input: String = ""): List<String> {
        val lines = input.lineSequence().iterator()
        val output = mutableListOf<String>()
        VmCli({ if (lines.hasNext()) lines.next() else null }) { output.add(it) }.execute(args.toList())
        return output
    }

    private fun inTempDir(block: (File) -> Unit) {
        val dir = createTempDirectory("vmp-tools").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun catalogAndCompilationFromStdin() = inTempDir { dir ->
        assertContains(runCli("stdlib"), "import \"std:text\";")
        assertContains(runCli("stdlib", "array"), "fun sort(a)")
        assertContains(runCli("stdlib", "std:math"), "fun intSqrt(x: Int): Int")
        assertFailsWith<IllegalArgumentException> { runCli("stdlib", "../other") }
        val program = dir.resolve("program.vmp")
        runCli("compile", "-", program.path, input = """import "std:math"; fun main(){return gcd(15, 25);}""")
        assertEquals(listOf("5"), runCli("run", program.path))
    }

    @Test fun outputFileOnlyReceivesProgramDataAndIsNeverOverwritten() = inTempDir { dir ->
        val input = dir.resolve("input.txt").apply { writeText("  a ,🌍,,Z  \n\n") }
        val target = dir.resolve("out put.txt")
        val args = arrayOf("run", "--input", input.path, "--output=${target.path}", "src/test/fixtures/normalize.xyj")
        assertEquals(listOf("2"), runCli(*args))
        assertEquals("A|🌍||Z\n\n", target.readText())
        assertFailsWith<IllegalArgumentException> { runCli(*args) }
        assertEquals("A|🌍||Z\n\n", target.readText())
        val bad = dir.resolve("bad.txt")
        assertFailsWith<IllegalArgumentException> { runCli("run", "--output", bad.path, "-", input = "BAD") }
        assertFalse(bad.exists())
        assertFailsWith<IllegalArgumentException> { runCli("run", "--output", "--quiet", "src/test/fixtures/sum.xyj") }
    }

    @Test fun debuggingSeesLibrarySourcesAndCallerVariables() = inTempDir { dir ->
        val file = dir.resolve("main.xyj")
        file.writeText("""
            import "std:math";
            fun main(n) {
                let extra = 5;
                return clamp(n + extra, 0, 10);
            }
        """.trimIndent())
        for (level in listOf("-O0", "-O1")) {
            val trace = runCli("debug", level, file.path, "8",
                input = "until clamp\ns\nlist 0\np x\np n 1\nvars 1\np n 99\nc")
            assertTrue(trace.any { it.startsWith("> std:math:") && "assert(low <= high)" in it })
            assertContains(trace, "x=13")
            assertContains(trace, "n=8")
            assertTrue(trace.any { it.startsWith("vars#1=") && "extra=5" in it })
            assertTrue(trace.any { it.startsWith("Expected vars") })
            assertEquals("result=10", trace.last())
        }
    }

    @Test fun localNamesFollowShadowingAndReusedSlots() = inTempDir { dir ->
        val file = dir.resolve("scopes.xyj")
        file.writeText("""
            global x = 1;
            const LIMIT = 9;
            fun main(n) {
                let x = n;
                if (n != 0) {
                    const x = 42;
                    print(x);
                }
                let next = 13;
                return x + next;
            }
        """.trimIndent())
        for (level in listOf("-O0", "-O1")) {
            val trace = runCli("debug", level, file.path, "3",
                input = "until :7\np x\np LIMIT\nuntil :9\np x\np next\nuntil :10\np next\nc")
            assertContains(trace, "x=42")
            assertContains(trace, "LIMIT=9")
            assertContains(trace, "x=3")
            assertContains(trace, "Unknown variable 'next' in frame #0")
            assertContains(trace, "next=13")
            assertEquals("result=16", trace.last())
        }
    }

    @Test fun debuggerReadsNamedArraysAndEscapesText() = inTempDir { dir ->
        val target = dir.resolve("program.txt")
        val file = dir.resolve("inspect.xyj")
        file.writeText("""
            fun main() {
                const msg = "A🌍\n";
                writeln(msg);
                msg[0] = -1;
                free(msg);
                return;
            }
        """.trimIndent())
        val trace = runCli("debug", "--output", target.path, file.path,
            input = "until :3\nlist 0\nmem msg 1 1\ntext msg\nuntil :5\ntext msg\nc")
        assertContains(trace, "> 3 |     writeln(msg);")
        assertContains(trace, "array=1 length=3 offset=1 [127757, ...]")
        assertContains(trace, "text=1 length=3 \"A🌍\\n\"")
        assertContains(trace, "Invalid Unicode value -1 at index 0")
        assertEquals("result=0", trace.last())
        assertEquals("A🌍\n\n", target.readText())
    }

    @Test fun fileImportsAndLibraryImportsShareOneModule() = inTempDir { dir ->
        dir.resolve("helper.xyj").writeText("""import "std:array"; fun first(a){return indexOf(a, 1);}""")
        val file = dir.resolve("main.xyj")
        file.writeText("""
            import "helper.xyj";
            import "std:text";
            fun main(){const data=[5,1]; const pos=first(data); free(data); return pos;}
        """)
        assertEquals(listOf("1"), runCli("run", file.path))
    }
}
