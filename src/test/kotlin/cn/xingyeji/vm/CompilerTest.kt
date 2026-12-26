package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class CompilerTest {
    private val compiler = VmCompiler()
    private val vm = VmMachine(maxSteps = 10_000)

    private fun eval(expression: String) = vm.run(compiler.compile("fun main() { return $expression; }"))

    @Test fun precedenceUnaryAndSignedBoundaries() {
        assertEquals(3, eval("2 + 3 * 4 - 11"))
        assertEquals(2, eval("12 / 3 / 2"))
        assertEquals(-15, eval("-(2 + 3) * 3"))
        assertEquals(Int.MIN_VALUE, eval("-2147483648"))
        assertEquals(1, eval("3 < 4 && !false || false"))
        assertEquals(16, eval("2 << 1 + 2"))
        assertEquals(3, eval("(~0 >>> 30) & 7"))
        assertEquals(7, eval("1 | 6 ^ 4 & 1"))
    }

    @Test fun shortCircuitSkipsFaultsAndNormalizesResults() {
        assertEquals(0, eval("false && 1 / 0 != 0"))
        assertEquals(1, eval("true || len(alloc(-1)) > 0"))
        assertEquals(1, eval("false || 3 != 0 && 5 != 0"))
        assertEquals(0, eval("true && false || false"))
        assertFailsWith<ArithmeticException> { eval("false || 1 / 0 != 0") }
    }

    @Test fun recursionAndIterationAgreeWithAssembly() {
        val factorial = compiler.compile(File("src/test/fixtures/factorial.xyj").readText())
        val reference = VmAssembler().assemble(File("src/test/fixtures/factorial.vmasm").readText())
        val sum = compiler.compile(File("src/test/fixtures/sum.xyj").readText())
        for (n in 0..12) {
            val args = intArrayOf(n)
            assertEquals(vm.run(reference, args), vm.run(factorial, args))
            assertEquals(n * (n + 1) / 2, vm.run(sum, args))
        }
        assertEquals(5050, vm.run(sum, intArrayOf(100)))
    }

    @Test fun helperBeforeEntryAndMutualRecursion() {
        val source = """
            fun odd(n): Bool {
                if (n == 0) { return false; } else { return even(n-1); }
            }
            fun main(n) { return odd(n); }
            fun even(n): Bool {
                if (n == 0) { return true; }
                return odd(n-1);
            }
        """.trimIndent()
        val program = compiler.compile(source)
        assertEquals(1, vm.run(program, intArrayOf(7)))
        assertEquals(0, vm.run(program, intArrayOf(8)))
    }

    @Test fun lexicalScopesBreakAndContinue() {
        val program = compiler.compile("""
            fun main() {
                let x = 10;
                let sum = 0;
                while (true) {
                    x = x - 1;
                    if (x < 3) { break; }
                    if (x % 2 == 0) { continue; }
                    let y = 2;
                    while (y > 0) {
                        let x = y;
                        y = y - 1;
                        if (x == 1) { break; }
                        sum = sum + x;
                    }
                    sum = sum + x;
                }
                return sum;
            }
        """)
        assertEquals(32, vm.run(program))
    }

    @Test fun sourceIoSurvivesAssemblyAndBinaryRoundTrip() {
        val source = File("src/test/fixtures/reverse.xyj").readText()
        val program = compiler.compile(source)
        val listing = VmDisassembler().disassemble(program)
        val restored = VmAssembler().assemble(listing)
        assertEquals(program.words, restored.words)
        val input = ArrayDeque(listOf("A火🌍", "", "hi"))
        val output = mutableListOf<String>()
        val env = VmEnvironment(8, { input.removeFirstOrNull() }, { output.add(it) })
        val bytes = restored.toByteArray()
        val session = vm.debug(VmProgram.fromByteArray(bytes), environment = env)
        assertEquals(3, session.resume().result)
        assertEquals(listOf("🌍火A", "", "ih"), output)
        assertEquals(0, session.stats().heapUsed)
    }

    @Test fun argumentOrderAndAllocation() {
        val program = compiler.compile("""
            fun main() {
                let a = alloc(1);
                a[0] = sub(8, 3);
                print(a[0]);
                let answer = a[0] * 2;
                free(a);
                return answer;
            }
            fun sub(a, b) { return a - b; }
        """)
        val out = mutableListOf<String>()
        assertEquals(10, vm.run(program, environment = VmEnvironment(writeLine = { out.add(it) })))
        assertEquals(listOf("5"), out)
    }

    @Test fun rejectsInvalidSourceWithLocations() {
        val invalid = listOf(
            "", "fun foo() { return 0; }", "fun main() { return main(); }",
            "fun main(a,a){ return a; }", "fun main(){ let x = 2; let x = 3; return x; }",
            "fun main(){ if (true) { let z=3; } return z; }",
            "fun main(){ if (true) {return 1;} }", "fun main() { return 1; print(2); }",
            "fun main(){ break; }", "fun main(){ return 2147483648; }",
            "fun main(){ return f(1); } fun f() {return 0;}", "fun main(){ return missing(); }",
            "fun main() { return 2 + ; }", "fun main(){return 1;", "fun main(){let x = 2 return x}",
            "fun main(" + (0..256).joinToString(",") { "a$it" } + "){return;}",
            "fun main(){return " + "(".repeat(200) + "1" + ")".repeat(200) + ";}"
        )
        for (source in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(source) { compiler.compile(source) }
            assertContains(error.message.orEmpty(), Regex("Line [0-9]+, column [0-9]+"))
        }
        assertEquals(42, eval("42"))
    }

    @Test fun cliCompilationFromStdinAndNoOverwrite() {
        val dir = createTempDirectory("xyj").toFile()
        val target = dir.resolve("program.vmp")
        val output = mutableListOf<String>()
        val input = ArrayDeque(listOf("fun main(n) {", "return 2 * n;", "}"))
        val cli = VmCli({ input.removeFirstOrNull() }) { output.add(it) }
        try {
            cli.execute(listOf("compile", "-", target.path))
            assertFailsWith<IllegalArgumentException> {
                cli.execute(listOf("compile", "src/test/fixtures/sum.xyj", target.path))
            }
            cli.execute(listOf("run", target.path, "-3"))
            assertEquals("-6", output.last())
        } finally {
            target.delete()
            dir.delete()
        }
    }

    @Test fun debugFunctionsAndSourceLines() {
        val commands = ArrayDeque(listOf("b factorial", "c", "b factorial", "b :10", "c", "bt", "b :10", "c"))
        val output = mutableListOf<String>()
        val cli = VmCli({ commands.removeFirstOrNull() }) { output.add(it) }
        cli.execute(listOf("debug", "src/test/fixtures/factorial.xyj", "5"))
        assertTrue(output.any { "ENTER 1" in it && "line=6" in it })
        assertTrue(output.any { "line=10" in it })
        assertTrue(output.any { it.startsWith("#0 factorial ") })
        assertEquals("result=120", output.last())
    }
}
