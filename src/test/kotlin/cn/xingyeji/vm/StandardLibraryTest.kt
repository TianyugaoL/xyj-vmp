package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.test.*

class StandardLibraryTest {
    private val vm = VmMachine(maxSteps = 100_000, stackCapacity = 32)

    private fun both(source: String, verify: (VmProgram) -> Unit) {
        for (optimize in listOf(false, true)) {
            val program = VmCompiler(optimize).compile(source)
            verify(VmProgram.fromByteArray(program.toByteArray()))
        }
    }

    @Test fun typedLibraryBoundariesRejectKnownScalarArguments() {
        for (call in listOf("binarySearch(1, 2)", "startsWith(7, 8)", "endsWith(1, 0)", "csvValid(7)", "csvColumn(2, 3)")) {
            for (optimize in listOf(false, true)) {
                val error = assertFailsWith<IllegalArgumentException>(call) {
                    VmCompiler(optimize).compile("fun main() { val answer = $call; return 0; }")
                }
                assertContains(error.message.orEmpty(), "got Int")
            }
        }
    }

    @Test fun libraryCallsCheckExplicitTypesForDefaultAndQualifiedImports() {
        val cases = listOf(
            Triple("text", """findFrom("a", "a", false)""", "Expected Int, got Bool"),
            Triple("text", """repeatText(1, 2)""", "Expected String, got Int"),
            Triple("text", """split("ab", ",")""", "Expected Int, got String"),
            Triple("text", """join(1, 44)""", "Expected Array, got Int"),
            Triple("csv", "csvParse(123)", "Expected String, got Int"),
            Triple("csv", """csvFormat("one")""", "Expected Array, got String"),
            Triple("array", """slice([1], "0", 1)""", "Expected Int, got String"),
            Triple("array", "sum(7)", "Expected Array, got Int"),
            Triple("deque", """dequeNew("4")""", "Expected Int, got String"),
            Triple("map", "mapSize(7)", "Expected Array, got Int")
        )
        for ((module, call, message) in cases) {
            for (optimize in listOf(false, true)) {
                for (qualified in listOf(false, true)) {
                    val header = if (qualified) "import \"std:$module\" as lib\n" else ""
                    val qualifier = if (qualified) "lib." else ""
                    val source = "${header}fun main() { val result = $qualifier$call; return 0; }"
                    val error = assertFailsWith<IllegalArgumentException>(source) { VmCompiler(optimize).compile(source) }
                    assertContains(error.message.orEmpty(), message, message = source)
                }
            }
        }
    }

    @Test fun numericBoundaries() {
        both("""
            import "std:math";
            fun main(x) {
                assert(min(x, x) == x);
                assert(max(-5, x) >= -5);
                assert(clamp(120, 0, 100) == 100);
                assert(clamp(-3, -1, 8) == -1);
                assert(sign(x) == (x > 0 ? 1 : x < 0 ? -1 : 0));
                assert(abs(-8) == 8 && gcd(-24, 18) == 6);
                assert(gcd(0, 0) == 0 && gcd(-2147483648, 12) == 4);
                assert(pow(0,0) == 1 && pow(-2,5) == -32 && pow(2,31) == -2147483648);
                assert(intSqrt(0) == 0 && intSqrt(24) == 4 && intSqrt(25) == 5);
                assert(intSqrt(2147483647) == 46340);
                return popcount(x);
            }
        """) { program ->
            for (x in listOf(0, 7, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
                assertEquals(x.countOneBits(), vm.run(program, intArrayOf(x)))
            }
        }
    }

    @Test fun arrayTransformsAndSearchUseSignedOrder() {
        both("""
            import "std:array";
            fun main() {
                const a = [5, -1, 0, 5, 2147483647, -2147483648, 5];
                const b = copy(a);
                assert(arrayEquals(a, b));
                sort(b);
                assert(a[0] == 5 && !arrayEquals(a, b));
                assert(b[0] == -2147483648 && b[6] == 2147483647);
                assert(indexOf(a, 5) == 0 && count(b, 5) == 3 && sum(a) == 13);
                assert(binarySearch(b, 5) == 3 && binarySearch(b, 2) == -1);
                reverseInPlace(b);
                assert(b[0] == 2147483647 && b[6] == -2147483648);
                const c = slice(a, 1, 3);
                const d = concat(c, c);
                assert(len(d) == 4 && d[0] == -1 && d[3] == 0);
                fill(c, 9);
                assert(sum(c) == 18 && d[0] == -1);
                free(a); free(b); free(c); free(d);
                const empty = [];
                sort(empty);
                assert(binarySearch(empty, 1) == -1);
                free(empty);
                return;
            }
        """) { program ->
            val session = vm.debug(program)
            assertEquals(0, session.resume().result)
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun splitJoinAndSearchWorkOnUnicodeCodePoints() {
        both("""
            import "std:text";
            import "std:array";
            fun main() {
                const text = "🌍ab🌍🌍中🌍";
                const part = "中🌍";
                const start = "🌍a";
                const empty = "";
                assert(startsWith(text, start) && endsWith(text, part));
                assert(find(text, part) == 5 && contains(text, part));
                assert(find(text, empty) == 0 && find(part, text) == -1);
                const pieces = split(text, '🌍');
                assert(len(pieces) == 5 && len(pieces[0]) == 0 && len(pieces[4]) == 0);
                const result = join(pieces, '🌍');
                assert(arrayEquals(text, result));
                freeParts(pieces);
                free(text); free(part); free(start); free(empty);
                writeln(result);
                free(result);
                return;
            }
        """) { program ->
            val output = mutableListOf<String>()
            val env = VmEnvironment(writeLine = { output.add(it) })
            val session = vm.debug(program, environment = env)
            assertEquals(0, session.resume().result)
            assertEquals(listOf("🌍ab🌍🌍中🌍"), output)
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun integerParsingIsStrictAndFormattingHandlesIntMin() {
        both("""
            import "std:text";
            fun main() {
                const line = readln();
                if (!isInt(line)) {free(line); return 0;}
                const result = toText(parseInt(line));
                writeln(result);
                free(result); free(line);
                return 1;
            }
        """) { program ->
            val inputs = listOf("0", "-0", "+0023", "2147483647", "-2147483648", "2147483648", "-2147483649",
                "99999999999", "3.5", "--1", "+", "-", "", " 1", "1 ", "12z")
            for (input in inputs) {
                val output = mutableListOf<String>()
                val env = VmEnvironment(32, { input }, { output.add(it) })
                val expected = input.toIntOrNull()
                assertEquals(if (expected == null) 0 else 1, vm.run(program, environment = env), input)
                assertEquals(listOfNotNull(expected?.toString()), output, input)
            }
        }
    }

    @Test fun asciiCaseAndTrimReturnIndependentArrays() {
        both("""
            import "std:text";
            fun main() {
                const text = " \tAz中🌍\r\n";
                const clean = trim(text);
                const upper = upperAscii(clean);
                const lower = lowerAscii(clean);
                assert(len(text) == 8 && clean[0] == 'A' && clean[1] == 'z');
                writeln(upper); writeln(lower);
                free(text); free(clean); free(upper); free(lower);
                return;
            }
        """) { program ->
            val out = mutableListOf<String>()
            vm.run(program, environment = VmEnvironment(writeLine = { out.add(it) }))
            assertEquals(listOf("AZ中🌍", "az中🌍"), out)
        }
    }

    @Test fun modulesDeduplicateAndUnusedFunctionsAreRemoved() {
        val source = """
            import "std:text";
            import "std:array";
            import "std:text";
            fun main(){const a = [1, 2]; return sum(a);}
        """
        val compiled = VmCompiler().compileWithSource(source)
        assertEquals(setOf("main", "sum"), compiled.labels.keys)
        assertContains(compiled.sourceFiles, "std:array")
        val assembly = VmDisassembler().disassemble(compiled.program)
        assertEquals(3, vm.run(VmAssembler().assemble(assembly)))
        assertEquals(3, vm.run(VmCompiler(false).compile(source)))
        for (spec in listOf("std:missing", "std:../text", "local.xyj")) {
            assertFailsWith<IllegalArgumentException> {
                VmCompiler().compile("import \"$spec\"; fun main(){return 0;}")
            }
        }
    }

    @Test fun libraryCodeUsesVmLimitsAndFailureLocations() {
        val code = VmCompiler().compileWithSource("""import "std:math"; fun main(){return pow(3, -1);}""")
        val session = vm.debug(code.program)
        assertFailsWith<IllegalStateException> { session.resume() }
        val fault = session.snapshot()
        assertEquals(VmCode.ASSERT, fault.instruction)
        assertEquals("std:math", code.sourceFiles[fault.pc / 2])
        assertEquals(0, fault.stack.last())
        val source = """import "std:array"; fun main(){let a = alloc(10); return copy(a);}"""
        val program = VmCompiler().compile(source)
        assertContains(assertFails { vm.run(program, environment = VmEnvironment(12)) }.message.orEmpty(), "Heap limit")
        assertContains(assertFails { VmMachine(maxSteps = 10).run(program) }.message.orEmpty(), "steps limit")
    }

    @Test fun examplesProcessInputWithoutLeakingArrays() {
        val input = ArrayDeque(List(12) { " a,🌍 , ,b " } + "")
        val output = mutableListOf<String>()
        val session = vm.debug(VmCompiler().compile(File("src/test/fixtures/normalize.xyj")),
            environment = VmEnvironment(40, { input.removeFirstOrNull() }, { output.add(it) }))
        assertEquals(13, session.resume().result)
        assertEquals(List(12) { "A|🌍||B" } + "", output)
        assertEquals(0, session.stats().heapUsed)
    }
}
