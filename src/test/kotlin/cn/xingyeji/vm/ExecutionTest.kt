package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class ExecutionTest {
    @Test fun duplicateTestKeepsTheOnlyHeapRootAcrossCollection() {
        val code = VmAssembler().assemble("""
            MANAGE
            PUSH 1
            ALLOC
            DUP
            JNZ keep
            RET
            keep: PUSH 3
            ALLOC
            DROP
            PUSH 3
            ALLOC
            DROP
            LEN
            RET
        """)
        for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
            val vm = VmMachine(100, 2)
            val observed = vm.debug(program, environment = VmEnvironment(8))
            val fast = vm.debug(program, environment = VmEnvironment(8))
            assertEquals(1, observed.resume().result)
            assertEquals(1, fast.finish())
            assertEquals(observed.stats(), fast.stats())
        }
    }

    @Test fun guardedLocalLoadsPreserveStepsPeakAndFaultSnapshots() {
        for (jump in listOf("JZ", "JNZ")) {
            val code = VmAssembler().assemble("LOAD 0\nDUP\n$jump done\nADDI 1\ndone: RET")
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                for (value in listOf(0, 42)) {
                    for (limit in 1..5) compare(program, intArrayOf(value), limit, capacity = 2)
                    compare(program, intArrayOf(value), capacity = 1)
                }
            }
        }
    }

    @Test fun immediateArithmeticKeepsStackBoundsAndFaultSnapshots() {
        for (op in listOf("ADDI", "SUBI", "MULI")) {
            for (value in listOf(Int.MIN_VALUE, -64, 0, 64, Int.MAX_VALUE)) {
                val source = "LOAD 0\n$op $value\nSTORE 1\nLOAD 1\nRET"
                val code = VmAssembler().assemble(source)
                val packed = VmProgram.fromByteArray(code.toByteArray())
                assertEquals(code.words, packed.words)
                assertEquals(code.words, VmAssembler().assemble(VmDisassembler().disassemble(packed)).words)
                for (limit in 1..5) compare(packed, intArrayOf(17), limit, capacity = 1)
                compare(VmAssembler().assemble(source.replace("STORE 1", "STORE 10")), intArrayOf(17))
            }
            val empty = VmAssembler().assemble("$op 1\nRET")
            assertFailsWith<VmVerificationException> { empty.verifyStack() }
            compare(empty, intArrayOf())
            val scalar = VmAssembler().assemble("PUSH 1\nALLOC\n$op 2\nLEN\nRET")
            assertFailsWith<VmVerificationException> { scalar.verifyReferences() }
        }
    }

    @Test fun signedBranchesPreserveStepLimitsStackAndFaults() {
        val assembler = VmAssembler()
        for (op in listOf("JEQ", "JNE", "JLT", "JLE", "JGT", "JGE")) {
            val code = assembler.assemble("LOAD 0\nLOAD 1\n$op yes\nPUSH 0\nRET\nyes: PUSH 1\nRET")
            val packed = VmProgram.fromByteArray(code.toByteArray())
            assertEquals(code.words, assembler.assemble(VmDisassembler().disassemble(packed)).words)
            for (args in listOf(intArrayOf(1, 1), intArrayOf(Int.MIN_VALUE, 1), intArrayOf(2, -1))) {
                for (program in listOf(code, packed)) {
                    for (limit in 1..5) compare(program, args, limit, capacity = 2)
                    compare(program, args, capacity = 1)
                }
            }
            val short = assembler.assemble("PUSH 1\n$op 0\nRET")
            assertFailsWith<VmVerificationException> { short.verifyStack() }
            val session = VmMachine().debug(short)
            assertFailsWith<IllegalStateException> { session.finish() }
            assertEquals(listOf(1), session.snapshot().stack)
            assertFailsWith<IllegalArgumentException> { assembler.assemble("$op 1\nRET") }
        }
    }

    @Test fun integerUpdatesAndFollowingJumpsRespectEveryStepBoundary() {
        for (op in listOf("MUL", "AND", "OR", "XOR", "SHL", "SHR", "USHR")) {
            for (right in listOf("LOAD 1", "PUSH -33")) {
                val code = VmAssembler().assemble("LOAD 0\n$right\n$op\nSTORE 0\nJMP end\nDROP\nend: LOAD 0\nRET")
                val args = intArrayOf(Int.MIN_VALUE + 3, 65)
                for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                    for (limit in 1..7) compare(program, args, limit, capacity = 2)
                    compare(program, args, capacity = 1)
                }
            }
        }
    }

    @Test fun decodedLoopsPreserveFaultsAtEveryExitAndInsidePartialSequences() {
        val prefix = """
            loop: LOAD 0
            PUSH 1
            SUB
            STORE 0
            LOAD 0
            PUSH 0
            GT
            JZ done
            JMP loop
            done: LOAD 0
        """.trimIndent()
        val assembler = VmAssembler()
        for (tail in listOf("LOAD 10\nADD\nSTORE 0", "PUSH 2\nSUB\nSTORE 10", "PUSH 0\nDIV")) {
            compare(assembler.assemble("$prefix\n$tail\nRET"), intArrayOf(80), limit = 1_000)
        }
        val program = assembler.assemble("$prefix\nPUSH 1\nADD\nSTORE 0\nLOAD 0\nRET")
        for (limit in 705..730) compare(program, intArrayOf(80), limit, capacity = 2)
    }

    @Test fun hotPackedLoopsKeepExactStepLimitsAndFaultState() {
        for (optimize in listOf(false, true)) {
            val program = VmCompiler(optimize).compile("""
                fun divide(x: Int, y: Int) = x / y
                fun main(n, divisor) {
                    var total = 0
                    while (n > 0) {
                        total += n
                        n--
                    }
                    return divide(total, divisor)
                }
            """)
            val packed = VmProgram.fromByteArray(program.toByteArray())
            for (limit in 250..270) compare(packed, intArrayOf(500, 2), limit)
            compare(packed, intArrayOf(500, 0), 20_000)
            compare(packed, intArrayOf(500, 2), 20_000)
        }
    }

    @Test fun packedBranchesCallsAndFaultsMatchRawWordExecution() {
        val builder = VmBuilder().jump("start")
        repeat(30) { builder.push(Int.MAX_VALUE) }
        val program = builder.label("start").load(0).push(1).sub().store(0)
            .load(0).jumpIfZero("done").jump("start")
            .label("done").push(Int.MIN_VALUE).call("divide").ret()
            .label("divide").load(1).div().ret().build()
        val loaded = VmProgram.fromByteArray(program.toByteArray())
        val raw = VmProgram(program.words)
        val machine = VmMachine(100, 20)
        for (divisor in listOf(0, 2)) {
            val args = intArrayOf(2, divisor)
            val reference = machine.debug(raw, args)
            val expected = runCatching { reference.resume().result }
            for (code in listOf(program, loaded)) {
                compare(code, args)
                val session = machine.debug(code, args)
                assertEquals(62, session.resume(setOf(62)).pc)
                val actual = runCatching { session.finish() }
                assertEquals(expected.getOrNull(), actual.getOrNull())
                assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
                assertEquals(reference.snapshot(), session.snapshot())
                assertEquals(reference.stats(), session.stats())
                assertEquals(reference.backtrace(), session.backtrace())
            }
        }
    }

    // The debugger executes one instruction at a time and serves as a reference for run().
    private fun compare(program: VmProgram, args: IntArray, limit: Int = 100, capacity: Int = 20) {
        val machine = VmMachine(limit, capacity)
        val reference = machine.debug(program, args)
        val fast = machine.debug(program, args)
        val expected = runCatching { reference.resume().result }
        val actual = runCatching { fast.finish() }
        assertEquals(expected.exceptionOrNull()?.javaClass, actual.exceptionOrNull()?.javaClass)
        assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
        assertEquals(expected.getOrNull(), actual.getOrNull())
        assertEquals(reference.snapshot(), fast.snapshot())
        assertEquals(reference.stats(), fast.stats())
    }

    @Test fun localUpdatesAndTestsMatchStepping() {
        for (op in listOf("LT", "LE", "GT", "GE", "EQ", "NE")) {
            val program = VmAssembler().assemble("""
                PUSH 42
                LOAD 0
                LOAD 1
                $op
                JZ done
                LOAD 0
                LOAD 1
                ADD
                STORE 2
                LOAD 2
                PUSH 1
                SUB
                STORE 2
                done: LOAD 2
                RET
            """.trimIndent())
            for (n in listOf(Int.MIN_VALUE, 1, Int.MAX_VALUE)) compare(program, intArrayOf(n, 1))
        }
    }

    @Test fun limitsAndInvalidSlotsPreservePartialState() {
        val loop = VmCompiler().compile("fun main(n){while(n>0){n--;} return n;}")
        for (steps in 1..24) compare(loop, intArrayOf(2), limit = steps)
        compare(loop, intArrayOf(2), capacity = 1)
        for (body in listOf("LOAD 10\nADD\nSTORE 0", "PUSH 2\nADD\nSTORE 10")) {
            compare(VmAssembler().assemble("LOAD 0\n$body\nRET"), intArrayOf(3))
        }
        val raw = VmProgram(arrayListOf(VmCode.LOAD.code, 0, VmCode.PUSH.code, 0,
            VmCode.GT.code, 0, VmCode.JZ.code, 1, VmCode.RET.code, 0))
        compare(raw, intArrayOf(0))
    }
}
