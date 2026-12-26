package cn.xingyeji.vmp.debug

import cn.xingyeji.vmp.report.format
import cn.xingyeji.vmp.report.heapReport
import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.runtime.VmSession

internal class VmDebugger(private val input: () -> String?, private val output: (String) -> Unit) {
    private val help = "s (step), n (step over), sl (step line), nl (next line), out (step out), c (continue), " +
        "b PC|LABEL|[FILE]:LINE [if EXPR] (toggle), bl (list), clear (remove all), until TARGET (temporary stop), " +
        "bt (backtrace), functions, stats, heap, list [RADIUS], vars [FRAME], p NAME [FRAME], mem|text HANDLE|NAME [OFFSET [COUNT]], " +
        "eval EXPR, display [EXPR], undisplay ID|all, global NAME|INDEX, q (quit)"
    private val movement = setOf("s", "n", "sl", "nl", "out", "c")

    fun debug(session: VmSession, assembly: VmAssembly) {
        fun location(pc: Int) =
            assembly.sourceFiles.getOrNull(pc / 2)?.let { " file=$it" }.orEmpty() +
                assembly.sourceLines.getOrNull(pc / 2)?.let { " line=$it" }.orEmpty()

        val functions = assembly.program.functions.associateBy { it.name }
        fun address(target: String): Int? {
            val pc = if (':' in target) {
                val file = target.substringBeforeLast(':').ifEmpty { assembly.entryFile }
                val number = target.substringAfterLast(':').toIntOrNull() ?: return null
                assembly.sourceLines.indices.firstOrNull {
                    assembly.sourceLines[it] == number && assembly.sourceFiles.getOrNull(it) == file
                }?.times(2)
            } else target.toIntOrNull() ?: assembly.labels[target] ?: functions[target]?.entryPc
            return pc?.takeIf { it in 0 until assembly.program.size && it % 2 == 0 }
        }

        val view = VmDebugView(session, assembly, output)
        val expressions = VmDebugExpressions(session, assembly, output)
        val stops = expressions.stops
        val names = assembly.labels.entries.associate { it.value to it.key } +
            functions.values.associate { it.entryPc to it.name }
        var fault: Exception? = null
        var showDisplays = false
        output(help)
        while (true) {
            val state = session.snapshot()
            with(state) {
                val op = instruction?.name ?: "END"
                val arg = operand?.let { " $it" }.orEmpty()
                output("pc=$pc $op$arg steps=$steps stack=$stack locals=$locals returns=$returnAddresses${location(pc)}")
            }
            if (state.result != null) return output("result=${state.result}")
            if (showDisplays) expressions.show(state.pc)
            showDisplays = false
            val line = input()?.trim()
            if (line == null || line == "q") {
                if (fault != null) throw fault
                return
            }
            if (line in movement || line.startsWith("until ")) {
                if (fault != null) throw fault
                try {
                    when (line) {
                        "s" -> session.step()
                        "n" -> session.stepOver(stops)
                        "sl", "nl" -> {
                            if (assembly.sourceLines.isEmpty()) {
                                output("No source lines available. Use s or n.")
                                continue
                            }
                            session.stepLine(assembly, over = line == "nl", breakpoints = stops)
                        }
                        "out" -> session.stepOut(stops)
                        "c" -> session.resume(stops)
                        else -> {
                            val pc = address(line.substringAfter(' ').trim())
                            if (pc == null) {
                                output("Invalid breakpoint")
                                continue
                            }
                            expressions.until(pc)
                        }
                    }
                } catch (e: Exception) {
                    if (e !is IllegalArgumentException && e !is IllegalStateException && e !is ArithmeticException) throw e
                    fault = e
                    output("Fault: ${e.message}. Inspect the current state, then q to exit.")
                }
                showDisplays = true
                continue
            }
            when {
                line == "functions" -> {
                    if (functions.isEmpty()) output("No function metadata. Debug XYJ source to see signatures.")
                    for (function in functions.values) {
                        output("pc=${function.entryPc} ${function.format()}${location(function.entryPc)}")
                    }
                }
                line == "heap" -> output(session.heapReport(assembly))
                line == "stats" -> output(session.stats().format())
                line.startsWith("eval ") -> expressions.evaluate(state.pc, line.substringAfter(' ').trim())
                line.startsWith("display ") -> expressions.display(state.pc, line.substringAfter(' ').trim())
                line == "display" -> expressions.show(state.pc)
                line.startsWith("undisplay ") -> expressions.remove(line.substringAfter(' ').trim())
                line.startsWith("global ") -> {
                    val name = line.drop(7).trim()
                    val slot = assembly.globals[name] ?: name.toIntOrNull()
                    if (slot == null || slot !in 0 until VmCode.GLOBAL_COUNT) output("Invalid global")
                    else output("global[$slot]=" + session.inspectGlobal(slot))
                }
                line == "list" || line.startsWith("list ") -> view.listSource(state.pc, line)
                line == "vars" || line.startsWith("vars ") || line.startsWith("p ") -> view.variables(line, state)
                line.startsWith("mem ") || line.startsWith("text ") -> view.memory(line, state)
                line == "bt" -> session.backtrace().forEachIndexed { index, frame ->
                    val name = names[frame.entryPc] ?: if (frame.entryPc == 0) "main" else "@${frame.entryPc}"
                    output("#$index $name pc=${frame.pc} locals=${frame.locals}${location(frame.pc)}")
                }
                line == "bl" -> {
                    output("breakpoints=$stops")
                    for (pc in stops) {
                        val label = names[pc]?.let { " label=$it" }.orEmpty()
                        output("breakpoint pc=$pc$label${location(pc)}${expressions.condition(pc)}")
                    }
                }
                line == "clear" -> expressions.clear()
                line.startsWith("b ") -> {
                    val spec = line.substringAfter(' ').trim()
                    val target = spec.substringBefore(" if ").trim()
                    val condition = if (" if " in spec) spec.substringAfter(" if ").trim() else null
                    var pc = address(target)
                    // A conditional function breakpoint needs the callee's parameters after ENTER.
                    if (pc != null && condition != null && (target in assembly.labels || target in functions) &&
                        assembly.program[pc] == VmCode.ENTER.code && pc + 2 < assembly.program.size) {
                        pc += 2
                        if (assembly.program[pc] == VmCode.FRAME.code && pc + 2 < assembly.program.size) pc += 2
                    }
                    if (pc == null) output("Invalid breakpoint") else expressions.toggle(pc, condition)
                }
                else -> output(help)
            }
        }
    }
}
