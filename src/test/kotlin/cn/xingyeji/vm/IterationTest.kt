package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class IterationTest {
    private val vm = VmMachine(maxSteps = 3000)

    @Test fun evaluateOnceWithLiveElementsAndScopedCopies() {
        val source = """
            global calls;
            fun once(a) {calls++; return a;}
            fun main() {
                let x = 40;
                const a = [1, 2, 3, 4, 5];
                let total = 0;
                for (let x in once(a)) {
                    if (x == 1) {a[2] = 7;}
                    if (x == 2) {continue;}
                    if (x == 4) {break;}
                    total += x;
                    x++;
                }
                assert(a[0] == 1 && a[2] == 7);
                free(a);
                return calls * 100 + x + total;
            }
        """
        for (mode in listOf(true, false)) assertEquals(148, vm.run(VmCompiler(mode).compile(source)))
    }

    @Test fun nestedIterationAndEmptyArrays() {
        val source = """
            fun main() {
                const a = [1, 2, 3];
                const b = [];
                const rows = [b, a, b];
                let total = 0;
                for (const row in rows) {
                    for (const x in row) {total += x;}
                }
                free(rows); free(b); free(a);
                return total;
            }
        """
        for (mode in listOf(true, false)) assertEquals(6, vm.run(VmCompiler(mode).compile(source)))
    }

    @Test fun standaloneCallsConsumeResultsAndBareReturnIsZero() {
        val source = """
            global count;
            fun main() {
                for (let i = 0; i < 30; i++) {add(i);}
                assert(count == 435);
                return;
            }
            fun add(x) {count += x; return 42;}
        """
        for (mode in listOf(true, false)) {
            val program = VmCompiler(mode).compile(source)
            val listing = VmDisassembler().disassemble(program)
            assertContains(listing, "DROP")
            assertContains(listing, "ASSERT")
            val session = VmMachine(1000, 2).debug(VmAssembler().assemble(listing))
            assertEquals(0, session.resume().result)
            assertEquals(2, session.stats().stackPeak)
        }
    }

    @Test fun statementsKeepNameAndArityChecks() {
        for (body in listOf(
            "for (const x in a) {x++;}", "for (let x in a) {} print(x);",
            "for (let x in missing) {}", "f();", "unknown(a);", "main();", "assert();",
            "for (const x in a) {" + (1..253).joinToString("") { "let v$it=1;" } + "}"
        )) {
            assertFailsWith<IllegalArgumentException>(body) {
                VmCompiler().compile("fun main(){let a=[]; $body return 0;} fun f(a){return a;}")
            }
        }
    }

    @Test fun dropAndAssertCannotConsumeCallerData() {
        for (op in listOf(VmCode.DROP, VmCode.ASSERT)) {
            val program = VmBuilder().push(1).call("f").ret().label("f").enter(0).emit(op).build()
            val session = vm.debug(program)
            assertContains(assertFails { session.resume() }.message.orEmpty(), "underflow")
            assertEquals(op, session.snapshot().instruction)
        }
        val session = vm.debug(VmBuilder().push(9).push(0).assertTrue().drop().build())
        val before = session.resume(setOf(4))
        assertFailsWith<IllegalStateException> { session.step() }
        assertEquals(before, session.snapshot())
    }
}
