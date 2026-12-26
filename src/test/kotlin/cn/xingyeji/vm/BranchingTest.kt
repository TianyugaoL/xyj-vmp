package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class BranchingTest {
    private val vm = VmMachine(maxSteps = 5000)

    private fun both(source: String, verify: (VmProgram) -> Unit) {
        for (mode in listOf(false, true)) {
            verify(VmProgram.fromByteArray(VmCompiler(mode).compile(source).toByteArray()))
        }
    }

    @Test fun initializersSupportForwardReferencesLazyBranchesAndSignedArithmetic() {
        both("""
            global seed = MASK + len("A🌍");
            const MASK = (1 << BITS) - 1;
            const BITS = 2 + 3 * 2;
            const SAFE = (true || 1 / 0 != 0) && !(false && 1 % 0 != 0) ? ~0 >>> 31 : 1 / 0;
            const LOW = -2_147_483_648;
            const WRAP = 0x7fffffff + 1;
            fun main() {
                assert(LOW == WRAP && LOW / -1 == LOW);
                assert(SAFE == 1 && MASK == 255);
                return seed + ('Z' - 'A');
            }
        """) { assertEquals(282, vm.run(it)) }
        both("const VALUE = 3 * 4 + 2; fun main(){return VALUE;}") {
            assertEquals(listOf(VmCode.PUSH.code, 14, VmCode.RET.code, 0), it.words)
        }
    }

    @Test fun importedDeclarationsWorkInInitializersAndCaseLabels() {
        val dir = createTempDirectory("vms-const").toFile()
        try {
            val lib = dir.resolve("values.xyj")
            lib.writeText("const OFFSET = SIZE + 1;")
            val main = dir.resolve("main.xyj")
            main.writeText("""
                import "values.xyj";
                const SIZE = 4;
                global initial = OFFSET * 2;
                fun main(){switch(initial) {case OFFSET << 1: return 7; default: return 0;}}
            """)
            for (mode in listOf(false, true)) assertEquals(7, vm.run(VmCompiler(mode).compile(main)))
            lib.writeText("const OFFSET = 1 / 0;")
            assertContains(assertFails { VmCompiler().compile(main) }.message.orEmpty(), "values.xyj: Line 1")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun invalidConstantExpressionsReportSourceLocations() {
        for (declaration in listOf(
            "const A = B; const B = A;", "const A = true ? 2 : unknown;", "const A = (1 << 3) % 0;",
            "global x; const A = x;", "const A = alloc(2);", "global x = len(readln());",
            "const A = ;", "const A = [1];", "const A = len(\"x\";", "const A = " + "-".repeat(200) + "2;"
        )) {
            val ex = assertFailsWith<IllegalArgumentException>(declaration) {
                VmCompiler().compile("$declaration fun main(){return 0;}")
            }
            assertContains(ex.message.orEmpty(), "Line 1, column")
        }
    }

    @Test fun selectorRunsOnceAndBranchesHaveTheirOwnScopes() {
        both("""
            global hits;
            fun select(x) { hits++; return x; }
            fun main(n) {
                let answer = -1;
                switch (select(n)) {
                    case -1, 0: let x = 2; answer = x;
                    case 1: case 2: { let x = 5; answer = x; break; }
                    case 3: answer = 6;
                    default: switch(n) {case 4: answer = 7; default: answer = 8;}
                }
                return hits * 100 + answer;
            }
        """) {
            val results = (-1..5).map { n -> vm.run(it, intArrayOf(n)) }
            assertEquals(listOf(102, 102, 105, 105, 106, 107, 108), results)
        }
    }

    @Test fun rangesShareBranchesWithSingleValuesAndEvaluateTheSelectorOnce() {
        both("""
            const LIMIT = 1 << 2;
            global hits;
            fun select(n) { hits++; return n; }
            fun main(n) {
                let answer = 0;
                switch (select(n)) {
                    case 'A'..'Z', 'a'..'z', '_': answer = 1;
                    case -LIMIT ..< -1:
                    case 0 ..< len("a🌍"): answer = 2;
                    case 2 .. LIMIT + 1: answer = 3;
                    case -1: answer = 4;
                    default: answer = 5;
                }
                return hits * 10 + answer;
            }
        """) { program ->
            for (n in -5..123) {
                val expected = when (n) {
                    in 65..90, in 97..122, 95 -> 11
                    -4, -3, -2, 0, 1 -> 12
                    in 2..5 -> 13
                    -1 -> 14
                    else -> 15
                }
                assertEquals(expected, vm.run(program, intArrayOf(n)), "selector=$n")
            }
        }
    }

    @Test fun rangesConsumeTheSelectorOnMatchAndMissInsideLoops() {
        both("""
            fun main() {
                let total = 0;
                for (const i in -5 .. 6) {
                    switch (i) {
                        case -2 .. 2: continue;
                        case 4 ..< 6: total += 10; break;
                    }
                    total++;
                }
                return total;
            }
        """) { assertEquals(27, VmMachine(5000, 3).run(it)) }
    }

    @Test fun invalidCaseRangesReportTheOffendingLabel() {
        val invalid = mapOf(
            "4 .. 3" to "Empty case range",
            "4 ..< 4" to "Empty case range",
            "-2147483648 ..< -2147483648" to "Empty case range",
            "1 ..< 5, 4 .. 7" to "Duplicate case value 4",
            "5 .. 9: case 2 .. 5" to "Duplicate case value 5",
            "3, 1 .. 9" to "Duplicate case value 3",
            "1 .. 9: return 1; case 2 + 3" to "Duplicate case value 5",
            "'0' .. '9', 48 ..< 50" to "Duplicate case value 48",
            "1 .. n" to "Expected a top-level constant",
            "1 .. (2 / 0)" to "Constant division by zero",
            "1 ..<" to "Expected expression"
        )
        for ((label, message) in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(label) {
                VmCompiler().compile("fun main(n) { switch (n) {\ncase $label: return 2; default: return 0; } }")
            }
            assertContains(error.message.orEmpty(), "Line 2, column")
            assertContains(error.message.orEmpty(), message, message = label)
        }
    }

    @Test fun checkingReturnsBreaksAndCaseConstants() {
        val invalid = listOf(
            "switch(n){case 1:return 2;}",
            "switch(n){case 1:break;default:return 3;}",
            "switch(n){case 1:if(n){break;}return 2;default:return 3;}",
            "switch(n){default:continue;}",
            "switch(n){case 1, 1<<0:break;}return 1;",
            "switch(n){case n:return 2;default:return 0;}",
            "switch(n){default:break;case 1:break;}return 1;",
            "switch(n){case 2:let x=1;default:return x;}return 1;",
            "switch(n){case 1:return 1;default:return 0;}return 1;",
            "let K=0;switch(n){case K:return 5;default:return 0;}"
        )
        for (body in invalid) {
            assertFailsWith<IllegalArgumentException>(body) {
                VmCompiler().compile("const K=4;fun main(n){$body}")
            }
        }
    }

    @Test fun switchInsideLoopConsumesSelectorEvenWhenNothingMatches() {
        both("""
            fun main(){
                let total = 0;
                for (const i in 0 ..< 30) {
                    switch(i % 4) {
                        case 0: continue;
                        case 1: total += 10; break;
                        case 2: total += 20;
                    }
                    total++;
                }
                return total;
            }
        """) {
            // 8 skipped, 8 tens, 7 twenties and 22 increments.
            assertEquals(242, VmMachine(5000, 3).run(it))
        }
    }

    @Test fun newContextualSyntaxPreservesExistingCallsAndNames() {
        both("""
            fun main(using) {switch(using); return argc() + arg(using);}
            fun switch(x) {return x;}
            fun argc() {return 40;}
            fun arg(x) {return x;}
        """) { assertEquals(42, vm.run(it, intArrayOf(2))) }
    }
}
