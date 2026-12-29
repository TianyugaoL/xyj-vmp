package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class StringMethodsTest {
    private val vm = VmMachine(maxSteps = 500_000)

    private fun both(source: String, expected: Int) {
        for (optimize in listOf(false, true)) {
            val original = VmCompiler(optimize).compile(source)
            val packed = VmProgram.fromByteArray(original.toByteArray())
            packed.verifyReferences(0, true)
            assertEquals(expected, vm.run(original))
            assertEquals(expected, vm.debug(packed).resume().result)
        }
    }

    @Test fun substringMembershipKeepsOrderAndUsesContent() = both("""
        global calls = 0
        fun needle(): String { calls = calls * 10 + 1; return "🌍b" }
        fun text(): String { calls = calls * 10 + 2; return "a🌍bc" }
        fun main(): Int {
            assert(needle() in text())
            assert("b🌍" !in "a🌍bc")
            assert("🌍" in ["a", "🌍"])
            assert('🌍' in "a🌍bc")
            assert("" in "" && "a" !in "")
            assert("aa" in "baa" && "aab" !in "aaa")
            val x = when ("ab") { in "a" -> 0; !in "abc" -> 1; in "dab" -> 2; else -> 3 }
            return calls * 10 + x
        }
    """, 122)

    @Test fun methodsComposeAndDoNotCaptureUserFunctions() = both("""
        fun trim(s: String): String = "local"
        fun contains(s: String, part: String): Bool = false
        fun main(): Int {
            val s = "  Ab🌍  ".trim().lowerAscii()
            assertEq(trim("abc"), "local")
            assert(!contains("x", "x"))
            assert("x" in "x" && s.contains("🌍"))
            assert(s.startsWith("ab") && s.endsWith("🌍"))
            assertEq(s.findFrom("🌍", 1), 2)
            assertEq(s.replaceAll("ab", "c").repeatText(2), "c🌍c🌍")
            assertEq(s.upperAscii().compareText("AB🌍"), 0)
            assertEq(s.countMatches("a"), 1)
            return "20, 22".split(',').map { it.trim().parseInt() }.sum()
        }
    """, 42)

    @Test fun nullableSafeCallsAndModuleAliases() = both("""
        import "std:text" as strings
        global hits = 0
        fun bump(): String { hits++; return "z" }
        fun main(): Int {
            val s: String? = null
            val i = s?.trim()?.find(bump()) ?: -1
            assertEq(hits, 0)
            assertEq(strings.trim(" z ").find("z"), 0)
            assert("a" in "abc")
            return i
        }
    """, -1)

    @Test fun wrongReceiversArgumentsAndUncheckedNullsAreRejected() {
        for (opt in listOf(false, true)) {
            for (expr in listOf("1.trim()", "\"ab\".find(3)", "true in \"abc\"",
                "readlnOrNull() in \"abc\"", "\"a\" in readlnOrNull()", "\"3\".split(',').sum()")) {
                assertFailsWith<IllegalArgumentException>(expr) { VmCompiler(opt).compile("fun main() = $expr") }
            }
        }
    }

    @Test fun searchMatchesCodePointOffsetsAtEveryStart() {
        for (opt in listOf(false, true)) {
            val code = VmCompiler(opt).compile("fun main(): Int = arg(0).findFrom(arg(1), arg(2).parseInt())")
            for (text in listOf("", "🌍aa🌍a", "aaaaab", "ababababa")) {
                val points = text.codePoints().toArray().toList()
                for (part in listOf("", "a", "🌍", "aa", "🌍a", "aaaab", "aba", "bbbbbbbbbb")) {
                    val pattern = part.codePoints().toArray().toList()
                    for (start in 0..points.size) {
                        val expected = (start..points.size - pattern.size).firstOrNull {
                            points.subList(it, it + pattern.size) == pattern
                        } ?: -1
                        val args = listOf(text, part, start.toString())
                        assertEquals(expected, vm.run(code, environment = VmEnvironment(args, 64)), args.toString())
                    }
                }
            }
        }
    }
}
