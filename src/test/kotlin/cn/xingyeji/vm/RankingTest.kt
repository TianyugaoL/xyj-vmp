package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.random.Random
import kotlin.test.*

class RankingTest {
    private val vm = VmMachine(2_000_000, 256)

    private fun both(source: String, expected: Int) {
        for (optimized in listOf(false, true)) {
            val code = VmCompiler(optimized).compile(source)
            val packed = VmProgram.fromByteArray(code.toByteArray())
            packed.verifyReferences(0, true)
            assertEquals(expected, vm.run(code))
            assertEquals(expected, vm.debug(packed).resume().result)
        }
    }

    @Test fun stableOrderMatchesHostAcrossDuplicateKeysAndOddRuns() {
        val source = """
            class Row(val id: Int, val key: Int)
            fun main(): Int {
                val rows = tabulate(argc()) { i -> Row(i, arg(i).parseInt()) }
                val asc = rows.sortedBy { it.key }
                val desc = rows.sortedByDescending { it.key }
                println(asc.map { toText(it.id) }.joinText(","))
                println(desc.map { toText(it.id) }.joinText(","))
                return rows.size
            }
        """
        val random = Random(719)
        val keys = listOf(Int.MIN_VALUE, -1, 0, 1, 2, Int.MAX_VALUE)
        val cases = (0..34).map { n -> List(n) { keys.random(random) } } +
            listOf(keys, keys.reversed(), List(65) { 1 }, List(127) { keys.random(random) })
        for (optimized in listOf(false, true)) {
            val code = VmProgram.fromByteArray(VmCompiler(optimized).compile(source).toByteArray())
            code.verifyReferences(0, true)
            for (values in cases) {
                val output = mutableListOf<String>()
                val env = VmEnvironment(values.map(Int::toString), 8192, writeLine = { output.add(it) })
                assertEquals(values.size, vm.run(code, environment = env))
                assertEquals(listOf(
                    values.indices.sortedBy { values[it] }.joinToString(","),
                    values.indices.sortedByDescending { values[it] }.joinToString(",")
                ), output, values.toString())
            }
        }
    }

    @Test fun keysRunOnceInOrderAndInputIsPreserved() = both("""
        global calls = 0
        fun record(n: Int): Int { calls = calls * 10 + n; return n }
        fun main(): Int {
            val items = [3,1,2,3]
            val copy = items.sortedBy(record)
            assertArrayEq(copy, [1,2,3,3])
            assertArrayEq(items, [3,1,2,3])
            assertEq(calls, 3123)
            calls = 0
            val second = copy.sortedBy(record)
            second[0] = 9
            assertEq(copy[0], 1)
            assertEq(calls, 1233)
            assertArrayEq(items.sortedDescending(), [3,3,2,1])
            assertArrayEq(items.sorted(), copy)
            assert(copy.isSortedBy { it })
            assert(!items.isSortedBy { it })
            return copy.size
        }
    """, 4)

    @Test fun binarySearchReturnsBothSidesOfDuplicateRuns() = both("""
        fun main(): Int {
            val empty: Array<Int> = []
            assertEq(empty.lowerBound(2), 0)
            assertEq(empty.upperBound(2), 0)
            val a = [-2147483648,0,0,0,2147483647]
            assertEq(a.lowerBound(-2147483648), 0)
            assertEq(a.upperBound(2147483647), 5)
            assertEq(a.lowerBound(1), 4)
            assertEq(a.upperBound(1), 4)
            val labels = ["a", "bc", "xy", "abc"]
            assertEq(labels.lowerBoundBy(2) { it.length }, 1)
            assertEq(labels.upperBoundBy(2) { it.length }, 3)
            return a.upperBound(0) - a.lowerBound(0)
        }
    """, 3)

    @Test fun partitionAndSpanPreserveOrderAndStopAtTheRightPoint() = both("""
        global calls = 0
        fun even(n: Int): Bool { calls++; return n % 2 == 0 }
        fun main(): Int {
            val a = [2,4,1,6,3]
            val (yes, no) = a.partition(even)
            assertEq(calls, 5)
            assertArrayEq(yes, [2,4,6])
            assertArrayEq(no, [1,3])
            val (head, tail) = a.span(even)
            assertEq(calls, 8)
            assertArrayEq(head, [2,4])
            assertArrayEq(tail, [1,6,3])
            val (_, all) = a.splitAt(0)
            all[0] = 7
            assertEq(a[0], 2)
            val (low, high) = a.minMaxOf { it }
            return high - low
        }
    """, 5)

    @Test fun extremeTiesAndFallbackValues() = both("""
        fun main(): Int {
            val words = ["cat", "a", "b", "dog"]
            assertEq(words.minBy { it.length }, "a")
            assertEq(words.maxBy { it.length }, "cat")
            val empty: Array<String> = []
            assertEq(empty.firstOr("first"), "first")
            assertEq(empty.lastOr("last"), "last")
            assertEq(words.getOr(-1, "missing"), "missing")
            assertEq(words.getOr(4, "missing"), "missing")
            return words.getOr(2, "missing").length
        }
    """, 1)

    @Test fun badBoundsAndKeyTypesAreRejected() {
        for (opt in listOf(false, true)) {
            for (expr in listOf("minBy { it }", "maxBy { it }", "minMaxOf { it }", "splitAt(1)", "splitAt(-1)")) {
                val program = VmCompiler(opt).compile("fun main(): Int { val a: Array<Int> = []; val b = a.$expr; return 0 }")
                assertFailsWith<IllegalStateException> { vm.run(program) }
            }
            for (expr in listOf("[true].sorted()", "[1].sortedBy { true }", "[1].getOr(0, false)", "[1].partition { it }")) {
                assertFailsWith<IllegalArgumentException>(expr) {
                    VmCompiler(opt).compile("fun main(): Int { val a = $expr; return 0 }")
                }
            }
        }
    }
}
