package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ScriptInputTest {
    private fun cli(vararg args: String, stdin: String = ""): List<String> {
        val data = stdin.lineSequence().iterator()
        val lines = mutableListOf<String>()
        VmCli({ if (data.hasNext()) data.next() else null }) { lines.add(it) }.execute(args.toList())
        return lines
    }

    @Test fun pipedSourceCanUseIntegerAndTextArgumentsAndLibraryImports() {
        val source = """
            import "std:text";
            fun main(n) {
                assert(readln() == 0);
                for (const i in 0 ..< argc()) {
                    using value = arg(i);
                    using upper = upperAscii(value);
                    writeln(upper);
                }
                return n + argc();
            }
        """
        for (level in listOf("-O0", "-O1")) {
            val args = arrayOf("-2", "--", "A 中🌍", "", "--stats", "-1", "--")
            val expected = listOf("A 中🌍", "", "--STATS", "-1", "--", "3")
            assertEquals(expected, cli("run", level, "--xyj", "-", *args, stdin = source))
            val asm = cli("disassemble", "--xyj", level, "-", stdin = source).single()
            assertContains(asm, "ARGC")
            assertContains(asm, ": ARG\n")
            assertEquals(expected, cli("run", "-", *args, stdin = asm))
        }
    }

    @Test fun commandsValidateBeforeRunningAndKeepPipeTypesSeparate() {
        for (args in listOf(
            listOf("run", "--xyj", "src/test/fixtures/sum.xyj"), listOf("debug", "--xyj", "-"),
            listOf("disassemble", "-O0", "-O1", "-"), listOf("disassemble", "--xyj", "--xyj", "-"),
            listOf("run", "src/test/fixtures/words.xyj", "abc"), listOf("run", "--xyj", "--xyj", "-"),
            listOf("disassemble", "--xyj", "src/test/fixtures/words.xyj")
        )) {
            assertFailsWith<IllegalArgumentException> { cli(*args.toTypedArray()) }
        }
        for (source in listOf(
            "fun main(){return argc(1);}", "fun main(){return arg();}", "fun main(){return arg(1,2);}",
            """import "lib/numbers.xyj"; fun main(){return 0;}"""
        )) assertFailsWith<IllegalArgumentException> { cli("run", "--xyj", "-", stdin = source) }
        assertFailsWith<IllegalArgumentException> { cli("run", "-", stdin = "fun main(){return 1;}") }
    }

    @Test fun argumentArraysAreIndependentAndUseTheSessionHeap() {
        val list = mutableListOf("🌍a", "")
        val env = VmEnvironment(arguments = list, heapSize = 7)
        list.clear()
        val code = VmBuilder().argumentCount().push(0).argument().len().add().build()
        assertEquals(4, VmMachine().run(VmAssembler().assemble(VmDisassembler().disassemble(code)), environment = env))
        val source = """
            fun main() {
                using a = arg(0);
                a[0] = 'x';
                using b = arg(0);
                using empty = arg(1);
                assert(b[0] == '🌍' && len(b) == 2 && len(empty) == 0);
                return argc();
            }
        """
        for (optimize in listOf(false, true)) {
            val program = VmProgram.fromByteArray(VmCompiler(optimize).compile(source).toByteArray())
            val session = VmMachine(200).debug(program, environment = env)
            assertEquals(2, session.finish())
            assertEquals(7, session.stats().heapPeak)
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun failedArgumentReadLeavesTheIndexAndHeapIntact() {
        for (i in listOf(-1, 0, 1)) {
            val env = VmEnvironment(listOf("🌍"), heapSize = 1)
            val code = VmBuilder().push(i).argument().build()
            val session = VmMachine().debug(code, environment = env)
            val before = session.step()
            val message = assertFails { session.step() }.message.orEmpty()
            assertContains(message, if (i == 0) "Heap limit" else "Argument index")
            assertEquals(before, session.snapshot())
            assertEquals(0, session.stats().heapPeak)
        }
        val nested = VmBuilder().push(0).call("f").ret().label("f").enter(0).argument().build()
        assertContains(assertFails { VmMachine().run(nested) }.message.orEmpty(), "underflow")
    }

    @Test fun debuggingAndPipedSourceSupportSeparateDataFiles() {
        val dir = createTempDirectory("vmp-data").toFile()
        try {
            val stdin = dir.resolve("text.txt").apply { writeText("a🌍b\n🌍\n") }
            val file = dir.resolve("test.xyj").apply {
                writeText("""
                    fun main() {
                        using pattern = arg(0);
                        using line = readln();
                        writeln(pattern);
                        writeln(line);
                        return len(pattern) + len(line);
                    }
                """.trimIndent())
            }
            for (level in listOf("-O0", "-O1")) {
                val trace = cli("debug", level, "--input", stdin.path, file.path, "--", "🌍",
                    stdin = "until :4\ntext pattern\ntext line\nc")
                assertContains(trace, "text=1 length=1 \"🌍\"")
                assertContains(trace, "text=2 length=3 \"a🌍b\"")
                assertEquals("result=4", trace.last())
            }
            assertEquals(listOf("🌍", "a🌍b", "4"),
                cli("run", "--input", stdin.path, "--xyj", "-", "--", "🌍", stdin = file.readText()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun examplesHandleEmptyLinesAndUnicodeOnSmallHeaps() {
        val input = "a🌍\n🌍b\n\n🌍🌍"
        for (level in listOf("-O0", "-O1")) {
            fun filter(mode: Int) = cli("run", level, "--heap-size=5", "src/test/fixtures/filter.xyj",
                mode.toString(), "--", "🌍", stdin = input)
            assertEquals(listOf("a🌍", "🌍b", "🌍🌍", "3"), filter(0))
            assertEquals(listOf("🌍b", "🌍🌍", "2"), filter(1))
            assertEquals(listOf("a🌍", "🌍🌍", "2"), filter(2))
            assertEquals(listOf("a", "b", "", "", "3"),
                cli("run", level, "--heap-size=8", "src/test/fixtures/replace.xyj", "--", "🌍", "", stdin = input))
            assertEquals(listOf("3", "0", "1", "4"),
                cli("run", level, "src/test/fixtures/words.xyj", stdin = "hi  中\t🌍\n\n vmp "))
            assertEquals(listOf("7", "4", "1", "12"),
                cli("run", level, "src/test/fixtures/progression.xyj", "7", "1", "-3"))
        }
        val session = VmMachine(100_000).debug(VmCompiler().compile(File("src/test/fixtures/replace.xyj")),
            environment = VmEnvironment(listOf("aa", "🌍"), heapSize = 14, readLine = { null }))
        assertEquals(0, session.finish())
        assertEquals(0, session.stats().heapUsed)
    }
}
