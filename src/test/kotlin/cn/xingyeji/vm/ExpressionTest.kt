package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.test.*

class ExpressionTest {
    private val vm = VmMachine(maxSteps = 10_000, stackCapacity = 64)

    private fun verify(source: String, vararg cases: Pair<Int, Int>) {
        for (optimize in listOf(false, true)) {
            val program = VmCompiler(optimize).compile(source)
            val loaded = VmProgram.fromByteArray(program.toByteArray())
            for ((input, expected) in cases) {
                assertEquals(expected, vm.run(loaded, intArrayOf(input)), "optimize=$optimize input=$input")
            }
        }
    }

    @Test fun literalsAndCommentsKeepUnicodeAndLineLocations() {
        verify("""
            const ALL = 0xFFFF_ffff;
            global small = 0B10_10;
            fun main(n) {
                /* // and # are ignored
                   even a " is fine */ const text = "/*ok*/";
                let size = len(text);
                free(text);
                return n != 0 ? '🌍' : ALL + small + size + '\n' + '\'';
            }
        """, 0 to 64, 1 to 0x1F30D)
        verify("fun main(n){return n != 0 ? -2_147_483_648 : 0x8000_0000;}", 0 to Int.MIN_VALUE, 1 to Int.MIN_VALUE)
        val error = assertFailsWith<IllegalArgumentException> {
            VmCompiler().compile("fun main(){\n  /* open\n return 1; }")
        }
        assertContains(error.message.orEmpty(), "Line 2, column 3")
    }

    @Test fun contextualKeywordsStillWorkAsNames() {
        verify("fun main(do){let const = do; const++; do += const; return do;}", 3 to 7)
    }

    @Test fun conditionalExpressionsAreLazyAndAssociateRight() {
        verify("""
            global calls;
            fun main(n) {
                const answer = n < 0 || n == 3 ? tick(1) : n == 0 ? tick(2) : tick(12 / n);
                return calls * 100 + answer;
            }
            fun tick(v) { calls++; return v; }
        """, -1 to 101, 3 to 101, 0 to 102, 2 to 106)
        verify("fun main(n){return true ? n != 0 ? 4 : 5 : 1/0;}", 1 to 4, 0 to 5)
    }

    @Test fun doWhileRunsOnceAndContinueChecksCondition() {
        verify("""
            fun main(n) {
                let i = 0;
                let s = 0;
                do {
                    i++;
                    if (i == 2) { continue; }
                    else if (i == 5) { break; }
                    else { s += i; }
                } while (i < n);
                return s;
            }
        """, 0 to 1, 2 to 1, 3 to 4, 100 to 8)
    }

    @Test fun allReturningElseIfAndScopedConstants() {
        verify("""
            const LIMIT = 9;
            fun main(n) {
                const next = n + 1;
                if (n < 0) { let LIMIT = 1; LIMIT++; return LIMIT; }
                else if (n == 0) { return next; }
                else if (n < LIMIT) { return n; }
                else { return LIMIT; }
            }
        """, -1 to 2, 0 to 1, 5 to 5, 12 to 9)
    }

    @Test fun arrayUpdatesEvaluateIndicesAndElementsExactlyOnce() {
        val source = """
            global calls;
            fun next() { calls++; return calls - 1; }
            fun main() {
                const row = [next(), next(), 3,];
                const matrix = [row, []];
                matrix[0][next()] += next();
                matrix[0][1]++;
                matrix[0][0] = 1;
                row[0]--;
                let result = calls * 100 + row[0] + row[1] * 10 + row[2] + len(matrix[1]);
                free(matrix[1]);
                free(row);
                free(matrix);
                return result;
            }
        """
        verify(source, 0 to 426)
        val program = VmCompiler().compile(source)
        val listing = VmDisassembler().disassemble(program)
        assertContains(listing, "DUP2")
        val session = vm.debug(VmAssembler().assemble(listing))
        assertEquals(426, session.resume().result)
        assertEquals(0, session.stats().heapUsed)
    }

    @Test fun bitAssignmentsWorkOnGlobalsLocalsAndArraySlots() {
        verify("""
            global flags = 0x8000_0000;
            fun main(n) {
                flags >>>= 31;
                let x = n;
                x &= 0xff;
                x <<= 2;
                x |= flags;
                const a = [x];
                a[0] ^= 0b100;
                a[0] >>= 1;
                let result = a[0];
                free(a);
                return result;
            }
        """, 0 to 2, 1 to 0, 258 to 6)
    }

    @Test fun rejectsInvalidLiteralsWritesAndControlFlow() {
        val invalid = listOf("0b120", "0x", "0x1_0000_0000", "0_1_", "1__2", "0x_1", "''", "'ab'",
            "'bad", "[1,,2]", "true ? 1", "false ? : 2").map { "fun main(){return $it;}" } + listOf(
            "const x = 1; fun main(){x++; return 0;}",
            "const x = 1; global x; fun main(){return 0;}",
            "fun main(){const a = []; a = []; return 1;}",
            "fun main(){const n = 1; n |= 2; return n;}",
            "fun main(){if (1){return 1;} else if (2){return 2;}}",
            "fun main(){do {} while (false) return 1;}",
            "fun main(){return true ? 1 : missing;}"
        )
        for (source in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(source) { VmCompiler().compile(source) }
            assertContains(error.message.orEmpty(), "column")
        }
    }

    @Test fun characterClassifierReleasesEachInputAndCountsCodePoints() {
        for (optimize in listOf(false, true)) {
            val input = ArrayDeque(listOf("Az9🌍", "", "0中"))
            val output = mutableListOf<String>()
            val environment = VmEnvironment(9, { input.removeFirstOrNull() }, { output.add(it) })
            val program = VmCompiler(optimize).compile(File("src/test/fixtures/classify.xyj"))
            val session = vm.debug(program, environment = environment)
            assertEquals(6, session.resume().result)
            assertEquals(listOf("2", "2", "2"), output)
            assertEquals(0, session.stats().heapUsed)
        }
    }
}
