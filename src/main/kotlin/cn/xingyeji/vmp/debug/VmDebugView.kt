package cn.xingyeji.vmp.debug

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmSnapshot
import cn.xingyeji.vmp.vm.runtime.VmSession

/** Read-only debugger commands. All source and scope data belong to the loaded program. */
internal class VmDebugView(
    private val session: VmSession,
    private val assembly: VmAssembly,
    private val output: (String) -> Unit
) {
    private val whitespace = Regex("\\s+")

    fun listSource(pc: Int, command: String) {
        val radius = command.substringAfter(' ', "2").trim().toIntOrNull()
        if (radius == null || radius !in 0..20) return output("Expected list [RADIUS] (0..20)")
        val line = assembly.sourceLines.getOrNull(pc / 2) ?: return output("No source lines available.")
        val file = assembly.sourceFiles.getOrNull(pc / 2)
        val source = assembly.sources[file] ?: return output("No source lines available.")
        val first = maxOf(1, line - radius)
        source.removePrefix("\uFEFF").lineSequence().drop(first - 1).take(line + radius - first + 1)
            .forEachIndexed { index, text ->
                val number = first + index
                val mark = if (number == line) ">" else " "
                output("$mark ${file?.let { "$it:" }.orEmpty()}$number | $text")
            }
    }

    // Resolve innermost locals last. A suspended frame points at its CALL instruction.
    private fun visible(pc: Int, locals: List<Int>): Map<String, Int> = buildMap {
        putAll(assembly.constants)
        for ((name, slot) in assembly.globals) put(name, session.inspectGlobal(slot))
        for (local in assembly.locals) {
            if (pc >= local.fromPc && pc < local.untilPc && local.slot in locals.indices) put(local.name, locals[local.slot])
        }
    }

    fun variables(command: String, state: VmSnapshot) {
        val args = command.split(whitespace)
        val single = args[0] == "p"
        val frameIndex = if (single) 2 else 1
        val index = if (args.size <= frameIndex) 0 else args[frameIndex].toIntOrNull()
        if (args.size !in frameIndex..frameIndex + 1 || index == null || index !in 0..state.returnAddresses.size) {
            return output("Expected vars [FRAME] or p NAME [FRAME] (see bt)")
        }
        val values = if (index == 0) visible(state.pc, state.locals) else {
            val frame = session.backtrace()[index]
            visible(frame.pc, frame.locals)
        }
        if (!single) return output("vars#$index=$values")
        val name = args[1]
        val value = values[name] ?: return output("Unknown variable '$name' in frame #$index")
        output("$name=$value")
    }

    fun memory(command: String, state: VmSnapshot) {
        val parts = command.split(whitespace)
        val handle = parts[1].toIntOrNull() ?: visible(state.pc, state.locals)[parts[1]]
        val offset = if (parts.size < 3) 0 else parts[2].toIntOrNull()
        val count = if (parts.size < 4) 32 else parts[3].toIntOrNull()
        if (parts.size > 4 || handle == null || offset == null || offset < 0 || count == null || count !in 1..256) {
            return output("Expected ${parts[0]} HANDLE|NAME [OFFSET [COUNT]] (count 1..256)")
        }
        try {
            val length = session.arrayLength(handle)
            val page = session.inspectArray(handle, offset, count)
            val position = if (parts.size > 2) " offset=$offset" else ""
            val more = page.size < length - offset
            if (parts[0] == "text") {
                val preview = quoted(page, offset)
                output("text=$handle length=$length$position $preview" + if (more) " ..." else "")
            } else {
                val suffix = if (more) ", ...]" else "]"
                output("array=$handle length=$length$position " + page.joinToString(prefix = "[", postfix = suffix))
            }
        } catch (e: IllegalArgumentException) {
            output(e.message.orEmpty())
        }
    }

    private fun quoted(page: IntArray, offset: Int) = buildString {
        append('"')
        for ((index, cp) in page.withIndex()) {
            require(Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                "Invalid Unicode value $cp at index ${offset + index}"
            }
            when (cp) {
                '\n'.code -> append("\\n")
                '\t'.code -> append("\\t")
                '\r'.code -> append("\\r")
                '\\'.code -> append("\\\\")
                '"'.code -> append("\\\"")
                else -> if (Character.isISOControl(cp)) append("\\u%04x".format(cp)) else appendCodePoint(cp)
            }
        }
        append('"')
    }
}
