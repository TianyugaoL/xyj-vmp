package cn.xingyeji.vmp.vm.model

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.EnumMap
import java.util.zip.CRC32

internal fun interface EncodedInstructionVisitor {
    fun visit(pc: Int, op: VmCode, operand: Int, offset: Int, length: Int)
}

private const val BLOCK_INSTRUCTIONS = 32
private fun blockCount(instructions: Int) = (instructions + BLOCK_INSTRUCTIONS - 1) / BLOCK_INSTRUCTIONS

internal class VmFileInfo(
    val version: Int,
    val fileBytes: Int,
    val headerBytes: Int,
    val instructions: Int
) {
    class Usage(var count: Int = 0, var bytes: Int = 0, var shortForms: Int = 0)

    val opcodes = EnumMap<VmCode, Usage>(VmCode::class.java)
    var runtimeBodyBytes = 0L
    val indexBytes get() = instructions.toLong() + blockCount(instructions) * Int.SIZE_BYTES.toLong()
    val decodedBytes get() = instructions * 2L * Int.SIZE_BYTES
    val shortForms get() = opcodes.values.sumOf { it.shortForms }
}

@JvmInline
internal value class VmInstruction(private val bits: Long) {
    constructor(opcode: Int, operand: Int) : this((opcode.toLong() shl 32) or (operand.toLong() and 0xffffffffL))
    val opcode get() = (bits shr 32).toInt()
    val operand get() = bits.toInt()
}

class VmProgram private constructor(
    private val code: Storage,
    internal val validated: Boolean,
    val functions: List<VmFunction> = emptyList()
) {
    // Only VMS compilation supplies these symbols. Sharing immutable storage keeps the v3 bytes unchanged.
    internal fun withFunctions(entries: List<VmFunction>) =
        VmProgram(code, validated, java.util.List.copyOf(entries))

    private interface Storage {
        val size: Int
        fun read(pc: Int): VmInstruction
    }

    private class Raw(val words: IntArray) : Storage {
        override val size get() = words.size
        override fun read(pc: Int) = VmInstruction(words[pc], words[pc + 1])
    }

    // Logical PCs stay stable across encodings. A block spans at most 32 * 6 bytes.
    private class Packed(val body: ByteArray, override val size: Int) : Storage {
        private val blocks = IntArray(blockCount(size / 2))
        private val offsets = ByteArray(size / 2)
        var canonical = true

        fun index(pc: Int, offset: Int) {
            val i = pc / 2
            if (i % BLOCK_INSTRUCTIONS == 0) blocks[i / BLOCK_INSTRUCTIONS] = offset
            offsets[i] = (offset - blocks[i / BLOCK_INSTRUCTIONS]).toByte()
        }

        override fun read(pc: Int): VmInstruction {
            val i = pc / 2
            var offset = blocks[i / BLOCK_INSTRUCTIONS] + (offsets[i].toInt() and 0xff)
            val opcode = body[offset++].toInt() and 0xff
            val form = byByte[opcode]
            if (form != null) return VmInstruction(form.op.code, form.operand(opcode, pc))
            val op = VmCode.fromCode(opcode)!!
            val operand = if (op.hasOperand) readOperand(op) { body[offset++].toInt() and 0xff } else 0
            return VmInstruction(opcode, operand)
        }
    }

    // Raw API clients can supply malformed words. Preserve their execution-time diagnostics.
    constructor(words: ArrayList<Int>) : this(Raw(words.toIntArray()), false)

    internal val size get() = code.size
    internal val encodedSize get() = (code as? Packed)?.body?.size
    internal fun instructionAt(pc: Int) = code.read(pc)
    internal operator fun get(index: Int): Int {
        val instruction = code.read(index and -2)
        return if (index % 2 == 0) instruction.opcode else instruction.operand
    }

    val words: ArrayList<Int> get() {
        val result = ArrayList<Int>(size)
        for (pc in 0 until size step 2) {
            val instruction = code.read(pc)
            result.add(instruction.opcode)
            result.add(instruction.operand)
        }
        return result
    }

    init {
        require(size > 0 && size % 2 == 0) { "wordsCount must be a positive even number" }
    }

    fun open() = words

    /** Check reachable stack operations without running the program or changing the raw API's execution policy. */
    fun verifyStack(): VmStackInfo {
        if (!validated) validate((code as Raw).words)
        return VmStackVerifier(this).verify()
    }

    /** Also check LOAD/STORE bounds for an invocation with this many integer arguments. */
    fun verifyLocals(argumentCount: Int = 0): VmStackInfo = verifyLocals(argumentCount, false)

    /** Optionally reject reads that rely on a frame's implicit zero initialization. */
    fun verifyLocals(argumentCount: Int, requireAssignment: Boolean): VmStackInfo {
        require(argumentCount >= 0) { "Negative argument count" }
        if (!validated) validate((code as Raw).words)
        return VmStackVerifier(this, argumentCount, requireAssignment).verify()
    }

    /** Check bounds and reject definite scalar inputs to operations requiring heap handles. */
    fun verifyReferences(argumentCount: Int = 0, requireAssignment: Boolean = false): VmStackInfo {
        require(argumentCount >= 0) { "Negative argument count" }
        if (!validated) validate((code as Raw).words)
        return VmStackVerifier(this, argumentCount, requireAssignment, checkReferences = true).verify()
    }

    fun toByteArray(): ByteArray {
        if (!validated) validate((code as Raw).words)
        val packed = if (code is Packed && code.canonical) code else pack()
        val buffer = ByteBuffer.allocate(Math.addExact(HEADER, packed.body.size))
        buffer.position(HEADER)
        buffer.put(packed.body)
        return finish(buffer, VERSION)
    }

    // Padding in old raw word pairs is not an operand and has no representation in v3.
    private fun pack(): Packed {
        var length = 0
        for (pc in 0 until size step 2) {
            val instruction = code.read(pc)
            val op = VmCode.fromCode(instruction.opcode)!!
            val operand = instruction.operand
            length = Math.addExact(length, packedLength(op, operand, pc))
        }
        val packed = Packed(ByteArray(length), size)
        val buffer = ByteBuffer.wrap(packed.body)
        for (pc in 0 until size step 2) {
            packed.index(pc, buffer.position())
            val instruction = code.read(pc)
            val op = VmCode.fromCode(instruction.opcode)!!
            val operand = instruction.operand
            val opcode = fileOpcode(op, operand, pc)
            buffer.put(opcode.toByte())
            if (op.hasOperand && opcode == op.code) {
                var value = encodedOperand(op, operand)
                while (value ushr 7 != 0) {
                    buffer.put((value or 0x80).toByte())
                    value = value ushr 7
                }
                buffer.put(value.toByte())
            }
        }
        return packed
    }

    // Compatibility fixtures only. Production writers always use v3.
    internal fun toLegacyByteArray(): ByteArray {
        if (!validated) validate((code as Raw).words)
        val length = Math.addExact(HEADER, Math.multiplyExact(size, Int.SIZE_BYTES))
        val buffer = ByteBuffer.allocate(length)
        buffer.position(HEADER)
        for (pc in 0 until size step 2) {
            val instruction = code.read(pc)
            buffer.putInt(instruction.opcode).putInt(instruction.operand)
        }
        return finish(buffer, LEGACY)
    }

    private fun finish(buffer: ByteBuffer, version: Int): ByteArray {
        buffer.position(0)
        buffer.putInt(MAGIC).putInt(version).putInt(size).putInt(checksum(buffer.array()))
        return buffer.array()
    }

    companion object {
        // Resolve labels in logical words before packing the final instruction stream.
        internal fun generate(size: Int, write: (IntArray) -> Unit) =
            checked(IntArray(size).also(write))

        internal fun checked(words: ArrayList<Int>) = checked(words.toIntArray())

        private fun checked(words: IntArray): VmProgram {
            validate(words)
            val program = VmProgram(Raw(words), true)
            return VmProgram(program.pack(), true)
        }

        private const val MAGIC = 0x564D5000 // VMP\0
        private const val LEGACY = 1
        private const val VERSION = 3
        private const val HEADER = 16

        private fun checksum(bytes: ByteArray) = CRC32().apply {
            update(bytes, HEADER, bytes.size - HEADER)
        }.value.toInt()

        private fun validate(words: IntArray) {
            for (pc in words.indices step 2) {
                val op = requireNotNull(VmCode.fromCode(words[pc])) { "Unknown opcode at pc=$pc" }
                op.checkOperand(words[pc + 1], pc, words.size)
            }
        }

        // Branch offsets count instructions from the current pc.
        private class ShortForm(val op: VmCode, val base: Int, val first: Int, val count: Int) {
            fun operand(opcode: Int, pc: Int): Int {
                val value = first + opcode - base
                return if (op.isBranch) pc + value * 2 else value
            }
        }

        private val shortForms = listOf(
            ShortForm(VmCode.JMP, 0x70, -16, 32),
            ShortForm(VmCode.JZ, 0x90, 1, 32),
            ShortForm(VmCode.LOAD, 0xb0, 0, 16),
            ShortForm(VmCode.STORE, 0xc0, 0, 16),
            ShortForm(VmCode.PUSH, 0xd0, -1, 16),
            ShortForm(VmCode.CLEAR, 0xe0, 0, 16),
            ShortForm(VmCode.ENTER, 0xf0, 0, 8),
            ShortForm(VmCode.FRAME, 0xf8, 0, 8)
        )
        private val byOpcode = arrayOfNulls<ShortForm>(256)
        private val byByte = arrayOfNulls<ShortForm>(256)

        init {
            for (form in shortForms) {
                check(byOpcode[form.op.code] == null)
                byOpcode[form.op.code] = form
                for (byte in form.base until form.base + form.count) {
                    check(VmCode.fromCode(byte) == null && byByte[byte] == null)
                    byByte[byte] = form
                }
            }
        }

        private fun packedLength(op: VmCode, operand: Int, pc: Int): Int {
            if (!op.hasOperand || fileOpcode(op, operand, pc) != op.code) return 1
            val bits = Int.SIZE_BITS - encodedOperand(op, operand).countLeadingZeroBits()
            return 1 + maxOf(1, (bits + 6) / 7)
        }

        private fun fileOpcode(op: VmCode, operand: Int, pc: Int): Int {
            val form = byOpcode[op.code] ?: return op.code
            val value = if (op.isBranch) (operand - pc) / 2 else operand
            val index = value - form.first
            return if (index in 0 until form.count) form.base + index else op.code
        }

        private fun encodedOperand(op: VmCode, value: Int) =
            if (op.hasSignedOperand) (value shl 1) xor (value shr 31) else value

        private inline fun readOperand(op: VmCode, next: () -> Int): Int {
            var value = 0
            for (shift in 0..28 step 7) {
                val byte = next()
                require(shift < 28 || byte <= 0x0f) { "VMP operand overflow" }
                require(shift == 0 || byte != 0) { "Overlong VMP operand" }
                value = value or ((byte and 0x7f) shl shift)
                if (byte < 0x80) {
                    return if (op.hasSignedOperand) (value ushr 1) xor -(value and 1) else value
                }
            }
            error("Unreachable")
        }

        private class Header(val version: Int, val count: Int)

        private fun readHeader(buffer: ByteBuffer): Header {
            val bytes = buffer.array()
            require(bytes.size >= HEADER) { "Incomplete VMP header" }
            require(buffer.int == MAGIC) { "Invalid VMP signature" }
            val version = buffer.int
            require(version in LEGACY..VERSION) { "Unsupported VMP version" }
            val count = buffer.int
            val bodySize = bytes.size - HEADER
            val instructions = count / 2
            val validLength = if (version == LEGACY) {
                count * 4L == bodySize.toLong()
            } else {
                bodySize >= instructions && bodySize <= instructions * 6L
            }
            require(count > 0 && count % 2 == 0 && validLength) {
                "Invalid VMP word count: $count"
            }
            require(buffer.int == checksum(bytes)) { "VMP checksum mismatch" }
            return Header(version, count)
        }

        private inline fun readInstructions(
            buffer: ByteBuffer, header: Header,
            accept: (pc: Int, op: VmCode, operand: Int, bytes: Int, shortForm: Boolean) -> Unit
        ) {
            for (pc in 0 until header.count step 2) {
                require(buffer.hasRemaining()) { "Missing VMP opcode at pc=$pc" }
                val start = buffer.position()
                val opcode = if (header.version == LEGACY) buffer.int else buffer.get().toInt() and 0xff
                val form = if (header.version >= 3) byByte[opcode] else null
                val op = form?.op ?: requireNotNull(VmCode.fromCode(opcode)) { "Unknown opcode at pc=$pc" }
                val operand = when {
                    header.version == LEGACY -> buffer.int
                    form != null -> form.operand(opcode, pc)
                    op.hasOperand -> readOperand(op) {
                        require(buffer.hasRemaining()) { "Truncated VMP operand" }
                        buffer.get().toInt() and 0xff
                    }
                    else -> 0
                }
                op.checkOperand(operand, pc, header.count)
                accept(pc, op, operand, buffer.position() - start, form != null)
            }
            require(!buffer.hasRemaining()) { "Trailing VMP bytes" }
        }

        // Offsets include the header and describe the original encoding, even for legacy files.
        internal fun visitEncoded(bytes: ByteArray, visitor: EncodedInstructionVisitor) {
            val buffer = ByteBuffer.wrap(bytes)
            val header = readHeader(buffer)
            readInstructions(buffer, header) { pc, op, operand, length, _ ->
                visitor.visit(pc, op, operand, buffer.position() - length, length)
            }
        }

        internal fun inspect(bytes: ByteArray): VmFileInfo {
            val buffer = ByteBuffer.wrap(bytes)
            val header = readHeader(buffer)
            val info = VmFileInfo(header.version, bytes.size, HEADER, header.count / 2)
            readInstructions(buffer, header) { pc, op, operand, size, shortForm ->
                // Only v1 is repacked on load. Preserve even noncanonical v2/v3 lengths.
                info.runtimeBodyBytes += if (header.version == LEGACY) packedLength(op, operand, pc) else size
                val usage = info.opcodes.getOrPut(op) { VmFileInfo.Usage() }
                usage.count++
                usage.bytes += size
                if (shortForm) usage.shortForms++
            }
            return info
        }

        /** Read a .vmp file after checking its header and optional size budgets with 64-bit arithmetic. */
        internal fun readFile(file: File, maxFileBytes: Long? = null, maxWords: Int? = null): ByteArray {
            require(file.isFile) { "Expected a regular file: $file" }
            RandomAccessFile(file, "r").use { input ->
                val fileSize = input.length()
                require(fileSize >= HEADER) { "Incomplete VMP header" }
                if (maxFileBytes != null) {
                    require(fileSize <= maxFileBytes) {
                        "VMP file size $fileSize exceeds limit $maxFileBytes bytes"
                    }
                }
                val headerBytes = ByteArray(HEADER)
                input.readFully(headerBytes)
                val header = ByteBuffer.wrap(headerBytes)
                require(header.int == MAGIC) { "Invalid VMP signature" }
                val version = header.int
                require(version in LEGACY..VERSION) { "Unsupported VMP version" }
                val count = header.int
                val bodySize = fileSize - HEADER
                val instructions = count / 2L
                val validLength = if (version == LEGACY) {
                    count * 4L == bodySize
                } else {
                    bodySize >= instructions && bodySize <= instructions * 6L
                }
                require(count > 0 && count % 2 == 0 && validLength) {
                    "Invalid VMP word count: $count"
                }
                if (maxWords != null) {
                    require(count <= maxWords) {
                        "VMP decoded word count $count exceeds limit $maxWords"
                    }
                }
                val bytes = ByteArray(Math.toIntExact(fileSize))
                headerBytes.copyInto(bytes)
                input.readFully(bytes, HEADER, Math.toIntExact(bodySize))
                return bytes
            }
        }

        fun fromByteArray(bytes: ByteArray): VmProgram {
            val buffer = ByteBuffer.wrap(bytes)
            val header = readHeader(buffer)
            if (header.version == LEGACY) {
                val words = IntArray(header.count)
                buffer.asIntBuffer().get(words)
                return checked(words)
            }
            val packed = Packed(bytes.copyOfRange(HEADER, bytes.size), header.count)
            var bufferPosition = 0
            readInstructions(ByteBuffer.wrap(packed.body), header) { pc, op, operand, length, _ ->
                packed.index(pc, bufferPosition)
                bufferPosition += length
                if (length > 1 && fileOpcode(op, operand, pc) != op.code) packed.canonical = false
            }
            return VmProgram(packed, true)
        }
    }
}
