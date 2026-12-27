package cn.xingyeji.vmp.report

/** Stable error categories and single-line JSONL formatting for tooling and editors. */
internal object VmDiagnostics {
    private val lineColPattern = Regex("""^(?:([^\n]+?):\s*)?Line (\d+), column (\d+):\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
    private val faultPattern = Regex("""^(.+?)(?::(\d+))?\s+pc=(\d+)\s+\S+\s+steps=(\d+):\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)

    private val quota = Regex(
        """ resource=(stack|heap|steps|callDepth) used=(\d+) requested=(\d+) limit=(\d+) unit=(\w+) source=(\w+) option=(--[a-z-]+)"""
    )

    fun classify(message: String, command: String?): String {
        val lower = message.lowercase()
        return when {
            lower.startsWith("steps=") || " stackPeak=" in message -> "stats"
            message.startsWith("COVERAGE ") -> "coverage"
            "execution timeout" in lower -> "timeout"
            "execution cancelled" in lower -> "cancelled"
            "steps limit" in lower || "stack overflow" in lower || "heap limit" in lower ||
                "exceeds limit" in lower || "handle space exhausted" in lower -> "resource"
            command in setOf("inspect", "disassemble") || "vmp header" in lower ||
                "vmp signature" in lower || "vmp version" in lower || "vmp checksum" in lower ||
                "vmp word count" in lower || "vmp operand" in lower || "trailing vmp" in lower ||
                "missing vmp" in lower || "truncated vmp" in lower -> "load"
            command == "test" && ("test failures" in lower || "no tests matched" in lower || "coverage below" in lower) -> "test"
            lineColPattern.matches(message) || command == "compile" -> "compile"
            "pc=" in message && "steps=" in message -> "runtime"
            "usage:" in lower || "unknown option" in lower || "missing value" in lower ||
                "expected a" in lower || "duplicate option" in lower -> "usage"
            else -> "io"
        }
    }

    fun formatJsonl(
        category: String,
        message: String,
        file: String? = null,
        line: Int? = null,
        column: Int? = null,
        pc: Int? = null,
        steps: Long? = null
    ): String = buildString {
        append('{')
        append("\"category\":").append(quote(category))
        append(",\"message\":").append(quote(message))
        append(",\"code\":").append(quote("VMP_" + category.uppercase()))
        if (category == "resource") quota.find(message)?.destructured?.let { (kind, used, request, limit, unit, source, option) ->
            append(",\"resource\":").append(quote(kind))
            append(",\"used\":$used,\"requested\":$request,\"limit\":$limit")
            append(",\"unit\":").append(quote(unit))
            append(",\"source\":").append(quote(source))
            append(",\"option\":").append(quote(option))
        }
        if (file != null) append(",\"file\":").append(quote(file))
        if (line != null) append(",\"line\":").append(line)
        if (column != null) append(",\"column\":").append(column)
        if (pc != null) append(",\"pc\":").append(pc)
        if (steps != null) append(",\"steps\":").append(steps)
        append('}')
    }

    fun formatError(error: Throwable, command: String?): String {
        val raw = error.message ?: error::class.simpleName.orEmpty()
        val category = classify(raw, command)
        lineColPattern.matchEntire(raw)?.let { match ->
            return formatJsonl(
                category = category,
                message = match.groupValues[4],
                file = match.groupValues[1].ifEmpty { null },
                line = match.groupValues[2].toIntOrNull(),
                column = match.groupValues[3].toIntOrNull()
            )
        }
        faultPattern.matchEntire(raw)?.let { match ->
            return formatJsonl(
                category = category,
                message = match.groupValues[5],
                file = match.groupValues[1],
                line = match.groupValues[2].toIntOrNull(),
                pc = match.groupValues[3].toIntOrNull(),
                steps = match.groupValues[4].toLongOrNull()
            )
        }
        return formatJsonl(category = category, message = raw)
    }

    fun quote(text: String): String = buildString {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
