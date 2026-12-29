package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmMachine
import kotlin.test.*

class CollectionPipelineTest {
    private val vm = VmMachine(maxSteps = 100_000)

    private fun both(source: String, expected: Int) {
        for (opt in listOf(false, true)) {
            val code = VmCompiler(opt).compile(source)
            val packed = VmProgram.fromByteArray(code.toByteArray())
            packed.verifyReferences(0, true)
            assertEquals(expected, vm.run(code))
            assertEquals(expected, vm.debug(packed).resume().result)
        }
    }

    @Test fun debugBuildKeepsUserFunctionsAndLinksOnlyTheirLibraryDependencies() {
        val code = VmCompiler(false).compileWithSource("""
            fun unused(): Int = [3,4].take(1).sum()
            fun main(): Int = [5,6].drop(1)[0]
        """)
        assertTrue("unused" in code.labels)
        assertTrue(code.program.functions.none { it.name.endsWith("foldIndexed") })
        code.program.verifyReferences(0, true)
        assertEquals(6, vm.run(code.program))
    }

    @Test fun boundariesIncludeEmptyOversizedAndNullableElements() = both("""
        fun main(): Int {
            val a = [1,2,3,4]
            val empty: Array<Int> = []
            assertEq(empty.take(1).size, 0)
            assertEq(empty.reversed().size, 0)
            assertArrayEq(a.take(2), [1,2])
            assertArrayEq(a.drop(2), [3,4])
            assertArrayEq(a.takeLast(2), [3,4])
            assertArrayEq(a.dropLast(2), [1,2])
            assertEq(a.dropLast(2147483647).size, 0)
            assertArrayEq(a.takeLast(2147483647), a)
            assertArrayEq(a.reversed(), [4,3,2,1])
            assertArrayEq(a.dropWhile { it < 3 }, [3,4])
            assertArrayEq(a.takeWhile { it < 3 }, [1,2])
            val names: Array<String?> = [null, "xyj"]
            val first = names.reversed().take(1)[0]
            return first?.length ?: -1
        }
    """, 3)

    @Test fun shortCircuitAndStablePredicateOrder() = both("""
        global calls = 0
        fun even(x: Int): Bool { calls++; return x % 2 == 0 }
        fun main(): Int {
            val a = [1,2,3,4]
            assertEq(a.indexOfFirst(even), 1)
            assertEq(calls, 2)
            assertEq(a.indexOfLast(even), 3)
            assertEq(calls, 3)
            assert(!a.none(even))
            assertEq(calls, 5)
            assertEq(a.indexOfLast { it < 0 }, -1)
            assertEq(a.indexOfFirst { it < 0 }, -1)
            assertArrayEq(a.filterNot(even), [1,3])
            assertArrayEq(a.filterIndexed { i, x -> i == 1 || x > 3 }, [2,4])
            return calls
        }
    """, 9)

    @Test fun chunkedWindowsAndMultiTypeTransforms() = both("""
        fun main(): Int {
            val a = [1,2,3,4,5]
            val chunks: Array<Array<Int>> = a.chunked(2)
            assertEq(chunks.size, 3)
            assertArrayEq(chunks[2], [5])
            assertArrayEq(a.chunked(2147483647)[0], a)
            assertArrayEq(a.windowed(3, 2)[1], [3,4,5])
            assertEq(a.windowed(3).size, 3)
            assertEq(a.windowed(6).size, 0)
            assertEq(a[:0].chunked(1).size, 0)
            val words = ["xyj", "vm"]
            val sums = a.zipWith(words) { x, s -> x + s.length }
            assertArrayEq(sums, [4,4])
            assertEq(sums.reduce { x, y -> x + y }, 8)
            return words.foldIndexed(0) { i, acc, word -> acc + i + word.length }
        }
    """, 6)

    @Test fun aliasesAndDefaults() = both("""
        import "std:functional" as seq
        fun main(): Int {
            val a = [1,2,3]
            return seq.take(a, 2).sum() + seq.windowed(a, 2).size
        }
    """, 5)

    @Test fun badLengthsFailBeforeAllocationAndTypesFailAtCompileTime() {
        for (opt in listOf(false, true)) {
            for (expr in listOf("take(-1)", "drop(-1)", "chunked(0)", "windowed(1, 0)", "windowed(-1)")) {
                val code = VmCompiler(opt).compile("fun main(): Int = [1,2].$expr.size")
                assertFailsWith<IllegalStateException> { vm.run(code) }
            }
            val empty = VmCompiler(opt).compile("fun main(): Int = [1][:0].reduce { a, b -> a + b }")
            assertFailsWith<IllegalStateException> { vm.run(empty) }
            for (expr in listOf("take(true)", "windowed(1, false)", "filterIndexed { i, x -> x }")) {
                assertFailsWith<IllegalArgumentException> { VmCompiler(opt).compile("fun main(): Int = [1].$expr.size") }
            }
        }
    }
}
