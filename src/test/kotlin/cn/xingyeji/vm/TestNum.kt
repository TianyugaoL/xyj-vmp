package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class VmTest {
    private val vm = VmMachine()
    private val listing = VmDisassembler()

    @Test fun arithmeticAndImplicitReturn() {
        val program = VmBuilder().push(1).push(2).add().push(3).mul().build()
        assertEquals(9, vm.run(program))
        assertEquals("0: PUSH 1\n2: PUSH 2\n4: ADD\n6: PUSH 3\n8: MUL\n10: RET", listing.disassemble(program))
    }

    @Test fun localWritesArePrivateToEachRun() {
        val program = VmBuilder().load(0).push(2).mul().store(0).load(0).build()
        val args = intArrayOf(6)
        assertEquals(12, vm.run(program, args))
        assertEquals(6, args[0])
        assertEquals(0, vm.run(program))
        assertEquals(11, vm.run(VmBuilder().load(10).build(), IntArray(11) { it + 1 }))
    }

    @Test fun localBounds() {
        assertFailsWith<IllegalArgumentException> { vm.run(VmBuilder().load(-1).build()) }
        assertFailsWith<IllegalArgumentException> { vm.run(VmBuilder().push(1).store(10).build()) }
    }

    @Test fun explicitReturnAndBuilderLifecycle() {
        val builder = VmBuilder()
        assertFailsWith<IllegalStateException> { builder.build() }
        val program = builder.push(-5).ret().build()
        assertEquals("0: PUSH -5\n2: RET", listing.disassemble(program))
        assertFailsWith<IllegalStateException> { builder.push(2) }
        assertFailsWith<IllegalStateException> { builder.build() }
    }

    @Test fun programIsIsolated() {
        val input = arrayListOf(3, 7, 0, 0)
        val program = VmProgram(input)
        input.clear()
        program.open().clear()
        program.words[1] = 0
        assertEquals(7, vm.run(program))
    }

    @Test fun invalidCode() {
        assertFailsWith<IllegalArgumentException> { VmProgram(arrayListOf(3)) }
        val program = VmProgram(arrayListOf(999, 8))
        assertEquals("0: UNKNOWN 999 8", listing.disassemble(program))
        assertTrue(assertFails { vm.run(program) }.message.orEmpty().contains("unknown vmCode"))
    }

    @Test fun executionLimits() {
        val program = VmBuilder().push(2).build()
        assertEquals(2, VmMachine(maxSteps = 2).run(program))
        assertEquals("steps limit", assertFails { VmMachine(maxSteps = 1).run(program) }.message)
        assertEquals("stack underflow", assertFails { vm.run(VmBuilder().store(0).build()) }.message)
        val deep = VmBuilder().push(1).push(2).add().build()
        assertEquals("stack overflow", assertFails { VmMachine(stackCapacity = 1).run(deep) }.message)
    }
}
