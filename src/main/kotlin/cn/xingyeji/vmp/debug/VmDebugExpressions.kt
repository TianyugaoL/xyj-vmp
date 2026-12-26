package cn.xingyeji.vmp.debug

import cn.xingyeji.vmp.vm.source.ReadOnlyExpression
import cn.xingyeji.vmp.vm.source.tokenize
import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.runtime.VmSession

/** Keep token lists for repeated reads. Only the current frame and its visible scopes are inspected. */
internal class VmDebugExpressions(
    private val session: VmSession,
    private val assembly: VmAssembly,
    private val output: (String) -> Unit
) {
    private inner class Expression(val source: String) {
        private val tokens = tokenize(source)

        init {
            // A condition may reference names that are not in scope until the breakpoint is reached.
            read(0, evaluate = false)
        }

        fun read(pc: Int, evaluate: Boolean = true): Int {
            val parser = ReadOnlyExpression(tokens, 0, session) { token, _ ->
                val name = token.text
                val local = assembly.locals.lastOrNull { it.name == name && pc >= it.fromPc && pc < it.untilPc }
                when {
                    local != null -> session.inspectLocal(local.slot)
                    name in assembly.globals -> session.inspectGlobal(assembly.globals.getValue(name))
                    else -> assembly.constants[name] ?: token.fail("Unknown variable '$name'")
                }
            }
            val result = parser.parse(evaluate = evaluate)
            if (parser.current.text.isNotEmpty()) parser.current.fail("Unexpected '${parser.current.text}'")
            return result
        }
    }

    val stops = sortedSetOf<Int>()
    private val conditions = mutableMapOf<Int, Expression>()
    private val displays = linkedMapOf<Int, Expression>()
    private var nextId = 1
    private var temporary: Int? = null

    init {
        session.breakpointFilter = { pc ->
            val condition = conditions[pc]
            if (pc == temporary || condition == null) true
            else try {
                condition.read(pc) != 0
            } catch (e: IllegalArgumentException) {
                output("Condition error at pc=$pc: ${e.message}")
                true
            }
        }
    }

    fun until(pc: Int) {
        temporary = pc
        try {
            session.resume(stops + pc)
        } finally {
            temporary = null
        }
    }

    fun condition(pc: Int) = conditions[pc]?.let { " if ${it.source}" }.orEmpty()

    fun clear() {
        stops.clear()
        conditions.clear()
        output("breakpoints=$stops")
    }

    fun toggle(pc: Int, source: String?) = checked {
        if (pc in stops && (source == null || source == conditions[pc]?.source)) {
            stops.remove(pc)
            conditions.remove(pc)
        } else {
            if (source != null) conditions[pc] = Expression(source)
            stops.add(pc)
        }
        output("breakpoints=$stops")
    }

    fun evaluate(pc: Int, source: String) = checked {
        output("$source = ${Expression(source).read(pc)}")
    }

    fun display(pc: Int, source: String) = checked {
        val expression = Expression(source)
        val id = nextId++
        displays[id] = expression
        printDisplay(id, expression, pc)
    }

    fun show(pc: Int) {
        for ((id, expression) in displays) printDisplay(id, expression, pc)
    }

    private fun printDisplay(id: Int, expression: Expression, pc: Int) {
        val value = try {
            expression.read(pc).toString()
        } catch (e: IllegalArgumentException) {
            "<${e.message}>"
        }
        output("display #$id ${expression.source} = $value")
    }

    fun remove(id: String) {
        if (id == "all") displays.clear()
        else if (displays.remove(id.toIntOrNull() ?: -1) == null) return output("Unknown display '$id'")
        output("displays=${displays.keys}")
    }

    private fun checked(action: () -> Unit) {
        try {
            action()
        } catch (e: IllegalArgumentException) {
            output("Expression error: ${e.message}")
        }
    }
}
