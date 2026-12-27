package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.VmMachine
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class VmStackVerifierTest {
    private val assembler = VmAssembler()

    @Test fun directCallsCarryArgumentsInOrderAndPropagateScalarResults() {
        val args = "PUSH 7\nPUSH 1\nALLOC\nCALL f\nRET\nf: ENTER 2\n"
        val valid = assembler.assemble(args + "LOAD 1\nLEN\nRET")
        assertEquals(valid.verifyStack(), valid.verifyReferences())
        val invalid = listOf(
            args + "LOAD 0\nLEN\nRET",
            "PUSH 7\nCALL f\nLEN\nRET\nf: ENTER 1\nLOAD 0\nRET",
            "CALL outer\nLEN\nRET\nouter: ENTER 0\nCALL inner\nRET\ninner: ENTER 0\nPUSH 7\nRET",
            "PUSH 1\nCALL f\nLEN\nRET\nf: ENTER 1\nLOAD 0\nJZ base\nPUSH 0\nCALL f\nRET\nbase: PUSH 7\nRET"
        )
        for (text in invalid) {
            val original = assembler.assemble(text)
            for (code in listOf(original, VmProgram.fromByteArray(original.toByteArray()))) {
                code.verifyLocals()
                val error = assertFailsWith<VmVerificationException> { code.verifyReferences() }
                assertContains(error.message.orEmpty(), "LEN expects a reference")
            }
        }
    }

    @Test fun laterReferenceReturnsInvalidateEveryDependentCaller() {
        val programs = listOf(
            "CALL f\nLEN\nRET\nf: ENTER 0\nPUSH 1\nJNZ array\nPUSH 7\nRET\narray: PUSH 1\nALLOC\nRET",
            "CALL f\nLEN\nRET\nf: ENTER 0\nCALL g\nRET\ng: ENTER 0\nPUSH 1\nALLOC\nRET",
            "CALL f\nCALL g\nRET\nf: ENTER 0\nPUSH 2\nALLOC\nRET\ng: ENTER 1\nLOAD 0\nLEN\nRET",
            "CALL f\nLEN\nRET\nCALL f\nDROP\nRET\nf: ENTER 0\nPUSH 1\nALLOC\nRET",
            "PUSH 1\nCALL f\nLEN\nRET\nf: ENTER 1\nLOAD 0\nJZ base\nPUSH 0\nCALL f\nRET\nbase: PUSH 1\nALLOC\nRET",
            "CALL f\nLEN\nCALL g\nLEN\nADD\nRET\nf: ENTER 0\nJMP body\ng: ENTER 0\nbody: PUSH 1\nALLOC\nRET",
            "PUSH 7\nCALL id\nDROP\nPUSH 2\nALLOC\nCALL id\nLEN\nRET\nid: ENTER 1\nLOAD 0\nRET",
            "CALL f\nLEN\nRET\nf: ENTER 0\nPUSH 1\nJZ alt\nPUSH 2\nALLOC\nRET\nalt: PUSH 0\nRET",
            "CALL f\nLEN\nRET\nf: ENTER 0\nloop: JMP loop"
        )
        for (source in programs) {
            val program = assembler.assemble(source)
            assertEquals(program.verifyStack(), program.verifyReferences(), source)
        }
    }

    @Test fun closureCaptureAndSharedDefaultBodyVerifyWithAndWithoutSymbols() {
        val source = """
            fun apply(f: (Int) -> Int, x: Int = 2): Int = f(x)
            fun main(): Int {
                val data = arrayOf(10)
                val add: (Int) -> Int = { data[0] + it }
                return apply(add) + apply(add, 3)
            }
        """.trimIndent()
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                assertEquals(program.verifyStack(), program.verifyReferences(requireAssignment = true))
                assertEquals(25, VmMachine(10000, 256).run(program))
            }
        }
    }

    @Test fun indirectCallsPropagateExplicitArgumentsAndCommonReturnFacts() {
        val prefix = "GLOAD 0\nPUSH 7\nINVOKE 1\n"
        for ((text, pc) in listOf(
            prefix + "RET\nENTER 2\nLOAD 1\nLEN\nRET" to 12,
            prefix + "LEN\nRET\nENTER 2\nLOAD 1\nRET\nENTER 2\nPUSH 0\nRET" to 6,
            "GLOAD 0\nINVOKE 0\nLEN\nRET\nENTER 1\nCALL helper\nRET\nhelper: ENTER 0\nPUSH 1\nRET" to 4
        )) {
            val code = assembler.assemble(text)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                program.verifyLocals()
                val error = assertFailsWith<VmVerificationException> { program.verifyReferences() }
                assertEquals(pc, error.pc)
                assertContains(error.message.orEmpty(), "LEN expects a reference")
            }
        }
    }

    @Test fun indirectCallsMergeLaterInputsSharedBodiesAndUnknownCaptures() {
        val prefix = "GLOAD 0\nPUSH 7\nINVOKE 1\n"
        for (text in listOf(
            prefix + "DROP\nGLOAD 0\nPUSH 1\nALLOC\nINVOKE 1\nLEN\nRET\nENTER 2\nLOAD 1\nRET",
            prefix + "LEN\nRET\nENTER 2\nPUSH 7\nRET\nENTER 2\nPUSH 1\nALLOC\nRET",
            prefix + "LEN\nRET\nENTER 2\nJMP body\nENTER 2\nbody: LOAD 0\nGETFIELD 1\nRET",
            prefix + "LEN\nRET\nENTER 2\nLOAD 1\nSTORE 2\nLOAD 0\nSTORE 2\nLOAD 2\nRET",
            prefix + "LEN\nRET\nENTER 2\nloop: JMP loop"
        )) {
            val code = assembler.assemble(text)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                assertEquals(program.verifyStack(), program.verifyReferences(), text)
            }
        }
    }

    @Test fun indirectEntryDoesNotInheritOnlyTheDirectCallersArgumentTypes() {
        val code = assembler.assemble(
            "PUSH 7\nCALL f\nDROP\nGLOAD 0\nINVOKE 0\nRET\nf: ENTER 1\nLOAD 0\nLEN\nRET"
        )
        assertEquals(code.verifyStack(), code.verifyReferences())
    }

    @Test fun referenceChecksLocateScalarOperandsAcrossLocalsAndStackOperations() {
        for ((body, depth) in listOf(
            "PUSH 8\nSTORE 2\nLOAD 2\nLEN" to 0,
            "PUSH 1\nALLOC\nLEN\nFREE" to 0,
            "PUSH 9\nPUSH 0\nAGET" to 1,
            "PUSH 9\nPUSH 0\nPUSH 2\nASET" to 2,
            "PUSH 3\nPUSH 2\nI2L\nLADD" to 1,
            "PUSH 2\nI2L\nPUSH 3\nLADD" to 0,
            "PUSH 1\nALLOC\nPUSH 3\nSWAP\nAGET" to 1,
            "PUSH 0\nDUP\nWRITELN" to 0,
            "PUSH 7\nPUSH 2\nINVOKE 1\nRET\nENTER 2" to 1
        )) {
            val code = assembler.assemble("$body\nPUSH 0\nRET")
            val packed = VmProgram.fromByteArray(code.toByteArray())
            for (program in listOf(code, packed)) {
                program.verifyLocals()
                val error = assertFailsWith<VmVerificationException> { program.verifyReferences() }
                assertContains(error.message.orEmpty(), "expects a reference at stack depth $depth")
            }
        }
    }

    @Test fun textEqualityRequiresReferencesOnlyWhenNeitherOperandCanBeEof() {
        for (inputs in listOf(
            "PUSH 7\nPUSH 8", "PUSH 7\nSTORE 0\nLOAD 0\nDUP",
            "PUSH 7\nPUSH 1\nALLOC", "PUSH 7\nPUSH 1\nALLOC\nSWAP"
        )) {
            val code = assembler.assemble("$inputs\nTEXT_EQ\nRET")
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                val error = assertFailsWith<VmVerificationException> { program.verifyReferences() }
                assertContains(error.message.orEmpty(), "TEXT_EQ expects a reference")
            }
        }
        for (inputs in listOf(
            "PUSH 0\nPUSH 7", "PUSH 7\nPUSH 0", "PUSH 7\nREADLN", "PUSH 1\nALLOC\nDUP",
            "PUSH 7\nLOAD 0\nJZ value\nPUSH 0\nJMP join\nvalue: PUSH 8\njoin: DUP\nDROP"
        )) {
            val code = assembler.assemble("$inputs\nTEXT_EQ\nRET")
            assertEquals(code.verifyStack(), code.verifyReferences(), inputs)
        }
    }

    @Test fun textEqualityTracksNonzeroReturnsThroughDirectCalls() {
        val prefix = "PUSH 7\nCALL f\nPUSH 8\nTEXT_EQ\nRET\nf: ENTER 1\n"
        val recursive = "LOAD 0\nJZ base\nPUSH 0\nCALL f\nRET\nbase: "
        val nested = "LOAD 0\nCALL g\nRET\ng: ENTER 1\n"
        val branch = "LOAD 0\nJZ alt\nPUSH 7\nRET\nalt: "
        for (body in listOf(
            "LOAD 0", nested + "LOAD 0", recursive + "PUSH 7", branch + "PUSH 1\nALLOC"
        )) {
            val code = assembler.assemble("$prefix$body\nRET")
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                val error = assertFailsWith<VmVerificationException> { program.verifyReferences() }
                assertEquals(6, error.pc, body)
                assertContains(error.message.orEmpty(), "TEXT_EQ expects a reference")
            }
        }
        for (body in listOf(
            "PUSH 0", nested + "READLN", recursive + "PUSH 0", branch + "PUSH 0",
            "JMP shared\ng: ENTER 1\nshared: PUSH 0"
        )) {
            val code = assembler.assemble("$prefix$body\nRET")
            assertEquals(code.verifyStack(), code.verifyReferences(), body)
        }
        // Losing nonzero information must not also lose the scalar guarantee.
        val zero = assembler.assemble("CALL f\nLEN\nRET\nf: ENTER 0\nPUSH 0\nRET")
        assertFailsWith<VmVerificationException> { zero.verifyReferences() }
    }

    @Test fun stackPermutationsPreserveScalarAndReferencePositions() {
        // Input slots are numbered from the bottom. Check each resulting slot using LEN.
        val orders = mapOf(
            "DUP" to "00", "DUP2" to "0101", "SWAP" to "10",
            "DUP_X1" to "101", "DUP_X2" to "2012",
            "DUP2_X1" to "12012", "DUP2_X2" to "230123"
        )
        for ((op, order) in orders) {
            val size = order.max().digitToInt() + 1
            for (scalar in 0 until size) {
                val inputs = (0 until size).joinToString("") {
                    if (it == scalar) "PUSH 0\n" else "PUSH 1\nALLOC\n"
                }
                for ((depth, slot) in order.reversed().withIndex()) {
                    val drops = "DROP\n".repeat(depth)
                    val program = assembler.assemble("$inputs$op\n${drops}LEN\nRET")
                    if (slot.digitToInt() == scalar) {
                        assertFailsWith<VmVerificationException> { program.verifyReferences() }
                    } else {
                        assertEquals(program.verifyStack(), program.verifyReferences())
                    }
                }
            }
        }
    }

    @Test fun referenceAnalysisWaitsForLaterPathsAndPreservesUnknownInputs() {
        val branch = "LOAD 0\nJZ short\nPUSH 2\nALLOC\nJMP join\nshort: PUSH 1\njoin: STORE 2\nLOAD 2\nLEN\nRET"
        val loop = "PUSH 0\nSTORE 1\nagain: LOAD 1\nLEN\nDROP\nPUSH 1\nALLOC\nSTORE 1\nJMP again"
        for (source in listOf(
            branch, loop, "READLN\nPUSH 0\nTEXT_EQ\nRET",
            "PUSH 1\nALLOC\nCALL f\nLEN\nRET\nf: ENTER 1\nLOAD 0\nRET",
            "PUSH 1\nALLOC\nPUSH 0\nAGET\nLEN\nRET",
            "PUSH 1\nALLOC\nPUSH 3\nDUP_X1\nDROP\nLEN\nRET",
            "PUSH 1\nI2L\nDUP\nLADD\nL2I\nRET",
            "PUSH 1\nALLOC\nPUSH 3\nSWAP\nLEN\nRET"
        )) {
            val program = assembler.assemble(source)
            assertEquals(program.verifyStack(), program.verifyReferences(), source)
        }
        assertFailsWith<VmVerificationException> {
            assembler.assemble(branch.replace("ALLOC", "NEG")).verifyReferences()
        }
    }

    @Test fun referenceOptionsComposeWithAssignmentChecksBeforeOpeningInput() {
        fun execute(vararg args: String) {
            val lines = ArrayDeque(listOf("LOAD 0", "LEN", "RET"))
            VmCli({ lines.removeFirstOrNull() }, {}).execute(args.toList())
        }
        val verify = assertFailsWith<IllegalArgumentException> { execute("verify", "--refs", "-") }
        assertContains(verify.message.orEmpty(), "INVALID -:2 pc=2 LEN expects a reference")
        val run = assertFailsWith<IllegalArgumentException> {
            execute("run", "--verify-refs", "--input", "missing-input", "-", "7")
        }
        assertContains(run.message.orEmpty(), "INVALID -:2 pc=2 LEN")
        val strict = assertFailsWith<IllegalArgumentException> {
            execute("run", "--verify-assigned", "--verify-refs", "-")
        }
        assertContains(strict.message.orEmpty(), "before assignment")
    }

    @Test fun assignmentCheckRequiresAWriteOnEveryPathIncludingTheFirstIteration() {
        val branch = "PUSH 1\nJZ short\nFRAME 10\nFRAME 10\nJMP join\nshort: PUSH 5\nSTORE 1\njoin: LOAD 1\nRET"
        val loop = "PUSH 1\nJZ done\nPUSH 5\nSTORE 1\nJMP 0\ndone: LOAD 1\nRET"
        for (source in listOf(branch, loop, "FRAME 256\nLOAD 255\nRET")) {
            val program = assembler.assemble(source)
            program.verifyLocals()
            val error = assertFailsWith<VmVerificationException> { program.verifyLocals(0, true) }
            assertContains(error.message.orEmpty(), "before assignment")
            assertEquals(VmCode.LOAD.code, program[error.pc])
        }
        val valid = listOf(
            branch.replace("FRAME 10\nFRAME 10", "PUSH 4\nSTORE 1"),
            "PUSH 5\nSTORE 1\nloop: LOAD 1\nJZ loop\nCLEAR 0\nLOAD 1\nRET"
        )
        for (source in valid) {
            val program = assembler.assemble(source)
            assertEquals(program.verifyStack(), program.verifyLocals(0, true))
        }
    }

    @Test fun assignmentsAreScopedToEachCallFrameAndIncludeTheClosureEnvironment() {
        for (call in listOf("CALL f", "INVOKE 0")) {
            val source = "PUSH 8\nSTORE 1\nPUSH 1\n$call\nDROP\nLOAD 1\nRET\nf: ENTER 1\nLOAD 0\nRET"
            val code = assembler.assemble(source)
            assertEquals(code.verifyStack(), code.verifyLocals(0, true))
            val bad = assembler.assemble(source.replace("LOAD 0", "LOAD 1"))
            assertFailsWith<VmVerificationException> { bad.verifyLocals(0, true) }
        }
        val wide = assembler.assemble("LOAD 1000000000\nRET")
        assertEquals(wide.verifyStack(), wide.verifyLocals(Int.MAX_VALUE, true))
    }

    @Test fun strictCliReportsImplicitZeroReadsBeforeProgramIO() {
        val output = mutableListOf<String>()
        fun execute(vararg args: String) {
            val lines = ArrayDeque(listOf("LOAD 0", "RET"))
            VmCli({ lines.removeFirstOrNull() }, output::add).execute(args.toList())
        }
        execute("run", "--verify-locals", "-")
        execute("run", "--verify-assigned", "-", "42")
        assertEquals(listOf("0", "42"), output)
        val invalid = listOf(
            listOf("verify", "--assigned", "-"),
            listOf("run", "--verify-assigned", "--input", "missing-file", "-", "--", "42")
        )
        for (args in invalid) {
            val failure = assertFailsWith<IllegalArgumentException> { execute(*args.toTypedArray()) }
            assertContains(failure.message.orEmpty(), "INVALID -:1 pc=0 LOAD local 0 may be read before assignment")
        }
    }

    @Test fun localBoundsFollowTheNarrowestPathEvenWhenItArrivesLater() {
        val source = "LOAD 0\nJZ wide\nFRAME 10\nFRAME 10\nJMP join\nwide: FRAME 12\njoin: LOAD 11\nRET"
        val program = assembler.assemble(source)
        assertEquals(8, program.verifyStack().reachableInstructions)
        val error = assertFailsWith<VmVerificationException> { program.verifyLocals() }
        assertEquals(12, error.pc)
        assertContains(error.message.orEmpty(), "LOAD local index 11 outside 0..9")
        val valid = assembler.assemble(source.replace("LOAD 11", "LOAD 9"))
        assertEquals(valid.verifyStack(), valid.verifyLocals())
        assertEquals(program.verifyStack(), program.verifyLocals(12))
        val loop = assembler.assemble("FRAME 12\nloop: FRAME 1\nLOAD 11\nJZ loop\nPUSH 0\nRET")
        assertEquals(loop.verifyStack(), loop.verifyLocals())
    }

    @Test fun localBoundsAreIndependentAcrossDirectAndIndirectCalls() {
        for (call in listOf("CALL f", "PUSH 0\nINVOKE 0")) {
            val enter = if (call == "CALL f") 0 else 1
            val code = assembler.assemble("FRAME 12\n$call\nRET\nf: ENTER $enter\nPUSH 1\nSTORE 11\nPUSH 0\nRET")
            val error = assertFailsWith<VmVerificationException> { code.verifyLocals(12) }
            assertContains(error.message.orEmpty(), "STORE local index 11")
        }
        val caller = assembler.assemble("CALL f\nDROP\nLOAD 10\nRET\nf: ENTER 0\nFRAME 11\nPUSH 0\nRET")
        assertEquals(4, assertFailsWith<VmVerificationException> { caller.verifyLocals() }.pc)
        val wide = assembler.assemble("PUSH 1\n".repeat(11) + "CALL f\nRET\nf: ENTER 11\nLOAD 10\nRET")
        assertEquals(wide.verifyStack(), wide.verifyLocals())
        assertFailsWith<IllegalArgumentException> { wide.verifyLocals(-1) }
    }

    @Test fun cliLocalVerificationUsesOnlyIntegerArgumentsBeforeOpeningFiles() {
        val output = mutableListOf<String>()
        fun execute(vararg args: String) {
            val input = ArrayDeque(listOf("LOAD 10", "RET"))
            VmCli({ input.removeFirstOrNull() }, output::add).execute(args.toList())
        }
        execute("verify", "-")
        assertContains(output.single(), "OK -")
        val invalid = assertFailsWith<IllegalArgumentException> { execute("verify", "--locals", "-") }
        assertContains(invalid.message.orEmpty(), "INVALID -:1 pc=0 LOAD")
        for (flags in listOf(listOf("-O0", "--locals"), listOf("--locals", "-O1"))) {
            execute("verify", *flags.toTypedArray(), "examples/main.xyj")
            assertContains(output.last(), "OK examples/main.xyj")
        }
        assertFailsWith<IllegalArgumentException> { execute("verify", "--locals", "--locals", "-") }
        assertFailsWith<IllegalArgumentException> { execute("verify", "--locals", "-O0", "-") }
        val args = Array(11) { it.toString() }
        val fault = assertFailsWith<IllegalArgumentException> {
            execute("run", "--verify-locals", "--input", "missing-input", "-", "--", *args)
        }
        assertContains(fault.message.orEmpty(), "local index 10")
        execute("run", "--verify-locals", "-", *args)
        assertEquals("10", output.last())
    }

    private fun invalid(source: String, pc: Int, detail: String) {
        val program = assembler.assemble(source)
        val failure = assertFailsWith<VmVerificationException> { program.verifyStack() }
        assertFalse(failure.unsupported)
        assertEquals(pc, failure.pc)
        assertContains(failure.message.orEmpty(), detail)
    }

    @Test fun checksBothBranchArmsAndTerminatesOnLoops() {
        val code = assembler.assemble("loop: LOAD 0\nJZ end\nJMP loop\nADD\nend: PUSH 42\nRET")
        assertEquals(VmStackInfo(5, 1), code.verifyStack())
        assertEquals(VmStackInfo(1, 0), assembler.assemble("JMP 0").verifyStack())
        invalid("PUSH 1\nJZ bad\nPUSH 42\nRET\nbad: ADD", 8, "need=2 have=0")
        invalid("PUSH 1\nJMP 0", 0, "inconsistent stack heights")
        invalid("LOAD 0\nJZ done\nPUSH 1\ndone: PUSH 2\nRET", 6, "inconsistent stack heights")
    }

    @Test fun frameCallsCheckArityAndIsolateTheCallerStack() {
        invalid("CALL f\nRET\nf: ENTER 1\nPUSH 1\nRET", 0, "CALL stack underflow")
        invalid("PUSH 42\nCALL f\nRET\nf: ENTER 0\nRET", 8, "RET stack underflow")
        invalid("JMP f\nf: ENTER 0\nPUSH 0", 2, "ENTER requires a call")
        invalid("ENTER 1\nPUSH 0", 0, "ENTER requires a call")
        val code = assembler.assemble("PUSH 5\nCALL f\nADD\nRET\nf: ENTER 0\nPUSH 2\nPUSH 3\nMUL\nRET")
        assertEquals(VmStackInfo(9, 2), code.verifyStack())
        val session = VmMachine().debug(code)
        assertEquals(11, session.finish())
        assertEquals(3, session.stats().stackPeak)
    }

    @Test fun recursiveFramesAreAnalyzedOnceAtEitherOptimizationLevel() {
        for (optimize in listOf(false, true)) {
            val program = VmCompiler(optimize).compile(File("src/test/fixtures/factorial.xyj"))
            val info = program.verifyStack()
            assertEquals(2, info.maxFrameStack)
            assertEquals(info, VmProgram.fromByteArray(program.toByteArray()).verifyStack())
            assertEquals(info, VmProgram.fromByteArray(program.toLegacyByteArray()).verifyStack())
        }
    }

    @Test fun tracksStackPermutationsAndArrayOperations() {
        invalid("PUSH 0\nPUSH 1\nDUP_X2", 4, "need=3")
        invalid("PUSH 0\nPUSH 1\nPUSH 2\nDUP2_X2", 6, "need=4")
        invalid("PUSH 0\nPUSH 1\nASET", 4, "need=3")
        invalid("PUSH 0\nLBOX", 2, "need=2")
        val program = assembler.assemble("PUSH 1\nPUSH 2\nDUP2\nDUP2_X2\nPOP2\nPOP2\nADD\nRET")
        assertEquals(VmStackInfo(8, 6), program.verifyStack())
    }

    @Test fun packedIndirectCallsCheckEveryEntryWithTheSameArity() {
        val source = "PUSH 1\nINVOKE 0\nRET\nENTER 1\nPUSH 42\nRET\nENTER 2\nRET"
        val valid = VmProgram.fromByteArray(assembler.assemble(source).toByteArray())
        assertEquals(VmStackInfo(6, 1), valid.verifyStack())
        val invalid = VmProgram.fromByteArray(assembler.assemble(source.replace("ENTER 2", "ENTER 1")).toByteArray())
        val error = assertFailsWith<VmVerificationException> { invalid.verifyStack() }
        assertFalse(error.unsupported)
        assertContains(error.message.orEmpty(), "RET stack underflow")
    }

    @Test fun reportsUnknownCallContractsSeparatelyFromInvalidCode() {
        for (text in listOf("CALL f\nRET\nf: PUSH 42", "PUSH 1\nINVOKE 0")) {
            val failure = assertFailsWith<VmVerificationException> { assembler.assemble(text).verifyStack() }
            assertTrue(failure.unsupported)
        }
        invalid("PUSH 1\nINVOKE 1", 2, "need=2 have=1")
        val legacy = assembler.assemble(File("src/test/fixtures/nested.vmasm").readText())
        assertEquals(15, VmMachine().run(legacy, intArrayOf(7)))
    }

    @Test fun rawWordsAreCheckedBeforeFollowingBranches() {
        assertFailsWith<IllegalArgumentException> { VmProgram(arrayListOf(9, 99)).verifyStack() }
        assertFailsWith<IllegalArgumentException> { VmProgram(arrayListOf(999, 0)).verifyStack() }
        val error = assertFailsWith<VmVerificationException> { VmProgram(arrayListOf(3, 42)).verifyStack() }
        assertContains(error.message.orEmpty(), "falls off")
    }

    @Test fun verifiedRunStopsBeforeProgramIOAndKeepsNormalOutput() {
        val dir = createTempDirectory("verified-run").toFile()
        val target = dir.resolve("output.txt")
        val missing = dir.resolve("missing.txt")
        val output = mutableListOf<String>()
        val input = ArrayDeque(listOf("READLN", "PRINT", "ADD", "RET"))
        val cli = VmCli({ input.removeFirstOrNull() }, output::add)
        try {
            val failure = assertFailsWith<IllegalArgumentException> {
                cli.execute(listOf("run", "--verify", "--input", missing.path, "--output", target.path, "-"))
            }
            assertContains(failure.message.orEmpty(), "INVALID -:3 pc=4 ADD")
            val unsupported = assertFailsWith<IllegalArgumentException> {
                cli.execute(listOf("run", "--verify", "--output", target.path, "src/test/fixtures/nested.vmasm", "7"))
            }
            assertContains(unsupported.message.orEmpty(), "UNVERIFIED")
            assertFalse(target.exists())
            assertTrue(output.isEmpty())
            cli.execute(listOf("run", "--verify", "src/test/fixtures/factorial.xyj", "6"))
            cli.execute(listOf("run", "src/test/fixtures/nested.vmasm", "7"))
            assertEquals(listOf("720", "15"), output)
        } finally {
            target.delete()
            dir.delete()
        }
    }

    @Test fun cliReportsSourceLocationsAndNeverRunsTheProgram() {
        val dir = createTempDirectory("verify-stack").toFile()
        val file = dir.resolve("bad.vmasm")
        val binary = dir.resolve("bad.vmp")
        val output = mutableListOf<String>()
        val cli = VmCli({ error("must not request input") }, output::add)
        try {
            file.writeText("READLN\nPRINT\nADD\nRET")
            cli.execute(listOf("assemble", file.path, binary.path))
            cli.execute(listOf("check", file.path, binary.path))
            output.clear()
            for (path in listOf(file.path, binary.path, "src/test/fixtures/nested.vmasm")) {
                val error = assertFailsWith<IllegalArgumentException> { cli.execute(listOf("verify", path)) }
                val expected = when (path) {
                    file.path -> "INVALID $path:3 pc=4 ADD"
                    binary.path -> "INVALID $path pc=4 ADD"
                    else -> "UNVERIFIED $path:3 pc=2 shared-stack CALL"
                }
                assertContains(error.message.orEmpty(), expected)
            }
            assertTrue(output.isEmpty())
            cli.execute(listOf("verify", "src/test/fixtures/recursive-sum.vmasm"))
            assertEquals("OK src/test/fixtures/recursive-sum.vmasm reachable=17/17 maxFrameStack=2", output.single())
        } finally {
            file.delete()
            binary.delete()
            dir.delete()
        }
    }
}
