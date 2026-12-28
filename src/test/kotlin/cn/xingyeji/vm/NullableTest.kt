package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class NullableTest {
    private val vm = VmMachine(maxSteps = 100_000)

    private fun both(source: String, expected: Int, line: String? = null) {
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                program.verifyReferences(0, true)
                fun input() = VmEnvironment(256, readLine = { line })
                assertEquals(expected, vm.run(program, environment = input()))
                assertEquals(expected, vm.debug(program, environment = input()).resume().result)
            }
        }
    }

    @Test fun nullableInputIsDistinctFromEmptyAndNarrowsInBothDirections() {
        val source = """
            fun main(): Int {
                val s = readlnOrNull()
                val a = if (s != null) s.length else 10
                val b = null == s ? 20 : s.length
                if (s == null) { return a + b } else { return a + b + s.length }
            }
        """
        both(source, 30)
        both(source, 0, "")
        both(source, 6, "🌍x")
    }

    @Test fun shortCircuitAndLoopGuardsAreScoped() {
        val source = """
            fun main(): Int {
                val s: String? = readlnOrNull()
                if (s == null || s.isEmpty()) { return 1 }
                if (null != s && s.length == 2) { return 2 }
                while (s != null) { return s.length }
                return -1
            }
        """
        both(source, 1)
        both(source, 1, "")
        both(source, 2, "hi")
        both(source, 3, "abc")
    }

    @Test fun optionalRecordsArraysAndDefaultsCompose() {
        both("""
            class Item(val name: String?)
            var last: Item? = null
            fun lookup(items: Array<Item?>?, index: Int = 0, fallback: Item? = null): Item? {
                return (items ?: [fallback])[index] ?: fallback
            }
            fun main(): Int {
                val rows: Array<Item?> = [null, Item("tea")]
                assert(last == null)
                last = lookup(index = 1, items = rows)
                val item = last
                if (item != null) {
                    val absent = lookup(null)
                    assertEq(null, absent)
                    return item.name?.length ?: -1
                }
                return -2
            }
        """, 3)
    }

    @Test fun joinTypesAndGenericSpecializationPreserveInnerNullability() {
        both("""
            class Box<T>(val item: T)
            fun identity<T>(x: T): T = x
            fun main(): Int {
                val value = if (true) "abc" else null
                val also = when (value) { null -> null; else -> "abc" }
                assertEq(value, also)
                val box: Box<String?>? = Box(identity(also))
                val nested: Array<Array<String?>?> = [[null, "x"], null]
                assert(nested[1] == null)
                return box?.item?.length ?: -1
            }
        """, 3)
    }

    @Test fun earlyReturnsNarrowOnlyTheRemainingBlock() {
        val source = """
            fun size(const line: String?): Int {
                if (line == null) { return 7 }
                return line.length
            }
            fun main(): Int = size(readlnOrNull()) + (null ?: 2)
        """
        both(source, 9)
        both(source, 4, "xy")
        both("""
            fun main(): Int {
                val s = readlnOrNull()
                if (s != null) {
                    val s = "inner"
                    return s.length
                }
                return 0
            }
        """, 5, "outer value")
    }

    @Test fun compoundGuardsRespectShortCircuitNegationAndJoins() {
        val source = """
            fun total(const a: String?, const b: String?): Int {
                if (a == null || null == b || a.isEmpty()) { return -1 }
                return a.length + b.length
            }
            fun main(): Int {
                val a = readlnOrNull()
                val b: String? = "abc"
                val x = if (!(a == null || b == null)) a.length + b.length else 0
                val y = (a != null && b != null && a.length > 0) ? b.length : 0
                if ((a != null && a.isEmpty()) || (null != a && a.length == 1)) {
                    return a.length
                }
                while (a != null && b != null) { return x + y + total(a, b) }
                return total(a, b)
            }
        """
        both(source, -1)
        both(source, 0, "")
        both(source, 1, "x")
        both(source, 13, "xy")
    }

    @Test fun optimizedNullBranchesTestTheHandleDirectly() {
        for (test in listOf("s == null", "null == s", "s != null", "null != s")) {
            val source = "fun main(): Int { val s = readlnOrNull(); if ($test) { return 1 } return 2 }"
            val code = VmCompiler(true).compile(source)
            assertTrue((0 until code.size step 2).none { code[it] == VmCode.NULL_REF.code })
            both(source, if ("==" in test) 1 else 2)
            both(source, if ("==" in test) 2 else 1, "")
        }
    }

    @Test fun assertionEvaluatesOnceAndFaultsAtItsOwnSourceLine() {
        both("""
            global calls = 0
            fun title(): String? { calls++; return "ok" }
            fun main(): Int = title()!!.length + calls
        """, 3)
        for (level in listOf(false, true)) {
            val assembly = VmCompiler(level).compileWithSource("fun main(): Int {\nval s: String? = null\nreturn s!!.length\n}")
            val session = vm.debug(assembly.program)
            assertFailsWith<IllegalStateException> { session.finish() }
            val state = session.snapshot()
            assertEquals(VmCode.ASSERT, state.instruction)
            assertEquals(3, assembly.sourceLines[state.pc / 2])
        }
    }

    @Test fun rejectsUnsafeOperationsAndNarrowingOutsideTheGuard() {
        val cases = mapOf(
            "val s = readlnOrNull(); { if (s == null) { return 1 } } return s.length" to "Cannot access",
            "val s = readlnOrNull(); if (s == null) { print(1) } return s.length" to "Cannot access",
            "val a: Int? = null; return 0" to "can be nullable",
            "val a: String = null; return 0" to "Expected String, got null",
            "val a = null; return 0" to "Specify a nullable type",
            "val a: Array<Int>? = null; return a[0]" to "Cannot access",
            "val a: Array<Int>? = null; a[0] = 1; return 0" to "Cannot access",
            "val a: Array<Int>? = null; return len(a)" to "Cannot index or measure",
            "var a = readlnOrNull(); if (a != null) { return a.length }; return 0" to "Cannot access",
            "val a = readlnOrNull(); if (a != null) { print(a.length) } return a.length" to "Cannot access",
            "val a = readlnOrNull(); if (a != null || a.length == 2) { return 1 } return 0" to "Cannot access",
            "val a: Array<String> = [null]; return 0" to "Expected String, got null",
            "val a = readlnOrNull(); if (a != null || true) { return a.length } return 0" to "Cannot access",
            "val a = readlnOrNull(); if (!(a != null)) { return a.length } return 0" to "Cannot access",
            "val a = readlnOrNull(); if ((a != null) == false) { return a.length } return 0" to "Cannot access",
            "val a = readlnOrNull(); if (a == null && false) { return 0 } return a.length" to "Cannot access",
            "return 1!!" to "Expected a reference"
        )
        for ((body, message) in cases) for (level in listOf(false, true)) {
            val error = assertFailsWith<IllegalArgumentException>(body) {
                VmCompiler(level).compile("fun main(): Int { $body }")
            }
            assertContains(error.message.orEmpty(), message, message = body)
        }
    }
}
