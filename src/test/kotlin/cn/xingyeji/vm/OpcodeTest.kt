package cn.xingyeji.vm

import cn.xingyeji.vmp.protect.MethodProtection
import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.assembly.VmDisassembler
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.model.VmVerificationException
import cn.xingyeji.vmp.vm.runtime.IntMethodVm
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class OpcodeTest {
    @Test fun localUpdatesRespectBoundsAssignmentAndReferenceTags() {
        val assembler = VmAssembler()
        for (op in listOf("INC", "DEC")) {
            assertFailsWith<IllegalArgumentException> { assembler.assemble("$op -1\nRET") }
            val unassigned = assembler.assemble("$op 0\nLOAD 0\nRET")
            assertFailsWith<VmVerificationException> { unassigned.verifyLocals(0, true) }
            unassigned.verifyLocals(1, true)
            val invalid = assembler.assemble("PUSH 7\n$op 10\nRET")
            assertFailsWith<VmVerificationException> { invalid.verifyLocals() }
            val session = VmMachine().debug(invalid)
            val before = session.step()
            assertFailsWith<IllegalArgumentException> { session.finish() }
            assertEquals(before, session.snapshot())
            val scalar = assembler.assemble("PUSH 1\nALLOC\nSTORE 0\n$op 0\nLOAD 0\nLEN\nRET")
            assertFailsWith<VmVerificationException> { scalar.verifyReferences() }
        }
        // INC turns handle 1 into integer 2. It must not keep the second array alive.
        val managed = assembler.assemble("""
            MANAGE
            PUSH 0
            ALLOC
            STORE 0
            PUSH 0
            ALLOC
            DROP
            INC 0
            PUSH 1
            ALLOC
            LEN
            RET
        """.trimIndent())
        assertEquals(1, VmMachine().run(managed, environment = VmEnvironment(2)))
        val wide = assembler.assemble("FRAME 256\nPUSH 7\nSTORE 255\nINC 255\nDEC 255\nLOAD 255\nRET")
        val packed = VmProgram.fromByteArray(wide.toByteArray())
        assertEquals(wide.words, assembler.assemble(VmDisassembler().disassemble(packed)).words)
        assertEquals(1, packed.verifyReferences(requireAssignment = true).maxFrameStack)
        assertEquals(7, VmMachine(stackCapacity = 1).run(packed))
    }

    @Test fun nonzeroJumpRoundTripsAndChecksBothSuccessors() {
        val assembler = VmAssembler()
        val code = VmBuilder().load(0).jumpIfNonzero("yes").push(0).ret().label("yes").push(1).ret().build()
        val packed = VmProgram.fromByteArray(code.toByteArray())
        assertEquals(code.words, assembler.assemble(VmDisassembler().disassemble(packed)).words)
        assertEquals(6, packed.verifyReferences(1, true).reachableInstructions)
        for (n in listOf(0, -1, Int.MIN_VALUE, 42)) {
            val fast = VmMachine().debug(packed, intArrayOf(n))
            val debug = VmMachine().debug(code, intArrayOf(n))
            debug.step()
            assertEquals(if (n == 0) 4 else 8, debug.step().pc)
            assertTrue(debug.snapshot().stack.isEmpty())
            assertEquals(if (n == 0) 0 else 1, fast.finish())
            assertEquals(debug.resume(), fast.snapshot())
            assertEquals(debug.stats(), fast.stats())
        }
        for (target in listOf(-2, 1, 8)) {
            assertFailsWith<IllegalArgumentException> { assembler.assemble("PUSH 1\nJNZ $target\nRET") }
        }
        for (body in listOf("JNZ 0", "PUSH 0\nJNZ bad\nPUSH 1\nRET\nbad: DROP",
            "PUSH 1\nJNZ good\nDROP\ngood: PUSH 1")) {
            assertFailsWith<VmVerificationException> { assembler.assemble("$body\nRET").verifyStack() }
        }
    }

    @Test fun fieldsPreserveManagedReferencesAndSupportWideOffsets() {
        val code = VmBuilder().push(130).alloc().emit(VmCode.DUP).push(42)
            .setField(129).getField(129).ret().build()
        assertEquals(42, VmMachine().run(VmProgram.fromByteArray(code.toByteArray())))
        val program = VmAssembler().assemble("""
            MANAGE
            PUSH 1
            ALLOC
            DUP
            PUSH 1
            ALLOC
            SETFIELD 0
            PUSH 0
            ALLOC
            DROP
            PUSH 0
            ALLOC
            DROP
            GETFIELD 0
            PUSH 2
            ALLOC
            DROP
            LEN
            RET
        """.trimIndent())
        program.verifyReferences()
        assertEquals(1, VmMachine().run(program, environment = VmEnvironment(5)))
    }

    @Test fun fieldFaultsPreserveOperandsAndFailVerificationOnKnownScalars() {
        for (op in listOf("GETFIELD", "SETFIELD")) {
            val value = if (op == "SETFIELD") "PUSH 42\n" else ""
            val assembler = VmAssembler()
            assertFailsWith<IllegalArgumentException> { assembler.assemble("$op -1\nRET") }
            for (prefix in listOf("", "PUSH 7\n")) {
                val bad = assembler.assemble("$prefix$value$op 0\nPUSH 1\nRET")
                assertFailsWith<VmVerificationException> { bad.verifyReferences() }
            }
            val code = assembler.assemble("PUSH 1\nALLOC\n$value$op 1\nRET")
            val fast = VmMachine().debug(VmProgram.fromByteArray(code.toByteArray()))
            val debug = VmMachine().debug(code)
            val failure = assertFailsWith<IllegalArgumentException> { fast.finish() }
            assertEquals(failure.message, assertFailsWith<IllegalArgumentException> { debug.resume() }.message)
            assertEquals(debug.snapshot(), fast.snapshot())
            assertEquals(debug.stats(), fast.stats())
            assertEquals(if (value.isEmpty()) listOf(1) else listOf(1, 42), fast.snapshot().stack)
            assertContentEquals(intArrayOf(0), fast.inspectArray(1))
        }
    }

    private val stackCases = mapOf(
        VmCode.POP2 to listOf(1, 2),
        VmCode.SWAP to listOf(1, 2, 4, 3),
        VmCode.DUP2 to listOf(1, 2, 3, 4, 3, 4),
        VmCode.DUP_X1 to listOf(1, 2, 4, 3, 4),
        VmCode.DUP_X2 to listOf(1, 4, 2, 3, 4),
        VmCode.DUP2_X1 to listOf(1, 3, 4, 2, 3, 4),
        VmCode.DUP2_X2 to listOf(3, 4, 1, 2, 3, 4)
    )

    private fun checkResult(program: VmProgram, expected: Int) {
        val restored = VmProgram.fromByteArray(program.toByteArray())
        val text = VmDisassembler().disassemble(restored)
        assertEquals(program.words, VmAssembler().assemble(text).words)
        val vm = VmMachine(maxSteps = 100)
        val fast = vm.debug(restored)
        val debug = vm.debug(restored)
        assertEquals(expected, fast.finish(), text)
        assertEquals(expected, debug.resume().result, text)
        assertEquals(debug.snapshot(), fast.snapshot())
        assertEquals(debug.stats(), fast.stats())
        assertEquals(expected, IntMethodVm.run(MethodProtection.literal(restored), IntArray(0), 20), text)
    }

    @Test fun stackReorderingMatchesJvmMethodsAndBothInterpreters() {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "StackOps", null, "java/lang/Object", null)
        for ((op, stack) in stackCases) {
            val code = VmBuilder()
            val method = writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, op.name, "()I", null, null)
            method.visitCode()
            for (value in 1..4) {
                code.push(value)
                method.visitInsn(Opcodes.ICONST_0 + value)
            }
            code.emit(op)
            method.visitInsn(Opcodes::class.java.getField(op.name).getInt(null))
            // Fold every slot into a decimal digit so incorrect permutations cannot pass.
            repeat(stack.size - 1) {
                code.push(10).mul().add()
                method.visitIntInsn(Opcodes.BIPUSH, 10)
                method.visitInsn(Opcodes.IMUL)
                method.visitInsn(Opcodes.IADD)
            }
            method.visitInsn(Opcodes.IRETURN)
            method.visitMaxs(0, 0)
            method.visitEnd()
            checkResult(code.ret().build(), stack.reversed().joinToString("").toInt())
        }
        writer.visitEnd()
        val dir = createTempDirectory("stack-ops").toFile()
        try {
            val source = dir.resolve("original.jar")
            JarOutputStream(source.outputStream()).use {
                it.putNextEntry(JarEntry("StackOps.class"))
                it.write(writer.toByteArray())
            }
            val output = dir.resolve("converted.jar")
            output.outputStream().use {
                MethodProtection.transform(source, it, stackCases.keys.map { op -> "StackOps#${op.name}()I" })
            }
            for (jar in listOf(source, output)) {
                URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
                    val type = loader.loadClass("StackOps")
                    for ((op, stack) in stackCases) {
                        val expected = stack.reversed().joinToString("").toInt()
                        assertEquals(expected, type.getMethod(op.name).invoke(null), op.name)
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun stackFaultsLeaveInstructionAndCountersUnchanged() {
        for ((op, stack) in stackCases) {
            for (count in listOf(1, 4)) {
                if (count == 4 && stack.size <= 4) continue
                val builder = VmBuilder()
                repeat(count) { builder.push(it) }
                val program = builder.emit(op).ret().build()
                for (fast in listOf(true, false)) {
                    val session = VmMachine(50, 4).debug(program)
                    repeat(count) { session.step() }
                    val before = session.snapshot()
                    val stats = session.stats()
                    val error = assertFailsWith<IllegalStateException> {
                        if (fast) session.finish() else session.step()
                    }
                    assertEquals(if (count == 1) "stack underflow" else "stack overflow", error.message)
                    assertEquals(before, session.snapshot())
                    assertEquals(stats, session.stats())
                }
            }
        }
    }

    @Test fun narrowingAndNegationPreserveJvmOverflow() {
        for (n in listOf(Int.MIN_VALUE, -65537, -1, 0, 128, 32768, 65535, Int.MAX_VALUE)) {
            checkResult(VmBuilder().push(n).neg().build(), -n)
            checkResult(VmBuilder().push(n).i2b().build(), n.toByte().toInt())
            checkResult(VmBuilder().push(n).i2s().build(), n.toShort().toInt())
            checkResult(VmBuilder().push(n).i2c().build(), n and 65535)
            checkResult(VmBuilder().push(n).i2f().build(), n.toFloat().toRawBits())
        }
    }

    @Test fun floatOperationsHandleSignedZeroInfinitiesAndUnorderedComparisons() {
        fun pair(a: Float, b: Float) = VmBuilder().push(a.toRawBits()).push(b.toRawBits())
        checkResult(pair(1.25f, 2.5f).fadd().build(), 3.75f.toRawBits())
        checkResult(pair(1.25f, 2.5f).fsub().build(), (-1.25f).toRawBits())
        checkResult(pair(-1.5f, 2f).fmul().build(), (-3f).toRawBits())
        checkResult(pair(-5.5f, 2f).frem().build(), (-1.5f).toRawBits())
        checkResult(pair(1f, -0f).fdiv().build(), Float.NEGATIVE_INFINITY.toRawBits())
        checkResult(pair(0f, 0f).fdiv().f2i().build(), 0)
        checkResult(pair(1f, 0f).fdiv().f2i().build(), Int.MAX_VALUE)
        checkResult(pair(-1f, 0f).fdiv().f2i().build(), Int.MIN_VALUE)
        checkResult(VmBuilder().push(0).fneg().build(), Int.MIN_VALUE)
        checkResult(pair(-0f, 0f).fcmpl().build(), 0)
        checkResult(pair(0f, -0f).fcmpg().build(), 0)
        checkResult(pair(Float.NaN, 2f).fcmpl().build(), -1)
        checkResult(pair(2f, Float.NaN).fcmpg().build(), 1)
    }
}
