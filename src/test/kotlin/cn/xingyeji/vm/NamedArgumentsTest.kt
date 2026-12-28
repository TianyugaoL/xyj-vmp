package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmArchive
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmMachine
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class NamedArgumentsTest {
    private val vm = VmMachine(maxSteps = 100_000)

    private fun checkBoth(source: String, expected: Int) {
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                program.verifyReferences(0, true)
                assertEquals(expected, vm.run(program))
                assertEquals(expected, vm.debug(program).finish())
            }
        }
    }

    @Test fun suppliedExpressionsRunOnceBeforeDefaultsInDeclarationOrder() {
        checkBoth("""
            global log = 0
            fun next(n: Int): Int { log = log * 10 + n; return n }
            fun main(): Int {
                val b = 99
                val result = pack(d = next(4), a = next(1))
                assertEq(1234, result)
                return log
            }
            fun pack(a: Int, b: Int = next(a + 1), c: Int = next(b + 1), d: Int = next(9)): Int =
                a * 1000 + b * 100 + c * 10 + d
        """, 4123)
    }

    @Test fun mixedCallsPreserveReferencesAndUseIndependentDefaults() {
        checkBoth("""
            fun add(n: Int, data: Array<Int> = [1], delta: Int = 2): Int {
                data[0] += delta
                return n + data[0]
            }
            fun main(): Int {
                val data = [10]
                val a = add(1, delta = 5)
                val b = add(delta = 3, n = 2,)
                val c = add(data = data, n = 4)
                return a + b + c + data[0]
            }
        """, 41)
    }

    @Test fun recursiveCallsAndDefaultsCanRequestOtherNamedEntries() {
        checkBoth("""
            fun diff(a: Int, b: Int): Int = a - b
            fun sum(n: Int, acc: Int = diff(b = 1, a = 3), step: Int = 1): Int {
                if (n == 0) { return acc }
                return sum(acc = acc + step, n = n - 1, step = step)
            }
            fun main(): Int = sum(3, step = 4)
        """, 14)
    }

    @Test fun aliasesAndGenericsUseTheDeclaredParameterTypes() {
        val dir = createTempDirectory("named-args").toFile()
        try {
            dir.resolve("lib.xyj").writeText("fun pick<T>(left: T, right: Int): T = left")
            val main = dir.resolve("main.xyj")
            main.writeText("import lib as tools\nfun main(): Int = tools.pick(right = 2, left = 42)")
            for (optimize in listOf(false, true)) {
                val compiler = VmCompiler(optimize)
                assertEquals(42, vm.run(compiler.compileMapped(main).program))
                assertEquals(42, vm.run(compiler.compileWithSource(main, debug = true).program))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun archivePreservesHelperDeclaredBeforeMainAndSharedNamedEntry() {
        val source = """
            fun scale(n: Int, factor: Int = 2, offset: Int = 1): Int = n * factor + offset
            fun main(): Int = scale(7, offset = 3) + scale(9, offset = 4)
        """
        val archive = kotlin.io.path.createTempFile(suffix = ".xyjar").toFile()
        try {
            for (optimize in listOf(false, true)) {
                val assembly = VmCompiler(optimize).compileWithSource(source)
                archive.writeBytes(VmArchive.encode(assembly, "main.xyj", if (optimize) "-O1" else "-O0"))
                val program = VmArchive.read(archive).assembly.program
                assertEquals(1, program.functions.count { it.name.startsWith("scale@named") })
                program.verifyReferences(0, true)
                assertEquals(39, vm.run(program))
            }
        } finally {
            archive.delete()
        }
    }

    @Test fun constructorsStoreFieldsInDeclarationSlotsAndEvaluateInSourceOrder() {
        checkBoth("""
            class Item(val amount: Int, val valid: Bool)
            struct Pair { x: Int, y: Int }
            global log = 0
            fun next(n: Int): Int { log = log * 10 + n; return n }
            fun main(): Int {
                val item = Item(valid = true, amount = 7)
                val pair = Pair(y = next(2), x = next(1))
                assert(item.valid)
                assertEq(1, pair.x)
                assertEq(2, pair.y)
                return log + item.amount
            }
        """, 28)
    }

    @Test fun trailingClosuresAndPositionalPrefixesBindToTheCorrectSlots() {
        checkBoth("""
            fun apply(x: Int, delta: Int, f: Fn<Int,Int>): Int = f(x) + delta
            fun score(a, b = 10, c = 5) = a + b + c
            fun main(): Int {
                val n = apply(delta = 3, x = 4) { x -> x * 2 }
                return score(n, c = 1)
            }
        """, 22)
    }

    @Test fun namedCleanupCannotDoubleReleaseOwnedValues() {
        val source = """
            fun dispose(data: Array) { free(data) }
            fun main() {
                using a = [1] with dispose
                dispose(data = a)
                return 0
            }
        """
        for (optimize in listOf(false, true)) {
            val error = assertFailsWith<IllegalArgumentException> { VmCompiler(optimize).compile(source) }
            assertContains(error.message.orEmpty(), "using frees it")
        }
    }

    @Test fun invalidNamesAndArgumentTypesFailAtCompileTime() {
        for ((args, message) in mapOf(
            "bad = 1" to "Unknown parameter 'bad'",
            "1, a = 2" to "Duplicate argument 'a'",
            "a = 1, a = 2" to "Duplicate argument 'a'",
            "a = 1, false" to "Positional argument after named argument",
            "b = true" to "Missing required argument 'a'",
            "b = 1, a = 2" to "Expected Bool, got Int"
        )) {
            for (optimize in listOf(false, true)) {
                val error = assertFailsWith<IllegalArgumentException>(args) {
                    VmCompiler(optimize).compile("fun f(a: Int, b: Bool = false): Int = a\nfun main(): Int = f($args)")
                }
                assertContains(error.message.orEmpty(), message)
            }
        }
    }
}
