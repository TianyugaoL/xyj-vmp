package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import java.util.HexFormat
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AssemblerTest {
    private val assembler = VmAssembler()

    @Test fun roundTrip() {
        val program = assembler.assemble("\uFEFFpush -3 ; test\ncall twice\nret\ntwice: push 2\nmul")
        assertEquals(-6, VmMachine().run(program))
        val listing = VmDisassembler().disassemble(program)
        assertEquals(program.words, assembler.assemble(listing).words)
    }

    @Test fun disassemblyPreservesRawOperandsAndUnknownInstructions() {
        val program = VmProgram(arrayListOf(VmCode.PUSH.code, Int.MIN_VALUE, 999, -7, VmCode.RET.code, 0))
        assertEquals("0: PUSH -2147483648\n2: UNKNOWN 999 -7\n4: RET", VmDisassembler().disassemble(program))
    }

    @Test fun byteListingUsesFileOffsetsEvenWhenTheWriterWouldShortenOperands() {
        val files = listOf(
            "564d500000000001000000083843884500000003ffffffff000000030000004000000001000000000000000000000000",
            "564d50000000000200000008d5f881db03010380010100",
            "564d5000000000030000000847fdc285d003020100"
        )
        val hex = HexFormat.of()
        for (file in files) {
            val bytes = hex.parseHex(file)
            val rows = VmDisassembler().disassembleBytes(bytes).lines().drop(1)
            assertEquals(4, rows.size)
            var offset = 16
            for ((i, row) in rows.withIndex()) {
                assertEquals(offset, row.take(8).toInt(16))
                val encoded = hex.parseHex(row.substring(10, 35).replace(" ", ""))
                assertContentEquals(bytes.copyOfRange(offset, offset + encoded.size), encoded)
                assertTrue(row.substring(35).startsWith("${2 * i}: "))
                offset += encoded.size
            }
            assertEquals(bytes.size, offset)
            assertContains(rows[0], "0: PUSH -1")
            assertContains(rows[1], "2: PUSH " + if (file == files.last()) "1" else "64")
        }
    }

    @Test fun byteListingKeepsUnreachableCodeAndMarksForwardAndBackwardTargets() {
        val program = assembler.assemble("JMP 0\nCALL 8\nJZ 8\nRET\nPUSH 64\nRET")
        val listing = VmDisassembler().disassembleBytes(program.toByteArray())
        assertContains(listing, ".L0:\n00000010  80")
        assertContains(listing, "0: JMP .L0")
        assertContains(listing, "2: CALL .sub8")
        assertContains(listing, "4: JZ .sub8")
        assertContains(listing, ".sub8:  ; call target\n00000015  03 80 01")
        assertEquals(1, listing.lines().count { it.startsWith(".sub8:") })
        assertTrue(listing.endsWith("10: RET"))
    }

    @Test fun trailingLabelAfterReturn() {
        val program = assembler.assemble("PUSH 7\nJMP end\nRET\nend:")
        assertEquals(7, VmMachine().run(program))
    }

    @Test fun reportsSourceLines() {
        for (bad in listOf("PUSH", "RET 0", "oops", "JMP missing", "JMP 1", "CALL 100",
            "LOAD -1", "start: ADD", "0: ADD", "PUSH 2147483648")) {
            val error = assertFailsWith<IllegalArgumentException> {
                assembler.assemble("start: PUSH 1\n# comment\n$bad")
            }
            assertContains(error.message.orEmpty(), "Line 3")
        }
    }

    @Test fun cliPipeline() {
        val dir = createTempDirectory("vmp-test").toFile()
        val target = File(dir, "factorial.vmp")
        try {
            val source = "src/test/fixtures/factorial.vmasm"
            val lines = mutableListOf<String>()
            val commands = listOf("b 4", "c", "s", "b 4", "c").iterator()
            val cli = VmCli({ commands.next() }) { lines.add(it) }
            cli.execute(listOf("assemble", source, target.path))
            assertFailsWith<IllegalArgumentException> { cli.execute(listOf("assemble", source, target.path)) }
            cli.execute(listOf("run", target.path, "5"))
            assertEquals("120", lines.last())
            cli.execute(listOf("disassemble", target.path))
            assertContains(lines.last(), "4: JZ 20")
            cli.execute(listOf("debug", source, "5"))
            assertTrue(lines.any { it.startsWith("pc=4 JZ 20 steps=2") })
            assertTrue(lines.any { it.startsWith("pc=6 LOAD 0 steps=3") })
            assertEquals("result=120", lines.last())
        } finally {
            target.delete()
            dir.delete()
        }
    }
}
