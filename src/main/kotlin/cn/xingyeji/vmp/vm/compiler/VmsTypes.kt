package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.source.Token

/** Structured representation of canonical XYJ type spellings (e.g. `Array<Fn<Int,Bool>>`). */
internal data class VmsType(val name: String, val arguments: List<VmsType> = emptyList()) {
    val isGeneric get() = arguments.isNotEmpty()
    val isFunction get() = name == "Fn" && arguments.isNotEmpty()

    fun specialize(types: Map<String, VmsType>): VmsType =
        if (!isGeneric) types[name] ?: this
        else VmsType(name, arguments.map { it.specialize(types) })

    fun dependsOn(parameters: Collection<String>): Boolean =
        name in parameters || arguments.any { it.dependsOn(parameters) }

    override fun toString(): String =
        if (arguments.isEmpty()) name else arguments.joinToString(",", "$name<", ">")

    companion object {
        fun parse(spelling: String): VmsType {
            val open = spelling.indexOf('<')
            if (open < 0) return VmsType(spelling)
            val head = spelling.substring(0, open)
            val args = mutableListOf<VmsType>()
            var start = open + 1
            var depth = 0
            for (i in start until spelling.lastIndex) when (spelling[i]) {
                '<' -> depth++
                '>' -> depth--
                ',' -> if (depth == 0) {
                    args += parse(spelling.substring(start, i))
                    start = i + 1
                }
            }
            args += parse(spelling.substring(start, spelling.lastIndex))
            return VmsType(head, args)
        }
    }
}

// Canonical type spelling has no spaces. Backed by VmsType parsing for consistency.
internal fun String.arguments(): List<String> = VmsType.parse(this).arguments.map { it.toString() }

internal fun String.specialize(types: Map<String, String>): String =
    when {
        types.isEmpty() -> this
        '<' !in this -> types[this] ?: this
        else -> VmsType.parse(this).specialize(types.mapValues { VmsType.parse(it.value) }).toString()
    }

internal class TypeBindings(private val parameters: List<String>) {
    private val bound = mutableMapOf<String, VmsType>()
    val types: Map<String, String> get() = if (bound.isEmpty()) emptyMap() else bound.mapValues { it.value.toString() }

    // map([1, 2], ...) must infer T from the array before hinting the lambda's input.
    fun argumentHint(formal: String): String? {
        if (parameters.isEmpty()) return formal
        val parsed = VmsType.parse(formal)
        val unknown = parameters.filterNot { it in bound }
        if (!parsed.dependsOn(unknown)) return parsed.specialize(bound).toString()
        if (!parsed.isFunction) return null
        val inputs = parsed.arguments.dropLast(1)
        if (inputs.any { it.dependsOn(unknown) }) return null
        return VmsType("Fn", inputs.map { it.specialize(bound) } + VmsType("?")).toString()
    }

    fun bind(token: Token, formal: String, actual: String) {
        bind(token, VmsType.parse(formal), VmsType.parse(actual))
    }

    private fun bind(token: Token, formal: VmsType, actual: VmsType) {
        if (formal.name in parameters && !formal.isGeneric) {
            val old = bound.putIfAbsent(formal.name, actual)
            if (old != null && old != actual) token.fail("Expected $old, got $actual")
        } else if (formal != actual || parameters.isNotEmpty()) {
            if (formal.name != actual.name || formal.arguments.size != actual.arguments.size) {
                token.fail("Expected $formal, got $actual")
            }
            for (i in formal.arguments.indices) bind(token, formal.arguments[i], actual.arguments[i])
        }
    }

    fun finish(token: Token) {
        for (param in parameters) if (param !in bound) token.fail("Cannot infer type parameter $param")
    }
}

internal fun String.dependsOn(parameters: List<String>): Boolean =
    parameters.isNotEmpty() && VmsType.parse(this).dependsOn(parameters)

internal val shifts = setOf("<<", ">>", ">>>")
internal val numeric = setOf("Int", "Long", "Float")
internal val arithmetic = mapOf(
    "Long" to mapOf(
        "+" to VmCode.LADD, "-" to VmCode.LSUB, "*" to VmCode.LMUL, "/" to VmCode.LDIV, "%" to VmCode.LREM,
        "&" to VmCode.LAND, "|" to VmCode.LOR, "^" to VmCode.LXOR,
        "<<" to VmCode.LSHL, ">>" to VmCode.LSHR, ">>>" to VmCode.LUSHR
    ),
    "Float" to mapOf("+" to VmCode.FADD, "-" to VmCode.FSUB, "*" to VmCode.FMUL, "/" to VmCode.FDIV, "%" to VmCode.FREM)
)

internal fun Token.isFloatLiteral() = text.firstOrNull()?.isDigit() == true &&
    !text.startsWith("0x", true) && !text.startsWith("0b", true) &&
    ('.' in text || text.endsWith("f", true) || text.contains("e", true))

internal fun Token.isLongLiteral() = text.firstOrNull()?.isDigit() == true && text.endsWith("L")
