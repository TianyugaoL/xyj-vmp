package cn.xingyeji.vmp.vm.source

internal data class Token(
    val text: String, val line: Int, val column: Int,
    val file: String? = null, val literal: String? = null, val method: String? = null
) {
    fun fail(message: String): Nothing {
        val prefix = file?.let { "$it: " }.orEmpty()
        throw IllegalArgumentException("${prefix}Line $line, column $column: $message")
    }
}

internal fun Char.isNameStart() = this == '_' || this in 'a'..'z' || this in 'A'..'Z'

// Decimal literals are signed. Hex and binary spellings also accept full 32-bit masks.
internal fun Token.integer(negative: Boolean = false): Int {
    if (!negative && text.all { it in '0'..'9' }) return text.toIntOrNull() ?: fail("Integer out of range")
    val radix = when {
        text.startsWith("0x", true) -> 16
        text.startsWith("0b", true) -> 2
        else -> 10
    }
    val digits = if (radix == 10) text else text.drop(2)
    if (digits.isEmpty() || digits.first() == '_' || digits.last() == '_' || "__" in digits ||
        digits.any { it != '_' && it.digitToIntOrNull(radix) == null }) fail("Invalid integer literal '$text'")
    val value = digits.replace("_", "").toLongOrNull(radix) ?: fail("Integer out of range")
    val limit = when {
        radix != 10 -> 0xffff_ffffL
        negative -> 2147483648L
        else -> Int.MAX_VALUE.toLong()
    }
    if (value > limit) fail("Integer out of range")
    return (if (negative) -value else value).toInt()
}
