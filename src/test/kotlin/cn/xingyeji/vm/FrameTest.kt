package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.test.*

class FrameTest {
    private val assembler = VmAssembler()
    private val sum = assembler.assemble(File("src/test/fixtures/recursive-sum.vmasm").readText())

    @Test fun expandedFramesPreserveArgumentsAndClearReusedSlotsAcrossSharedCalls() {
        val source = """
            MANAGE
            PUSH 7
            CALL f
            PUSH 9
            CALL f
            ADD
            RET
            f: ENTER 1
            CALL shared
            LOAD 0
            ADD
            RET
            shared: FRAME 64
            LOAD 63
            LOAD 0
            STORE 63
            RET
        """.trimIndent()
        for (body in listOf(source, source.replace("shared: FRAME 64", "shared: FRAME 32\nFRAME 64"))) {
            val code = assembler.assemble(body)
            for (limit in 1..32) {
                val machine = VmMachine(limit, 8)
                val running = machine.debug(code)
                val stepping = machine.debug(code)
                val expected = runCatching { stepping.resume().result }
                val actual = runCatching { running.finish() }
                assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
                assertEquals(expected.getOrNull(), actual.getOrNull())
                assertEquals(stepping.snapshot(), running.snapshot())
                assertEquals(stepping.backtrace(), running.backtrace())
                assertEquals(stepping.stats(), running.stats())
                if (limit == 32) assertEquals(16, actual.getOrThrow())
            }
        }
    }

    @Test fun recursiveExpansionsKeepSuspendedLocalsAndClearNewSlots() {
        val program = assembler.assemble("""
            PUSH 5
            CALL f
            PUSH 5
            CALL f
            ADD
            RET
            f: ENTER 1
            FRAME 32
            LOAD 31
            PUSH 0
            ASSERT_EQ
            LOAD 0
            STORE 31
            FRAME 64
            LOAD 63
            PUSH 0
            ASSERT_EQ
            LOAD 31
            STORE 63
            LOAD 0
            JZ done
            LOAD 0
            PUSH 1
            SUB
            CALL f
            LOAD 63
            ADD
            RET
            done: LOAD 63
            RET
        """.trimIndent())
        val machine = VmMachine(500, 32)
        val fast = machine.debug(program)
        val debug = machine.debug(program)
        assertEquals(30, fast.finish())
        assertEquals(debug.resume(), fast.snapshot())
        assertEquals(debug.stats(), fast.stats())
    }

    @Test fun narrowerCallsCannotSeeSlotsFromAPreviousWideFrame() {
        val prefix = "PUSH 7\n".repeat(11) + "CALL wide\nDROP\nCALL small\nRET\nwide: ENTER 11\nLOAD 10\nRET\nsmall: ENTER 0\n"
        val machine = VmMachine(100, 20)
        for (body in listOf("LOAD 10", "PUSH 1\nSTORE 10\nLOAD 0")) {
            val program = assembler.assemble(prefix + body + "\nRET")
            val running = machine.debug(program)
            val stepping = machine.debug(program)
            assertFailsWith<IllegalArgumentException> { running.finish() }
            assertFailsWith<IllegalArgumentException> { stepping.resume() }
            assertEquals(10, running.snapshot().locals.size)
            assertEquals(10, running.snapshot().operand)
            assertEquals(stepping.snapshot(), running.snapshot())
            assertEquals(stepping.stats(), running.stats())
        }
        val expanded = assembler.assemble(prefix + "FRAME 11\nLOAD 10\nRET")
        val running = machine.debug(expanded)
        val stepping = machine.debug(expanded)
        assertEquals(0, running.finish())
        assertEquals(stepping.resume(), running.snapshot())
        assertEquals(stepping.stats(), running.stats())
    }

    @Test fun reusedFramesClearLocalsAndHideInactiveCalls() {
        val program = VmBuilder().push(7).call("outer").call("empty").add().ret()
            .label("outer").enter(1).load(0).call("inner").ret()
            .label("inner").enter(1).load(0).ret()
            .label("empty").enter(0).load(0).ret().build()
        val session = VmMachine(maxCallDepth = Int.MAX_VALUE).debug(program)
        session.step()
        repeat(2) {
            val state = session.stepOver()
            assertTrue(state.returnAddresses.isEmpty())
            assertEquals(state.pc, session.backtrace().single().pc)
        }
        assertEquals(7, session.resume().result)
        assertEquals(2, session.stats().callPeak)
    }

    @Test fun recursiveCallsKeepEachArgumentAcrossReturn() {
        val vm = VmMachine(maxSteps = 100_000, stackCapacity = 2, maxCallDepth = 5001)
        assertEquals(0, vm.run(sum, intArrayOf(-1)))
        assertEquals(0, vm.run(sum, intArrayOf(0)))
        assertEquals(12_502_500, vm.run(sum, intArrayOf(5000)))
        val error = assertFailsWith<IllegalStateException> { vm.run(sum, intArrayOf(5001)) }
        assertContains(error.message.orEmpty(), "call stack overflow")
    }

    @Test fun mixedCallsKeepArgumentOrderAndRestoreCaller() {
        val program = VmBuilder()
            .push(99).push(8).push(3).call("subtract").load(0).add().ret()
            .label("subtract").enter(2).push(888).call("helper").load(0).ret()
            .label("helper").load(0).load(1).sub().store(0).ret()
            .build()
        val session = VmMachine().debug(program, intArrayOf(7))
        session.resume(setOf(6))
        val state = session.stepOver()
        assertEquals(listOf(99, 5), state.stack)
        assertEquals(7, state.locals[0])
        assertEquals(12, session.resume().result)
    }

    @Test fun backtraceAndStepOutPreserveRecursiveState() {
        val session = VmMachine(maxSteps = 200).debug(sum, intArrayOf(3))
        session.resume(setOf(8))
        val second = session.resume(setOf(8))
        assertTrue(second.stack.isEmpty())
        val trace = session.backtrace()
        assertEquals(listOf(8, 22, 2), trace.map { it.pc })
        assertEquals(listOf(6, 6, 0), trace.map { it.entryPc })
        assertEquals(listOf(2, 3, 3), trace.map { it.locals[0] })
        val caller = session.stepOut()
        assertEquals(24, caller.pc)
        assertEquals(3, caller.locals[0])
        assertEquals(listOf(3), caller.stack)
        assertEquals(6, session.resume().result)
        assertEquals(2, trace.first().locals[0])
    }

    @Test fun errorsPreserveTheFailingInstructionAndCallerStack() {
        for (body in listOf("ENTER 2", "ENTER 0\nSTORE 0", "ENTER 0\nPUSH 2\nADD",
            "ENTER 0\nRET", "ENTER 0\nJMP f")) {
            val program = assembler.assemble("PUSH 7\nCALL f\nRET\nf: $body")
            val session = VmMachine().debug(program)
            assertFailsWith<IllegalStateException> { session.resume() }
            val fault = session.snapshot()
            assertEquals(listOf(4), fault.returnAddresses)
            assertFailsWith<IllegalStateException> { session.step() }
            assertEquals(fault, session.snapshot())
        }
    }

    @Test fun enterRequiresAValidCountAndDirectCall() {
        assertFailsWith<IllegalArgumentException> { assembler.assemble("ENTER -1") }
        assertFailsWith<IllegalArgumentException> { VmBuilder().enter(-1).build() }
        val invalid = VmProgram(arrayListOf(VmCode.ENTER.code, -1))
        assertFailsWith<IllegalArgumentException> { invalid.toByteArray() }
        assertFailsWith<IllegalStateException> { VmMachine().run(assembler.assemble("ENTER 0")) }
        val late = assembler.assemble("CALL f\nRET\nf: PUSH 1\nENTER 1")
        assertFailsWith<IllegalStateException> { VmMachine().run(late) }
    }

    @Test fun roundTripThroughBytesAndAssembly() {
        val loaded = VmProgram.fromByteArray(sum.toByteArray())
        val listing = VmDisassembler().disassemble(loaded)
        assertContains(listing, "6: ENTER 1")
        val rebuilt = assembler.assemble(listing)
        assertEquals(sum.words, rebuilt.words)
        assertEquals(55, VmMachine(maxSteps = 200).run(rebuilt, intArrayOf(10)))
    }

    @Test fun largeArgumentListsAndStackGrowth() {
        val builder = VmBuilder()
        repeat(100) { builder.push(it) }
        val program = builder.call("last").ret().label("last").enter(100).load(99).ret().build()
        assertEquals(99, VmMachine(110, 100).run(program))
        assertFailsWith<IllegalStateException> { VmMachine(110, 99).run(program) }
    }
}
