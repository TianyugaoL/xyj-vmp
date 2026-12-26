package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class ControlFlowTest {
    private val vm = VmMachine(maxSteps = 100)

    @Test fun loadedProgramsStillCheckLocalBoundsBeforePopping() {
        val words = VmBuilder().push(7).store(10).push(1).build().toByteArray()
        val program = VmProgram.fromByteArray(words)
        val session = vm.debug(program)
        val before = session.step()
        assertFailsWith<IllegalArgumentException> { session.resume() }
        assertEquals(before, session.snapshot())
        assertEquals(1, vm.run(program, IntArray(11)))
    }

    @Test fun factorialLoop() {
        val program = VmBuilder()
            .push(1)
            .label("loop").load(0).jumpIfZero("done")
            .load(0).mul()
            .load(0).push(1).sub().store(0)
            .jump("loop").label("done").build()
        assertEquals(1, vm.run(program, intArrayOf(0)))
        assertEquals(120, vm.run(program, intArrayOf(5)))
        assertEquals("4: JZ 20", VmDisassembler().disassemble(program).lines()[2])
    }

    @Test fun nestedCallsReturnInOrder() {
        val program = VmBuilder()
            .push(10).call("outer").push(1).sub().ret()
            .label("outer").call("half").push(3).mul().ret()
            .label("half").push(2).div().ret().build()
        assertEquals(14, vm.run(program))
    }

    @Test fun signedArithmetic() {
        assertEquals(-2, vm.run(VmBuilder().push(-7).push(3).div().build()))
        assertEquals(-1, vm.run(VmBuilder().push(-7).push(3).mod().build()))
        for (op in listOf(VmCode.DIV, VmCode.MOD)) {
            val program = VmBuilder().push(1).push(0).emit(op).build()
            assertContains(assertFailsWith<ArithmeticException> { vm.run(program) }.message.orEmpty(), "pc=4")
        }
    }

    @Test fun labelErrorsCanBeCorrectedBeforeBuild() {
        val builder = VmBuilder().push(7).jump("end").push(0).ret()
        assertFailsWith<IllegalStateException> { builder.build() }
        builder.label("end")
        assertFailsWith<IllegalArgumentException> { builder.label("end") }
        assertEquals(7, vm.run(builder.build()))
        assertFailsWith<IllegalStateException> { builder.label("late") }
    }

    @Test fun invalidAddressesAreRejected() {
        for (target in listOf(-2, 1, 4, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { VmBuilder().emit(VmCode.JMP, target).build() }
            val raw = VmProgram(arrayListOf(VmCode.CALL.code, target, VmCode.RET.code, 0))
            assertFailsWith<IllegalArgumentException> { vm.run(raw) }
        }
    }

    @Test fun runawayProgramsAreBounded() {
        val loop = VmBuilder().label("start").jump("start").build()
        assertEquals("steps limit", assertFails { vm.run(loop) }.message)
        val recursive = VmBuilder().label("self").call("self").build()
        assertContains(assertFailsWith<IllegalStateException> { vm.run(recursive) }.message.orEmpty(), "call stack overflow")
    }
}
