package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class VmSessionTest {
    private val vm = VmMachine()

    @Test fun timeoutUsesOnlyActiveTimeAcrossBreakpointsAndSteps() {
        var now = 0L
        val env = VmEnvironment(writeLine = { now += 600_000 }).apply {
            timeoutMs = 1
            nanoTime = { now }
        }
        val code = VmAssembler().assemble("PUSH 1\nPRINT\nPUSH 2\nPRINT\nPUSH 3\nRET")
        val session = vm.debug(code, environment = env)
        assertEquals(4, session.resume(setOf(4)).pc)
        now += 10_000_000
        assertEquals(6, session.step().pc)
        assertEquals(8, session.step().pc)
        val error = assertFailsWith<IllegalStateException> { session.resume() }
        assertContains(error.message.orEmpty(), "Execution timeout")
        assertEquals(4L, session.stats().steps)
        assertEquals(8, session.snapshot().pc)
        assertEquals(3, vm.run(code, environment = env))
    }

    @Test fun timeoutStopsLoopsWithAndWithoutCoverage() {
        val code = VmAssembler().assemble("loop: JMP loop")
        for (coverage in listOf(false, true)) {
            var now = 0L
            val env = VmEnvironment().apply {
                timeoutMs = 2
                nanoTime = { now.also { now += 1_000_000 } }
            }
            val session = VmMachine(1000).debug(code, environment = env)
            val error = assertFailsWith<IllegalStateException> {
                if (coverage) session.finishWithCoverage(BooleanArray(1)) else session.finish()
            }
            assertContains(error.message.orEmpty(), "Execution timeout")
            assertEquals(256L, session.stats().steps)
            assertEquals(0, session.snapshot().pc)
        }
    }

    @Test fun hostSessionsDoNotShareInputHeapGlobalsOrLimits() {
        val program = VmBuilder().readLine().len().storeGlobal(0).loadGlobal(0).ret().build()
        fun session(text: String, slots: Int) = VmMachine.withLimits(5L, 2, 1).debug(
            program, environment = VmEnvironment(slots, { text })
        )
        val first = session("abc", 4)
        val second = session("火", 2)
        val small = session("abc", 2)
        first.step()
        second.step()
        val failure = assertFailsWith<VmLimitExceeded> { small.step() }
        assertEquals("heap", failure.resource)
        assertEquals(4L, failure.requested)
        assertEquals(0L, small.stats().steps)
        assertEquals(3, first.resume().result)
        assertEquals(0, second.inspectGlobal(0))
        assertEquals(1, second.resume().result)
        assertEquals(3, first.inspectGlobal(0))
        val (steps, _) = first.stats().copy(steps = 3_000_000_000L)
        assertEquals(3_000_000_000L, steps)
        assertFailsWith<IllegalArgumentException> { VmEnvironment().timeoutMs = 0 }
    }

    private val nested = VmAssembler().assemble(
        "LOAD 0\nCALL outer\nRET\nouter: CALL twice\nPUSH 1\nADD\nRET\ntwice: PUSH 2\nMUL\nRET"
    )

    @Test fun stepOverNestedCalls() {
        val session = vm.debug(nested, intArrayOf(7))
        assertEquals(2, session.stepOver().pc)
        val state = session.stepOver()
        assertEquals(4, state.pc)
        assertEquals(listOf(15), state.stack)
        assertTrue(state.returnAddresses.isEmpty())
        assertEquals(15, session.stepOut().result)
        assertFailsWith<IllegalStateException> { session.stepOver() }
    }

    @Test fun breakpointsInterruptDepthStepping() {
        val session = vm.debug(nested, intArrayOf(7))
        val stops = setOf(2, 14, 8)
        assertEquals(2, session.resume(stops).pc)
        assertEquals(14, session.stepOver(stops).pc)
        val state = session.stepOut(stops)
        assertEquals(8, state.pc)
        assertEquals(listOf(4), state.returnAddresses)
        assertEquals(listOf(14), state.stack)
        assertEquals(15, session.resume(stops).result)
    }

    @Test fun stepOutSkipsDeeperCalls() {
        val session = vm.debug(nested, intArrayOf(3))
        session.resume(setOf(6))
        assertFailsWith<IllegalArgumentException> { session.stepOut(setOf(1)) }
        assertEquals(6, session.snapshot().pc)
        assertEquals(4, session.stepOut().pc)
        assertEquals(7, session.step().result)
    }

    @Test fun stepThroughCallAndReturn() {
        val program = VmBuilder().push(3).call("double").ret()
            .label("double").push(2).mul().ret().build()
        val session = vm.debug(program)
        assertEquals(3, session.snapshot().operand)
        val call = session.step()
        assertEquals(VmCode.CALL, call.instruction)
        assertEquals(listOf(3), call.stack)
        val entered = session.step()
        assertEquals(6, entered.pc)
        assertEquals(listOf(4), entered.returnAddresses)
        val returned = session.resume(setOf(4))
        assertTrue(returned.returnAddresses.isEmpty())
        assertEquals(listOf(6), returned.stack)
        val done = session.step()
        assertEquals(6, done.steps)
        assertEquals(vm.run(program), done.result)
        assertNull(done.instruction)
        assertEquals(done, session.resume())
        assertFailsWith<IllegalStateException> { session.step() }
    }

    @Test fun repeatedBreakpointsAndIndependentSessions() {
        val program = VmBuilder().label("loop").load(0).jumpIfZero("end")
            .load(0).push(1).sub().store(0).jump("loop")
            .label("end").push(42).build()
        val args = intArrayOf(2)
        val session = vm.debug(program, args)
        val other = vm.debug(program, args)
        args[0] = 9
        val first = session.resume(setOf(0))
        assertEquals(0, first.steps)
        assertEquals(1, session.resume(setOf(0)).locals[0])
        assertEquals(0, session.resume(setOf(0)).locals[0])
        assertEquals(42, session.resume(setOf(0)).result)
        assertEquals(2, first.locals[0])
        assertEquals(first, other.snapshot())
    }

    @Test fun cancelStopsExecutionAtInstructionBoundary() {
        val program = VmBuilder().label("loop").push(1).jump("loop").build()
        val session = VmMachine(maxSteps = 10_000).debug(program)
        session.step()
        session.cancel()
        val error = assertFailsWith<IllegalStateException> { session.finish() }
        assertContains(error.message.orEmpty(), "Execution cancelled")
        assertEquals(1L, session.stats().steps)
    }

    @Test fun invalidStopsDoNotExecuteAnything() {
        val session = vm.debug(VmBuilder().push(2).build())
        for (address in listOf(-2, 1, 4)) {
            assertFailsWith<IllegalArgumentException> { session.resume(setOf(address)) }
        }
        assertEquals(0, session.snapshot().steps)
    }

    @Test fun faultsKeepOperandsAndLocation() {
        val session = vm.debug(VmBuilder().push(7).push(0).div().build())
        val before = session.resume(setOf(4))
        assertFailsWith<ArithmeticException> { session.step() }
        assertEquals(before, session.snapshot())
        assertEquals(listOf(7, 0), before.stack)
    }

    @Test fun automaticAndLimitedExecutionAgreeAcrossRunDebugAndCoverage() {
        val program = VmAssembler().assemble("LOAD 0\nPUSH 1\nADD\nSTORE 0\nLOAD 0\nRET")
        for (limit in listOf(null, 3L, 4L, 6L, 2147483648L)) {
            val machine = VmMachine.withLimits(limit, null, null)
            val fast = machine.debug(program)
            val debug = machine.debug(program)
            val covered = machine.debug(program)
            val visited = BooleanArray(6)
            if (limit != null && limit < 6) {
                val failure = assertFails { fast.finish() }
                assertEquals("steps limit", failure.message)
                assertEquals(failure.message, assertFails { debug.resume() }.message)
                assertEquals(failure.message, assertFails { covered.finishWithCoverage(visited) }.message)
            } else {
                assertEquals(1, fast.finish())
                assertEquals(1, debug.resume().result)
                assertEquals(1, covered.finishWithCoverage(visited))
            }
            assertEquals(minOf(limit ?: 6L, 6L), visited.count { it }.toLong())
            for (session in listOf(debug, covered)) {
                assertEquals(fast.snapshot(), session.snapshot())
                assertEquals(fast.stats(), session.stats())
            }
        }
    }

    @Test fun pausingDoesNotResetStepBudget() {
        val session = VmMachine(maxSteps = 2).debug(VmBuilder().label("loop").jump("loop").build())
        assertEquals(0, session.resume(setOf(0)).steps)
        assertEquals(1, session.resume(setOf(0)).steps)
        assertEquals(2, session.step().steps)
        assertEquals("steps limit", assertFails { session.resume() }.message)
    }
}
