package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import cn.xingyeji.vmp.vm.source.bufferSymbols
import cn.xingyeji.vmp.vm.source.tokenize
import kotlin.test.*

class DestructuringTest {
    private val vm = VmMachine(maxSteps = 100_000)

    private fun both(source: String, expected: Int) {
        for (opt in listOf(false, true)) {
            val original = VmCompiler(opt).compile(source)
            val packed = VmProgram.fromByteArray(original.toByteArray())
            packed.verifyReferences(0, true)
            assertEquals(expected, vm.run(original))
            assertEquals(expected, vm.debug(packed).resume().result)
        }
    }

    @Test fun recordTypesSingleEvaluationAndIgnoredFields() {
        val code = """
            class Entry<T>(val name: String, val kind: Int, val data: T)
            global calls = 0
            fun next(): Entry<Array<Int>> { calls++; return Entry("XYJ", 7, [5,8,13]) }
            fun main(): Int {
                val (name, _, values) = next()
                var (a, _, b) = values
                a += b
                const (_, icon) = "x🌍"
                assertEq(icon, '🌍')
                assertEq(calls, 1)
                return name.length + a
            }
        """
        both(code, 21)
        val fast = VmCompiler(true).compile(code)
        assertTrue(fast.words.chunked(2).count { it.first() == VmCode.GETFIELD.code } >= 5)
    }

    @Test fun shadowingClosuresAndTypedNullableElements() = both("""
        fun main(): Int {
            val a = 5
            var sum = 0
            {
                val (a, b) = [a + 1, a + 2, 42]
                val add: (Int) -> Int = { a + b + it }
                sum = add(2)
            }
            val (x, y): Array<String?> = [null, "🌍"]
            assert(x == null)
            if (y == null) { return 0 }
            return sum + a + y.length
        }
    """, 21)

    @Test fun missingTrailingSkippedComponentStillFaultsAtDeclaration() {
        for (opt in listOf(false, true)) {
            val unit = VmCompiler(opt).compileWithSource("fun main(): Int {\nval (a, _) = [1]\nreturn a\n}")
            val session = vm.debug(unit.program)
            assertFailsWith<IllegalStateException> { session.finish() }
            val state = session.snapshot()
            assertEquals(VmCode.ASSERT, state.instruction)
            assertEquals(2, unit.sourceLines[state.pc / 2])
        }
    }

    @Test fun invalidPatternsAreRejected() {
        for (opt in listOf(false, true)) {
            for (body in listOf("val (a, a) = [1,2]", "val (_, _) = [1,2]", "val (a,b) = Box(1)",
                "val (x) = 4", "val (x) = readlnOrNull()", "val (a,b) = [1,2]; a = 3",
                "val (a,b): Array<String> = [1,2]")) {
                assertFailsWith<IllegalArgumentException>(body) {
                    VmCompiler(opt).compile("class Box(val id: Int)\nfun main(): Int { $body; return 0 }")
                }
            }
        }
    }

    @Test fun bufferSymbolsKeepEachLocationWithoutPlaceholders() {
        val names = mutableListOf<Pair<String, Int>>()
        bufferSymbols(tokenize("val (a, _, b) = [1,2,3]")) { _, _, name -> names += name.text to name.column }
        assertEquals(listOf("a" to 6, "b" to 12), names)
    }
}
