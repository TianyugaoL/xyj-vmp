package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.random.Random
import kotlin.test.*

class OptimizerTest {
    @Test fun numericMethodsPreserveConversionRulesAndCheckTypes() {
        for (compiler in listOf(plain, fast)) {
            for ((expr, expected) in mapOf(
                "255.toByte()" to -1, "32768.toShort()" to -32768, "(-1).toUShort()" to 65535,
                "3.75.toInt()" to 3, "(-3.75).toLong().toInt()" to -3,
                "4000000000L.toInt()" to 4000000000L.toInt(),
                "42.toLong().toFloat().toInt()" to 42, "42.toFloat().toInt()" to 42,
                "(0.0 / 0.0).toInt()" to 0, "1.toInt().toInt()" to 1
            )) {
                val code = compiler.compile("fun main(): Int = $expr")
                assertEquals(expected, vm.run(VmProgram.fromByteArray(code.toByteArray())), expr)
            }
            for (expr in listOf("1L.toShort()", "2.5.toByte()", "3.toFloat(1)", "true.toInt()")) {
                assertFailsWith<IllegalArgumentException>(expr) { compiler.compile("fun main(): Int = $expr") }
            }
        }
        val constant = fast.compile("fun main(): Int = 255.toByte()")
        assertFalse("I2B" in VmDisassembler().disassemble(constant))
    }

    @Test fun narrowLoopHelperInlinesAndReducesExecutionSteps() {
        val source = """
            fun narrow(n: Int): Int = n.toByte()
            fun main(n: Int): Int {
                var total = 0
                for (i in 0 ..< n) { total += narrow(i) }
                return total
            }
        """
        val baseline = vm.debug(plain.compile(source), intArrayOf(256))
        val optimized = fast.compile(source)
        val listing = VmDisassembler().disassemble(optimized)
        assertContains(listing, "I2B")
        assertFalse("CALL" in listing)
        val session = vm.debug(optimized, intArrayOf(256))
        assertEquals(-128, baseline.finish())
        assertEquals(-128, session.finish())
        assertTrue(session.stats().steps < baseline.stats().steps)
    }

    @Test fun narrowingUsesSingleInstructionsWithoutLosingEffectsOrUnsignedShifts() {
        val cases = mapOf(
            "(n << 24) >> 24" to "I2B", "(n << 48) >> 16" to "I2S",
            "n & 65535" to "I2C", "n.toByte().toByte()" to "I2B",
            "(n << 24) >>> 24" to "USHR", "(n << 24) >> 16" to "SHR"
        )
        for ((expr, op) in cases) {
            val source = "fun main(n: Int): Int = $expr"
            val original = plain.compile(source)
            val packed = VmProgram.fromByteArray(fast.compile(source).toByteArray())
            packed.verifyReferences(1, true)
            val listing = VmDisassembler().disassemble(packed)
            assertEquals(1, listing.lines().count { it.endsWith(op) }, listing)
            for (n in listOf(Int.MIN_VALUE, -65537, -32768, -129, -1, 0, 128, 255, 32768, 65535, Int.MAX_VALUE)) {
                val args = intArrayOf(n)
                assertEquals(vm.run(original, args), vm.run(packed, args), expr)
            }
        }
        val source = """
            global calls = 0
            fun next(n: Int): Int { calls += 1; return n }
            fun main(n: Int): Int = ((next(n) << 24) >> 24) + calls
        """.trimIndent()
        for (compiler in listOf(plain, fast)) {
            assertEquals(0, vm.run(compiler.compile(source), intArrayOf(255)))
        }
    }

    @Test fun classFieldsRespectMutabilityAndModuleBoundaries() {
        val root = kotlin.io.path.createTempDirectory("xyj-classes").toFile()
        try {
            root.resolve("model.xyj").writeText("""
                class Counter<T>(val key: T, var count: Int,)
                class Group(val item: Counter<Int>)
                fun create() = Group(Counter(7, 1))
            """.trimIndent())
            val entry = root.resolve("main.xyj")
            for (compiler in listOf(plain, fast)) {
                entry.writeText("""
                    import model
                    fun main() {
                        val group: model.Group = model.create()
                        group.item.count += 34
                        return group.item.key + group.item.count
                    }
                """.trimIndent())
                val program = compiler.compile(entry)
                assertEquals(42, vm.run(VmProgram.fromByteArray(program.toByteArray())))
                for (assignment in listOf("item.key = 1", "item.key++", "item = model.Counter(2, 3)")) {
                    entry.writeText("import model\nfun main() { val g = model.create(); g.$assignment; return 0 }")
                    assertContains(assertFails { compiler.compile(entry) }.message.orEmpty(), "val field")
                }
                assertFails { compiler.compile("class Bad(x: Int)\nfun main() = 0") }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun signedImmediateArithmeticMatchesPlainExpressionsAndPreservesCalls() {
        for ((symbol, opcode) in listOf("+" to "ADDI", "-" to "SUBI", "*" to "MULI")) {
            for (constant in listOf(-65, -3, 63, 64, Int.MAX_VALUE)) {
                val source = "fun main(n) { return n $symbol ($constant) }"
                val original = plain.compile(source)
                val packed = VmProgram.fromByteArray(fast.compile(source).toByteArray())
                assertContains(VmDisassembler().disassemble(packed), "$opcode $constant")
                assertEquals(1, packed.verifyReferences(1, true).maxFrameStack)
                for (n in listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE)) {
                    val args = intArrayOf(n)
                    assertEquals(vm.run(original, args), VmMachine(10, 1).run(packed, args))
                }
            }
        }
        val effect = """
            global calls = 0
            fun next(n) { calls += 1; return n }
            fun main(n) { return next(n) * 0 + calls }
        """.trimIndent()
        for (compiler in listOf(plain, fast)) {
            assertEquals(1, vm.run(compiler.compile(effect), intArrayOf(7)))
        }
    }

    @Test fun unitLocalUpdatesWrapAndOnlyFuseMatchingSlots() {
        for ((update, op) in listOf("n++" to "INC", "n -= -1" to "INC", "n--" to "DEC", "n += -1" to "DEC")) {
            val source = "fun main(n) { $update; return n }"
            val original = plain.compile(source)
            val optimized = fast.compile(source)
            assertEquals("0: $op 0\n2: LOAD 0\n4: RET", VmDisassembler().disassemble(optimized))
            // The unoptimized negative literal also emits NEG.
            val removed = if (update.endsWith("-1")) 4 else 3
            assertEquals(removed, (original.size - optimized.size) / 2, update)
            val packed = VmProgram.fromByteArray(optimized.toByteArray())
            packed.verifyReferences(1, true)
            for (n in listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE)) {
                val args = intArrayOf(n)
                val expected = if (op == "INC") n + 1 else n - 1
                assertEquals(expected, vm.run(original, args))
                val running = vm.debug(packed, args)
                val stepping = vm.debug(optimized, args)
                assertEquals(expected, running.finish())
                assertEquals(expected, stepping.step().locals[0])
                assertEquals(stepping.resume(), running.snapshot())
                assertEquals(stepping.stats(), running.stats())
            }
        }
        for (compiler in listOf(plain, fast)) {
            val source = "fun main(a,b) { b = a + 1; a += b; return a + b }"
            assertEquals(11, vm.run(compiler.compile(source), intArrayOf(3, 10)))
        }
    }

    @Test fun signedComparisonBranchesPreserveResultsAtIntegerLimits() {
        val jumps = mapOf("==" to "JNE", "!=" to "JEQ", "<" to "JGE",
            "<=" to "JGT", ">" to "JLE", ">=" to "JLT")
        val values = listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)
        for ((op, jump) in jumps) {
            val source = "fun main(a,b){ if(a $op b){return 7;} return 3; }"
            val before = plain.compile(source)
            val after = fast.compile(source)
            val packed = VmProgram.fromByteArray(after.toByteArray())
            assertEquals(before.size - 2, after.size)
            assertContains(VmDisassembler().disassemble(packed), "$jump 10")
            assertEquals(after.verifyStack(), packed.verifyReferences(2, true))
            val boolean = fast.compile("fun main(a,b){return a $op b;}")
            for (a in values) for (b in values) {
                val args = intArrayOf(a, b)
                val expected = vm.run(before, args)
                assertEquals(expected, vm.run(packed, args), "$a $op $b")
                assertEquals(if (expected == 7) 1 else 0, vm.run(boolean, args))
            }
        }
    }

    @Test fun fieldOpcodesPreserveNestedUpdatesAndEvaluateIndicesOnce() {
        val source = """
            struct Box<T> { value: T }
            struct Row { id: Int, box: Box<Int> }
            global calls = 0
            fun index() { calls += 1; return 0 }
            fun delta() = 2
            fun main() {
                val rows = [Row(0, Box(39))]
                rows[index()].box.value += delta()
                rows[0].id = calls
                return rows[0].box.value + rows[0].id
            }
        """.trimIndent()
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            val asm = VmDisassembler().disassemble(code)
            assertEquals(optimize, "GETFIELD" in asm)
            assertEquals(optimize, "SETFIELD" in asm)
            assertContains(asm, "AGET")
            assertEquals(code.words, VmAssembler().assemble(asm).words)
            val packed = VmProgram.fromByteArray(code.toByteArray())
            assertEquals(code.verifyStack(), packed.verifyReferences(requireAssignment = true))
            val machine = VmMachine(1000, 64)
            val fast = machine.debug(packed)
            val debug = machine.debug(code)
            assertEquals(42, fast.finish())
            assertEquals(debug.resume(), fast.snapshot())
            assertEquals(debug.stats(), fast.stats())
        }
    }

    @Test fun bothOptimizationLevelsProvideEnoughSlotsForWideFunctionsAndClosures() {
        for (compiler in listOf(plain, fast)) {
            for (source in listOf("examples/main.xyj", "examples/ledger/main.xyj")) {
                val code = compiler.compile(File(source))
                val binary = VmProgram.fromByteArray(code.toByteArray())
                assertEquals(code.verifyStack(), code.verifyLocals())
                assertEquals(binary.verifyStack(), binary.verifyLocals())
                assertEquals(code.verifyStack(), code.verifyLocals(0, requireAssignment = true))
                assertEquals(binary.verifyStack(), binary.verifyLocals(0, requireAssignment = true))
                assertEquals(code.verifyStack(), code.verifyReferences(requireAssignment = true))
                assertEquals(binary.verifyStack(), binary.verifyReferences(requireAssignment = true))
            }
        }
    }

    @Test fun repeatedCompilationsIsolateAliasesAndReloadLocalModules() {
        val dir = kotlin.io.path.createTempDirectory("xyj-imports").toFile()
        try {
            val file = dir.resolve("main.xyj")
            val local = dir.resolve("numbers.xyj")
            for (compiler in listOf(plain, fast)) {
                for ((index, alias) in listOf("mathA", "mathB", "mathA").withIndex()) {
                    local.writeText("fun value() = ${40 + index}")
                    file.writeText("""
                        import "std:math" as $alias
                        import numbers
                        fun main() = $alias.max(numbers.value(), 0)
                    """.trimIndent())
                    val assembly = compiler.compileWithSource(file, debug = true)
                    assertEquals(40 + index, vm.run(assembly.program))
                    assertEquals(local.readText(), assembly.sources["numbers.xyj"])
                    assertContains(assembly.sources.getValue("std:math"), "fun max")
                    assertEquals(42, vm.run(compiler.compile("fun main() = max(42, 0)")))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun booleanDefaultsPreserveTheirExpressionType() {
        for (compiler in listOf(plain, fast)) {
            val source = "fun f(flag = 1 < 2) = flag ? 42 : 0; fun main() = f() + f(false);"
            assertEquals(42, vm.run(compiler.compile(source)))
            assertFailsWith<IllegalArgumentException> {
                compiler.compile("fun f(flag = 1 < 2) = flag + 1; fun main() = f();")
            }
        }
    }

    @Test fun nestedClosuresPreferCapturedLocalsAndAllowTrailingCommas() {
        val source = """
            fun x() = 0
            fun main() {
                val x = 41
                val get = { -> { -> x } }
                val add: (Int) -> Int = { it + get()() }
                return add(1,)
            }
        """
        for (compiler in listOf(plain, fast)) {
            assertEquals(42, vm.run(compiler.compile(source)))
            assertFailsWith<IllegalArgumentException> {
                compiler.compile("fun main() { val f = { -> 42 }; return f(,) }")
            }
        }
    }

    @Test fun membershipEvaluatesOperandsOnceAndWorksInGuardsAndWhenArms() {
        val source = """
            val OK = 3 in 1..<4 && 0 !in 3 downTo 1
            var order = 0
            fun mark(n: Int) { order = order * 10 + n; return n }
            fun values() { order++; return arrayOf("A", "🌍") }
            fun band(n: Int, limit: Int) = when (n) {
                !in 0 until limit -> -1
                in 3 downTo 1 -> 1
                in arrayOf(4, 5) -> 2
                else -> 0
            }
            fun main() {
                assert(OK)
                assert(mark(1) !in mark(2)..mark(3))
                assertEq(123, order)
                assert(true || mark(4) in 0..mark(5))
                assert("🌍" in values())
                assertEq(124, order)
                assert(1 + 2 in 2 - 1..<2 * 2 && 0 !in 2..1)
                assert(-2147483648 in -2147483648..2147483647)
                assert(2147483647 in 2147483647 downTo -2147483648)
                assert(-2147483648 !in -2147483648 until -2147483648)
                assert(1 !in 0 downTo 2)
                assert(1 in "A🌍".indices && -1 !in "A🌍".indices && 2 !in "A🌍".indices)
                assert('🌍' in "A🌍" && 'A' !in "")
                assert(4000000000L in arrayOf(3L, 4000000000L))
                assert(0.0 in arrayOf(-0.0) && (0.0 / 0.0) !in arrayOf(0.0 / 0.0))
                val empty: Array<Int> = arrayOf()
                assert(0 !in empty && 0 !in empty.indices)
                assertEq(-1, band(6, 6))
                assertEq(1, band(3, 6))
                assertEq(2, band(5, 6))
                assertEq(0, band(0, 6))
                val input = false
                assert(!input)
                return arrayOf(40, 42, 50).filter { it in 41..49 }.sum()
            }
        """
        for (compiler in listOf(plain, fast)) {
            val code = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            code.verifyStack()
            val fastSession = vm.debug(code)
            val debugger = vm.debug(code)
            assertEquals(42, fastSession.finish())
            assertEquals(debugger.resume(), fastSession.snapshot())
            assertEquals(debugger.stats(), fastSession.stats())
            assertEquals(0, fastSession.stats().heapUsed)
            for (bad in listOf("true in 1..3", "1 in false..3", "1 in 0 until true", "2 in 1",
                "1 in arrayOf(true)", "false in \"hello\".indices", "2 in 1..", "2 in 1..4 step 2")) {
                assertFailsWith<IllegalArgumentException>(bad) { compiler.compile("fun main() = $bad") }
            }
        }
    }

    @Test fun ledgerReadsMultilineCsvAndExportsOnlyValidatedRecords() {
        val entry = File("examples/ledger/main.xyj")
        for (compiler in listOf(plain, fast)) {
            val bytes = compiler.compile(entry).toByteArray()
            assertEquals(3, VmProgram.inspect(bytes).version)
            val code = VmProgram.fromByteArray(bytes)
            code.verifyStack()
            fun run(lines: List<String>, expected: Int, month: String = "2026-05"): List<String> {
                val input = ArrayDeque(lines)
                val output = mutableListOf<String>()
                val env = VmEnvironment(listOf(month), 4096, { input.removeFirstOrNull() }, { output.add(it) })
                val session = VmMachine(2_000_000).debug(code, environment = env)
                assertEquals(expected, session.finish())
                assertEquals(0, session.stats().heapUsed)
                return output
            }
            val sample = entry.resolveSibling("transactions.csv").readLines()
            assertEquals(listOf(
                "type,category,transactions,income,expense,net",
                "category,Salary,1,5200.00,0.00,5200.00",
                "category,\"Food, groceries\",2,2.10,82.35,-80.25",
                "category,Transit,2,0.00,24.50,-24.50",
                "total,,5,5202.10,106.85,5095.25"
            ), run(sample, 5))
            val rows = listOf("amount,category,date,note", "-0.01,餐饮,2026-05-02,\"line", "two\"")
            assertEquals("category,餐饮,1,0.00,0.01,-0.01", run(rows, 1)[1])
            assertEquals("total,,0,0.00,0.00,0.00", run(rows, 0, "2026-06").last())
            assertEquals(listOf("Record 3: invalid amount"), run(rows + "1.005,B,2026-05-02,bad", -1))
            assertEquals(listOf("Record 3: invalid date"), run(rows + "1,B,2026-02-29,bad", -1))
            assertEquals(listOf("Record 3: missing category"), run(rows + "1, ,2026-05-02,bad", -1))
            assertEquals(listOf("Record 3: invalid CSV or wrong column count"), run(rows + "bad", -1))
        }
    }

    @Test fun countWithoutPredicateUsesOnlyLengthInstructions() {
        for (compiler in listOf(plain, fast)) {
            for ((value, property) in listOf("\"abc\"" to "length", "arrayOf(1, 2)" to "size")) {
                val direct = compiler.compile("fun main() = $value.$property")
                val count = compiler.compile("fun main() = $value.count()")
                assertEquals(direct.words, count.words)
            }
            assertEquals(2, vm.run(compiler.compile("fun main() = arrayOf(1, 2, 3).count() { it > 1 }")))
        }
    }

    @Test fun filteringPreservesOrderTypesAndSingleEvaluationInPackedPrograms() {
        val source = """
            import "std:functional" as seq
            var calls = 0
            struct Entry { name: String, score: Int }
            fun keep(entry: Entry): Bool {
                calls++
                return entry.score >= 10
            }
            fun main() {
                val data = arrayOf(Entry("A", 10), Entry("B", 9), Entry("C", 30))
                val passing = data.filter(keep)
                assertEq(3, calls)
                assertEq(2, passing.count())
                assertEq("A", passing[0].name)
                assertEq("C", passing[1].name)
                assertEq(2, data.count { it.score >= 10 })
                assertEq(2, data.count() { it.score >= 10 })
                assertEq(2, seq.countWhere(data, keep))
                assertEq(6, calls)
                val empty: Array<Int> = arrayOf()
                assert(empty.filter { it > 0 }.isEmpty())
                assertEq(0, empty.sumOf { 1 / it })
                assertEq(0, empty.count { it == 0 })
                val original = arrayOf(1, 2, 1)
                val copy = original.filter { true }
                copy[0] = 10
                assertEq(2, count(original, 1))
                assertArrayEq(arrayOf(1, 3, 3), original.mapIndexed { i, n -> i + n })
                return passing.sumOf { it.score } + passing.count()
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            program.verifyStack()
            val normal = vm.debug(program)
            val stepped = vm.debug(program)
            assertEquals(42, normal.finish())
            assertEquals(stepped.resume(), normal.snapshot())
            assertEquals(stepped.stats(), normal.stats())
            assertEquals(0, normal.stats().heapUsed)
            for (invalid in listOf("filter { it }", "count { 1 }", "sumOf { true }", "isEmpty(1)", "mapIndexed { it }")) {
                assertFailsWith<IllegalArgumentException>(invalid) {
                    compiler.compile("fun main() { val bad = arrayOf(1).$invalid }")
                }
            }
        }
    }

    @Test fun arrayExtensionsBindOnceAndKeepLocalFunctionsIndependent() {
        val source = """
            var calls = 0
            fun source() {
                calls++
                return arrayOf(1, 2, 3)
            }
            fun map(x: Int) = x + 1
            fun main() {
                val items = source().map { map(it) }.map { it * 2 }
                assertEq(1, calls)
                assert(items.any { it == 4 })
                assert(items.all { it >= 4 })
                assertEq(18, items.sum())
                return items.fold(24) { acc, item -> acc + item }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val code = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            code.verifyStack()
            assertEquals(42, vm.run(code))
            for (invalid in listOf("arrayOf(true).sum()", "arrayOf(1).all { it + 1 }", "arrayOf(1).map()")) {
                assertFailsWith<IllegalArgumentException>(invalid) {
                    compiler.compile("fun main() { val result = $invalid }")
                }
            }
        }
    }

    @Test fun automaticTypingAndRangesWorkInPackedPrograms() {
        val source = """
            var calls = 0
            fun values() {
                calls++
                return [10, 20, 30]
            }
            fun main() {
                val numbers = map(values()) { it + 1 }
                var total = 0
                for (i in numbers.indices step 2) { total += numbers[i] }
                for (i in values().indices) { total += i }
                for (i in 5 downTo 1 step 2) { total -= i }
                for (i in 0 until 4) { total += i }
                for (i in 0 until 0) { total++ }
                for (i in 0 downTo 1) { total++ }
                for (i in -2147483648 downTo -2147483648) { total++ }
                for (i in "A🌍".indices) { total++ }
                return total + calls
            }
        """
        for (compiler in listOf(plain, fast)) {
            val code = compiler.compile(source)
            val bytes = code.toByteArray()
            assertEquals(3, VmProgram.inspect(bytes).version)
            val packed = VmProgram.fromByteArray(bytes)
            assertEquals(code.verifyStack(), packed.verifyStack())
            assertEquals(47, vm.run(packed))
            for (loop in listOf("5 downTo 1 step -1", "0 until 3 step 0", "[1].indices step -2")) {
                val invalid = compiler.compile("fun main() { for (i in $loop) {} return 0 }")
                assertFailsWith<IllegalStateException> { vm.run(invalid) }
            }
            assertFailsWith<IllegalArgumentException> { compiler.compile("fun main() { var n = 1; n = false; return n }") }
            assertFailsWith<IllegalArgumentException> { compiler.compile("strict; fun main() = 0") }
            assertFailsWith<IllegalArgumentException> { compiler.compile("fn main() = 0") }
        }
    }

    @Test fun defaultPrintingUsesExpressionResultsIncludingForwardReferences() {
        val source = """
            fun main() {
                println(greet("Ada"))
                println(toText(42))
                println(contains("abc", "b"))
                println(map(arrayOf(1, 2), twice).size)
                return 0
            }
            fun greet(name: String) = "Hi " + name
            fun twice(n: Int) = n * 2
        """
        for (compiler in listOf(plain, fast)) {
            val lines = mutableListOf<String>()
            val code = compiler.compile(source)
            assertEquals(0, vm.run(code, environment = VmEnvironment(writeLine = lines::add)))
            assertEquals(listOf("Hi Ada", "42", "true", "2"), lines)
        }
    }

    @Test fun defaultFunctionsWorkWithoutDirectivesAndRespectUserDeclarations() {
        val source = """
            fun abs(n: Int) = 99
            fun main() {
                val numbers = arrayOf(1, 2, 3, 4)
                val squares = map(numbers) { it * it }
                assert(any(squares) { it == 16 })
                assert(all(numbers) { it > 0 })
                assert(abs(1) == 99)
                assert(gcd(-6, -9) == 3)
                assert(sum(squares) == 30)
                return fold(squares, 12) { acc, x -> acc + x }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            assertEquals(42, vm.run(program))
            val alias = """import "std:math" as m
                fun main() = m.max(1, 2) + max(40, 3)"""
            assertEquals(42, vm.run(compiler.compile(alias)))
            val shadow = "fun sum(n: Int) = n + 1\nfun main() = sum(41)"
            val custom = compiler.compile(shadow)
            assertEquals(42, vm.run(custom))
            assertEquals(setOf("sum", "main"), custom.functions.map { it.name }.toSet())
            val local = "fun main() { val abs = { n: Int -> n + 2 }; return abs(40) }"
            assertEquals(42, vm.run(compiler.compile(local)))
            assertFailsWith<IllegalArgumentException> { compiler.compile("fun main() = _mapSlot(1, 2, 3)") }
        }
    }

    @Test fun defaultLibraryDependenciesStaySeparateFromUserFunctions() {
        val source = """
            fun slice(a, b, c) = 0
            fun main() {
                val m = mapNew()
                mapPut(m, 7, 42)
                println(upperAscii(trim("  hi  ")))
                println(true)
                println(2L)
                println(1.5)
                println()
                return mapGet(m, 7, 0)
            }
        """
        for (compiler in listOf(plain, fast)) {
            val lines = mutableListOf<String>()
            val code = compiler.compile(source)
            assertEquals(42, vm.run(code, environment = VmEnvironment(writeLine = lines::add)))
            assertEquals(listOf("HI", "true", "2", "1.5", ""), lines)
            val std = compiler.compile("fun main() = max(1, abs(-42))")
            assertEquals(42, vm.run(std))
        }
    }

    @Test fun functionalCallsInferGenericInputsBeforeTypingTrailingLambdas() {
        val source = """
            import "std:functional" as seq
            fun main() {
                val squares = seq.map([1, 2, 3]) { it * it }
                val rows = seq.map(squares) { [it, it * 2] }
                return seq.fold(rows, 0) { sum, row -> sum + row[0] + row[1] }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val code = compiler.compile(source)
            code.verifyStack()
            assertEquals(42, vm.run(code))
        }
    }

    @Test fun bracedLambdasReuseClosureBytecodeAndInferTrailingParameters() {
        val classic = "fun main() { const a = tabulate(3, lambda(x: Int) => x + 40); return a[len(a)-1]; }"
        val modern = "fun main() { val a = tabulate(3) { it + 40 }; return a[a.size-1] }"
        val nested = """
            fun apply<T,R>(value: T, f: Fn<T,R>): R = f(value)
            fun call(f: Fn<Int>) = f()
            fun main() {
                val base = 10
                val add: Fn<Int,Int,Int> = { a, b -> a + b }
                val times = { n: Int -> { x: Int -> n * x } }
                val grid = tabulate(2) { i -> tabulate(3) { j -> base * i + j } }
                val n = apply(grid[1][2]) { it + 2 }
                return call { add(times(2)(n), n) }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(modern)
            assertContentEquals(compiler.compile(classic).toByteArray(), program.toByteArray())
            assertEquals(42, vm.run(program))
            val code = compiler.compile(nested)
            code.verifyStack()
            assertEquals(42, vm.run(code))
            val squares = compiler.compile(File("src/test/fixtures/squares.xyj"))
            squares.verifyStack()
            assertEquals(16, vm.run(squares))
        }
    }

    @Test fun lengthsAreReadOnlyButStructFieldsKeepTheirMeaning() {
        val source = """
            struct Shape { size: Int, length: Int }
            fun main() {
                val s = Shape(1, 30)
                s.size++
                s.length += 5
                return s.size + s.length + "A🌍".length + tabulate(3) { it }.size
            }
        """
        for (compiler in listOf(plain, fast)) {
            assertEquals(42, vm.run(compiler.compile(source)))
            for ((statement, reason) in listOf(
                "val x = [1]; x.size++" to "read-only",
                "val x = \"x\"; x.length = 0" to "read-only",
                "val f = { x -> x }" to "Cannot infer lambda parameter",
                "val f: Fn<Int,Int> = { true }" to "Expected Fn",
                "val xs = [1]; val s = f\"\$xs\"" to "Cannot interpolate",
                "val s = f\"\${1 + 2" to "Unterminated template expression"
            )) {
                val error = assertFailsWith<IllegalArgumentException>(statement) {
                    compiler.compile("fun main() { $statement\nreturn 0 }")
                }
                assertContains(error.message.orEmpty(), reason)
            }
        }
    }

    @Test fun whenEvaluatesTheSubjectOnceAndStopsAtTheFirstMatch() {
        val source = """
            var calls = 0
            fun count(n: Int) {
                calls++
                return n
            }
            fun main(n: Int) {
                val negative = 50
                val value = when (count(n)) {
                    0, count(1), count(2) -> 10
                    -1 -> 20
                    in 2..4, in 6..<8 -> 30
                    in 4..6 -> 40
                    else -> when {
                        (n < 0) -> negative
                        (n > 0) -> 60
                        else -> 1 / 0
                    }
                }
                return calls * 100 + value
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            val expected = listOf(350, 320, 110, 210, 310, 330, 330, 340, 330, 330, 360)
            assertEquals(expected, (-2..8).map { vm.run(program, intArrayOf(it)) })
            val ratings = compiler.compile(File("src/test/fixtures/ratings.xyj"))
            ratings.verifyStack()
            assertEquals(9, vm.run(VmProgram.fromByteArray(ratings.toByteArray())))
        }
    }

    @Test fun whenWorksInDefaultsAndSupportsTypedResultsAndLegacyNames() {
        val source = """
            enum Mode { Low, High }
            fun when(x: Int) = x + 1
            fun value(n: Int, m: Mode = when (n) { 1, 2 -> Mode.High; else -> Mode.Low }) =
                when (m) { Mode.Low -> 0; else -> when(40) }
            fun main() {
                val values: Array<Int> = when ("a" + "b") {
                    "ab" -> [value(2), value(3)]
                    else -> []
                }
                return values[0] + values[1] + when (42L) { 42L -> 1; else -> 1 / 0 }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            assertEquals(42, vm.run(program))
            assertEquals(42, vm.run(compiler.compile("fun main(n) = when (n) { 0 -> 42; else -> n };")))
        }
    }

    @Test fun whenRejectsMissingFallbackBadRangesAndTypeMismatches() {
        val invalid = listOf(
            "when (1) { 1 -> 2 }" to "Expected 'else'",
            "when { else -> 1; true -> 2 }" to "else must be the last",
            "when { 1 -> 1; else -> 2 }" to "Expected Bool",
            "when (1) { false -> 1; else -> 2 }" to "Expected Int",
            "when (1) { in 2..<2 -> 1; else -> 2 }" to "Empty when range",
            "when (1) { in 2 -> 1; else -> 2 }" to "Expected '..'",
            "when (1) { 1 -> 1; else -> false }" to "Expected Int",
            "when (1) { 1 : 2; else -> 0 }" to "Expected '->'"
        )
        for (compiler in listOf(plain, fast)) for ((source, expected) in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(source) {
                compiler.compile("fun main() = $source")
            }
            assertContains(error.message.orEmpty(), expected)
        }
    }

    @Test fun kotlinStyleDeclarationsAndExpressionsKeepTheOriginalBytecode() {
        val classic = """
            const PASS = 60;
            fun bonus(score: Int) = score >= PASS ? 10 : 0;
            fun main() {
                const scores = [75, 42, 91, 60];
                let total = 0;
                for (const score in scores) { total += bonus(score); }
                return total;
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(File("src/test/fixtures/bonuses.xyj"))
            assertContentEquals(compiler.compile(classic).toByteArray(), program.toByteArray())
            assertEquals(30, vm.run(program))
            assertEquals(42, vm.run(compiler.compile("fun main() = 42")))
            assertEquals(2, vm.run(compiler.compile("fun main(){return 2}")))
        }
    }

    @Test fun multilineDeclarationsAndIfExpressionsKeepEvaluationOrder() {
        val source = """
            val BASE = 10
                + 10
            var calls = 0
            fun twice(x: Int): Int {
                calls++
                return
                    x * 2
            }
            fun main() {
                val values: Array<Int> = if (true) [BASE, 1] else []
                var result = 0
                for ((i, x) in values) {
                    if (i == 0) { continue }
                    result += if (false) 1 / 0 else if (x == 1) twice(BASE) else twice(0)
                }
                for (var i = 0; i < 1; i++) { result++ }
                return result + calls
            }
        """
        for (compiler in listOf(plain, fast)) {
            val code = compiler.compile(source)
            code.verifyStack()
            assertEquals(42, vm.run(code))
            val range = "fun main() { var n = 0; for (i in 1..5 step 2) { n += i } return n }"
            assertEquals(9, vm.run(compiler.compile(range)))
            val oldNames = "fun next(val) = val + 1; fun main() { let var = 41; return next(var); }"
            assertEquals(42, vm.run(compiler.compile(oldNames)))
            val single = "fun main() { var total = 0; for (i, n in [10, 31]) { total += i + n } return total }"
            assertEquals(42, vm.run(compiler.compile(single)))
            val legacy = "fun main(){let n=0;for(let in in 1..2){n+=in;}return n;}"
            assertEquals(3, vm.run(compiler.compile(legacy)))
        }
    }

    @Test fun newSyntaxPreservesOwnershipAndRejectsAmbiguousStatements() {
        val invalid = listOf(
            "fun main(){val x = 1\nx++\nreturn x}" to "constant",
            "fun main(){for (i in 0..<5) {i++} return 0}" to "constant",
            "fun main(){for ((i, x) in 1..3) {} return 0}" to "Indexed iteration",
            "fun main(){using x = [1]\nreturn x}" to "using frees",
            "fun main(){var x = 1 return x}" to "Expected ';'",
            "fun main() = if (true) 42" to "Expected 'else'",
            "fun main() = if (true) 42 else false" to "Expected",
            "fun main(){for(var i = 0\ni < 5; i++) {} return 0}" to "Expected ';'"
        )
        for (compiler in listOf(plain, fast)) for ((source, reason) in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(source) { compiler.compile(source) }
            assertContains(error.message.orEmpty(), reason)
        }
    }

    @Test fun moduleAliasesAndVisibilityRecognizeKotlinStyleDeclarations() {
        val dir = kotlin.io.path.createTempDirectory("vms-functions").toFile()
        try {
            val main = dir.resolve("main.xyj")
            val library = dir.resolve("numbers.xyj")
            library.writeText("private val BASE = 20\npublic fun twice(x: Int) = (x + BASE) * 2")
            main.writeText("import \"numbers.xyj\" as math\nfun main() = math.twice(1)")
            for (compiler in listOf(plain, fast)) assertEquals(42, vm.run(compiler.compile(main)))
            main.writeText("import \"numbers.xyj\" as math\nfun main() = math.BASE")
            assertContains(assertFailsWith<IllegalArgumentException> { fast.compile(main) }.message.orEmpty(), "Private")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun functionTableRelocatesRecursiveDefaultsAndClosures() {
        val source = """
            fun main(): Int {
                let offset = 2;
                let add = lambda(n: Int) => n + offset;
                return add(sum(4));
            }
            fun sum(n: Int, acc: Int = n): Int = n == 0 ? acc : sum(n - 1, acc + n);
            fun unused(x: Int) = x;
        """
        for (mode in listOf(false, true)) {
            val assembly = VmCompiler(mode).compileWithSource(source)
            val program = assembly.program
            val table = program.functions.associateBy { it.name }
            assertEquals(!mode, "unused" in table)
            assertEquals(2, table.getValue("main").maxLocals)
            for (arity in 1..2) {
                val entry = table.getValue("sum@$arity")
                assertEquals(arity, entry.argumentSlots)
                assertEquals(2, entry.maxLocals)
                assertEquals("Int", entry.returnType)
                assertEquals(assembly.labels[entry.name], entry.entryPc)
                assertNotEquals(assembly.labels["sum"], entry.entryPc)
            }
            val closure = program.functions.single { it.kind == VmFunction.Kind.CLOSURE }
            assertEquals(listOf("Int"), closure.parameterTypes)
            assertEquals("Int", closure.returnType)
            assertEquals(2, closure.argumentSlots)
            val entries = program.functions.filter { it.kind != VmFunction.Kind.MAIN }
            assertEquals((0 until program.size step 2).filter { program[it] == VmCode.ENTER.code },
                entries.map { it.entryPc })
            for (entry in entries) assertEquals(entry.argumentSlots, program[entry.entryPc + 1])
            assertTrue(program.verifyStack().maxFrameStack > 0)
            assertEquals(program.verifyStack(), program.verifyLocals(0, requireAssignment = true))
            assertEquals(program.verifyStack(), program.verifyReferences(requireAssignment = true))
            assertEquals(16, vm.run(program))
            val binary = VmProgram.fromByteArray(program.toByteArray())
            assertTrue(binary.functions.isEmpty())
            assertEquals(program.words, binary.words)
            assertEquals(program.verifyStack(), binary.verifyStack())
            assertEquals(16, vm.run(binary))
        }
    }

    @Test fun indirectVerificationVisitsEveryMatchingEntryAndChecksArity() {
        val source = """
            fun main() {
                let grid = tabulate(2, lambda(i: Int) => tabulate(2, lambda(j: Int) => i + j));
                let f: Fn<Int, Int> = twice;
                return f(grid[1][1]) + f(19);
            }
            fun twice(x: Int) = x * 2;
        """
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile(source)
            assertEquals(3, program.functions.count { it.kind == VmFunction.Kind.CLOSURE })
            assertEquals(4, program.functions.single { it.kind == VmFunction.Kind.HELPER }.maxLocals)
            assertEquals(program.verifyStack(), program.verifyLocals(0, requireAssignment = true))
            assertEquals(program.verifyStack(), program.verifyReferences(requireAssignment = true))
            assertEquals(42, vm.run(program))
            val broken = program.withFunctions(program.functions.map {
                if (it.kind == VmFunction.Kind.CLOSURE) it.copy(parameterTypes = emptyList()) else it
            })
            assertContains(assertFailsWith<VmVerificationException> { broken.verifyStack() }.message.orEmpty(), "invalid entry")
            val omitted = program.functions.first { it.kind == VmFunction.Kind.CLOSURE }
            val incomplete = program.withFunctions(program.functions - omitted)
            val failure = assertFailsWith<VmVerificationException> { incomplete.verifyStack() }
            assertTrue(failure.unsupported)
            assertEquals(omitted.entryPc, failure.pc)
        }
    }

    @Test fun typedExamplePreservesOutputAndResult() {
        for (mode in listOf(false, true)) {
            val output = mutableListOf<String>()
            val code = VmCompiler(mode).compile(File("src/test/fixtures/typed.xyj"))
            val session = VmMachine(10000).debug(code, environment = VmEnvironment(64, writeLine = { output.add(it) }))
            assertEquals(42, session.finish())
            assertEquals(listOf("4000000042", "3.5"), output)
            val suite = VmCompiler(mode).compileTests(File("src/test/fixtures/typed.xyj"))
            assertEquals(0, suite.session("test_functional", vm, VmEnvironment()).finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    private val plain = VmCompiler(optimize = false)
    private val fast = VmCompiler()
    private val vm = VmMachine(maxSteps = 100_000, stackCapacity = 64)

    @Test fun defaultsAreCompiledAtCallSitesAndExpressionBodiesReturnValues() {
        val source = """
            const K = 2;
            fun main() = sum(4,) + f() + f(1) + f(2, 3,);
            fun sum(const n, acc = 0,): Int = n == 0 ? acc : sum(n - 1, acc + n);
            fun f(x = K * 2, const y = len("🌍",)) = x * 10 + y;
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            assertEquals(85, vm.run(VmProgram.fromByteArray(program.toByteArray())))
            val calls = compiler.compile("fun main()=f(); fun f(const x=42,)=x;")
            val explicit = compiler.compile("fun main(){return f(42);} fun f(x){return x;}")
            assertEquals(explicit.words, calls.words)
            val suite = compiler.compileTests("fun test_zero()=f();fun f(x=0)=x;")
            assertEquals(0, suite.session("test_zero", vm, VmEnvironment()).finish())
        }
    }

    @Test fun defaultArgumentsCrossModulesAndPreserveDebugNames() {
        val dir = kotlin.io.path.createTempDirectory("vms-default").toFile()
        try {
            val main = dir.resolve("main.xyj")
            main.writeText("""import "lib.xyj"; fun main(){const BASE=3;return twice(1);}""")
            dir.resolve("lib.xyj").writeText("const BASE=20; fun twice(const x, delta=BASE)=2*(x+delta);")
            for (compiler in listOf(plain, fast)) {
                val code = compiler.compileWithSource(main, debug = true)
                assertEquals(42, vm.run(code.program))
                assertTrue(code.locals.any { it.name == "delta" && it.slot == 1 })
                assertEquals(9, vm.run(compiler.compile(File("src/test/fixtures/window.xyj"))))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun trailingCommasRespectOwnershipAndConstParametersAllowElementWrites() {
        val source = """
            fun main(){
                using a=[1,];
                set(a,);
                assertEq(1,len("🌍",),);
                assert(a[0]==42,);
                writeln("ok",);
                return a[0];
            }
            fun set(const a, v=42,){a[0]=v;return;}
        """
        for (compiler in listOf(plain, fast)) {
            val session = vm.debug(compiler.compile(source))
            assertEquals(42, session.finish())
            assertEquals(0, session.stats().heapUsed)
            assertEquals(9, vm.run(compiler.compile("fun main()=f(9,);fun f(const)=const;")))
        }
    }

    @Test fun invalidFunctionHeadersAndCallsReportSourceLocations() {
        val invalid = mapOf(
            "fun main(n=0)=n;" to "main parameters",
            "fun main()=0;fun f(x=0,y)=y;" to "Required parameter",
            "fun main()=0;fun f(x,x=0)=x;" to "Duplicate variable",
            "fun main()=0;fun f(x=y,y=1)=x;" to "Unknown variable",
            "fun main()=0;fun f(a=1/0)=a;" to "division by zero",
            "fun main()=f();fun f(a,b=2)=a;" to "expects 1..2",
            "fun main()=f(1,2,3);fun f(a,b=2)=a;" to "expects 1..2",
            "fun main(const n){n++;return n;}" to "constant",
            "fun main(){using a=[];free(a,);return;}" to "using frees",
            "fun main(){using a=[] with f;f(a,);return;}fun f(a)=0;" to "using frees",
            "fun main(){using a=[] with f;return;}fun f(a,b=0)=0;" to "exactly one",
            "fun main()=42 fun f()=1" to "Expected ';'",
            "fun main()=f(,);fun f(x=1)=x;" to "Expected",
            "fun main()=0;fun f(a,,)=0;" to "Expected"
        )
        for (compiler in listOf(plain, fast)) for ((source, reason) in invalid) {
            val error = assertFailsWith<IllegalArgumentException>(source) { compiler.compile(source) }
            assertContains(error.message.orEmpty(), "Line 1, column")
            assertContains(error.message.orEmpty(), reason)
        }
    }

    @Test fun scopedDeclarationsReleaseInReverseOrderOnExitAndContinue() {
        val source = """
            global order;
            fun dispose(a) { order = order * 10 + a[0]; free(a); return; }
            fun main() {
                /* outer /* inner */
                   still a comment */
                let n = 1, total = n;
                for (let i = 0, j = 4; i < j; i++, j--) {
                    {
                        const n = i + 1, k = n + 2;
                        using a = [n] with dispose, b = [k] with dispose;
                        if (i == 0) { continue; }
                        total += j;
                    }
                    total += n;
                }
                { using text = "/*"; return total + len(text); }
            }
        """
        for (compiler in listOf(plain, fast)) {
            val session = vm.debug(compiler.compile(source))
            assertEquals(7, session.finish())
            assertEquals(3142, session.inspectGlobal(0))
            assertEquals(0, session.stats().heapUsed)
            val sequential = "fun main(){let i=9,j=9;for(i=0,j=i+3;i<2;i++,j+=i){}return j;}"
            assertEquals(6, vm.run(compiler.compile(sequential)))
        }
    }

    @Test fun declarationGroupsRespectScopeAndDiagnoseMissingItems() {
        for (compiler in listOf(plain, fast)) {
            for (body in listOf(
                "let a=1,a=2;", "const a=1,b=a;b++;", "let a=b,b=2;", "{let a=1;}print(a);",
                "let a=1,;", "for(let i=0;i<2;i++,){}", "{return;}print(1);", "/* outer /* inner */"
            )) {
                val error = assertFailsWith<IllegalArgumentException>(body) {
                    compiler.compile("fun main(){ $body return; }")
                }
                assertContains(error.message.orEmpty(), "column")
            }
        }
    }

    @Test fun constantArithmeticMatchesRuntimeIntSemantics() {
        val random = Random(42)
        val ops = listOf("+", "-", "*", "/", "%", "<<", ">>", ">>>", "&", "|", "^",
            "<", ">", "<=", ">=", "==", "!=")
        for (op in ops) repeat(16) {
            val a = if (it == 0) Int.MIN_VALUE else random.nextInt()
            val b = if (it == 0) -1 else random.nextInt() or 1
            val source = "fun main(){ return ($a) $op ($b); }"
            val expected = vm.run(plain.compile(source))
            assertEquals(listOf(3, expected, 0, 0), fast.compile(source).words, source)
        }
    }

    @Test fun equalityToZeroUsesNonzeroBranchOnlyForControlFlow() {
        val source = "fun main(n){ if(n == 0){return 7;} return 3; }"
        val original = plain.compile(source)
        val optimized = fast.compile(source)
        assertEquals(original.words.size - 4, optimized.words.size)
        assertContains(VmDisassembler().disassemble(optimized), "JNZ 8")
        assertFalse("JNZ" in VmDisassembler().disassemble(original))
        for (compiler in listOf(plain, fast)) {
            val branch = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            val value = compiler.compile("fun main(n){return n == 0;}")
            val effect = compiler.compile("""
                global calls = 0
                fun probe(n) { calls += 1; return n }
                fun main(n) {
                    if (probe(n) == 0) { calls += 10 }
                    return calls
                }
            """.trimIndent())
            for (n in listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) {
                val args = intArrayOf(n)
                assertEquals(if (n == 0) 7 else 3, vm.run(branch, args))
                assertEquals(if (n == 0) 1 else 0, vm.run(value, args))
                assertEquals(if (n == 0) 11 else 1, vm.run(effect, args))
            }
            val fault = compiler.compile("fun main(n){if(1 / n == 0){return 1;} return 0;}")
            val session = vm.debug(fault, intArrayOf(0))
            assertFails { session.finish() }
            assertEquals(VmCode.DIV, session.snapshot().instruction)
            assertEquals(listOf(1, 0), session.snapshot().stack)
        }
    }

    @Test fun nonzeroBranchesSkipNormalizationButReturnedBooleansKeepIt() {
        val source = "fun main(n){ if(n != 0){return 7;} return 3; }"
        val optimized = fast.compile(source)
        val original = plain.compile(source)
        assertEquals(original.words.size - 4, optimized.words.size)
        assertEquals("0: LOAD 0\n2: JZ 8\n4: PUSH 7\n6: RET\n8: PUSH 3\n10: RET",
            VmDisassembler().disassemble(optimized))
        val value = fast.compile("fun main(n){return n != 0;}")
        for (n in listOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) {
            val args = intArrayOf(n)
            assertEquals(vm.run(original, args), vm.run(optimized, args))
            assertEquals(if (n == 0) 0 else 1, vm.run(value, args))
        }
    }

    @Test fun nestedComparisonsFoldWithoutChangingSignedResults() {
        for (op in listOf("==", "!=", "<", "<=", ">", ">=")) {
            val comparison = "(a $op b)"
            for (expr in listOf("!$comparison", "$comparison == true", "$comparison != true", "$comparison != false")) {
                val source = "fun main(a,b){return $expr;}"
                val before = plain.compile(source)
                val after = fast.compile(source)
                assertEquals(8, after.words.size, expr)
                for (a in listOf(Int.MIN_VALUE, 0, Int.MAX_VALUE)) {
                    val args = intArrayOf(a, 0)
                    assertEquals(vm.run(before, args), vm.run(after, args), expr)
                }
            }
        }
    }

    @Test fun switchRangesCoverSignedExtremesWithoutExpandingTheLabels() {
        val source = """
            fun main(n) {
                switch (n) {
                    case -2147483648 ..< 0: return -1;
                    case 0 .. 0: return 0;
                    case 1 ..< 2147483647: return 1;
                    case 2147483647: return 2;
                    default: return 3;
                }
            }
        """
        val inputs = listOf(Int.MIN_VALUE, Int.MIN_VALUE + 1, -1, 0, 1, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            assertEquals(listOf(-1, -1, -1, 0, 1, 1, 2), inputs.map { vm.run(program, intArrayOf(it)) })

            fun oneRange(label: String) =
                compiler.compile("fun main(n){switch(n){case $label: return 7; default: return 0;}}")
            val full = oneRange("-2147483648 .. 2147483647")
            assertEquals(oneRange("-1 .. 1").size, full.size)
            for (n in inputs) assertEquals(7, vm.run(full, intArrayOf(n)))
        }
    }

    @Test fun nonzeroShortCircuitPreservesCallsAndJoinValues() {
        val source = """
            global calls;
            fun main(n) {
                if (tick(n) != 0 && tick(1) != 0) {return calls + 10;}
                return calls;
            }
            fun tick(x) {calls++; return x;}
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            assertEquals(1, vm.run(program, intArrayOf(0)))
            assertEquals(12, vm.run(program, intArrayOf(-5)))
        }
    }

    @Test fun deadBranchesFunctionsAndJumpsAreRemoved() {
        val source = """
            fun unused(x) { return x / 0; }
            fun main() {
                if ((3 + 2) * 2 == 10) { return ~0; }
                else { return unused(4); }
            }
        """
        val code = fast.compileWithSource(source)
        assertEquals(mapOf("main" to 0), code.labels)
        assertEquals("0: PUSH -1\n2: RET", VmDisassembler().disassemble(code.program))
        assertEquals(2, code.sourceLines.size)
        assertEquals(2, code.sourceFiles.size)
        assertFailsWith<IllegalArgumentException> {
            fast.compile("fun main(){ if(false){ return missing(); } return 1; }")
        }
    }

    @Test fun shortCircuitAndIdentityPreserveEffects() {
        val source = """
            global count;
            fun tick() { count++; return 3; }
            fun main(n) {
                let v = tick() * 0 + (tick() + 0) * 1;
                if (false && tick() != 0) { return 999; }
                if (true || tick() != 0) { v += 4; }
                if (n != 0 && 10 / n > 0) { v += 1; }
                return count * 10 + v;
            }
        """
        val program = fast.compile(source)
        assertEquals(27, vm.run(program, intArrayOf(0)))
        assertEquals(28, vm.run(program, intArrayOf(1)))
        assertFailsWith<ArithmeticException> { vm.run(fast.compile("fun main(){return (1/0)*0;}")) }
        assertFailsWith<ArithmeticException> { vm.run(fast.compile("fun main(){return 1%0;}")) }
    }

    @Test fun optimizedSourceLocationsFollowFaults() {
        val source = "fun main(){\n if(false) {return 9;}\n let x=3*2;\n return x/(3-3);\n}"
        val assembly = fast.compileWithSource(source)
        val session = vm.debug(assembly.program)
        assertFailsWith<ArithmeticException> { session.resume() }
        val state = session.snapshot()
        assertEquals(VmCode.DIV, state.instruction)
        assertEquals(4, assembly.sourceLines[state.pc / 2])
        assertEquals(listOf(6, 0), state.stack)
    }

    @Test fun loopHeadersFoldReadonlyConstantsButNotMutableCounters() {
        val source = """
            fun main(n) {
                val scale = 7
                var sum = 0
                while (n > 0) { sum += scale * 3; n-- }
                for (i in 1..3) { sum += i + scale * 3 }
                for ((i, x) in [2, 3]) { sum += i + x + scale * 3 }
                return sum
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            assertEquals(180, vm.run(program, intArrayOf(3)))
            assertEquals(117, vm.run(program, intArrayOf(0)))
            val text = VmDisassembler().disassemble(program)
            if (compiler === fast) assertFalse("MUL" in text) else assertContains(text, "MUL")
        }
    }

    @Test fun inlineLoopHelpersEvaluateEachArgumentOnceAndRelocateLaterBranches() {
        val source = """
            var calls = 0
            fun tick(): Int { calls++; return calls }
            fun main(n) {
                var total = 0
                while (n > 0) {
                    total += step(tick())
                    n--
                    if (total > 20) { break }
                }
                return total + calls
            }
            fun step(x: Int) = x * 3 + 1
        """
        for (compiler in listOf(plain, fast)) {
            val assembly = compiler.compileWithSource(source)
            val program = VmProgram.fromByteArray(assembly.program.toByteArray())
            assertEquals(program.size / 2, assembly.sourceLines.size)
            assertEquals(program.size / 2, assembly.sourceFiles.size)
            program.verifyStack()
            assertEquals(24, vm.run(program, intArrayOf(10)))
            assertEquals(0, vm.run(program, intArrayOf(0)))
            assertEquals(compiler === plain, "step" in assembly.labels)
            assertTrue("tick" in assembly.labels)
        }
    }

    @Test fun deadIntegerStoresDisappearWithoutDroppingEffectsOrDebugLocals() {
        val source = """
            var calls = 0
            fun tick() { calls++; return 8 }
            fun main(n) {
                var x = 1
                x = 42
                val unused = tick()
                val y = 7
                return x + n + calls
            }
        """.trimIndent()
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            assertEquals(45, vm.run(program, intArrayOf(2)))
            val stores = program.words.chunked(2).count { it.first() == VmCode.STORE.code }
            assertEquals(if (compiler === fast) 1 else 4, stores)
        }
        val file = kotlin.io.path.createTempFile("xyj-stores", ".xyj").toFile()
        try {
            file.writeText(source)
            val assembly = fast.compileWithSource(file, debug = true)
            val session = vm.debug(assembly.program, intArrayOf(2))
            assertEquals(45, session.finish())
            assertEquals(listOf(2, 42, 8, 7), session.snapshot().locals.take(4))
        } finally {
            file.delete()
        }
    }

    @Test fun tailCallsEvaluateArgumentsBeforeReplacingTheCurrentFrame() {
        val source = """
            var calls = 0
            fun record(x: Int): Int { calls = calls * 10 + x; return x }
            fun swap(n: Int, a: Int, b: Int): Int =
                n == 0 ? a * 10 + b : swap(n - 1, record(b), record(a))
            fun main(n) = swap(n, 1, 2) * 10000 + calls
        """.trimIndent()
        for (compiler in listOf(plain, fast)) {
            val program = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            program.verifyStack()
            val session = vm.debug(program, intArrayOf(2))
            assertEquals(122112, session.finish())
            assertEquals(if (compiler === fast) 2 else 3, session.stats().callPeak)
        }
    }

    @Test fun deepTailRecursionReusesOneFrameAndKeepsManagedArgumentsAlive() {
        val source = """
            fun loop(n: Int, row: Array<Int>): Int {
                if (n == 0) { return row[0] }
                val next = [row[0] + 1]
                return loop(n - 1, next)
            }
            fun main(n) = loop(n, [0])
        """
        val machine = VmMachine(500_000, 32, 1)
        val program = VmProgram.fromByteArray(fast.compile(source).toByteArray())
        program.verifyStack()
        fun session() = machine.debug(program, intArrayOf(5000), VmEnvironment(4))
        val normal = session()
        val debug = session()
        assertEquals(5000, normal.finish())
        assertEquals(debug.resume(), normal.snapshot())
        assertEquals(debug.stats(), normal.stats())
        assertEquals(1, normal.stats().callPeak)
        assertEquals(0, normal.stats().heapUsed)
        assertEquals(12, vm.run(plain.compile(source), intArrayOf(12)))
        assertContains(assertFails { machine.run(plain.compile(source), intArrayOf(2)) }.message.orEmpty(),
            "call stack overflow")
    }

    @Test fun nonTailCallsAndPendingCleanupKeepTheirFrames() {
        val sources = listOf(
            "fun f(n: Int): Int = n == 0 ? 0 : 1 + f(n - 1); fun main() = f(3)",
            "fun f(n: Int): Int { using a = [n]; if(n==0){return 0} return f(n-1) } fun main() = f(3)"
        )
        for (compiler in listOf(plain, fast)) for ((i, source) in sources.withIndex()) {
            val session = vm.debug(compiler.compile(source))
            assertEquals(if (i == 0) 3 else 0, session.finish())
            assertEquals(4, session.stats().callPeak)
        }
    }

    @Test fun forwardJoinsKeepOnlyAgreedValuesAndPreserveCallEffects() {
        val source = """
            var calls = 0
            fun tick() { calls++ }
            fun main(n) {
                var a = 0
                if (n < 0) { a = 20 } else if (n == 0) { a = 20 } else { a = 20 }
                tick()
                if (a != 20) { return 1 / 0 }
                return a * 2 + calls
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = VmProgram.fromByteArray(compiler.compile(source).toByteArray())
            program.verifyStack()
            for (n in -1..1) assertEquals(41, vm.run(program, intArrayOf(n)))
            val text = VmDisassembler().disassemble(program)
            if (compiler === fast) {
                assertContains(text, "PUSH 40")
                assertFalse("DIV" in text)
            } else assertContains(text, "DIV")
        }
    }

    @Test fun assignmentsKeepDivergentValuesAndDiscardOnlyRedundantWrites() {
        val source = """
            fun main(n) {
                var x = 7
                n = n
                x += 0
                if (n > 0) { x = 7 } else { x = 8 }
                if (n == 0) { x = 9 }
                return x
            }
        """
        for (compiler in listOf(plain, fast)) {
            val program = compiler.compile(source)
            program.verifyStack()
            assertEquals(listOf(8, 9, 7), (-1..1).map { vm.run(program, intArrayOf(it)) })
            val stores = program.words.chunked(2).count { it.first() == VmCode.STORE.code }
            assertEquals(if (compiler === fast) 3 else 6, stores)
        }
    }

    @Test fun identicalBranchDestinationsStillEvaluateEffectsAndFaults() {
        val pure = "fun main(n) { var a = 7; if(n > 0) { a=7 } else { a=7 } return a+1 }"
        val effect = """
            var calls = 0
            fun tick() { calls++; return true }
            fun main(n) {
                if (n > 0 && tick()) {}
                if (tick()) {}
                return calls
            }
        """
        val fault = "fun main(n) {\n if (10 / n > 0) {}\n return 1\n}"
        for (compiler in listOf(plain, fast)) {
            val code = compiler.compile(pure)
            if (compiler === fast) assertFalse("JZ" in VmDisassembler().disassemble(code))
            val sideEffects = compiler.compile(effect)
            sideEffects.verifyStack()
            for (n in -1..1) {
                assertEquals(8, vm.run(code, intArrayOf(n)))
                assertEquals(if (n > 0) 2 else 1, vm.run(sideEffects, intArrayOf(n)))
            }
            val assembly = compiler.compileWithSource(fault)
            val session = vm.debug(assembly.program, intArrayOf(0))
            assertFailsWith<ArithmeticException> { session.finish() }
            assertEquals(2, assembly.sourceLines[session.snapshot().pc / 2])
        }
    }

    @Test fun jumpChainsPreserveBackEdgesAndExitPaths() {
        val source = """
            fun main(n) {
                while (n > 0) {
                    n--
                    if (n > 5) { continue }
                    if (n == 2) { break }
                }
                return n
            }
        """
        val before = plain.compile(source)
        val after = VmProgram.fromByteArray(fast.compile(source).toByteArray())
        after.verifyStack()
        for (i in 0 until after.size step 2) {
            if (after[i] == VmCode.JZ.code || after[i] == VmCode.JNZ.code || after[i] == VmCode.JMP.code) {
                assertNotEquals(VmCode.JMP.code, after[after[i + 1]])
            }
        }
        for (n in -1..12) {
            val args = intArrayOf(n)
            assertEquals(vm.run(before, args), vm.run(after, args))
        }
        for (compiler in listOf(plain, fast)) {
            val loop = compiler.compile("fun main() { while (true) { continue } }")
            val session = VmMachine(100).debug(loop)
            assertContains(assertFails { session.finish() }.message.orEmpty(), "steps limit")
            assertEquals(100L, session.stats().steps)
        }
    }

    @Test fun loopsAndJoinsInvalidateConstants() {
        val source = """
            fun step(x) {return x+1;}
            fun main(n) {
                let a=1;
                let b=0;
                if(n>4) {a=2;} else {a=3;}
                for(let i=0; i<n; i=step((i))) {
                    if (i==5) {continue;}
                    if (i==11) {break;}
                    b+=a*i;
                }
                return b;
            }
        """
        val before = plain.compile(source)
        val after = fast.compile(source)
        val restored = VmProgram.fromByteArray(after.toByteArray())
        for (n in -2..15) {
            val args = intArrayOf(n)
            assertEquals(vm.run(before, args), vm.run(restored, args))
        }
        assertTrue(vm.debug(after, intArrayOf(10)).resume().steps < vm.debug(before, intArrayOf(10)).resume().steps)
    }

    @Test fun singleFileExampleRunsFromPackedBytecodeAndPassesItsOwnTests() {
        val source = File("examples/main.xyj")
        for (compiler in listOf(plain, fast)) {
            val bytes = compiler.compile(source).toByteArray()
            assertEquals(3, VmProgram.inspect(bytes).version)
            val code = VmProgram.fromByteArray(bytes)
            code.verifyStack()
            val output = mutableListOf<String>()
            val session = vm.debug(code, environment = VmEnvironment(writeLine = { output.add(it) }))
            assertEquals(2, session.finish())
            assertEquals(listOf("Results", "Ada: 95 (A)", "Lin: 60 (B)", "Kai: 46 (C)", "Passed: 2/3"), output)
            val suite = compiler.compileTests(source)
            for (name in listOf("test_grades", "test_loops", "test_closures", "test_text_and_numbers")) {
                assertEquals(0, suite.session(name, vm, VmEnvironment()).finish(), name)
            }
        }
    }

    @Test fun allExamplesKeepOutputsAndReturnValues() {
        for (file in File("src/test/fixtures").listFiles()!!.filter { it.extension == "xyj" }) {
            fun run(compiler: VmCompiler): Pair<Int, List<String>> {
                val lines = ArrayDeque(listOf("text", "🌍", ""))
                val out = mutableListOf<String>()
                val env = VmEnvironment(64, { lines.removeFirstOrNull() }, { out.add(it) })
                val result = vm.run(compiler.compile(file), intArrayOf(6), env)
                return result to out
            }
            assertEquals(run(plain), run(fast), file.name)
        }
    }

    @Test fun reusedFramesResetLocalsAndKeepSnapshots() {
        val program = VmAssembler().assemble("""
            PUSH 7
            CALL first
            CALL second
            ADD
            RET
            first: ENTER 1
            LOAD 0
            STORE 8
            LOAD 8
            RET
            second: ENTER 0
            LOAD 8
            RET
        """.trimIndent())
        val session = vm.debug(program)
        val state = session.resume(setOf(16))
        assertEquals(7, state.locals[8])
        assertEquals(7, session.resume().result)
        assertEquals(7, state.locals[8])
    }

    @Test fun cliLevelsPreserveAssemblyAndDebugDefaults() {
        val lines = mutableListOf<String>()
        val cli = VmCli({ null }) { lines.add(it) }
        val path = "src/test/fixtures/counter.xyj"
        cli.execute(listOf("disassemble", "-O0", path))
        val before = lines.last()
        cli.execute(listOf("disassemble", "-O1", path))
        assertTrue(lines.last().lines().size < before.lines().size)
        cli.execute(listOf("run", "--max-steps", "1000", "-O0", path, "3"))
        assertEquals("14", lines.last())
        assertFailsWith<IllegalArgumentException> { cli.execute(listOf("run", "-O0", "-O1", path)) }
        assertFailsWith<IllegalArgumentException> { cli.execute(listOf("run", "-O1", "src/test/fixtures/factorial.vmasm")) }
    }
}
