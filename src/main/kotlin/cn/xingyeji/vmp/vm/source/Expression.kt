package cn.xingyeji.vmp.vm.source

import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.evaluateBinary
import cn.xingyeji.vmp.vm.runtime.VmSession

// Compile-time and runtime expressions use the same precedence and integer operations.
internal val precedence = listOf(
    listOf("||"), listOf("&&"), listOf("|"), listOf("^"), listOf("&"),
    listOf("==", "!="), listOf("<", ">", "<=", ">=", "in", "!in"), listOf("<<", ">>", ">>>"),
    listOf("+", "-"), listOf("*", "/", "%")
).flatMapIndexed { level, ops -> ops.map { it to level } }.toMap()

internal val binary = mapOf(
    "+" to VmCode.ADD, "-" to VmCode.SUB, "*" to VmCode.MUL, "/" to VmCode.DIV, "%" to VmCode.MOD,
    "<" to VmCode.LT, ">" to VmCode.GT, "<=" to VmCode.LE, ">=" to VmCode.GE,
    "==" to VmCode.EQ, "!=" to VmCode.NE, "&" to VmCode.AND, "|" to VmCode.OR, "^" to VmCode.XOR,
    "<<" to VmCode.SHL, ">>" to VmCode.SHR, ">>>" to VmCode.USHR
)

internal fun Token.isMinMagnitude() = text.startsWith("2") && text.replace("_", "") == "2147483648"

internal fun Token.isMembership() = text == "in" || text == "!in"
internal val rangeOperators = setOf("..", "..<", "until", "downTo")
internal fun Token.rangeContains(value: Int, first: Int, last: Int): Boolean = when (text) {
    ".." -> value in first..last
    "..<", "until" -> value in first until last
    "downTo" -> value <= first && value >= last
    else -> fail("Expected '..', '..<', 'until' or 'downTo'")
}

/** Constants and switch labels cannot access a session. Debugger reads are lazy and never emit code. */
internal class ReadOnlyExpression(
    private val tokens: List<Token>,
    var pos: Int,
    private val session: VmSession? = null,
    private val resolve: (Token, Int) -> Int
) {
    val current get() = tokens[pos]

    private fun expect(text: String) {
        if (current.text != text) current.fail("Expected '$text'")
        pos++
    }

    fun parse(minLevel: Int = 0, depth: Int = 0, evaluate: Boolean = true): Int {
        if (depth >= 128) current.fail("Expression nesting too deep")
        if (current.text.isEmpty()) current.fail("Expected expression")
        val token = tokens[pos++]
        var value = when (token.text) {
            "(" -> parse(0, depth + 1, evaluate).also { expect(")") }
            "true" -> 1
            "false" -> 0
            "null" -> if (session != null) 0 else token.fail("Expected an integer constant")
            "-" -> if (current.isMinMagnitude()) tokens[pos++].integer(negative = true)
                else -parse(Int.MAX_VALUE, depth + 1, evaluate)
            "!" -> if (parse(Int.MAX_VALUE, depth + 1, evaluate) == 0) 1 else 0
            "~" -> parse(Int.MAX_VALUE, depth + 1, evaluate).inv()
            "len" -> {
                expect("(")
                val text = current.literal
                val length = if (text != null) {
                    pos++
                    text.codePointCount(0, text.length)
                } else {
                    if (session == null) current.fail("Expected a string literal")
                    val handle = parse(0, depth + 1, evaluate)
                    if (evaluate) session.arrayLength(handle) else 0
                }
                if (current.text == ",") pos++
                expect(")")
                length
            }
            else -> when {
                token.text.firstOrNull()?.isDigit() == true -> token.integer()
                session != null && current.text == "(" -> {
                    if (token.text != "local" && token.text != "global" && token.text != "stack") {
                        token.fail("Cannot call '${token.text}' in a read-only expression")
                    }
                    pos++
                    val index = parse(0, depth + 1, evaluate)
                    if (current.text == ",") pos++
                    expect(")")
                    when {
                        !evaluate -> 0
                        token.text == "local" -> session.inspectLocal(index)
                        token.text == "global" -> session.inspectGlobal(index)
                        else -> session.inspectStack(index)
                    }
                }
                token.text.firstOrNull()?.isNameStart() == true ->
                    if (evaluate || session == null) resolve(token, depth + 1) else 0
                else -> token.fail("Expected expression")
            }
        }
        while (session != null && current.text == "[") {
            pos++
            val index = parse(0, depth + 1, evaluate)
            expect("]")
            if (evaluate) value = session.inspectElement(value, index)
        }
        while (true) {
            val op = current
            val level = precedence[op.text] ?: break
            if (level < minLevel) break
            pos++
            val skip = (op.text == "&&" && value == 0) || (op.text == "||" && value != 0)
            val right = parse(level + 1, depth + 1, evaluate && !skip)
            if (op.isMembership()) {
                val range = current
                val inside = if (session != null && range.text == "." && tokens[pos + 1].text == "indices") {
                    pos += 2
                    evaluate && value in 0 until session.arrayLength(right)
                } else {
                    if (range.text !in rangeOperators) range.fail("Expected an integer range")
                    pos++
                    val last = parse(level + 1, depth + 1, evaluate)
                    range.rangeContains(value, right, last)
                }
                value = if (inside != (op.text == "!in")) 1 else 0
                continue
            }
            if (!evaluate) continue
            value = when (op.text) {
                "&&" -> if (value != 0 && right != 0) 1 else 0
                "||" -> if (value != 0 || right != 0) 1 else 0
                else -> {
                    if (right == 0 && (op.text == "/" || op.text == "%")) {
                        op.fail(if (session == null) "Constant division by zero" else "Division by zero")
                    }
                    evaluateBinary(binary.getValue(op.text), value, right, 0)
                }
            }
        }
        if (minLevel == 0 && current.text == "?") {
            pos++
            val yes = parse(0, depth + 1, evaluate && value != 0)
            expect(":")
            val no = parse(0, depth + 1, evaluate && value == 0)
            return if (value != 0) yes else no
        }
        return value
    }
}
