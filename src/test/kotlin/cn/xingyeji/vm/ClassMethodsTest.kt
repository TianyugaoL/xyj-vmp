package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.test.*

class ClassMethodsTest {
    private fun both(source: String, expected: Int) {
        for (optimized in listOf(false, true)) {
            val program = VmCompiler(optimized).compile(source)
            val restored = VmProgram.fromByteArray(program.toByteArray())
            restored.verifyReferences(0, true)
            val machine = VmMachine(maxSteps = 100_000)
            assertEquals(expected, machine.run(program))
            assertEquals(expected, machine.debug(restored).resume().result)
        }
    }

    @Test fun callsUseStaticOwnerAndShareState() = both("""
        class Counter(var n: Int) {
            fun add(a: Int, b: Int = this.n): Counter {
                this.n += a + b
                return this
            }
            fun twice(): Counter = this.add(0)
        }
        class Other(val n: Int) { fun twice(): Int = this.n * 2 }
        class Group(val counter: Counter)
        fun twice(): Int = 1
        fun main(): Int {
            val group = Group(Counter(3))
            group.counter.twice().add(b = 5, a = 7)
            val items = [group.counter]
            items[0].add(1)
            return group.counter.n + Other(2).twice() + twice()
        }
    """, 42)

    @Test fun boundReferenceCapturesOnceAndSpecializes() = both("""
        class Box<T>(var item: T) {
            fun get(): T = this.item
            fun set(value: T) { this.item = value }
        }
        global calls = 0
        fun pick(b: Box<String>): Box<String> { calls++; return b }
        fun read(f: () -> String): Int = f().length
        fun main(): Int {
            var box = Box("A")
            val get = pick(box).get
            val set = box.set
            box = Box("other")
            set("abc")
            return calls * 30 + read(get) + get().length + box.get().length
        }
    """, 41)

    @Test fun recursionSafeCallAndSkippedArguments() = both("""
        class Scale(val factor: Int) {
            fun power(n: Int): Int {
                if (n == 0) { return 1 }
                return this.factor * this.power(n - 1)
            }
        }
        global calls = 0
        fun next(): Int { calls++; return 3 }
        fun test(s: Scale?): Int = s?.power(next()) ?: 5
        fun main(): Int {
            val result = test(null) + test(Scale(3))
            assertEq(calls, 1)
            return result
        }
    """, 32)

    @Test fun genericMethodWithPrefixAndNoClosureOnDirectCalls() {
        val code = """
            class Box<T>(val item: T) {
                fun <R> choose(other: R): R = other
            }
            fun main(): Int = Box(true).choose(42)
        """
        both(code, 42)
        for (optimized in listOf(false, true)) {
            val words = VmCompiler(optimized).compile(code).words
            assertEquals(1, words.chunked(2).count { it.first() == VmCode.ALLOC.code })
        }
    }

    @Test fun importedGenericMethodAndTrailingLambda() {
        for (optimized in listOf(false, true)) {
            val program = VmCompiler(optimized).compile(File("examples/cart/main.xyj"))
            program.verifyReferences(0, true)
            assertEquals(3150, VmMachine(maxSteps = 100_000).run(program))
        }
    }

    @Test fun rejectInvalidDeclarationsAndCalls() {
        for ((source, message) in listOf(
            "class C(val n: Int) { fun n() = 1 }" to "conflicts with a field",
            "class C() { fun f() {} fun f() {} }" to "Duplicate method",
            "class C() { fun f() { this = C() } }" to "Cannot assign to constant",
            "class C(val n: Int) { fun f() { this.n++ } }" to "Cannot assign to val",
            "class C() { fun f(this: Int) {} }" to "Duplicate variable",
            "class C() { fun f(x: Int) {} } fun bad() = C().f()" to "f expects 1 argument, got 0",
            "class C() { fun f(x: Int) {} } fun bad() = C().f(true)" to "Expected Int",
            "class C() { fun f() = 1 } fun bad() = C().missing()" to "Unknown field"
        )) for (optimized in listOf(false, true)) {
            val error = assertFailsWith<IllegalArgumentException> {
                VmCompiler(optimized).compile(source + "\nfun main() = 0")
            }
            assertContains(error.message.orEmpty(), message)
        }
    }
}
