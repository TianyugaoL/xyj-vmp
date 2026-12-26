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
