package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class AssertionTest {
    @Test fun newInstructionsRoundTripAndConsumeTwoValues() {
        val program = VmBuilder().push(8).push(8).assertEq().push(1).push(2).assertNe()
            .push(0).alloc().push(0).alloc().assertArrayEq().push(42).build()
        val assembly = VmDisassembler().disassemble(program)
        for (op in listOf("ASSERT_EQ", "ASSERT_NE", "ASSERT_ARRAY_EQ")) assertContains(assembly, ": $op\n")
        val restored = VmProgram.fromByteArray(VmAssembler().assemble(assembly).toByteArray())
        assertEquals(program.words, restored.words)
        val session = VmMachine(20, 2).debug(restored)
        assertEquals(42, session.finish())
        assertTrue(session.snapshot().stack.isEmpty())
    }

    @Test fun assertionFailuresPreserveTheStackAndReportTheMismatch() {
        for ((source, reason) in listOf(
            "assertEq(2,3);" to "Expected 2, got 3",
            "assertNe(4,4);" to "different from 4",
            "assertArrayEq([1],[]);" to "Expected length 1, got 0",
            "assertArrayEq([0,7],[0,5]);" to "Array index 1: expected 7, got 5",
            "assertArrayEq([],0);" to "Invalid array handle 0"
        )) {
            val program = VmCompiler().compile("fun main(){$source return;}")
            val session = VmMachine(200).debug(program)
            val ex = assertFails { session.finish() }
            assertContains(ex.message.orEmpty(), reason)
            val fault = session.snapshot()
            assertEquals(2, fault.stack.size)
            assertFails { session.step() }
            assertEquals(fault, session.snapshot())
        }
    }

    @Test fun assertionsRespectFrameBoundariesAndUserFunctions() {
        for (op in listOf(VmCode.ASSERT_EQ, VmCode.ASSERT_NE, VmCode.ASSERT_ARRAY_EQ)) {
            val code = VmBuilder().push(1).call("check").ret().label("check").enter(0).push(2).emit(op).build()
            val session = VmMachine().debug(code)
            assertContains(assertFails { session.resume() }.message.orEmpty(), "underflow")
            assertEquals(listOf(2), session.snapshot().stack)
        }
        val source = "global calls;fun main(){assertEq(3);return calls;}fun assertEq(n){calls+=n;return;}"
        assertEquals(3, VmMachine().run(VmCompiler().compile(source)))
        for (call in listOf("assertNe(2)", "assertArrayEq()", "assertEq(1, 2, 3)")) {
            assertFailsWith<IllegalArgumentException> { VmCompiler().compile("fun main(){$call;return;}") }
        }
    }
}
