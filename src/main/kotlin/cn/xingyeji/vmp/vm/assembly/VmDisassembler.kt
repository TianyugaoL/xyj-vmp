package cn.xingyeji.vmp.vm.assembly

import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmProgram
import java.util.BitSet
import java.util.HexFormat

class VmDisassembler {
    fun disassemble(program: VmProgram): String = buildString {
        for (pc in 0 until program.size step 2) {
            if (pc != 0) append('\n')
            append(pc).append(": ")
            val instruction = program.instructionAt(pc)
            val op = VmCode.fromCode(instruction.opcode)
            if (op == null) append("UNKNOWN ").append(instruction.opcode) else append(op.name)
            if (op == null || op.hasOperand) append(' ').append(instruction.operand)
        }
    }

    /** List the original file bytes, including instructions unreachable from the entry point. */
    fun disassembleBytes(bytes: ByteArray): String = disassembleBytes(bytes, emptyMap(), emptyMap())

    internal fun disassembleBytes(bytes: ByteArray, labels: Map<String, Int>, signatures: Map<String, String>): String {
        val names = labels.keys.groupBy { labels.getValue(it) }
        val targets = BitSet()
        val calls = BitSet()
        // Collect backward targets before printing, without retaining a full decoded program.
        VmProgram.visitEncoded(bytes) { _, op, operand, _, _ ->
            if (op.isBranch) targets.set(operand / 2)
            if (op == VmCode.CALL) calls.set(operand / 2)
        }

        fun target(pc: Int) = names[pc]?.first() ?: if (calls[pc / 2]) ".sub$pc" else ".L$pc"

        val hex = HexFormat.ofDelimiter(" ").withUpperCase()
        return buildString {
            append("OFFSET    BYTES                    PC: INSTRUCTION")
            VmProgram.visitEncoded(bytes) { pc, op, operand, offset, length ->
                val aliases = names[pc]
                if (aliases != null || targets[pc / 2]) {
                    for (name in aliases ?: listOf(target(pc))) {
                        append('\n').append(name).append(':')
                        when {
                            name in signatures -> append("  ; function ").append(signatures.getValue(name))
                            calls[pc / 2] -> append("  ; call target")
                        }
                    }
                }
                append('\n').append(hex.toHexDigits(offset)).append("  ")
                hex.formatHex(this, bytes, offset, offset + length)
                // The widest encoding is a pair of 32-bit words in v1.
                repeat(2 + (8 - length) * 3) { append(' ') }
                append(pc).append(": ").append(op.name)
                if (op.isBranch) append(' ').append(target(operand))
                else if (op.hasOperand) append(' ').append(operand)
            }
        }
    }
}
