package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.nio.ByteBuffer
import java.util.HexFormat
import java.util.zip.CRC32
import kotlin.test.*

class BytecodeTest {
    private val vm = VmMachine()

    @Test fun nullHandleHasItsOwnOpcodeAndPreservesIntegerChecks() {
        val program = VmBuilder().pushNull().ret().build()
        val assembler = VmAssembler()
        assertEquals(program.words, assembler.assemble("NULL_REF\nRET").words)
        assertEquals(0x6e, program[0])
        assertEquals(0x6e, program.toByteArray()[16].toInt())
        for (image in listOf(program.toLegacyByteArray(), program.toByteArray())) {
            val code = VmProgram.fromByteArray(image)
            assertEquals(1, code.verifyReferences().maxFrameStack)
            assertEquals(0, vm.run(code))
            assertEquals(0, vm.debug(code).finish())
            assertEquals(code.words, assembler.assemble(VmDisassembler().disassemble(code)).words)
        }
        assertFailsWith<VmVerificationException> { assembler.assemble("PUSH 0\nLEN\nRET").verifyReferences() }
        assertFailsWith<IllegalArgumentException> { assembler.assemble("NULL_REF 1") }
    }

    // Hand-encoded file headers, CRC32 and bodies, independent of the current writer.
    private fun sample(hex: String) = HexFormat.of().parseHex(hex)

    @Test fun inspectionCountsOriginalBytesAcrossFileVersions() {
        // PUSH -1, PUSH 64, ADD, RET
        val files = listOf(
            sample("564d500000000001000000083843884500000003ffffffff000000030000004000000001000000000000000000000000"),
            sample("564d50000000000200000008d5f881db03010380010100"),
            sample("564d5000000000030000000811dc2a11d00380010100")
        )
        for ((index, file) in files.withIndex()) {
            val info = VmProgram.inspect(file)
            assertEquals(index + 1, info.version)
            assertEquals(4, info.instructions)
            assertEquals(32L, info.decodedBytes)
            assertEquals(listOf(6L, 7L, 6L)[index], info.runtimeBodyBytes)
            assertEquals(8L, info.indexBytes)
            assertEquals(VmProgram.fromByteArray(file).encodedSize!!.toLong(), info.runtimeBodyBytes)
            assertEquals(listOf(0, 0, 1)[index], info.shortForms)
            assertEquals(2, info.opcodes.getValue(VmCode.PUSH).count)
            assertEquals(listOf(16, 5, 4)[index], info.opcodes.getValue(VmCode.PUSH).bytes)
            assertEquals(file.size - 16, info.opcodes.values.sumOf { it.bytes })
            assertEquals(info.instructions, info.opcodes.values.sumOf { it.count })
            val program = VmProgram.fromByteArray(file)
            assertEquals(listOf(3, -1, 3, 64, 1, 0, 0, 0), program.words)
            assertEquals(63, vm.run(program))
            assertEquals(program.words, VmProgram.fromByteArray(program.toByteArray()).words)
        }
    }

    @Test fun storageMatchesLoadedProgramsAcrossIndexBlockBoundaries() {
        for (count in listOf(1, 31, 32, 33, 64, 65)) {
            val code = VmAssembler().assemble("PUSH -2147483648\n".repeat(count - 1) + "RET")
            for (bytes in listOf(code.toByteArray(), code.toLegacyByteArray())) {
                val info = VmProgram.inspect(bytes)
                assertEquals(count, info.instructions)
                assertEquals(count + 4L * ((count + 31) / 32), info.indexBytes)
                assertEquals(6L * (count - 1) + 1, info.runtimeBodyBytes)
                assertEquals(VmProgram.fromByteArray(bytes).encodedSize!!.toLong(), info.runtimeBodyBytes)
            }
        }
    }

    @Test fun inspectionHandlesSingleReturnRelativeBranchesAndSignedExtremes() {
        val samples = listOf(
            sample("564d50000000000300000002d202ef8d00") to listOf(0, 0),
            sample("564d50000000000300000004f022f448907f") to listOf(10, 2, 9, 0),
            sample("564d50000000000300000006dca58adb03ffffffff0f03feffffff0f00") to
                listOf(3, Int.MIN_VALUE, 3, Int.MAX_VALUE, 0, 0)
        )
        for ((file, words) in samples) {
            val info = VmProgram.inspect(file)
            assertEquals(words.size / 2, info.instructions)
            assertEquals(file.size - 16, info.opcodes.values.sumOf { it.bytes })
            val program = VmProgram.fromByteArray(file)
            assertEquals(words, program.words)
            assertEquals(words, VmProgram.fromByteArray(program.toByteArray()).words)
        }
        assertEquals(2, VmProgram.inspect(samples[1].first).shortForms)
    }

    @Test fun shortAndFullBranchEncodingsMeetAtTheExpectedOffsets() {
        // JMP +15/+16, JZ +32/+33, 12 returns, JMP -16/-17, 19 returns.
        val file = sample(
            "564d5000000000030000004af17745e0" +
                "8f0922af0a48" + "00".repeat(12) + "700900" + "00".repeat(19)
        )
        val info = VmProgram.inspect(file)
        assertEquals(3, info.shortForms)
        assertEquals(6, info.opcodes.getValue(VmCode.JMP).bytes)
        assertEquals(3, info.opcodes.getValue(VmCode.JZ).bytes)
        val program = VmProgram.fromByteArray(file)
        assertEquals(listOf(9, 30, 9, 34, 10, 68, 10, 72), program.words.take(8))
        assertEquals(listOf(9, 0, 9, 0), program.words.subList(32, 36))
        assertContentEquals(file, program.toByteArray())
    }

    @Test fun inspectionAndLoadingRejectTheSameInvalidFiles() {
        for (file in listOf(
            sample("564d50000000000100000002e9de761c0000010300000000"), // v1 unknown full-width opcode
            sample("564d5000000000020000000254d13d59d0"), // v2 cannot contain short forms
            sample("564d50000000000300000002220d7cc990"), // v3 jump past the end
            sample("564d50000000000400000002d202ef8d00"), // unknown version
            sample("564d50000000000300000002d202ef8d01") // bad checksum
        )) {
            val load = assertFailsWith<IllegalArgumentException> { VmProgram.fromByteArray(file) }
            val inspect = assertFailsWith<IllegalArgumentException> { VmProgram.inspect(file) }
            assertEquals(load.message, inspect.message)
        }
    }

    @Test fun integerOperations() {
        fun checkOp(a: Int, b: Int, expected: Int, emit: VmBuilder.() -> VmBuilder) {
            val program = VmBuilder().push(a).push(b).emit().build()
            assertEquals(expected, vm.run(program))
        }
        checkOp(6, 3, 2) { and() }
        checkOp(6, 3, 7) { or() }
        checkOp(6, 3, 5) { xor() }
        assertEquals(-1, vm.run(VmBuilder().push(0).not().build()))
        checkOp(1, 33, 2) { shl() }
        checkOp(-8, 2, -2) { shr() }
        checkOp(-1, 1, Int.MAX_VALUE) { ushr() }
        checkOp(4, 4, 1) { eq() }
        checkOp(4, 4, 0) { ne() }
        checkOp(Int.MIN_VALUE, Int.MAX_VALUE, 1) { lt() }
        checkOp(3, 3, 1) { le() }
        checkOp(-2, 5, 0) { gt() }
        checkOp(-1, -1, 1) { ge() }
    }

    @Test fun packedInstructionsRetainUnsignedOffsetsAndLogicalAddresses() {
        val builder = VmBuilder()
        repeat(65) { builder.push(Int.MIN_VALUE + it) }
        val program = builder.build()
        val bytes = program.toByteArray()
        val restored = VmProgram.fromByteArray(bytes)
        bytes.fill(0)
        for (code in listOf(program, restored)) {
            assertEquals(65 * 6 + 1, code.encodedSize)
            for (i in 64 downTo 0) {
                assertEquals(VmCode.PUSH.code, code[i * 2])
                assertEquals(Int.MIN_VALUE + i, code[i * 2 + 1])
            }
            assertEquals(VmCode.RET.code, code[130])
            assertContentEquals(program.toByteArray(), code.toByteArray())
            val copy = code.open()
            copy.clear()
            assertEquals(132, code.words.size)
        }
    }

    @Test fun generatedAndLoadedProgramsUseVariableLengthBodies() {
        val assembled = VmAssembler().assemble("PUSH -1\nPUSH 64\nADD\nRET")
        val compiled = VmCompiler().compile("fun main(){ return 42; }")
        for (program in listOf(assembled, compiled)) {
            val bytes = program.toByteArray()
            assertEquals(bytes.size - 16, program.encodedSize)
            assertEquals(program.encodedSize, VmProgram.fromByteArray(bytes).encodedSize)
            assertEquals(program.encodedSize, VmProgram.fromByteArray(program.toLegacyByteArray()).encodedSize)
        }
        val mixed = VmProgram.fromByteArray(sample("564d5000000000030000000847fdc285d003020100"))
        assertEquals(5, mixed.encodedSize)
        assertEquals(4, mixed.toByteArray().size - 16)
        assertEquals(0, vm.run(mixed))
    }

    @Test fun roundTripWithBranchesAndCalls() {
        val program = VmBuilder().load(0).push(0).lt().jumpIfZero("positive")
            .push(-1).call("scale").ret()
            .label("positive").load(0).ret()
            .label("scale").load(0).mul().ret().build()
        val bytes = program.toByteArray()
        val restored = VmProgram.fromByteArray(bytes)
        assertContentEquals(bytes, restored.toByteArray())
        bytes.fill(0)
        assertEquals(program.words, restored.words)
        for (x in listOf(-42, 0, 13)) {
            assertEquals(kotlin.math.abs(x), vm.run(restored, intArrayOf(x)))
        }
    }

    @Test fun rejectsDamagedFiles() {
        val bytes = VmBuilder().push(Int.MIN_VALUE).build().toByteArray()
        fun reject(data: ByteArray) {
            assertFailsWith<IllegalArgumentException> { VmProgram.fromByteArray(data) }
        }
        for (length in bytes.indices) reject(bytes.copyOf(length))
        reject(bytes + 0.toByte())
        for (offset in listOf(0, 4, 8, 12, 16)) {
            reject(bytes.copyOf().also { ByteBuffer.wrap(it).putInt(offset, Int.MAX_VALUE - 1) })
        }
    }

    @Test fun compactInstructionsOmitUnusedWordsAndEncodeSignedConstants() {
        val program = VmBuilder().push(-1).push(64).add().build()
        val bytes = program.toByteArray()
        assertEquals(3, ByteBuffer.wrap(bytes).getInt(4))
        assertContentEquals(byteArrayOf(0xd0.toByte(), 3, -128, 1, 1, 0), bytes.copyOfRange(16, bytes.size))
        assertEquals(63, vm.run(VmProgram.fromByteArray(bytes)))
        for (value in listOf(Int.MIN_VALUE, -8193, -65, -64, 0, 63, 8191, 8192, Int.MAX_VALUE)) {
            val encoded = VmBuilder().push(value).build().toByteArray()
            assertEquals(value, vm.run(VmProgram.fromByteArray(encoded)))
        }
    }

    @Test fun readsV2AndRestrictsShortFormsToV3() {
        val body = byteArrayOf(3, 1, 3, -128, 1, 1, 0)
        val bytes = ByteBuffer.allocate(16 + body.size)
            .putInt(0x564D5000).putInt(2).putInt(8)
            .putInt(CRC32().apply { update(body) }.value.toInt()).put(body).array()
        val restored = VmProgram.fromByteArray(bytes)
        assertEquals(63, vm.run(restored))
        val compact = restored.toByteArray()
        assertEquals(bytes.size - 1, compact.size)
        ByteBuffer.wrap(compact).putInt(4, 2)
        assertFailsWith<IllegalArgumentException> { VmProgram.fromByteArray(compact) }
    }

    @Test fun shortFormsRoundTripAtBothEndsAndFallBackOutsideRange() {
        fun checkRange(op: VmCode, range: IntRange) {
            for (value in range.first - 1..range.last + 1) {
                if (value < 0 && op in listOf(VmCode.LOAD, VmCode.STORE, VmCode.CLEAR, VmCode.ENTER, VmCode.FRAME)) continue
                val words = ArrayList(List(104) { 0 })
                words[36] = op.code
                words[37] = if (op == VmCode.JMP || op == VmCode.JZ) 36 + 2 * value else value
                val bytes = VmProgram(words).toByteArray()
                assertEquals(words, VmProgram.fromByteArray(bytes).words)
                assertEquals(value in range, bytes.size == 16 + words.size / 2, "$op $value")
            }
        }
        for (op in listOf(VmCode.LOAD, VmCode.STORE)) {
            assertFailsWith<IllegalArgumentException> { VmProgram(arrayListOf(op.code, -1, VmCode.RET.code, 0)).toByteArray() }
        }
        checkRange(VmCode.PUSH, -1..14)
        checkRange(VmCode.LOAD, 0..15)
        checkRange(VmCode.STORE, 0..15)
        checkRange(VmCode.JMP, -16..15)
        checkRange(VmCode.JZ, 1..32)
        checkRange(VmCode.CLEAR, 0..15)
        checkRange(VmCode.ENTER, 0..7)
        checkRange(VmCode.FRAME, 0..7)
    }

    @Test fun readsLegacyProgramsAndRewritesCompactly() {
        val program = VmBuilder().push(42).build()
        val legacy = program.toLegacyByteArray()
        assertEquals(1, ByteBuffer.wrap(legacy).getInt(4))
        val restored = VmProgram.fromByteArray(legacy)
        assertEquals(program.words, restored.words)
        assertEquals(19, restored.toByteArray().size)
    }

    @Test fun normalizesUnusedLegacyPaddingWhenWritingV3() {
        val program = VmProgram(arrayListOf(VmCode.RET.code, 42))
        val canonical = VmBuilder().emit(VmCode.RET).build().toByteArray()
        assertEquals(3, VmProgram.inspect(canonical).version)
        assertContentEquals(canonical, program.toByteArray())
        assertContentEquals(canonical, VmProgram.fromByteArray(program.toLegacyByteArray()).toByteArray())
    }

    @Test fun rejectsInvalidInstructionsEvenWithMatchingChecksum() {
        fun reject(vararg body: Int) {
            val bytes = VmBuilder().push(1).build().toByteArray().copyOf(16 + body.size)
            for ((index, byte) in body.withIndex()) bytes[16 + index] = byte.toByte()
            ByteBuffer.wrap(bytes).putInt(12, CRC32().apply { update(bytes, 16, body.size) }.value.toInt())
            assertFailsWith<IllegalArgumentException> { VmProgram.fromByteArray(bytes) }
            assertFailsWith<IllegalArgumentException> { VmProgram.inspect(bytes) }
        }
        reject(0x6f, 0) // Unassigned opcode below the short forms.
        reject(VmCode.JEQ.code, 1, 0)
        reject(0x70, 0)
        reject(0, 0x90)
        reject(VmCode.JMP.code, 1, 0)
        reject(VmCode.GLOAD.code, 0x80, 2, 0)
        reject(0, 0, 0)
        reject(0, VmCode.PUSH.code)
        reject(VmCode.PUSH.code, 0x80)
        reject(VmCode.PUSH.code, 0x80, 0, 0)
        reject(VmCode.PUSH.code, 0xff, 0xff, 0xff, 0xff, 0x10, 0)
        reject(VmCode.PUSH.code, 0xff, 0xff, 0xff, 0xff, 0x80, 1, 0)
    }
}
