package cn.xingyeji.vmp.vm.assembly

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmLocal
import cn.xingyeji.vmp.vm.model.VmProgram

class VmAssembler {
    private data class Instruction(val line: Int, val op: VmCode, val arg: String?)
    private val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")
    private val whitespace = Regex("\\s+")
    private val operations = VmCode.entries.associateBy { it.name }

    fun assemble(source: String): VmProgram = assembleWithSource(source).program

    internal fun assembleWithSource(source: String): VmAssembly {
        val labels = mutableMapOf<String, Int>()
        val instructions = mutableListOf<Instruction>()
        source.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            val line = index + 1
            var text = raw.substringBefore(';').substringBefore('#').trim()
            if (':' in text) {
                val prefix = text.substringBefore(':').trim()
                val pc = instructions.size * 2
                when {
                    prefix.all { it.isDigit() } ->
                        require(prefix.toIntOrNull() == pc) { "Line $line: expected address $pc" }
                    else -> {
                        require(identifier.matches(prefix)) { "Line $line: invalid label '$prefix'" }
                        require(labels.put(prefix, pc) == null) { "Line $line: duplicate label '$prefix'" }
                    }
                }
                text = text.substringAfter(':').trim()
            }
            if (text.isEmpty()) return@forEachIndexed
            val tokens = text.split(whitespace)
            val op = requireNotNull(operations[tokens.first().uppercase()]) {
                "Line $line: unknown instruction '${tokens.first()}'"
            }
            val count = if (op.hasOperand) 1 else 0
            require(tokens.size == count + 1) { "Line $line: $op expects $count operands" }
            instructions += Instruction(line, op, tokens.getOrNull(1))
        }

        require(instructions.isNotEmpty()) { "No instructions" }
        if (instructions.last().op != VmCode.RET || instructions.size * 2 in labels.values) {
            instructions += Instruction(instructions.last().line, VmCode.RET, null)
        }
        val size = instructions.size * 2
        val program = VmProgram.generate(size) { words ->
            var pc = 0
            for ((line, op, arg) in instructions) {
                val value = when {
                    arg == null -> 0
                    op.isBranch && identifier.matches(arg) ->
                        requireNotNull(labels[arg]) { "Line $line: undefined label '$arg'" }
                    else -> requireNotNull(arg.toIntOrNull()) { "Line $line: invalid Int '$arg'" }
                }
                try {
                    op.checkOperand(value, pc, size)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Line $line: ${e.message}", e)
                }
                words[pc++] = op.code
                words[pc++] = value
            }
        }
        return VmAssembly(program, labels, instructions.map { it.line })
    }
}
