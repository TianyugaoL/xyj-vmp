package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class SliceTest {
    private val vm = VmMachine(maxSteps = 100_000)

    @Test fun bytecodeAndVerifier() {
        val assembler = VmAssembler()
        for (arity in listOf(0, 1, 4)) {
            assertFailsWith<IllegalArgumentException> { assembler.assemble("SLICE $arity") }
        }
        val code = VmBuilder().push(5).alloc().push(1).push(4).slice().push(2).sliceFrom().len().ret().build()
        val loaded = VmProgram.fromByteArray(code.toByteArray())
        assertEquals(code.words, assembler.assemble(VmDisassembler().disassemble(loaded)).words)
        assertEquals(3, loaded.verifyReferences().maxFrameStack)
        assertEquals(1, vm.run(loaded))
        for (bad in listOf("PUSH 1\nPUSH 0\nSLICE 2", "PUSH 1\nPUSH 0\nPUSH 1\nSLICE 3", "SLICE 3")) {
            assertFailsWith<VmVerificationException> { assembler.assemble("$bad\nRET").verifyReferences() }
        }
    }

    @Test fun shallowCopyRetainsNestedHandlesUnderCollection() {
        val source = """
            fun main(): Int {
                val outer = [[1], [2], [3]]
                val part = outer[1:]
                part[0][0] = 42
                assertEq(outer[1][0], 42)
                outer[1] = [7]
                for (i in 0 ..< 40) { val temp = alloc(6) }
                return part[0][0]
            }
        """
        for (opt in listOf(false, true)) {
            val code = VmCompiler(opt).compile(source)
            code.verifyReferences(0, true)
            assertEquals(42, vm.run(code, environment = VmEnvironment(32)))
            assertEquals(42, vm.debug(code, environment = VmEnvironment(32)).resume().result)
        }
    }

    @Test fun typedRangesCopyOnceInSourceOrder() {
        val source = """
            global n = 0
            fun mark(x: Int): Int { n = n * 10 + x; return x }
            fun data(): Array<Int> { n = 9; return [1,2,3,4] }
            fun main(): Int {
                val part: Array<Int> = data()[mark(1):mark(3)]
                assertEq(n, 913)
                assertArrayEq(part, [2,3])
                val other = part[:]
                other[0] = 9
                assertEq(part[0], 2)
                assertEq(part[2:].size, 0)
                assertEq(part[:0].size, 0)
                val text: String = "a🌍字b"[1:3]
                assertEq(text, "🌍字")
                assertEq(text[:1], "🌍")
                val names: Array<String?> = ["a", null]
                assert(names[1:][0] == null)
                return part[true ? 0 : 1:2].sum()
            }
        """
        for (opt in listOf(false, true)) {
            val code = VmCompiler(opt).compile(source)
            code.verifyReferences(0, true)
            assertEquals(5, vm.run(code))
            assertEquals(5, vm.debug(code).resume().result)
        }
    }

    @Test fun rangeFaultsPreserveOperandsAndLocation() {
        for (opt in listOf(false, true)) {
            for (range in listOf("-1:", "3:", "1:0", ":3", "0:-1", "0:2147483647")) {
                val unit = VmCompiler(opt).compileWithSource("fun main(): Int {\nreturn [1,2][$range].size\n}")
                val session = vm.debug(unit.program)
                assertContains(assertFails { session.finish() }.message.orEmpty(), "outside length 2")
                val fault = session.snapshot()
                assertEquals(2, unit.sourceLines[fault.pc / 2])
                assertEquals(if (range.endsWith(':')) 2 else 3, fault.stack.size)
            }
            for (body in listOf("return [1][true:].size", "return [1][:false].size", "return 1[:]",
                "val a = [1]; a[:] = [2]; return 0", "val a: String? = null; return a[:].length")) {
                assertFailsWith<IllegalArgumentException>(body) { VmCompiler(opt).compile("fun main(): Int { $body }") }
            }
        }
    }
}
