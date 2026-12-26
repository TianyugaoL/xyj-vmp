package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class InspectionTest {
    @Test fun checkValidatesEveryInputWithoutRunningIt() {
        val dir = createTempDirectory("vmp-check").toFile()
        val binary = dir.resolve("ok.vmp")
        val broken = dir.resolve("bad.vmp")
        val messages = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val input = ArrayDeque(listOf("fun main(){print(5);return 1/0;}"))
        val cli = VmCli({ input.removeFirstOrNull() }, { messages.add(it) }, { errors.add(it) })
        try {
            binary.writeBytes(VmBuilder().push(1).build().toByteArray())
            broken.writeBytes(byteArrayOf(1))
            val failure = assertFailsWith<IllegalArgumentException> {
                cli.execute(listOf("check", "-", broken.path, binary.path, "src/test/fixtures/flags.xyj", "src/test/fixtures/nested.vmasm"))
            }
            assertEquals("1 of 5 checks failed", failure.message)
            assertContains(errors.single(), broken.path)
            assertEquals(4, messages.size)
            assertTrue(messages.all { it.startsWith("OK ") && " instructions=" in it })
            assertEquals(2, dir.listFiles()!!.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun temporaryStopsRespectPermanentBreakpointsAndClear() {
        val commands = ArrayDeque(listOf("b :10", "bl", "until :18", "clear", "until :18", "bl",
            "mem 1 1 2", "mem 1 0 1", "mem 1 4", "mem 1 0 257", "until :999", "c"))
        val output = mutableListOf<String>()
        VmCli({ commands.removeFirstOrNull() }) { output.add(it) }
            .execute(listOf("debug", "src/test/fixtures/classify.xyj"))
        assertTrue(output.any { it.startsWith("breakpoint pc=") && it.endsWith(" line=10") })
        assertTrue(output.any { it.startsWith("pc=") && it.endsWith(" line=10") })
        assertTrue(output.any { it.startsWith("pc=") && it.endsWith(" line=18") })
        assertEquals(2, output.count { it == "breakpoints=[]" })
        assertContains(output, "array=1 length=3 offset=1 [0, 0]")
        assertContains(output, "array=1 length=3 offset=0 [0, ...]")
        assertTrue(output.any { it.startsWith("Invalid array range") })
        assertTrue(output.any { it.startsWith("Expected mem HANDLE") })
        assertContains(output, "Invalid breakpoint")
        assertEquals("result=0", output.last())
    }

    @Test fun memoryPagesAreBoundedCopies() {
        val session = VmMachine().debug(VmBuilder().push(3).alloc().build())
        session.resume()
        assertEquals(3, session.arrayLength(1))
        val page = session.inspectArray(1, 2, Int.MAX_VALUE)
        assertEquals(1, page.size)
        page[0] = 42
        assertEquals(0, session.inspectArray(1)[2])
        assertTrue(session.inspectArray(1, 3, 1).isEmpty())
        assertFailsWith<IllegalArgumentException> { session.inspectArray(1, -1, 2) }
        assertFailsWith<IllegalArgumentException> { session.inspectArray(1, 0, -1) }
    }

    @Test fun dup2IsAtomicAndRespectsCallBoundaries() {
        val pair = VmBuilder().push(5).push(8).dup2().build()
        val success = VmMachine(stackCapacity = 4).debug(pair)
        success.step()
        success.step()
        assertEquals(listOf(5, 8, 5, 8), success.step().stack)
        val overflow = VmMachine(stackCapacity = 3).debug(pair)
        val nested = VmBuilder().push(5).push(8).call("f").ret().label("f").enter(1).dup2().build()
        val underflow = VmMachine().debug(nested)
        for (session in listOf(overflow, underflow)) {
            assertFailsWith<IllegalStateException> { session.resume() }
            val fault = session.snapshot()
            val stats = session.stats()
            assertEquals(VmCode.DUP2, fault.instruction)
            assertEquals(2, stats.stackPeak)
            assertFailsWith<IllegalStateException> { session.step() }
            assertEquals(fault, session.snapshot())
            assertEquals(stats, session.stats())
        }
    }
}
