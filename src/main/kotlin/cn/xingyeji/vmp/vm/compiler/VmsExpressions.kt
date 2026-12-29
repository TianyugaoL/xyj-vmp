package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.source.*
import java.util.TreeMap

private val numericMethods = mapOf("toInt" to "Int", "toLong" to "Long", "toFloat" to "Float")
private val narrowingMethods = mapOf("toByte" to VmCode.I2B, "toShort" to VmCode.I2S, "toUShort" to VmCode.I2C)

private fun Compiler.convertNumber(token: Token, from: String?, to: String) {
    if (from !in numeric) token.fail("Expected a number")
    if (from != to) emit(token, VmCode.valueOf("${from!!.first()}2${to.first()}"))
}

internal fun Compiler.integerExpression() {
    val token = current
    val actual = expression()
    if (typed) checkType(token, "Int", actual)
}

// Each outcome records only the immutable locals known to be present on every
// path producing it. A short-circuited operand may never have been evaluated.
internal class NullGuard(
    val yes: Set<Int> = emptySet(),
    val no: Set<Int> = emptySet()
) {
    fun combine(and: Boolean, rhs: NullGuard): NullGuard {
        if (this === NONE && rhs === NONE) return NONE
        return if (and) {
            NullGuard(yes + rhs.yes, no intersect (yes + rhs.no))
        } else {
            NullGuard(yes intersect (no + rhs.yes), no + rhs.no)
        }
    }

    companion object {
        val NONE = NullGuard()
    }
}

internal fun Compiler.predicate(level: Int = 0): NullGuard {
    val token = current
    var guard = NullGuard.NONE
    val actual = expression(level, onGuard = { guard = it })
    if (typed) checkType(token, "Bool", actual)
    return guard
}

internal fun Compiler.condition(token: Token, falseTarget: String): NullGuard {
    expect("(")
    val guard = predicate()
    expect(")")
    branch(token, VmCode.JZ, falseTarget)
    return guard
}

private fun Compiler.nullGuard(start: Int, end: Int): NullGuard {
    if (end - start != 3) return NullGuard.NONE
    val name = when {
        tokens[start].text == "null" -> tokens[start + 2].text
        tokens[start + 2].text == "null" -> tokens[start].text
        else -> return NullGuard.NONE
    }
    val index = locals.indexOfLast { it.name == name }
    val local = locals.getOrNull(index) ?: return NullGuard.NONE
    if (!local.readOnly || local.type?.endsWith('?') != true) return NullGuard.NONE
    return if (tokens[start + 1].text == "!=") NullGuard(yes = setOf(index)) else NullGuard(no = setOf(index))
}

internal inline fun <T> Compiler.withGuard(slots: Set<Int>, body: () -> T): T {
    if (slots.isEmpty()) return body()
    val originals = slots.associateWith { locals[it] }
    for ((slot, local) in originals) locals[slot] = local.copy(type = local.type!!.removeSuffix("?"))
    return try {
        body()
    } finally {
        for ((slot, local) in originals) locals[slot] = local
    }
}

internal fun Compiler.conditional(token: Token, onPresent: (Int) -> Unit): Boolean {
    val end = builder.forwardTarget(label())
    var test = token
    var fallsThrough = false
    while (true) {
        val otherwise = builder.forwardTarget(label())
        val guard = condition(test, otherwise)
        val stops = withGuard(guard.yes) { block() }
        val hasElse = match("else")
        if (!stops && hasElse) branch(test, VmCode.JMP, end)
        builder.label(otherwise)
        fallsThrough = fallsThrough || !stops
        if (!hasElse) {
            if (!fallsThrough) guard.no.forEach(onPresent)
            fallsThrough = true
            break
        }
        test = current
        if (match("if")) continue
        if (!withGuard(guard.no) { block() }) fallsThrough = true
        break
    }
    builder.label(end)
    return !fallsThrough
}

internal fun Compiler.wideOperation(token: Token, type: String, operation: String) {
    val op = arithmetic.getValue(type)[operation]
    if (op != null) {
        emit(token, op)
        return
    }
    if (operation !in listOf("==", "!=", "<", ">", "<=", ">=")) token.fail("Invalid $type operator $operation")
    emit(token, when {
        type == "Long" -> VmCode.LCMP
        operation == "<" || operation == "<=" -> VmCode.FCMPG
        else -> VmCode.FCMPL
    })
    emit(token, VmCode.PUSH, 0)
    emit(token, binary.getValue(operation))
}

// Matching a when label uses the same value semantics as == and !=.
internal fun Compiler.equality(token: Token, left: String?, right: String?, negate: Boolean) {
    when {
        left == "null" || right == "null" -> {
            val other = if (left == "null") right else left
            if (other != "null" && !isHandle(other)) token.fail("Cannot compare $other with null")
            emit(token, if (negate) VmCode.NE else VmCode.EQ)
        }
        left.isNullable() || right.isNullable() -> {
            val a = left?.removeSuffix("?")
            val b = right?.removeSuffix("?")
            if (a != b) token.fail("Cannot compare $left and $right")
            equality(token, a, b, negate)
        }
        left in arithmetic || right in arithmetic -> {
            if (left != right) token.fail("Expected $left, got $right")
            wideOperation(token, checkNotNull(left), if (negate) "!=" else "==")
        }
        textComparison(left, right) -> {
            emit(token, VmCode.TEXT_EQ)
            if (negate) {
                emit(token, VmCode.PUSH, 0)
                emit(token, VmCode.EQ)
            }
        }
        else -> {
            if (typed || left in enums || right in enums) {
                checkType(token, left, right)
                if (left in generics) token.fail("Generic values cannot be compared")
            }
            emit(token, if (negate) VmCode.NE else VmCode.EQ)
        }
    }
}

internal fun Compiler.expression(
    minLevel: Int = 0, hint: String? = null, forSource: Boolean = false,
    onGuard: ((NullGuard) -> Unit)? = null
): String? {
    enterSyntax()
    val first = pos
    var guard = NullGuard.NONE
    var type = primary(hint, forSource) { guard = it }
    while (true) {
        val op = current
        val level = precedence[op.text] ?: break
        if (level < minLevel) break
        if ((op.text == "-" || op.isMembership()) && startsWhenArm()) break
        pos++
        if (op.isMembership()) {
            guard = NullGuard.NONE
            membership(op, type)
            type = "Bool"
        } else if (op.text == "&&" || op.text == "||") {
            if (typed) checkType(op, "Bool", type)
            val and = op.text == "&&"
            val rhs = withGuard(if (and) guard.yes else guard.no) {
                shortCircuit(op, level + 1)
            }
            guard = guard.combine(and, rhs)
            type = "Bool"
        } else {
            val start = pos
            val right = expression(level + 1)
            val isEquality = op.text == "==" || op.text == "!="
            when {
                // readln() uses handle zero for EOF, distinct from an empty string.
                isEquality && type == "String" && pos == start + 1 && tokens[start].text == "0" ->
                    emit(op, if (op.text == "==") VmCode.EQ else VmCode.NE)
                isEquality -> equality(op, type, right, negate = op.text == "!=")
                type in arithmetic || right in arithmetic -> {
                    if (type == "Long" && op.text in shifts) {
                        checkType(op, "Int", right)
                        wideOperation(op, type, op.text)
                        continue
                    }
                    if (type != right) op.fail("Expected $type, got $right")
                    wideOperation(op, checkNotNull(type), op.text)
                    if (op.text in arithmetic.getValue(type)) continue
                }
                op.text == "+" && (type == "String" || right == "String") -> {
                    checkType(op, "String", type)
                    checkType(op, "String", right)
                    emit(op, VmCode.CONCAT)
                    type = "String"
                    continue
                }
                else -> {
                    if (typed || type in enums || right in enums) {
                        checkType(op, type, right)
                        checkType(op, "Int", type)
                        if (type in generics) op.fail("Generic values cannot be compared")
                    }
                    if (type == "String" || right == "String" ||
                        type in records || right in records) op.fail("Invalid operands for '${op.text}'")
                    emit(op, binary.getValue(op.text))
                }
            }
            guard = if (isEquality) nullGuard(first, pos) else NullGuard.NONE
            type = if (isEquality || op.text in listOf("<", ">", "<=", ">=")) "Bool" else "Int"
        }
    }
    if (minLevel == 0 && current.text == "?:") {
        guard = NullGuard.NONE
        val op = tokens[pos++]
        if (type == "null") {
            emit(op, VmCode.DROP)
            type = expression(hint = hint)
        } else {
            requireHandle(op, type)
            type = fallback(op, type, null)
        }
    }
    // Parse both arms at the lowest precedence so a ? b : c ? d : e associates right.
    if (minLevel == 0 && current.text == "?") {
        val question = tokens[pos++]
        if (typed) checkType(question, "Bool", type)
        type = conditionalValue(question, ":", hint, guard)
        guard = NullGuard.NONE
    }
    onGuard?.invoke(guard)
    nesting--
    return type
}

internal fun Compiler.isHandle(type: String?): Boolean {
    val base = type?.removeSuffix("?")?.substringBefore('<')
    return base == "String" || base == "Array" || base in records
}

private fun Compiler.requireHandle(token: Token, type: String?) {
    if (!isHandle(type)) token.fail("Expected String, Array or record before '${token.text}', got ${type ?: "unknown type"}")
}

// Each failed receiver test leaves one zero on the stack. A successful
// scalar access can also produce zero, so only test the result for handles.
private fun Compiler.fallback(op: Token, type: String?, missing: String?): String? {
    val end = builder.forwardTarget(label())
    if (isHandle(type)) {
        emit(op, VmCode.DUP)
        branch(op, VmCode.JNZ, end)
    } else {
        branch(op, VmCode.JMP, end)
    }
    if (missing != null) builder.label(missing)
    emit(op, VmCode.DROP)
    if (current.text in listOf("", ")", "]", "}", ",", ";")) op.fail("Expected fallback expression after '?:'")
    val present = type?.removeSuffix("?")
    val value = expression(hint = present)
    val result = if (isHandle(type)) joinTypes(op, present, value) else {
        checkType(op, type, value)
        type
    }
    builder.label(end)
    return result
}

internal fun Compiler.conditionalValue(token: Token, separator: String, hint: String?, guard: NullGuard): String? {
    val otherwise = builder.forwardTarget(label())
    val end = builder.forwardTarget(label())
    branch(token, VmCode.JZ, otherwise)
    val yes = withGuard(guard.yes) { expression(hint = hint) }
    expect(separator)
    branch(token, VmCode.JMP, end)
    builder.label(otherwise)
    val no = withGuard(guard.no) { expression(hint = hint) }
    builder.label(end)
    return joinTypes(token, yes, no)
}

internal fun Compiler.shortCircuit(op: Token, rightLevel: Int): NullGuard {
    val onZero = builder.forwardTarget(label())
    val end = builder.forwardTarget(label())
    branch(op, VmCode.JZ, onZero)
    if (op.text == "||") {
        emit(op, VmCode.PUSH, 1)
        branch(op, VmCode.JMP, end)
        builder.label(onZero)
    }
    val guard = predicate(rightLevel)
    emit(op, VmCode.PUSH, 0)
    emit(op, VmCode.NE)
    if (op.text == "&&") {
        branch(op, VmCode.JMP, end)
        builder.label(onZero)
        emit(op, VmCode.PUSH, 0)
    }
    builder.label(end)
    return guard
}

internal fun Compiler.endsArguments(index: Int): Boolean = tokens.getOrNull(index)?.text == ")" ||
    (tokens.getOrNull(index)?.text == "," && tokens.getOrNull(index + 1)?.text == ")")

internal fun Compiler.endArguments() {
    match(",")
    expect(")")
}

internal fun Compiler.directLiteral() = current.literal != null && endsArguments(pos + 1)

internal fun Compiler.stringLiteral(token: Token, value: String) {
    emit(token, VmCode.PUSH, value.codePointCount(0, value.length))
    emit(token, VmCode.ALLOC)
    var offset = 0
    var index = 0
    while (offset < value.length) {
        val cp = value.codePointAt(offset)
        emit(token, VmCode.DUP)
        emit(token, VmCode.PUSH, index++)
        emit(token, VmCode.PUSH, cp)
        emit(token, VmCode.ASET)
        offset += Character.charCount(cp)
    }
}

internal fun Compiler.stringTemplate() {
    expect("(")
    var first = true
    do {
        val part = current
        when (val type = expression()) {
            "String" -> Unit
            "Int" -> emit(part, VmCode.I2TEXT)
            "Bool" -> emit(part, VmCode.B2TEXT)
            "Long" -> emit(part, VmCode.L2TEXT)
            "Float" -> emit(part, VmCode.F2TEXT)
            else -> part.fail("Cannot interpolate ${type ?: "an untyped value"}")
        }
        if (!first) emit(part, VmCode.CONCAT)
        first = false
    } while (match(","))
    expect(")")
}

internal fun Compiler.arrayLiteral(token: Token, hint: String?, close: String = "]"): String {
    val declared = hint?.takeIf { it.startsWith("Array<") }?.arguments()?.single()
    var element = declared
    var homogeneous = true
    val length = builder.size
    emit(token, VmCode.PUSH, 0)
    emit(token, VmCode.ALLOC)
    var count = 0
    if (!match(close)) {
        do {
            emit(token, VmCode.DUP)
            emit(token, VmCode.PUSH, count++)
            val item = current
            val actual = expression(hint = element)
            if (typed) checkType(item, element, actual)
            if (declared == null) {
                if (count == 1) element = actual else if (element != actual) homogeneous = false
            }
            emit(token, VmCode.ASET)
        } while (match(",") && current.text != close)
        expect(close)
    }
    builder.setArrayLength(length, count)
    return if (homogeneous && element != null) "Array<$element>" else "Array"
}

internal fun Compiler.elementType(token: Token, owner: String?): String? = when {
    owner.isNullable() -> token.fail("Cannot index or measure $owner before a null check")
    owner == "String" -> "Int"
    owner?.startsWith("Array<") == true -> owner.arguments().single()
    owner == null || owner == "Array" -> null
    typed -> token.fail("Expected an array or String, got $owner")
    else -> null
}

internal fun Compiler.isLengthProperty(owner: String?, member: String): Boolean = when (member) {
    "length" -> owner == "String"
    "size" -> owner == "Array" || owner?.startsWith("Array<") == true
    else -> false
}

// Dynamic subscripts leave the index on the stack. Optimized fields encode it in the instruction.
internal data class Subscript(
    val type: String?, val field: Int? = null,
    val sliceArity: Int = 0
) {
    val read get() = when {
        sliceArity != 0 -> VmCode.SLICE
        field != null -> VmCode.GETFIELD
        else -> VmCode.AGET
    }
    val write get() = if (field == null) VmCode.ASET else VmCode.SETFIELD
    val operand get() = field ?: sliceArity
}

internal fun Compiler.subscript(owner: String?, assignment: Boolean = false): Subscript {
    owner.requirePresent(current)
    if (match("[")) {
        if (owner?.substringBefore('<') in records) current.fail("Access struct members by name")
        val start = current
        if (start.text == ":") emit(start, VmCode.PUSH, 0) else checkType(start, "Int", expression())
        if (match(":")) {
            if (assignment) start.fail("Cannot assign to a slice")
            elementType(start, owner)
            val openEnd = current.text == "]"
            if (!openEnd) checkType(current, "Int", expression())
            expect("]")
            return Subscript(owner, sliceArity = if (openEnd) 2 else 3)
        }
        expect("]")
        return Subscript(elementType(current, owner))
    }
    expect(".")
    val member = name()
    if (isLengthProperty(owner, member.text)) member.fail("Property '${member.text}' is read-only")
    val base = owner?.substringBefore('<')
    val fields = records[base] ?: member.fail("Expected a struct before '${member.text}'")
    val index = fields.indexOfFirst { it.name == member.text }
    if (index < 0) member.fail("Unknown field '${member.text}' on $owner")
    if (assignment && fields[index].readOnly && current.text != "[" && current.text != ".") {
        member.fail("Cannot assign to val field '${member.text}'")
    }
    if (!optimize) emit(member, VmCode.PUSH, index)
    val bindings = recordParams[base].orEmpty().zip(checkNotNull(owner).arguments()).toMap()
    return Subscript(fields[index].type.specialize(bindings), if (optimize) index else null)
}

// Ordinary positional calls allocate no order list. A named argument starts
// tracking the slots already filled, including a possible extension receiver.
private inline fun Compiler.argumentOrder(
    callee: Token, count: Int, order: MutableList<Int>?, lookup: (String) -> Int
): MutableList<Int>? {
    val label = current
    if (tokens.getOrNull(pos + 1)?.text != "=") {
        if (order != null) label.fail("Positional argument after named argument")
        return null
    }
    val slot = lookup(label.text)
    if (slot < 0) label.fail("Unknown parameter '${label.text}' for '${callee.text}'")
    val slots = order ?: MutableList(count) { it }
    if (slot in slots) label.fail("Duplicate argument '${label.text}'")
    slots += slot
    pos += 2
    return slots
}

internal fun Compiler.construct(token: Token, fields: List<Compiler.Field>): String {
    val params = recordParams.getValue(token.text)
    val bindings = TypeBindings(params)
    emit(token, VmCode.PUSH, fields.size)
    emit(token, VmCode.ALLOC)
    var order: MutableList<Int>? = null
    for (count in fields.indices) {
        if (order != null && (current.text == ")" || current.text == "," && tokens.getOrNull(pos + 1)?.text == ")")) {
            val supplied = order
            val missing = fields.indices.first { it !in supplied }
            current.fail("Missing required argument '${fields[missing].name}'")
        }
        if (count > 0) expect(",")
        order = argumentOrder(token, count, order) { name -> fields.indexOfFirst { it.name == name } }
        val i = order?.last() ?: count
        val field = fields[i]
        emit(token, VmCode.DUP)
        if (!optimize) emit(token, VmCode.PUSH, i)
        val argument = current
        val actual = expression()
        if (params.isEmpty()) checkType(argument, field.type, actual)
        else bindings.bind(argument, field.type, actual ?: argument.fail("Unknown generic argument"))
        if (optimize) emit(token, VmCode.SETFIELD, i) else emit(token, VmCode.ASET)
    }
    if (fields.isEmpty()) expect(")") else endArguments()
    bindings.finish(token)
    return if (params.isEmpty()) token.text else params.joinToString(",", "${token.text}<", ">") { bindings.types.getValue(it) }
}

internal fun Compiler.longLiteral(token: Token, negative: Boolean) {
    val value = ((if (negative) "-" else "") + token.text.dropLast(1))
        .toLongOrNull() ?: token.fail("Long out of range")
    emit(token, VmCode.PUSH, (value shr 32).toInt())
    emit(token, VmCode.PUSH, value.toInt())
    emit(token, VmCode.LBOX)
}

internal fun Compiler.loadValue(token: Token): String? {
    val env = environment
    if (env != null && locals.none { it.name == token.text }) {
        val type = env.capture(token)
        if (type != null) {
            emit(token, VmCode.LOAD, 0)
            emit(token, VmCode.PUSH, env.captures.keys.indexOf(token.text) + 1)
            emit(token, VmCode.AGET)
            return type
        }
    }
    val slot = slot(token)
    emit(token, slot.load, slot.index)
    return slot.type
}

internal fun Compiler.closure(
    token: Token, named: Compiler.Signature? = null, hint: String? = null, receiver: String? = null
): String {
    val entry = label()
    val skip = label()
    branch(token, VmCode.JMP, skip)
    builder.label(entry)
    val entryStart = builder.size
    val env = Compiler.Environment(environment, locals.toList())
    val types = mutableListOf<String>()
    var closureLocals = 0
    if (named != null) {
        if (named.typed) infer(token.text)
        val bindings = TypeBindings(named.types)
        if (receiver != null) {
            bindings.bind(token, checkNotNull(named.parameters.first().type), receiver)
            bindings.finish(token)
        } else if (named.types.isNotEmpty() || token.text == "main") token.fail("Expected a concrete function")
        val substitutions = bindings.types
        for (param in named.parameters.drop(if (receiver == null) 0 else 1)) {
            types += param.type?.specialize(substitutions) ?: token.fail("Function value needs typed parameters")
        }
        if (types.size >= VmCode.LOCAL_LIMIT) token.fail("Too many closure arguments")
        emit(token, VmCode.ENTER, types.size + 1)
        if (receiver != null) {
            emit(token, VmCode.LOAD, 0)
            emit(token, VmCode.GETFIELD, 1)
        }
        for (i in types.indices) emit(token, VmCode.LOAD, i + 1)
        branch(token, VmCode.CALL, token.text)
        types += named.result?.specialize(substitutions) ?: token.fail("Function value needs a return type")
        closureLocals = types.size
    } else {
        val peak = peakLocals
        peakLocals = 0
        environment = env
        locals.clear()
        declare(token.copy(text = "@environment"), 0)
        val braced = match("{")
        val expected = hint?.takeIf { it.startsWith("Fn<") }?.arguments()
        val inputs = expected?.dropLast(1)
        fun parameter() {
            val param = name()
            val type = annotation() ?: inputs?.getOrNull(types.size)
                ?: param.fail("Cannot infer lambda parameter type")
            types += type
            declare(param, 0, true, type = type)
        }
        if (!braced) {
            expect("(")
            if (!match(")")) {
                do { parameter() } while (match(","))
                expect(")")
            }
            expect("=")
            expect(">")
        } else if (!match("->")) {
            if (current.text.firstOrNull()?.isNameStart() == true &&
                tokens[pos + 1].text in listOf(":", ",", "->")) {
                do { parameter() } while (match(","))
                expect("->")
            } else if (inputs?.size == 1) {
                types += inputs.single()
                declare(token.copy(text = "it"), 0, true, type = inputs.single())
            } else if (!inputs.isNullOrEmpty()) token.fail("Expected lambda parameters before '->'")
        }
        emit(token, VmCode.ENTER, types.size + 1)
        val frameIndex = builder.size
        emit(token, VmCode.FRAME)
        val resultHint = expected?.last()?.takeUnless { it == "?" }
        types += expression(hint = resultHint) ?: token.fail("Cannot infer lambda result")
        if (braced) {
            match(";")
            expect("}")
        }
        closureLocals = maxOf(types.size, peakLocals)
        builder.setFrame(frameIndex, closureLocals)
        environment = env.outer
        locals.clear()
        locals.addAll(env.bindings)
        peakLocals = peak
    }
    emit(token, VmCode.RET)
    val id = entry.removePrefix("@")
    val name = if (named == null) "@lambda$id" else "@ref${id}_${token.text}"
    builder.function(name, entryStart, VmFunction.Kind.CLOSURE, types.dropLast(1), types.last(), closureLocals)
    builder.label(skip)
    emit(token, VmCode.PUSH, if (receiver == null) env.captures.size + 1 else 2)
    emit(token, VmCode.ALLOC)
    emit(token, VmCode.DUP)
    emit(token, VmCode.PUSH, 0)
    // An address constant must participate in reachability and relocation.
    branch(token, VmCode.PUSH, entry)
    emit(token, VmCode.ASET)
    if (receiver != null) {
        // [receiver, closure] -> [closure, closure, receiver]. Bind exactly once.
        emit(token, VmCode.DUP_X1)
        emit(token, VmCode.SWAP)
        emit(token, VmCode.SETFIELD, 1)
    }
    for ((i, capture) in env.captures.keys.withIndex()) {
        emit(token, VmCode.DUP)
        emit(token, VmCode.PUSH, i + 1)
        loadValue(token.copy(text = capture))
        emit(token, VmCode.ASET)
    }
    return types.joinToString(",", "Fn<", ">")
}

internal fun Compiler.invoke(token: Token, type: String?): String {
    if (type?.startsWith("Fn<") != true) token.fail("Expected a function value")
    val args = type.arguments()
    for (i in 0 until args.lastIndex) {
        if (i > 0) expect(",")
        if (tokens.getOrNull(pos + 1)?.text == "=") current.fail("Function values require positional arguments")
        checkType(current, args[i], expression(hint = args[i]))
    }
    if (args.lastIndex > 0) match(",")
    expect(")")
    emit(token, VmCode.INVOKE, args.lastIndex)
    return args.last()
}

// One shared helper for every Array<T>. Construct each element by invoking the
// initializer with its index, so nested rows need not alias one backing array.

internal fun Compiler.emitTabulate(token: Token) {
    val loop = label()
    val end = label()
    builder.label("@tabulate")
    builder.function("@tabulate", builder.size, VmFunction.Kind.HELPER, listOf("Int", "Fn<Int,T>"), "Array<T>", 4)
    emit(token, VmCode.ENTER, 2)
    emit(token, VmCode.LOAD, 0)
    emit(token, VmCode.ALLOC)
    emit(token, VmCode.STORE, 2)
    emit(token, VmCode.PUSH, 0)
    emit(token, VmCode.STORE, 3)
    builder.label(loop)
    emit(token, VmCode.LOAD, 3)
    emit(token, VmCode.LOAD, 0)
    emit(token, VmCode.LT)
    branch(token, VmCode.JZ, end)
    emit(token, VmCode.LOAD, 2)
    emit(token, VmCode.LOAD, 3)
    emit(token, VmCode.LOAD, 1)
    emit(token, VmCode.LOAD, 3)
    emit(token, VmCode.INVOKE, 1)
    emit(token, VmCode.ASET)
    emit(token, VmCode.LOAD, 3)
    emit(token, VmCode.PUSH, 1)
    emit(token, VmCode.ADD)
    emit(token, VmCode.STORE, 3)
    branch(token, VmCode.JMP, loop)
    builder.label(end)
    emit(token, VmCode.LOAD, 2)
    emit(token, VmCode.RET)
}

internal fun Compiler.primary(hint: String?, forSource: Boolean, onGuard: (NullGuard) -> Unit): String? {
    val token = current
    var type: String? = "Int"
    when {
        token.text == "when" && (tokens[pos + 1].text == "{" || hasParenthesizedBlock()) ->
            type = whenValue(hint)
        match("if") -> {
            expect("(")
            val guard = predicate()
            expect(")")
            type = conditionalValue(token, "else", hint, guard)
        }
        token.text == "lambda" && token.text !in signatures && match("lambda") -> type = closure(token, hint = hint)
        token.text == "{" -> type = closure(token, hint = hint)
        match("@template") -> {
            stringTemplate()
            type = "String"
        }
        token.literal != null -> {
            pos++
            stringLiteral(token, token.literal)
            type = "String"
        }
        match("[") -> {
            type = arrayLiteral(token, hint)
        }
        match("-") -> {
            if (current.isLongLiteral()) {
                type = "Long"
                longLiteral(tokens[pos++], true)
            } else if (current.isMinMagnitude()) {
                emit(token, VmCode.PUSH, tokens[pos++].integer(negative = true))
            } else {
                val operand = expression(Int.MAX_VALUE)
                if (typed && operand !in numeric) token.fail("Expected numeric operand")
                type = operand ?: "Int"
                emit(token, when (type) {
                    "Float" -> VmCode.FNEG
                    "Long" -> VmCode.LNEG
                    else -> VmCode.NEG
                })
            }
        }
        match("!") -> {
            type = "Bool"
            val inner = predicate(Int.MAX_VALUE)
            onGuard(NullGuard(inner.no, inner.yes))
            emit(token, VmCode.PUSH, 0)
            emit(token, VmCode.EQ)
        }
        match("~") -> {
            val operand = expression(Int.MAX_VALUE)
            if (operand == "Long") {
                emit(token, VmCode.LNOT)
                type = "Long"
            } else {
                if (typed || operand in arithmetic) checkType(token, "Int", operand)
                emit(token, VmCode.NOT)
            }
        }
        match("(") -> {
            type = expression(onGuard = onGuard)
            expect(")")
        }
        match("null") -> {
            emit(token, VmCode.NULL_REF)
            type = "null"
        }
        token.text == "readlnOrNull" && tokens[pos + 1].text == "(" && builtinAvailable(token) -> {
            pos += 2
            expect(")")
            emit(token, VmCode.READLN)
            type = "String?"
        }
        match("true") || match("false") -> {
            type = "Bool"
            emit(token, VmCode.PUSH, if (token.text == "true") 1 else 0)
        }
        token.isLongLiteral() -> {
            type = "Long"
            pos++
            longLiteral(token, false)
        }
        token.isFloatLiteral() -> {
            type = "Float"
            pos++
            val value = token.text.toFloatOrNull()?.takeIf { it.isFinite() } ?: token.fail("Invalid Float literal")
            emit(token, VmCode.PUSH, value.toRawBits())
        }
        token.text in enums -> {
            pos++
            type = token.text
            expect(".")
            val variant = name()
            val index = enums.getValue(type).indexOf(variant.text)
            if (index < 0) variant.fail("Unknown variant of $type")
            emit(token, VmCode.PUSH, index)
        }
        token.text in numeric && tokens[pos + 1].text == "(" && token.text !in signatures -> {
            pos += 2
            val from = expression()
            expect(")")
            type = token.text
            convertNumber(token, from, type)
        }
        token.text.firstOrNull()?.isDigit() == true -> {
            pos++
            emit(token, VmCode.PUSH, token.integer())
        }
        token.text == "arrayOf" && tokens[pos + 1].text == "(" && builtinAvailable(token) -> {
            pos += 2
            type = arrayLiteral(token, hint, ")")
        }
        token.text in builtins -> {
            pos++
            expect("(")
            if (token.text == "len" && directLiteral()) {
                val value = checkNotNull(tokens[pos++].literal)
                emit(token, VmCode.PUSH, value.codePointCount(0, value.length))
            } else {
                if (token.text != "readln") {
                    val argument = expression()
                    if (typed && token.text == "len") elementType(token, argument)
                    if (typed && token.text == "alloc") checkType(token, "Int", argument)
                }
                emit(token, builtins.getValue(token.text))
            }
            if (token.text == "readln") expect(")") else endArguments()
            type = when (token.text) {
                "readln" -> "String"
                "alloc" -> if (typed) "Array<Int>" else "Array"
                else -> "Int"
            }
        }
        else -> {
            val variable = name()
            type = when {
                startsLambdaCall(variable, pos) -> call(variable, bareLambda = true)
                current.text == "(" && !startsWhenArm() -> {
                    pos++
                    call(variable)
                }
                variable.text in signatures && locals.none { it.name == variable.text } &&
                    environment?.contains(variable.text) != true ->
                    closure(variable, signature(variable))
                else -> loadValue(variable)
            }
        }
    }
    return postfix(token, type, forSource, onGuard)
}

internal fun Compiler.methodTarget(type: String?): String? {
    if (type == null || symbols.methods.isEmpty() || current.text != ".") return null
    return symbols.methods[type.substringBefore('<')]?.get(tokens[pos + 1].text)
}

internal fun Compiler.postfix(
    token: Token, initial: String?, forSource: Boolean = false, onGuard: (NullGuard) -> Unit = {}
): String? {
    var type = initial
    var missing: String? = null
    while (current.text == "[" || current.text == "." || current.text == "(" ||
        current.text == "?" && tokens.getOrNull(pos + 1)?.text == "." ||
        current.text == "!" && tokens.getOrNull(pos + 1)?.text == "!") {
        if (startsWhenArm()) break
        onGuard(NullGuard.NONE)
        if (current.text == "!") {
            val assertion = current
            if (!isHandle(type)) assertion.fail("Expected a reference before '!!'")
            pos += 2
            emit(assertion, VmCode.DUP)
            emit(assertion, VmCode.ASSERT)
            type = type?.removeSuffix("?")
            continue
        }
        if (current.text == "?") {
            val safe = tokens[pos++]
            requireHandle(safe.copy(text = "?."), type)
            type = type?.removeSuffix("?")
            if (missing == null) missing = builder.forwardTarget(label())
            emit(safe, VmCode.DUP)
            branch(safe, VmCode.JZ, missing)
        } else type.requirePresent(current)
        if (match("(")) {
            type = invoke(token, type)
            continue
        }
        val index = current
        val method = methodTarget(type)
        if (method != null) {
            val member = tokens[pos + 1]
            pos += 2
            val bare = trailingLambda()
            val target = member.copy(text = method, method = member.text)
            type = if (bare || match("(")) call(target, bareLambda = bare, receiver = type)
            else closure(target, signature(target), receiver = type)
            continue
        }
        if (index.text == "." && type in numeric) {
            val member = tokens[pos + 1]
            val target = numericMethods[member.text]
            val narrow = narrowingMethods[member.text]
            if (target != null || narrow != null) {
                pos += 2
                expect("(")
                expect(")")
                if (target != null) {
                    convertNumber(member, type, target)
                    type = target
                } else {
                    if (type != "Int") member.fail("Expected Int, got $type")
                    emit(member, checkNotNull(narrow))
                }
                continue
            }
        }
        if (forSource && index.text == "." && tokens[pos + 1].text == "indices" &&
            (type == "String" || type == "Array" || type?.startsWith("Array<") == true)) break
        if (index.text == "." && isLengthProperty(type, tokens[pos + 1].text)) {
            pos += 2
            emit(index, VmCode.LEN)
            type = "Int"
            continue
        }
        if (index.text == "." && (type == "String" || type == "Array" || type?.startsWith("Array<") == true)) {
            val member = tokens[pos + 1]
            if (VmsLibrary.isLengthCall(tokens, pos + 1)) {
                pos += 4
                emit(member, VmCode.LEN)
                type = "Int"
                if (member.text != "count") {
                    emit(member, VmCode.PUSH, 0)
                    emit(member, if (member.text == "isEmpty") VmCode.EQ else VmCode.NE)
                    type = "Bool"
                }
                continue
            }
            val methods = if (type == "String") VmsLibrary.stringExtensions else VmsLibrary.arrayExtensions
            val target = methods[member.text]?.let(symbols.extensions::get)
            if (target != null && type != "Array") {
                pos += 2
                val bare = trailingLambda()
                if (!bare) expect("(")
                if (member.text == "sum") checkType(member, "Array<Int>", type)
                type = call(member.copy(text = target), bareLambda = bare, receiver = type)
                continue
            }
        }
        val access = subscript(type)
        type = access.type
        emit(index, access.read, access.operand)
    }
    if (missing != null) {
        if (current.text != "?:") current.fail("Safe access requires a fallback with '?:'")
        type = fallback(tokens[pos++], type, missing)
    }
    return type
}

internal fun Compiler.builtinAvailable(token: Token) = token.text !in signatures && token.text !in records &&
    token.text !in globals && locals.none { it.name == token.text }

internal fun Compiler.startsLambdaCall(token: Token, index: Int): Boolean {
    val next = tokens.getOrNull(index) ?: return false
    if (next.text != "{" || next.line != token.line) return false
    return signatures[token.text]?.parameters?.singleOrNull()?.type?.startsWith("Fn<") == true
}

internal fun Compiler.trailingLambda() = current.text == "{" && tokens[pos - 1].line == current.line

internal fun Compiler.call(token: Token, bareLambda: Boolean = false, receiver: String? = null): String? {
    if (receiver == null && !bareLambda && (locals.lastOrNull { it.name == token.text }?.type?.startsWith("Fn<") == true ||
        globalTypes[token.text]?.startsWith("Fn<") == true ||
        environment?.capture(token)?.startsWith("Fn<") == true)) {
        return invoke(token, loadValue(token))
    }
    if (token.text == "tabulate" && token.text !in signatures) {
        checkType(current, "Int", expression())
        val factory = if (match(")")) {
            if (!trailingLambda()) token.fail("Expected tabulate initializer")
            closure(current, hint = "Fn<Int,?>")
        } else {
            expect(",")
            expression(hint = "Fn<Int,?>").also { expect(")") }
        }
        if (factory?.startsWith("Fn<Int,") != true || factory.arguments().size != 2) {
            token.fail("Expected Fn<Int,T> initializer")
        }
        tabulateSource = token
        branch(token, VmCode.CALL, "@tabulate")
        return "Array<${factory.arguments().last()}>"
    }
    records[token.text]?.let { return construct(token, it) }
    if (token.text == "main") token.fail("main is the entry point and cannot be called")
    if (endsArguments(pos + 1)) checkManagedUse(current, "clean up", token.text)
    val declared = signatures[token.text]
    val bindings = TypeBindings(declared?.types.orEmpty())
    var count = 0
    var namedOrder: MutableList<Int>? = null
    fun bind(argument: Token, actual: String?, index: Int = count) {
        val parameter = declared?.parameters?.getOrNull(index)
        if (typed && declared?.typed == true && parameter != null && parameter.type == null) {
            if (actual != null && actual.dependsOn(generics)) argument.fail("Annotate generic callee parameters")
            parameter.type = actual
        }
        val expected = parameter?.type
        if (expected != null && declared.types.isNotEmpty()) {
            bindings.bind(argument, expected, actual ?: argument.fail("Unknown generic argument"))
        } else checkType(argument, if (token.text == "arg" && declared == null) "Int" else expected, actual)
        count++
    }
    // The receiver is already on the stack. Bind it before inferring lambda parameters.
    if (receiver != null) bind(token, receiver)
    fun argument(trailing: Boolean) {
        if (trailing) {
            namedOrder?.let {
                val params = checkNotNull(declared).parameters
                if (params.lastIndex in it) current.fail("Duplicate argument '${params.last().name.text}'")
                it += params.lastIndex
            }
        } else {
            namedOrder = argumentOrder(token, count, namedOrder) { name ->
                val params = declared?.parameters ?: current.fail("Named arguments require a declared function")
                params.indexOfFirst { it.name.text == name }
            }
        }
        val index = namedOrder?.last() ?: count
        val argument = current
        if (namedOrder != null && count == 0 && endsArguments(pos + 1)) checkManagedUse(argument, "clean up", token.text)
        val hint = declared?.parameters?.getOrNull(index)?.type?.let(bindings::argumentHint)
        bind(argument, if (trailing) closure(argument, hint = hint) else expression(hint = hint), index)
    }
    if (!bareLambda && !match(")")) {
        do { argument(trailing = false) } while (match(",") && current.text != ")")
        expect(")")
    }
    if (trailingLambda() && declared != null && (count == declared.parameters.lastIndex || namedOrder != null) &&
        declared.parameters.lastOrNull()?.type?.startsWith("Fn<") == true) argument(trailing = true)
    if ((token.text == "argc" || token.text == "arg") && token.text !in signatures) {
        val expected = if (token.text == "argc") 0 else 1
        if (count != expected) token.fail("${token.text} expects $expected arguments, got $count")
        emit(token, if (expected == 0) VmCode.ARGC else VmCode.ARG)
        return if (expected == 0) "Int" else "String"
    }
    val signature = signature(token)
    val total = signature.parameters.size
    val order = namedOrder
    if (order != null) {
        for (i in 0 until signature.required) {
            if (i !in order) token.fail("Missing required argument '${signature.parameters[i].name.text}'")
        }
    }
    if (count !in signature.required..total) {
        val hidden = if (token.method != null) 1 else 0
        val expected = if (signature.required == total) "${total - hidden}" else "${signature.required - hidden}..${total - hidden}"
        val unit = if (hidden == 1 && expected == "1") "argument" else "arguments"
        token.fail("${token.method ?: token.text} expects $expected $unit, got ${count - hidden}")
    }
    if (signature.typed && (typed || signature.result == null && signature.parameters.all { it.type != null })) infer(token.text)
    if (order != null && order.indices.any { order[it] != it }) {
        branch(token, VmCode.CALL, namedTarget(token.text, order))
    } else if (signature.runtimeDefaults && count < total) {
        branch(token, VmCode.CALL, "${token.text}@$count")
    } else {
        for (i in count until total) {
            emit(token, VmCode.PUSH, checkNotNull(signature.parameters[i].constant))
        }
        branch(token, VmCode.CALL, token.text)
    }
    bindings.finish(token)
    return signature.result?.specialize(bindings.types) ?: signature.libraryResult
}
