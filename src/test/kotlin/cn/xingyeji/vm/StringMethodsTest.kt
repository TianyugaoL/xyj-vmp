package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.*
import cn.xingyeji.vmp.vm.source.sourceUnits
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

    @Test fun iterationDoesNotImportTheTextLibrary() {
        for (binding in listOf("x", "val x", "const i, x", "(i, x)")) {
            val units = sourceUnits("fun main() { for ($binding in [1,2]) { print(x) } }")
            assertEquals(1, units.size, binding)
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

    @Test fun whitespaceAndLineEndingsRetainOnlyTheIntendedFields() = both("""
        fun main(): Int {
            assert(" \t\n\r".isBlank())
            assert("🌍".isNotBlank())
            assertEq(" a \t".trimStart(), "a \t")
            assertEq(" a \t".trimEnd(), " a")
            assertEq(" \t ".words().size, 0)
            assertEq(" \t a  🌍 b \n".words().joinText("::"), "a::🌍::b")
            assertEq("".lines().size, 1)
            assertEq("a\r\nb\rc\n\n".lines().joinText("|"), "a|b|c||")
            assertEq("".words().joinText(","), "")
            val words: Array<String> = " one two three ".words()
            return words.map { it.length }.sum()
        }
    """, 11)

    @Test fun multiCodePointDelimitersAndCopies() = both("""
        fun main(): Int {
            val s = "🌍-a🌍-🌍-b🌍-"
            val pieces: Array<String> = s.splitText("🌍-")
            assertEq(pieces.size, 5)
            assertEq(pieces.joinText("🌍-"), s)
            assertEq("aaaaa".splitText("aa").joinText("|"), "||a")
            assertEq("aaa".findLast("aa"), 1)
            assertEq("🌍a".findLast(""), 2)
            assertEq("abc".findLast("abcd"), -1)
            assertEq("a/b/c".substringBefore("/"), "a")
            assertEq("a/b/c".substringAfter("/"), "b/c")
            assertEq("a/b/c".substringBeforeLast("/"), "a/b")
            assertEq("a/b/c".substringAfterLast("/"), "c")
            assertEq("a/b".substringAfterLast("?"), "a/b")
            assertEq("abc".substringAfter(""), "abc")
            assertEq("ababa".replaceFirst("aba", "🌍"), "🌍ba")
            assertEq("aa".replaceFirst("x", "z"), "aa")
            val copy = s.removePrefix("x")
            copy[0] = 'q'
            assertEq(s[0], '🌍')
            return s.removePrefix("🌍-").removeSuffix("🌍-").length
        }
    """, 6)

    @Test fun paddingReversalAndFallbackParsing() = both("""
        fun main(): Int {
            assertEq("a🌍".padStart(4), "  a🌍")
            assertEq("a🌍".padEnd(3, '🌍'), "a🌍🌍")
            assertEq("abc".padEnd(1), "abc")
            assertEq("abc".padStart(width = 4, fillChar = '0'), "0abc")
            assertEq("🌍ab".reversedText(), "ba🌍")
            assertEq("2147483648".parseIntOr(-7), -7)
            assertEq("-2147483648".parseIntOr(1), -2147483648)
            return "oops".parseIntOr(20) + "+22".parseIntOr(0)
        }
    """, 42)

    @Test fun invalidDelimitersSizesAndTypesFailPredictably() {
        for (opt in listOf(false, true)) {
            for (expr in listOf("splitText(\"\")", "padStart(-1)", "padEnd(-1)", "replaceFirst(\"\", \"x\")")) {
                val code = VmCompiler(opt).compile("fun main(): Int = len(\"abc\".$expr)")
                assertFailsWith<IllegalStateException>(expr) { vm.run(code) }
            }
            for (expr in listOf("[1].joinText(\",\")", "\"s\".splitText(2)", "\"42\".parseIntOr(true)")) {
                assertFailsWith<IllegalArgumentException>(expr) { VmCompiler(opt).compile("fun main() = $expr") }
            }
        }
    }
}
