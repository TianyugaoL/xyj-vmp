package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.protect.MethodProtection
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.IntMethodVm
import cn.xingyeji.vmp.vm.runtime.VmMachine
import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.Opcodes as DexOpcodes
import org.jf.dexlib2.dexbacked.DexBackedDexFile
import org.jf.dexlib2.iface.instruction.NarrowLiteralInstruction
import org.jf.dexlib2.iface.instruction.ReferenceInstruction
import org.jf.dexlib2.iface.instruction.ThreeRegisterInstruction
import org.jf.dexlib2.iface.reference.MethodReference
import org.jf.dexlib2.iface.reference.StringReference
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableDexFile
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.instruction.*
import org.jf.dexlib2.writer.pool.DexPool
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.IntPredicate
import java.util.function.IntUnaryOperator
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.CRC32
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class MethodProtectionTest {
    private val targets = listOf(
        "total", "distance", "average", "bits", "monthDays", "adjust", "reward",
        "limit", "spread", "offset", "combined", "nested", "scaled", "percent", "narrow"
    )
    private val selectors = targets.map { "demo.Score#$it(II)I" }.toTypedArray()
    private val inputs = listOf(Int.MIN_VALUE, -1000000, -50000, -10000, -1024, -7) +
        (-3..13) + listOf(100, 500, 1024, 65536, 1000000, Int.MAX_VALUE)

    private fun secondInputs(method: String) =
        if (method == "average") listOf(-1, 1, 2, 6, 33) else listOf(-1, 0, 1, 2, 6, 33)

    private fun example(signed: Boolean = false, type: String = "Score", test: (File, File) -> Unit) {
        val dir = createTempDirectory("vmp methods ").toFile()
        try {
            val jar = dir.resolve("input.jar")
            JarOutputStream(jar.outputStream()).use { out ->
                out.putNextEntry(JarEntry("demo/$type.class"))
                checkNotNull(javaClass.getResourceAsStream("/demo/$type.class")).use { it.copyTo(out) }
                val resource = "example".toByteArray()
                out.putNextEntry(JarEntry("value.txt").apply {
                    method = JarEntry.STORED
                    size = resource.size.toLong()
                    crc = CRC32().apply { update(resource) }.value
                })
                out.write(resource)
                if (signed) out.putNextEntry(JarEntry("META-INF/TEST.SF"))
            }
            test(dir, jar)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun transform(source: File, target: File, vararg methods: String) {
        val output = mutableListOf<String>()
        VmCli({ null }) { output.add(it) }.execute(
            listOf("protect", source.path, target.path) + methods
        )
        assertEquals(listOf("Created $target"), output)
    }

    private fun inspect(source: File, vararg options: String): List<String> = buildList {
        VmCli({ null }) { add(it) }.execute(listOf("protect", "list", source.path) + options)
    }

    private fun load(jar: File, type: String = "Score", test: (Class<*>) -> Unit) {
        // No parent: a missing embedded interpreter cannot be supplied by the test classpath.
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { test(it.loadClass("demo.$type")) }
    }

    private fun call(type: Class<*>, name: String, x: Int, n: Int) =
        type.getDeclaredMethod(name, Integer.TYPE, Integer.TYPE).apply { isAccessible = true }.invoke(null, x, n) as Int

    @Test fun cachedBinaryOperationsMatchTheVmAndDebugger() {
        val operations = listOf(
            VmCode.ADD, VmCode.SUB, VmCode.MUL, VmCode.DIV, VmCode.MOD, VmCode.AND, VmCode.OR, VmCode.XOR,
            VmCode.SHL, VmCode.SHR, VmCode.USHR, VmCode.EQ, VmCode.NE, VmCode.LT, VmCode.LE, VmCode.GT, VmCode.GE
        )
        val vm = VmMachine()
        for (op in operations) {
            // Keep a value below both operands to check the resulting stack depth.
            val program = VmBuilder().push(17).load(0).load(1).emit(op).sub().ret().build()
            val literal = MethodProtection.literal(program)
            assertEquals(3, VmProgram.inspect(literal.toByteArray(Charsets.ISO_8859_1)).version)
            for (x in listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE)) for (y in listOf(-1, 0, 1, 33)) {
                val args = intArrayOf(x, y)
                val fast = vm.debug(program, args)
                val debug = vm.debug(program, args)
                val expected = runCatching { debug.resume().result }
                val actual = runCatching { fast.finish() }
                assertEquals(expected.getOrNull(), actual.getOrNull())
                assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
                assertEquals(debug.stats(), fast.stats())
                assertEquals(debug.snapshot(), fast.snapshot())
                if (y == 0 && (op == VmCode.DIV || op == VmCode.MOD)) {
                    assertTrue(expected.isFailure)
                    assertFailsWith<ArithmeticException> { IntMethodVm.run(literal, args, 3) }
                } else {
                    assertEquals(expected.getOrThrow(), IntMethodVm.run(literal, args, 3), "$x $op $y")
                }
            }
        }
    }

    @Test fun indexedBranchesPreserveKeysDefaultsStackValuesAndInteriorEntries() {
        val vm = VmMachine(maxSteps = 1000)
        val groups = listOf(
            List(12) { Int.MIN_VALUE + it },
            List(12) { Int.MAX_VALUE - 11 + it },
            listOf(Int.MIN_VALUE, -9999, -13, 1, 8, 2048, Int.MAX_VALUE),
            listOf(1, 2, 3, 4, 4, -5, -4, -3, -2, -1)
        )
        for (keys in groups) {
            val code = VmBuilder().push(100).load(1).jumpIfZero("case2")
            for ((index, key) in keys.withIndex()) {
                code.label("case$index").load(0).push(key).ne().jumpIfZero("hit$index")
            }
            code.push(-1).jump("done")
            for (i in keys.indices) code.label("hit$i").push(i).jump("done")
            val program = code.label("done").add().ret().build()
            val literal = MethodProtection.literal(program)
            assertEquals(3, VmProgram.inspect(literal.toByteArray(Charsets.ISO_8859_1)).version)
            for (key in keys + inputs) for (start in listOf(0, 2)) {
                val args = intArrayOf(key, if (start == 0) 1 else 0)
                val expected = 100 + (keys.indices.firstOrNull { it >= start && keys[it] == key } ?: -1)
                val fast = vm.debug(program, args)
                val debug = vm.debug(program, args)
                assertEquals(expected, fast.finish())
                assertEquals(expected, debug.resume().result)
                assertEquals(debug.stats(), fast.stats())
                assertEquals(debug.snapshot(), fast.snapshot())
                assertEquals(expected, IntMethodVm.run(literal, args, 3))
            }
            assertFailsWith<ArrayIndexOutOfBoundsException> {
                IntMethodVm.run(literal, intArrayOf(keys.first(), 1), 2)
            }
        }
    }

    @Test fun decodedMethodsAreReusedAndEvictedWithinBothLimits() = example { dir, jar ->
        val output = dir.resolve("cached.jar")
        transform(jar, output, selectors.first())
        load(output) { score ->
            // Inspect a fresh, isolated runtime without adding a cache API to every protected file.
            val runtime = score.classLoader.loadClass(IntMethodVm::class.java.name)
            val run = runtime.getMethod("run", String::class.java, IntArray::class.java, Integer.TYPE)
            val cache = runtime.getDeclaredField("PROGRAMS").apply { isAccessible = true }.get(null) as Map<*, *>
            fun execute(value: Int, padding: Int = 0): String {
                val code = VmBuilder().push(value).ret()
                repeat(padding) { code.push(0).drop() }
                val literal = MethodProtection.literal(code.build())
                assertEquals(value, run.invoke(null, literal, IntArray(0), 2))
                return literal
            }
            val first = execute(0)
            val decoded = assertNotNull(cache[first])
            assertSame(decoded, cache[execute(0)])
            for (i in 1..64) execute(i)
            assertEquals(64, cache.size)
            assertFalse(cache.containsKey(first))
            execute(0)
            for (i in 1..10) execute(i, 2000)
            assertTrue(cache.values.sumOf { (it as IntArray).size } <= 65536)
            assertTrue(cache.size < 10)
        }
    }

    @Test fun cacheHitsStillRejectDamagedProgramsAndUseFreshExecutionState() {
        val literal = MethodProtection.literal(VmBuilder().load(0).load(1).div().ret().build())
        fun divide(x: Int, y: Int) = IntMethodVm.run(literal, intArrayOf(x, y), 2)
        assertEquals(5, divide(15, 3))
        assertFailsWith<ArithmeticException> { divide(1, 0) }
        val damaged = literal.dropLast(1) + (literal.last().code xor 1).toChar()
        repeat(2) {
            val error = assertFailsWith<IllegalArgumentException> {
                IntMethodVm.run(damaged, intArrayOf(1, 1), 2)
            }
            assertContains(error.message.orEmpty(), "checksum mismatch")
        }
        assertEquals(-7, divide(14, -2))
    }

    @Test fun parallelCallsKeepArgumentsAndResultsIndependentDuringEviction() {
        val programs = List(96) { delta ->
            MethodProtection.literal(VmBuilder().load(0).push(delta).add().store(0).load(0).ret().build())
        }
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val jobs = List(4) { thread ->
                pool.submit {
                    start.await()
                    repeat(1000) { i ->
                        val delta = if (i % 2 == 0) 0 else (i / 2 + thread * 13) % programs.size
                        val value = thread * 10000 + i
                        val args = intArrayOf(value)
                        assertEquals(value + delta, IntMethodVm.run(programs[delta], args, 2))
                        assertEquals(value + delta, args[0])
                    }
                }
            }
            start.countDown()
            jobs.forEach { it.get(20, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun standaloneJarPreservesCallsOverloadsExceptionsAndResources() = example { dir, source ->
        val original = source.readBytes()
        val output = dir.resolve("output.jar")
        transform(source, output, *selectors)
        assertContentEquals(original, source.readBytes())
        JarFile(output).use { jar ->
            assertNotNull(jar.getEntry("${MethodProtection.RUNTIME}.class"))
            assertEquals(JarEntry.STORED, jar.getEntry("value.txt").method)
            assertEquals("example", jar.getInputStream(jar.getEntry("value.txt")).bufferedReader().use { it.readText() })
        }
        load(source) { before ->
            load(output) { after ->
                for (method in targets) for (x in inputs) for (n in secondInputs(method)) {
                    assertEquals(call(before, method, x, n), call(after, method, x, n))
                }
                assertEquals(17, after.getMethod("distance", Integer.TYPE).invoke(null, -17))
                val failure = assertFailsWith<InvocationTargetException> { call(after, "average", 5, 0) }
                assertIs<ArithmeticException>(failure.cause)
                assertEquals(IntMethodVm::class.java.name, failure.cause!!.stackTrace.first().className)
            }
        }
    }

    private fun compileDex(dir: File, jar: File, api: Int = 21): File {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val command = D8Command.builder().addProgramFiles(jar.toPath()).setMinApiLevel(api)
                .setMode(CompilationMode.RELEASE).setOutput(dir.toPath(), OutputMode.DexIndexed).build()
            D8.run(command, worker)
        } finally {
            worker.shutdown()
        }
        return dir.resolve("classes.dex")
    }

    private val doubler = "demo.Functions#doubler()Ljava/util/function/IntUnaryOperator;"
    private val adder = "demo.Functions#adder(I)Ljava/util/function/IntUnaryOperator;"
    private val above = "demo.Functions#above(I)Ljava/util/function/IntPredicate;"
    private val validator = "demo.Functions#validator(I)Ljava/lang/Runnable;"
    private val factories = listOf(doubler, adder, above, validator)
    private val functions = factories.toTypedArray() + listOf(
        "select(ZBCS)I",
        "half(F)F", "positive(I)Z", "low(I)B", "narrow(I)S", "symbol(I)C", "check(I)V", "checked(I)I", "blend(FI)F"
    ).map { "demo.Functions#$it" }

    private fun implementations(source: File): Map<String, String> {
        val lines = inspect(source, "demo.Functions")
        assertContains(lines, "OK $doubler -> demo.Functions#twice(I)I")
        return factories.associateWith { factory ->
            lines.single { it.startsWith("OK $factory -> demo.Functions#") }
                .substringAfter(" -> demo.Functions#").substringBefore('(')
        }
    }

    @Test fun jarReturnsCallableFunctionsAndPreservesPrimitiveResults() = example(type = "Functions") { dir, source ->
        val names = implementations(source)
        val output = dir.resolve("functions.jar")
        transform(source, output, *functions)
        load(output, "Functions") { cls ->
            fun invoke(name: String, x: Int) = cls.getMethod(name, Integer.TYPE).invoke(null, x)
            val twice = cls.getMethod("doubler").invoke(null) as IntUnaryOperator
            val addFive = invoke("adder", 5) as IntUnaryOperator
            val addThree = invoke("adder", 3) as IntUnaryOperator
            val test = invoke("above", 3) as IntPredicate
            (invoke("validator", 5) as Runnable).run()
            assertFailsWith<ArithmeticException> { (invoke("validator", 0) as Runnable).run() }
            val select = cls.getMethod("select", java.lang.Boolean.TYPE, java.lang.Byte.TYPE,
                Character.TYPE, java.lang.Short.TYPE)
            assertEquals(65534, select.invoke(null, true, (-1).toByte(), Char.MAX_VALUE, (-3).toShort()))
            assertEquals(-3, select.invoke(null, false, (-1).toByte(), Char.MAX_VALUE, (-3).toShort()))
            for (x in inputs) {
                assertEquals(x * 2, twice.applyAsInt(x))
                assertEquals(x + 5, addFive.applyAsInt(x))
                assertEquals(x + 3, addThree.applyAsInt(x))
                assertEquals(x > 3, test.test(x))
                assertEquals(x > 0, invoke("positive", x))
                assertEquals(x.toByte(), invoke("low", x))
                assertEquals(x.toShort(), invoke("narrow", x))
                assertEquals(x.toChar(), invoke("symbol", x))
            }
            val half = cls.getMethod("half", java.lang.Float.TYPE)
            for (x in listOf(-0f, 7.25f, Float.NaN, Float.NEGATIVE_INFINITY)) {
                assertEquals(x / 2, half.invoke(null, x))
            }
            assertEquals(5.5f, cls.getMethod("blend", java.lang.Float.TYPE, Integer.TYPE).invoke(null, 7f, 2))
            assertNull(invoke("check", 1))
            assertEquals(5, invoke("checked", 5))
            for (name in listOf("check", "checked")) {
                val exception = assertFailsWith<InvocationTargetException> { invoke(name, 0) }
                assertIs<ArithmeticException>(exception.cause)
            }
        }
        JarFile(output).use { jar ->
            val node = ClassNode()
            jar.getInputStream(jar.getJarEntry("demo/Functions.class")).use { ClassReader(it).accept(node, 0) }
            for (name in names.values) {
                val method = node.methods.single { it.name == name }
                assertTrue(method.instructions.any { it is MethodInsnNode && it.owner == MethodProtection.RUNTIME })
            }
        }
    }

    @Test fun dexForwardsFunctionsToTypedRuntimeEntries() = example(type = "Functions") { dir, jar ->
        val source = compileDex(dir, jar, 24)
        val names = implementations(source)
        val output = dir.resolve("functions.dex")
        transform(source, output, *functions, "demo.Functions#twice(I)I")
        val dex = DexBackedDexFile(null, output.readBytes())
        val cls = dex.classes.single { it.type == "Ldemo/Functions;" }
        val runtime = dex.classes.single { it.type == "L${MethodProtection.RUNTIME};" }
        fun execute(name: String, vararg args: Int): Int {
            val method = cls.methods.single { it.name == name }
            val code = method.implementation!!.instructions.toList()
            val call = code.single { it.opcode == Opcode.INVOKE_STATIC } as ReferenceInstruction
            val entry = runtime.methods.single { it.returnType == method.returnType && it.name.startsWith("run") }
            assertEquals(entry as MethodReference, call.reference)
            assertEquals(if (method.returnType == "V") Opcode.RETURN_VOID else Opcode.RETURN, code.last().opcode)
            if ("F" in method.parameterTypes) {
                val bits = code.single { it.opcode == Opcode.INVOKE_STATIC_RANGE } as ReferenceInstruction
                assertEquals("floatToRawIntBits", (bits.reference as MethodReference).name)
            }
            val program = ((code.first() as ReferenceInstruction).reference as StringReference).string
            val locals = IntArray((code[1] as NarrowLiteralInstruction).narrowLiteral)
            val stores = code.indices.filter { code[it].opcode == Opcode.APUT }
            assertEquals(args.size, stores.size)
            for ((i, store) in stores.withIndex()) {
                assertEquals(3 + i, (code[store] as ThreeRegisterInstruction).registerA)
                locals[(code[store - 1] as NarrowLiteralInstruction).narrowLiteral] = args[i]
            }
            return IntMethodVm.run(program, locals, 2)
        }
        assertEquals(14, execute(names.getValue(doubler), 7))
        assertEquals(12, execute(names.getValue(adder), 5, 7))
        assertEquals(1, execute(names.getValue(above), 3, 7))
        assertEquals(0, execute(names.getValue(above), 3, 3))
        assertFailsWith<ArithmeticException> { execute(names.getValue(validator), 0) }
        assertEquals(65534, execute("select", 1, -1, 65535, -3))
        assertEquals(-3, execute("select", 0, -1, 65535, -3))
        assertEquals(3.5f.toRawBits(), execute("half", 7f.toRawBits()))
        assertEquals(5.5f.toRawBits(), execute("blend", 7f.toRawBits(), 2))
        assertEquals(1, execute("positive", 7))
        assertEquals(-1, execute("low", 255))
        assertEquals(-1, execute("narrow", 65535))
        assertEquals(65535, execute("symbol", -1))
        assertEquals(0, execute("check", 2))
        assertFailsWith<ArithmeticException> { execute("checked", 0) }
    }

    @Test fun unrelatedObjectsAndExternalReferencesAreSkipped() = example(type = "Functions") { dir, jar ->
        for (source in listOf(jar, compileDex(dir, jar, 24))) {
            val lines = inspect(source)
            for (target in listOf("external()Ljava/util/function/IntUnaryOperator;", "text()Ljava/lang/String;")) {
                val selector = "demo.Functions#$target"
                assertTrue(lines.any { it.startsWith("SKIP $selector ") })
                val output = dir.resolve("bad.${source.extension}")
                assertFailsWith<IllegalArgumentException> { transform(source, output, adder, selector) }
                assertFalse(output.exists())
            }
        }
    }

    @Test fun exampleExercisesSwitchAndFloatInstructionsInEachFormat() = example { dir, jar ->
        val node = ClassNode()
        javaClass.getResourceAsStream("/demo/Score.class")!!.use { ClassReader(it).accept(node, 0) }
        val jvmOps = node.methods.flatMap { it.instructions.map { insn -> insn.opcode } }
        for (op in listOf(Opcodes.I2F, Opcodes.F2I, Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV,
            Opcodes.FREM, Opcodes.FNEG, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.FLOAD, Opcodes.FSTORE)) {
            assertContains(jvmOps, op)
        }
        assertContains(jvmOps, Opcodes.TABLESWITCH)
        assertContains(jvmOps, Opcodes.LOOKUPSWITCH)
        val dex = DexBackedDexFile(null, compileDex(dir, jar).readBytes())
        val dexOps = dex.classes.single { it.type == "Ldemo/Score;" }.methods.flatMap { it.implementation!!.instructions.map { insn -> insn.opcode } }
        for (op in listOf(Opcode.INT_TO_FLOAT, Opcode.FLOAT_TO_INT, Opcode.CMPL_FLOAT, Opcode.CMPG_FLOAT)) {
            assertContains(dexOps, op)
        }
        assertTrue(Opcode.DIV_FLOAT in dexOps || Opcode.DIV_FLOAT_2ADDR in dexOps)
        assertTrue(Opcode.REM_FLOAT in dexOps || Opcode.REM_FLOAT_2ADDR in dexOps)
        assertContains(dexOps, Opcode.PACKED_SWITCH)
        assertContains(dexOps, Opcode.SPARSE_SWITCH)
    }

    @Test fun unaryMathPreservesMinValueAndLeavesOtherOverloadAlone() = example { dir, jar ->
        val method = "demo.Score#distance(I)I"
        val converted = dir.resolve("math.jar")
        transform(jar, converted, method)
        load(converted) { after ->
            val abs = after.getMethod("distance", Integer.TYPE)
            for (x in inputs) assertEquals(Math.abs(x), abs.invoke(null, x))
            assertEquals(9, call(after, "distance", -3, 6))
        }
        val dex = dir.resolve("math.dex")
        transform(compileDex(dir, jar), dex, method)
        val score = DexBackedDexFile(null, dex.readBytes()).classes.single { it.type == "Ldemo/Score;" }
        val body = score.methods.single { it.name == "distance" && it.parameterTypes.size == 1 }.implementation!!
        val code = body.instructions.toList()
        val program = ((code.first() as ReferenceInstruction).reference as StringReference).string
        val locals = (code[1] as NarrowLiteralInstruction).narrowLiteral
        for (x in inputs) {
            val args = IntArray(locals)
            args[locals - 1] = x
            assertEquals(Math.abs(x), IntMethodVm.run(program, args, 2))
        }
    }

    @Test fun recursiveCallsFailWithoutPublishingPartialOutput() = example { dir, jar ->
        val recursive = "demo.Score#recursive(I)I"
        for (source in listOf(jar, compileDex(dir, jar))) {
            val result = dir.resolve("bad.${source.extension}")
            assertTrue(inspect(source).any { it.startsWith("SKIP $recursive Recursive call") })
            val failure = assertFailsWith<IllegalArgumentException> {
                transform(source, result, "demo.Score#nested(II)I", recursive)
            }
            assertContains(failure.message.orEmpty(), "Recursive call")
            assertFalse(result.exists())
        }
    }

    @Test fun listingChecksBothFormatsWithoutModifyingTheInput() = example { dir, jar ->
        val dex = compileDex(dir, jar)
        for (source in listOf(jar, dex)) {
            val bytes = source.readBytes()
            // D8 can move addExact into a separate synthetic backport class.
            val result = inspect(source, "demo.Score")
            assertEquals(result, inspect(source).filter { " demo.Score#" in it })
            assertEquals(result, inspect(source, "demo/Score"))
            assertEquals((selectors + "demo.Score#distance(I)I").sorted().map { "OK $it" }, result.filter { it.startsWith("OK ") })
            val skipped = result.single { it.startsWith("SKIP demo.Score#checkedSum") }
            assertTrue(skipped.startsWith("SKIP demo.Score#checkedSum(II)I unsupported "))
            if (source == jar) assertContains(skipped, "java.lang.Math#addExact(II)I")
            else assertContains(skipped, "INVOKE_STATIC (call ")
            assertEquals(selectors.size + 3, result.size)
            assertContains(assertFails { inspect(source, "missing.Class") }.message.orEmpty(), "Class not found")
            assertContentEquals(bytes, source.readBytes())
        }
        assertEquals(setOf("input.jar", "classes.dex"), dir.list()!!.toSet())
    }

    @Test fun invalidDexSwitchTablesAndBranchesAreRejectedBeforeWriting() = example { dir, _ ->
        val source = dir.resolve("invalid.dex")
        val output = dir.resolve("out.dex")
        val target = "demo.Invalid#value()I"
        // At code unit 1 the switch must point to the table at 6, not the return at 4.
        fun invalid(tableOffset: Int, caseOffset: Int, message: String) {
            val body = listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction31t(Opcode.PACKED_SWITCH, 0, tableOffset),
                ImmutableInstruction11x(Opcode.RETURN, 0),
                ImmutableInstruction10x(Opcode.NOP),
                ImmutablePackedSwitchPayload(listOf(ImmutableSwitchElement(0, caseOffset)))
            )
            val type = "Ldemo/Invalid;"
            val method = ImmutableMethod(type, "value", emptyList(), "I", AccessFlags.STATIC.value,
                emptySet(), emptySet(), ImmutableMethodImplementation(1, body, emptyList(), emptyList()))
            val cls = ImmutableClassDef(type, AccessFlags.PUBLIC.value, "Ljava/lang/Object;", emptyList(),
                null, emptySet(), emptyList(), listOf(method))
            DexPool.writeTo(source.path, ImmutableDexFile(DexOpcodes.forApi(21), listOf(cls)))
            assertContains(inspect(source).single(), "SKIP $target $message")
            val failure = assertFailsWith<IllegalArgumentException> { transform(source, output, target) }
            assertContains(failure.message.orEmpty(), message)
            assertFalse(output.exists())
        }
        invalid(3, 3, "invalid PACKED_SWITCH table")
        invalid(5, 5, "invalid PACKED_SWITCH case target")
    }

    @Test fun dexProgramsPreserveParameterRegistersAndMatchBothInterpreters() = example { dir, jar ->
        val source = compileDex(dir, jar)
        val output = dir.resolve("protected.dex")
        transform(source, output, *selectors)
        val dex = DexBackedDexFile(null, output.readBytes())
        val runtime = dex.classes.single { it.type == "L${MethodProtection.RUNTIME};" }
        val entry = runtime.methods.single { it.name == "run" }
        val score = dex.classes.single { it.type == "Ldemo/Score;" }
        val vm = VmMachine(maxSteps = 10000)
        load(jar) { before ->
            for (name in targets) {
                val method = score.methods.single { it.name == name && it.parameterTypes.size == 2 }
                val body = method.implementation!!
                assertEquals(5, body.registerCount)
                val code = body.instructions.toList()
                val program = ((code[0] as ReferenceInstruction).reference as StringReference).string
                val locals = (code[1] as NarrowLiteralInstruction).narrowLiteral
                val invoke = code.single { it.opcode == Opcode.INVOKE_STATIC } as ReferenceInstruction
                assertEquals(entry as MethodReference, invoke.reference)
                val stores = code.filter { it.opcode == Opcode.APUT }.map { it as ThreeRegisterInstruction }
                assertEquals(listOf(3, 4), stores.map { it.registerA })
                assertTrue(stores.all { it.registerB == 1 && it.registerC == 2 })
                val first = (code[3] as NarrowLiteralInstruction).narrowLiteral
                assertTrue(first in 0..locals - 2)
                assertEquals(first + 1, (code[5] as NarrowLiteralInstruction).narrowLiteral)
                val decoded = VmProgram.fromByteArray(program.toByteArray(Charsets.ISO_8859_1))
                for (x in inputs) for (n in secondInputs(name)) {
                    val args = IntArray(locals)
                    args[first] = x
                    args[first + 1] = n
                    val expected = call(before, name, x, n)
                    assertEquals(expected, vm.run(decoded, args))
                    assertEquals(expected, IntMethodVm.run(program, args, 2))
                }
            }
        }
        val bad = dir.resolve("bad.dex")
        val failure = assertFails { transform(source, bad, "demo.Score#checkedSum(II)I") }
        assertContains(failure.message.orEmpty(), "unsupported DEX opcode")
        assertFalse(bad.exists())
    }

    @Test fun failuresNeverPublishPartiallyConvertedFiles() = example { dir, jar ->
        val result = dir.resolve("out.jar")
        for (bad in listOf("demo.Score#checkedSum(II)I", "demo.Score#missing()I", "demo.Score#total(J)I", selectors[0])) {
            assertFailsWith<IllegalArgumentException> { transform(jar, result, selectors[0], bad) }
            assertFalse(result.exists())
        }
        transform(jar, result, selectors[0])
        val bytes = result.readBytes()
        assertFails { transform(jar, result, selectors[1]) }
        assertContentEquals(bytes, result.readBytes())
        assertFails { transform(result, dir.resolve("again.jar"), selectors[1]) }
        assertContains(assertFails { inspect(result) }.message.orEmpty(), "runtime already present")
        assertEquals(setOf("input.jar", "out.jar"), dir.list()!!.toSet())
    }

    @Test fun signedJarsAreRejectedBeforeRewriting() = example(signed = true) { dir, jar ->
        val error = assertFails { transform(jar, dir.resolve("out.jar"), *selectors) }
        assertContains(error.message.orEmpty(), "unsigned JAR")
        assertContains(assertFails { inspect(jar) }.message.orEmpty(), "unsigned JAR")
        assertEquals(listOf("input.jar"), dir.list()!!.toList())
    }
}
