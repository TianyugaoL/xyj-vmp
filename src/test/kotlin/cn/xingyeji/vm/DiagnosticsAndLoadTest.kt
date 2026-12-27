package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.report.VmDiagnostics
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmProgram
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeBytes
import kotlin.test.*

class DiagnosticsAndLoadTest {
    @Test fun processDiagnosticsKeepTheCommandAndFormatEveryCheckFailure() {
        for (prefix in listOf(listOf("--diagnostics=jsonl"), listOf("--diagnostics", "jsonl"))) {
            val errors = mutableListOf<String>()
            val cli = VmCli({ null }, {}, { errors.add(it) })
            assertEquals(1, cli.executeForProcess(prefix + listOf("check", "missing-a.xyj", "missing-b.xyj")))
            assertEquals(3, errors.size)
            assertTrue(errors.all { it.startsWith("{\"category\":") && it.endsWith("}") && '\n' !in it })
            errors.clear()
            assertEquals(1, cli.executeForProcess(prefix + listOf("inspect", "missing.vmp")))
            assertContains(errors.single(), "\"category\":\"load\"")
        }
    }

    @Test fun structuredQuotaReportsIncludeLimitOriginAndSeparateStats() {
        val errors = mutableListOf<String>()
        val cli = VmCli({ null }, {}, { errors.add(it) })
        val flags = listOf("run", "--diagnostics=jsonl", "--stats-detail", "--sandbox")
        val program = listOf("src/test/fixtures/recursive-sum.vmasm", "10000")
        for (options in listOf(emptyList(), listOf("--max-depth=2"))) {
            errors.clear()
            assertEquals(1, cli.executeForProcess(flags + options + program))
            assertContains(errors.first(), "\"category\":\"stats\"")
            val message = errors.last()
            val depth = if (options.isEmpty()) 8192 else 2
            val origin = if (options.isEmpty()) "sandbox" else "explicit"
            assertContains(message, "\"code\":\"VMP_RESOURCE\"")
            assertContains(message, "\"resource\":\"callDepth\"")
            assertContains(message, "\"used\":$depth,\"requested\":1,\"limit\":$depth")
            assertContains(message, "\"source\":\"$origin\"")
        }
    }

    @Test fun windowsPathsPreserveSourcePositions() {
        val json = VmDiagnostics.formatError(IllegalArgumentException("D:\\src\\a.xyj: Line 4, column 2: bad"), "check")
        assertContains(json, "\"file\":\"D:\\\\src\\\\a.xyj\"")
        assertContains(json, "\"line\":4,\"column\":2")
    }

    @Test fun classifiesAndEscapesJsonlErrors() {
        val line = VmDiagnostics.formatError(
            IllegalArgumentException("例子.xyj: Line 3, column 7: bad \"quote\"\nnext"),
            "compile"
        )
        assertContains(line, "\"category\":\"compile\"")
        assertContains(line, "\"file\":\"例子.xyj\"")
        assertContains(line, "\"line\":3")
        assertContains(line, "\"column\":7")
        assertContains(line, "bad \\\"quote\\\"\\nnext")
        assertFalse('\n' in line)

        val fault = VmDiagnostics.formatError(
            IllegalStateException("main.xyj:12 pc=44 DIV steps=100: DIV at pc=44: division by zero"),
            "run"
        )
        assertContains(fault, "\"category\":\"runtime\"")
        assertContains(fault, "\"line\":12")
        assertContains(fault, "\"pc\":44")
        assertContains(fault, "\"steps\":100")

        assertEquals("resource", VmDiagnostics.classify("Heap limit: length=10 used=5 capacity=12", "run"))
        assertEquals("cancelled", VmDiagnostics.classify("Execution cancelled", "run"))
        assertEquals("load", VmDiagnostics.classify("VMP checksum mismatch", "run"))
        assertEquals("test", VmDiagnostics.classify("1 test failures, 0 file errors", "test"))
    }

    @Test fun builderLongHelpersComputeExpectedResult() {
        val program = VmBuilder()
            .manage()
            .push(20).i2l()
            .push(22).i2l()
            .ladd()
            .l2i()
            .ret()
            .build()
        assertEquals(42, cn.xingyeji.vmp.vm.runtime.VmMachine(maxSteps = 100).run(program))
    }

    @Test fun readFileEnforcesFileAndWordBudgets() {
        val temp = createTempFile("vmp-budget-", ".vmp")
        try {
            val bytes = VmBuilder().push(42).build().toByteArray()
            temp.writeBytes(bytes)
            val file = temp.toFile()

            assertContentEquals(bytes, VmProgram.readFile(file, maxFileBytes = bytes.size.toLong(), maxWords = 4))
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    VmProgram.readFile(file, maxFileBytes = bytes.size.toLong() - 1)
                }.message.orEmpty(),
                "exceeds limit"
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    VmProgram.readFile(file, maxWords = 2)
                }.message.orEmpty(),
                "exceeds limit"
            )
        } finally {
            temp.deleteIfExists()
        }
    }
}
