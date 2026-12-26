package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LanguageTest {
    private val compiler = VmCompiler()
    private val vm = VmMachine(maxSteps = 10_000)

    private fun eval(body: String) = vm.run(compiler.compile("fun main() { $body }"))

    @Test fun globalsPersistAcrossCallsButNotSessions() {
        val source = """
            global visits = -1;
            fun bump() { visits++; return visits; }
            fun main() {
                let visits = 100;
                return visits + bump() + bump();
            }
        """
        val program = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
        val first = vm.debug(program)
        val other = vm.debug(program)
        assertEquals(101, first.resume().result)
        assertEquals(1, first.inspectGlobal(0))
        assertEquals(0, other.inspectGlobal(0))
        assertEquals(101, other.resume().result)
        assertEquals(7, eval("return 5--2;"))
    }

    @Test fun globalBoundsAndBadDeclarations() {
        for (i in listOf(-1, 256)) {
            assertFailsWith<IllegalArgumentException> { VmBuilder().loadGlobal(i).build() }
            assertFailsWith<IllegalArgumentException> { VmAssembler().assemble("GSTORE $i") }
        }
        val last = VmBuilder().push(12).storeGlobal(255).loadGlobal(255).build()
        assertEquals(12, vm.run(last))
        for (decl in listOf("global x; global x;", "global main;", "global x = alloc(1);")) {
            assertFailsWith<IllegalArgumentException> { compiler.compile("$decl fun main() { return 0; }") }
        }
    }

    @Test fun inspectGlobalByName() {
        val commands = ArrayDeque(listOf("b :13", "c", "global calls", "c"))
        val out = mutableListOf<String>()
        VmCli({ commands.removeFirstOrNull() }) { out.add(it) }
            .execute(listOf("debug", "src/test/fixtures/counter.xyj", "3"))
        assertContains(out, "global[0]=3")
        assertEquals("result=14", out.last())
    }

    @Test fun quotedTextKeepsCommentsAndEscapes() {
        val program = compiler.compile("""
            fun main() {
                writeln("https://example.org/#name"); // trailing
                writeln("转义\t\"\\\n🌍"); # more
                writeln("");
                return len("你好🌍");
            }
        """)
        val out = mutableListOf<String>()
        val env = VmEnvironment(writeLine = { out.add(it) })
        val session = vm.debug(program, environment = env)
        assertEquals(3, session.resume().result)
        assertEquals(listOf("https://example.org/#name", "转义\t\"\\\n🌍", ""), out)
        assertEquals(0, session.stats().heapUsed)
    }

    @Test fun mutableStringArrayAndLiteralLength() {
        assertEquals(0x1F30D, eval("""
            let text = "x🌍";
            text[0] = text[1];
            let first = text[0];
            free(text);
            return first;
        """))
        val folded = compiler.compile("fun main() { return len(\"x🌍\"); }")
        assertEquals("0: PUSH 2\n2: RET", VmDisassembler().disassemble(folded))
    }

    @Test fun repeatedLiteralPrintingReleasesItsTemporary() {
        val program = compiler.compile("""fun main() {
            for (let i = 0; i < 20; i++) { writeln("ok"); }
            return 7;
        }""")
        val out = mutableListOf<String>()
        val env = VmEnvironment(heapSize = 3, writeLine = { out.add(it) })
        assertEquals(7, vm.run(program, environment = env))
        assertEquals(List(20) { "ok" }, out)
    }

    @Test fun dupRespectsFrameBoundsAndStackLimit() {
        assertEquals(14, vm.run(VmBuilder().push(7).dup().add().build()))
        val program = VmBuilder().push(1).call("f").ret().label("f").enter(0).dup().build()
        assertFailsWith<IllegalStateException> { vm.run(program) }
        val session = VmMachine(stackCapacity = 1).debug(VmBuilder().push(2).dup().build())
        val before = session.step()
        assertFailsWith<IllegalStateException> { session.step() }
        assertEquals(before, session.snapshot())
    }

    @Test fun forUpdatesContinueAndBreak() {
        assertEquals(9, eval("""
            let s = 0;
            for (let i = 0; i < 100; i++) {
                if (i == 6) { break; }
                if (i % 2 == 0) { continue; }
                s += i;
            }
            return s;
        """))
        assertEquals(6, eval("""
            let s = 0;
            let i = 0;
            for (i = 3; i > 0; i--) {
                for (;;) { s += i; break; }
            }
            return s;
        """))
        assertEquals(2, eval("let i = 6; for (; i > 2;) { i -= 2; } return i;"))
        assertEquals(7, eval("let i = 7; for (let i = 0; i < 3; i += 1) { } return i;"))
    }

    @Test fun malformedSourceFailsAtCompileTime() {
        for (source in listOf(
            """writeln("bad\q");""", """let x = "oops;""",
            "for (let i = 0; i < 2; i++) { } return i;",
            "for (let i = 0; i < 4; let j = 1) { }", "for (let x = 1 x < 3; x++) { }"
        )) {
            val ex = assertFailsWith<IllegalArgumentException> { eval(source) }
            assertContains(ex.message.orEmpty(), "column")
        }
        assertFailsWith<IllegalArgumentException> { compiler.compile("""import "lib.xyj"; fun main(){return 0;}""") }
    }

    @Test fun importsSurviveBinaryAndAssemblyRoundTrips() {
        val source = File("src/test/fixtures/modules.xyj")
        val program = compiler.compile(source)
        val disassembly = VmDisassembler().disassemble(program)
        assertContains(disassembly, "DUP")
        val fromAsm = VmAssembler().assemble(disassembly)
        assertEquals(program.words, fromAsm.words)
        val out = mutableListOf<String>()
        val env = VmEnvironment(writeLine = { out.add(it) })
        assertEquals(25, vm.run(VmProgram.fromByteArray(program.toByteArray()), intArrayOf(10), env))
        assertEquals(listOf("奇数之和"), out)
    }

    @Test fun debuggerDistinguishesModuleAndEntryLines() {
        val commands = ArrayDeque(listOf("b lib/numbers.xyj:4", "c", "b lib/numbers.xyj:4", "c"))
        val out = mutableListOf<String>()
        val cli = VmCli({ commands.removeFirstOrNull() }) { out.add(it) }
        cli.execute(listOf("debug", "src/test/fixtures/modules.xyj", "10"))
        assertTrue(out.any { "file=lib/numbers.xyj line=4" in it })
        assertEquals("result=25", out.last())
    }

    @Test fun dottedModulesResolveFromEntryAndShareCanonicalStateAcrossBranches() {
        val dir = createTempDirectory("xyj modules ").toFile()
        try {
            val core = dir.resolve("core").apply { mkdir() }
            val entry = dir.resolve("main.xyj")
            val counter = core.resolve("counter.xyj")
            counter.writeText("private var n = 0\nfun next() { n++; return n }")
            core.resolve("left.xyj").writeText("import core.counter\nfun value() = counter.next()")
            core.resolve("right.xyj").writeText("import \"counter.xyj\" as c\nfun value() = c.next()")
            entry.writeText("""
                import core.left
                import core.right as other
                import core.counter
                fun main() = left.value() * 100 + other.value() * 10 + counter.next()
            """.trimIndent())
            for (mode in listOf(false, true)) {
                val bytes = VmCompiler(mode).compile(entry).toByteArray()
                assertEquals(123, vm.run(VmProgram.fromByteArray(bytes)))
            }
            fun rejects(source: String, message: String) {
                entry.writeText(source)
                assertContains(assertFailsWith<IllegalArgumentException> { compiler.compile(entry) }.message.orEmpty(), message)
            }
            rejects("import core.counter\nfun main() = counter.n", "Private member")
            rejects("import core.counter.n\nfun main() = 0", "Private member")
            rejects("import core.counter.unknown\nfun main() = 0", "Unknown member")
            rejects("import core.counter.next\nfun next() = 1\nfun main() = 0", "conflicts with a declaration")
            rejects("import core.left.value\nimport core.right.value\nfun main() = 0", "Duplicate import name")
            rejects("import core.left\nimport core.right.value as left\nfun main() = 0", "Duplicate import name")
            rejects("import core.left\nimport core.right as left\nfun main() = 0", "Duplicate module alias")
            rejects("import core.missing\nfun main() = 0", "core/missing.xyj")
            rejects("import core.\n", "Expected module name")
            counter.writeText("import core.left\nfun next() = 0")
            rejects("import core.left\nfun main() = 0", "main.xyj -> core/left.xyj -> core/counter.xyj -> core/left.xyj")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun selectedImportsShareIdentityAndKeepAliasesLocal() {
        val dir = createTempDirectory("xyj selected ").toFile()
        try {
            val core = dir.resolve("core").apply { mkdir() }
            core.resolve("values.xyj").writeText("""
                val BASE = 30
                var calls = 0
                enum Mode { On, Off }
                struct Item { value: Int }
                fun <T> id(value: T): T = value
                fun next() { calls++; return calls }
            """.trimIndent())
            core.resolve("other.xyj").writeText("import core.values.next as advance\nfun run() = advance()")
            val entry = dir.resolve("main.xyj")
            entry.writeText("""
                import core.values.BASE
                import core.values.Mode
                import core.values.Item as Box
                import core.values.id
                import core.values.next as advance
                import core.values
                import core.other.run
                fun read(box: Box, mode: Mode) = if (mode == Mode.On) box.value else 0
                fun main() {
                    val box: values.Item = id(Box(BASE))
                    return read(box, Mode.On) + advance() * 10 + run()
                }
            """.trimIndent())
            for (mode in listOf(false, true)) {
                val packed = VmCompiler(mode).compile(entry).toByteArray()
                assertEquals(42, vm.run(VmProgram.fromByteArray(packed)))
            }
            entry.writeText("import core.other.run\nfun main() = advance()")
            assertContains(assertFails { compiler.compile(entry) }.message.orEmpty(), "Unknown function")
            core.resolve("values").mkdir()
            core.resolve("values/next.xyj").writeText("fun value() = 7")
            entry.writeText("import core.values.next\nfun main() = next.value()")
            assertEquals(7, vm.run(compiler.compile(entry)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun nestedImportsDeduplicateAndReportModuleErrors() {
        val dir = createTempDirectory("vms-unit").toFile()
        val sub = dir.resolve("lib")
        val entry = dir.resolve("main.xyj")
        val helper = sub.resolve("helper.xyj")
        val common = dir.resolve("common.xyj")
        try {
            sub.mkdir()
            entry.writeText("""import "lib/helper.xyj"; import "common.xyj"; fun main(){ return help(); }""")
            helper.writeText("""import "../common.xyj"; fun help(){ return twice(21); }""")
            common.writeText("global factor = 2; fun twice(x){return x * factor;}")
            assertEquals(42, vm.run(compiler.compile(entry)))
            common.writeText("fun twice(x){\nreturn x / 0;}")
            val fault = assertFailsWith<IllegalStateException> {
                VmCli({ null }, {}).execute(listOf("run", entry.path))
            }
            assertContains(fault.message.orEmpty(), "common.xyj:2")
            common.writeText("fun twice(x){return unknown;}")
            assertContains(assertFails { compiler.compile(entry) }.message.orEmpty(), "common.xyj: Line 1")
            common.writeText("""import "main.xyj";""")
            assertContains(assertFails { compiler.compile(entry) }.message.orEmpty(), "Circular import")
            helper.writeText("""import "../common.xyj"; fun main(){return 0;}""")
            assertContains(assertFails { compiler.compile(helper) }.message.orEmpty(), "entry directory")
            entry.writeText("""import "missing.xyj"; fun main(){return 1;}""")
            assertContains(assertFails { compiler.compile(entry) }.message.orEmpty(), "Cannot read import")
        } finally {
            helper.delete()
            common.delete()
            entry.delete()
            sub.delete()
            dir.delete()
        }
    }
}
