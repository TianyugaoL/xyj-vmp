package cn.xingyeji.vm

import cn.xingyeji.vmp.protect.MethodProtection
import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.assembly.VmDisassembler
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.IntMethodVm
import cn.xingyeji.vmp.vm.runtime.VmMachine
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class OpcodeTest {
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
