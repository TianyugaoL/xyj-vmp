package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class RangeAndScopeTest {
    private val vm = VmMachine(20_000)

    private fun both(source: String, verify: (VmProgram) -> Unit) {
        for (mode in listOf(false, true)) verify(VmCompiler(mode).compile(source))
    }

    @Test fun rangesMatchLongArithmeticAtIntBoundaries() {
        val cases = listOf(
            intArrayOf(-2, 3, 2), intArrayOf(3, -3, -2), intArrayOf(4, 4, -1),
            intArrayOf(5, 3, 1), intArrayOf(0, 2, -1), intArrayOf(Int.MAX_VALUE - 1, Int.MAX_VALUE, 2),
            intArrayOf(Int.MIN_VALUE + 2, Int.MIN_VALUE, -1), intArrayOf(0, Int.MIN_VALUE, Int.MIN_VALUE),
            intArrayOf(Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), intArrayOf(Int.MAX_VALUE, -1, Int.MIN_VALUE)
        )
        for (op in listOf("..", "..<")) {
            both("fun main(a,b,s){ for (const i in a $op b step s) {print(i);} return; }") { program ->
                for (args in cases) {
                    val (first, end, delta) = args
                    val expected = mutableListOf<String>()
                    var n = first.toLong()
                    while ((n == end.toLong() && op == "..") || (if (delta > 0) n < end else n > end)) {
                        expected += n.toString()
                        n += delta
                    }
                    val out = mutableListOf<String>()
                    val env = VmEnvironment(heapSize = 1, writeLine = { out.add(it) })
                    val fast = vm.debug(program, args, env)
                    val slow = vm.debug(program, args)
                    assertEquals(0, fast.finish())
                    assertEquals(expected, out, "$op ${args.contentToString()}")
                    assertEquals(slow.resume(), fast.snapshot())
                    assertEquals(slow.stats(), fast.stats())
                    assertEquals(0, fast.stats().heapPeak)
                }
            }
        }
    }

    @Test fun boundsAreEvaluatedOnceInOrderAndMutableVariablesAreCopies() {
        both("""
            global visits;
            fun mark(order, value) {
                visits = visits * 10 + order;
                return value;
            }
            fun main() {
                let n = 5;
                let total = 0;
                for (let n in mark(1, n) .. mark(2, 0) step mark(3, -1)) {
                    if (n == 4) {continue;}
                    if (n == 1) {break;}
                    total += n;
                    n = 0;
                }
                assert(visits == 123 && n == 5);
                for (const i in 2147483646..2147483647) {total++;}
                return total;
            }
        """) { assertEquals(12, vm.run(it)) }
    }

    @Test fun zeroStepStopsBeforeTheFirstIteration() {
        both("fun main(s){for(const i in 1..<0 step s){return 1;}return 0;}") {
            val session = vm.debug(it)
            assertFailsWith<IllegalStateException> { session.resume() }
            val fault = session.snapshot()
            assertEquals(VmCode.ASSERT, fault.instruction)
            // DUP keeps the step for STORE, and the failed ASSERT preserves its own operand.
            assertEquals(listOf(0, 0), fault.stack)
            assertFailsWith<IllegalStateException> { session.step() }
            assertEquals(fault, session.snapshot())
        }
    }

    @Test fun indexedIterationSeesMutationsAndShadowsOuterNames() {
        both("""
            fun main() {
                let i = 40;
                using values = [1, 2, 3];
                let total = 0;
                for (let i, value in values) {
                    if (i == 0) {values[2] = 9;}
                    total += i * value;
                    value++;
                }
                assert(values[1] == 2);
                using text = "🌍X";
                for (const j, c in text) {if (c == 'X') {total += j;}}
                return i + total;
            }
        """) {
            val session = vm.debug(it)
            assertEquals(61, session.resume().result)
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun usingReleasesOnlyExitedScopesOnReturnBreakContinueAndFallthrough() {
        both("""
            fun main() {
                using outer = [5];
                let total = 0;
                for (const i in 0 ..< 80) {
                    using item = [i];
                    switch (i % 3) {
                        case 0: using a = [1]; continue;
                        case 1: using a = [2]; a[0]++; break;
                        default: using a = [3]; total += a[0];
                    }
                    if (item[0] == 7) {break;}
                    total += outer[0];
                }
                return total + inner(outer);
            }
            fun inner(data) {
                using a = [4];
                if (data.size > 0) {
                    using a = [2];
                    return data[0] + a[0];
                }
                return a[0];
            }
        """) {
            val env = VmEnvironment(heapSize = 6)
            val fast = vm.debug(it, environment = env)
            val slow = vm.debug(it, environment = env)
            // 4 ordinary iterations, two threes, then 5 + 2.
            assertEquals(33, fast.finish())
            assertEquals(slow.resume(), fast.snapshot())
            assertEquals(slow.stats(), fast.stats())
            assertEquals(6, fast.stats().heapPeak)
            assertEquals(0, fast.stats().heapUsed)
        }
    }

    @Test fun emptyLineAndEofDoNotLeakOrFreeAnInvalidHandle() {
        both("""
            fun main() {
                let count = 0;
                while (true) {
                    using line = readln();
                    if (line == 0) {break;}
                    if (len(line) == 0) {continue;}
                    count++;
                }
                return count;
            }
        """) {
            val lines = ArrayDeque(List(30) { if (it % 2 == 0) "🌏" else "" })
            val session = vm.debug(it, environment = VmEnvironment(2, { lines.removeFirstOrNull() }))
            assertEquals(15, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun invalidLoopsAndDirectOwnershipErrorsAreDiagnosed() {
        for (body in listOf(
            "for(const i in 1..2){i++;}", "for(let i in 1..2){}print(i);",
            "for(const i in 1.. step){}", "for(let i,x in 1..2){}", "for(let i,i in a){}",
            "for(let i,x in a){i++;}", "for(const i,x in a){}print(x);",
            "using x=[];x=a;", "using x=[];free(x);", "using x=[];return x;"
        )) {
            val tail = if (body.endsWith("return x;")) "" else "return;"
            assertFailsWith<IllegalArgumentException>(body) {
                VmCompiler().compile("fun main(a){$body $tail}")
            }
        }
    }
}
