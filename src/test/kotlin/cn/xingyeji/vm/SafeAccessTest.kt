package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import kotlin.test.*

class SafeAccessTest {
    private fun checkBoth(source: String, expected: Int, vararg input: String?) {
        val vm = VmMachine(maxSteps = 50_000)
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            for (program in listOf(code, VmProgram.fromByteArray(code.toByteArray()))) {
                program.verifyReferences(0, true)
                for (run in listOf(true, false)) {
                    var reads = 0
                    val env = VmEnvironment(128, readLine = {
                        assertTrue(reads < input.size, "Unexpected read")
                        input[reads++]
                    })
                    val session = vm.debug(program, environment = env)
                    assertEquals(expected, if (run) session.finish() else session.resume().result)
                    assertEquals(input.size, reads)
                }
            }
        }
    }

    @Test fun eofIsDistinctFromEmptyAndFalse() {
        val length = "fun main(): Int { val line = readln(); return line?.length ?: -1 }"
        checkBoth(length, -1, null)
        checkBoth(length, 0, "")
        checkBoth(length, 3, "abc")
        val empty = "fun main(): Bool = readln()?.isEmpty() ?: true"
        checkBoth(empty, 0, "abc")
        checkBoth(empty, 1, null)
    }

    @Test fun fallbackIsLazyAndRightAssociative() {
        val source = """
            fun main(): Int {
                val first = readln()
                val line = first ?: readln() ?: "guest"
                return line.length
            }
        """
        checkBoth(source, 0, "")
        checkBoth(source, 3, null, "tea")
        checkBoth(source, 5, null, null)
        checkBoth("fun main(): Int = readln()?.length ?: 1 / 0", 1, "x")
    }

    @Test fun nestedFieldsShareOneFallbackAndSkipSubsequentCalls() {
        val source = """
            class Box(val text: String)
            global calls = 0
            fun box(): Box { calls++; return Box(readln()) }
            fun fallback(): Int { calls += 10; return 4 }
            fun main(): Int {
                val n = box()?.text?.length ?: fallback()
                return calls * 10 + n
            }
        """
        checkBoth(source, 114, null)
        checkBoth(source, 10, "")
        checkBoth(source, 12, "ok")
        checkBoth("""
            class Box(val text: String)
            fun main(): Int {
                val text = Box(readln())?.text ?: "missing"
                return text.length
            }
        """, 7, null)
    }

    @Test fun arrayExtensionsAndLegacyTernaryRemainAvailable() {
        checkBoth("""
            fun main(): Int {
                val a: Array<Int> = [1, 2, 3]
                val total = a?.sum() ?: 42
                return total == 6 ? (readln()?.length ?: 11) : 9
            }
        """, 11, null)
    }

    @Test fun missingFallbackAndScalarMisuseAreDiagnosed() {
        for ((expr, message) in mapOf(
            "1 ?: 3" to "Expected String, Array or record",
            "false?.length ?: 1" to "Expected String, Array or record",
            "readln()?.length" to "Safe access requires a fallback",
            "readln() ?: 1" to "Expected String, got Int",
            "readln()?.length ?: false" to "Expected Int, got Bool",
            "readln() ?:" to "Expected fallback expression"
        )) {
            for (optimize in listOf(false, true)) {
                val error = assertFailsWith<IllegalArgumentException>(expr) {
                    VmCompiler(optimize).compile("fun main() { val x = $expr; return 0 }")
                }
                assertContains(error.message.orEmpty(), message)
            }
        }
    }
}
