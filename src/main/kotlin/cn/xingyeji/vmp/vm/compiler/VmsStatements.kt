package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.source.*
import java.util.TreeMap

// True means control cannot fall through the end of the block.
internal fun Compiler.block(scopeStart: Int = locals.size): Boolean {
    enterSyntax()
    expect("{")
    val terminated = statements(scopeStart)
    expect("}")
    nesting--
    return terminated
}

internal fun Compiler.statements(scopeStart: Int, insideCase: Boolean = false): Boolean {
    var terminated = false
    var restored: MutableMap<Int, Compiler.Local>? = null
    while (current.text != "}") {
        if (insideCase && (current.text == "case" || current.text == "default")) break
        if (current.text.isEmpty()) current.fail("Expected '}'")
        if (terminated) current.fail("Unreachable statement")
        val token = current
        terminated = if (match("if")) conditional(token) { index ->
            // The null path terminated. Keep the fact until this block exits.
            val local = locals[index]
            if (index < scopeStart) {
                if (restored == null) restored = mutableMapOf()
                restored!![index] = local
            }
            locals[index] = local.copy(type = local.type!!.dropLast(1))
        } else statement(scopeStart)
    }
    restored?.forEach { (index, local) -> locals[index] = local }
    if (!terminated) {
        releaseSince(scopeStart)
        if (locals.size > scopeStart) emit(current, VmCode.CLEAR, scopeStart)
    }
    leaveScope(scopeStart)
    return terminated
}

internal fun Compiler.statement(scopeStart: Int): Boolean {
    val token = current
    when {
        current.text == "{" -> return block()
        match("let") || localDeclarationKeyword("var") -> declaration(scopeStart)
        localDeclarationKeyword("const") || localDeclarationKeyword("val") -> declaration(scopeStart, readOnly = true)
        token.text == "using" && tokens[pos + 1].text.firstOrNull()?.isNameStart() == true -> {
            pos++
            declaration(scopeStart, readOnly = true, release = token)
        }
        match("return") -> {
            if (current.text == ";" || current.text == "}") {
                returned(token, "Int")
                emit(token, VmCode.PUSH, 0)
            } else {
                val start = pos
                returned(token, expression(hint = resultType))
                if (pos == start + 1) checkManagedUse(tokens[start], "return")
            }
            endStatement()
            releaseSince(0)
            emit(token, VmCode.RET)
            return true
        }
        token.text == "switch" && hasParenthesizedBlock() -> return switchStatement(token)
        match("for") -> {
            forLoop(token)
            return false
        }
        token.text == "do" && tokens[pos + 1].text == "{" -> {
            pos++
            val body = label()
            val loop = Control()
            loopHeader(body, loop)
            controls.addLast(loop)
            block()
            controls.removeLast()
            builder.label(loop.start) // continue must evaluate the condition first
            val test = current
            expect("while")
            condition(test, loop.end)
            branch(test, VmCode.JMP, body)
            builder.label(loop.end)
        }
        match("while") -> {
            val loop = Control()
            controls.addLast(loop)
            loopHeader(loop.start, loop)
            val guard = condition(token, loop.end)
            if (!withGuard(guard.yes) { block() }) branch(token, VmCode.JMP, loop.start)
            builder.label(loop.end)
            controls.removeLast()
            return false
        }
        match("break") || match("continue") -> {
            val exit = token.text == "break"
            val target = controls.lastOrNull { exit || it.isLoop } ?: token.fail("${token.text} outside loop")
            if (exit) target.hasBreak = true
            releaseSince(target.scopeStart)
            if (locals.size > target.scopeStart) emit(token, VmCode.CLEAR, target.scopeStart)
            branch(token, VmCode.JMP, if (exit) target.end else target.start)
            endStatement()
            return true
        }
        token.text == "println" && tokens[pos + 1].text == "(" && builtinAvailable(token) -> {
            pos += 2
            val type = if (current.text == ")") {
                stringLiteral(token, "")
                "String"
            } else expression()
            endArguments()
            when (type) {
                "String" -> emit(token, VmCode.WRITELN)
                "Bool" -> {
                    emit(token, VmCode.B2TEXT)
                    emit(token, VmCode.WRITELN)
                }
                "Long" -> emit(token, VmCode.LPRINT)
                "Float" -> emit(token, VmCode.FPRINT)
                "Int", null -> emit(token, VmCode.PRINT)
                else -> token.fail("Cannot print $type")
            }
        }
        token.text in commands -> {
            pos++
            expect("(")
            if (token.text == "free" && endsArguments(pos + 1)) checkManagedUse(current, "free")
            val temporary = token.text == "writeln" && directLiteral()
            val value = expression()
            if (typed) when (token.text) {
                "print" -> if (value !in numeric && value != "Bool") token.fail("Expected numeric value")
                "writeln" -> if (value != "Array<Int>") checkType(token, "String", value)
            }
            endArguments()
            if (temporary) emit(token, VmCode.DUP)
            emit(token, when {
                token.text == "print" && value == "Float" -> VmCode.FPRINT
                token.text == "print" && value == "Long" -> VmCode.LPRINT
                else -> commands.getValue(token.text)
            })
            if (temporary) emit(token, VmCode.FREE)
        }
        startsLambdaCall(token, pos + 1) -> {
            call(name(), bareLambda = true)
            emit(token, VmCode.DROP)
        }
        token.text.firstOrNull()?.isNameStart() == true && tokens[pos + 1].text == "(" -> {
            val function = name()
            expect("(")
            if (function.text == "assert") {
                predicate()
                endArguments()
                emit(function, VmCode.ASSERT)
            } else if (function.text in comparisons && function.text !in signatures) {
                val left = expression()
                expect(",")
                val right = expression()
                endArguments()
                // Raw VM assertions can also compare handles or diagnose an invalid array at runtime.
                if ((left.isNullable() || right.isNullable()) && function.text != "assertArrayEq") {
                    equality(function, left, right, negate = function.text == "assertNe")
                    emit(function, VmCode.ASSERT)
                } else if ((textComparison(left, right) || left in arithmetic) && function.text != "assertArrayEq") {
                    if (left in arithmetic) {
                        checkType(function, left, right)
                        wideOperation(function, checkNotNull(left), "==")
                    } else emit(function, VmCode.TEXT_EQ)
                    emit(function, VmCode.PUSH, if (function.text == "assertEq") 1 else 0)
                    emit(function, VmCode.ASSERT_EQ)
                } else emit(function, comparisons.getValue(function.text))
            } else {
                postfix(function, call(function))
                emit(function, VmCode.DROP)
            }
        }
        else -> assignment()
    }
    endStatement()
    return false
}

internal fun Compiler.declaration(scopeStart: Int, readOnly: Boolean = false, release: Token? = null) {
    if (release == null && current.text == "(") {
        destructure(scopeStart, readOnly)
        return
    }
    val inferArrays = typed || tokens[pos - 1].text in listOf("val", "var")
    do {
        declareInitializedLocal(scopeStart, readOnly, release, inferArrays)
    } while (match(","))
}

private fun Compiler.destructure(scopeStart: Int, readOnly: Boolean) {
    val pattern = current
    expect("(")
    val names = mutableListOf<Token>()
    do { names += name() } while (match(",") && current.text != ")")
    expect(")")
    val last = names.indexOfLast { it.text != "_" }
    if (last < 0) pattern.fail("Destructuring requires at least one named binding")
    val hint = annotation()
    expect("=")
    // Evaluate before declaring any names so shadowing never changes the initializer.
    val actual = expression(hint = hint)
    checkType(pattern, hint, actual)
    val owner = hint ?: actual ?: pattern.fail("Specify the type of the destructured value")
    owner.requirePresent(pattern)
    val base = owner.substringBefore('<')
    val fields = records[base]
    val element = when {
        fields != null -> {
            if (names.size > fields.size) pattern.fail("$owner has only ${fields.size} fields")
            null
        }
        owner == "String" || owner.startsWith("Array<") -> elementType(pattern, owner)
        else -> pattern.fail("Cannot destructure $owner. Expected a record, typed array or String")
    }
    val bindings = recordParams[base].orEmpty().zip(owner.arguments()).toMap()
    if (fields == null) {
        // Check the whole prefix, including skipped components, before any stores.
        emit(pattern, VmCode.DUP)
        emit(pattern, VmCode.LEN)
        emit(pattern, VmCode.PUSH, names.size)
        emit(pattern, VmCode.GE)
        emit(pattern, VmCode.ASSERT)
    }
    for ((index, item) in names.withIndex()) {
        if (item.text == "_") continue
        val type = fields?.get(index)?.type?.specialize(bindings) ?: element
        if (index != last) emit(item, VmCode.DUP)
        if (optimize) {
            emit(item, VmCode.GETFIELD, index)
        } else {
            emit(item, VmCode.PUSH, index)
            emit(item, VmCode.AGET)
        }
        emit(item, VmCode.STORE, declare(item, scopeStart, readOnly, type = type))
    }
}

internal fun Compiler.declareInitializedLocal(scopeStart: Int, readOnly: Boolean, release: Token?, inferArrays: Boolean) {
    val variable = name()
    val type = annotation()
    expect("=")
    val actual = expression(hint = type)
    if (type == null && actual == "null") variable.fail("Specify a nullable type for '${variable.text}'")
    checkType(variable, type, actual)
    val cleanup = release?.let { keyword ->
        val function = if (match("with")) name() else null
        if (function != null) {
            if (function.text == "main") function.fail("main cannot be a cleanup function")
            // Check once at declaration, regardless of how many return or loop edges use it.
            if (signature(function).parameters.size != 1) {
                function.fail("Cleanup function must declare exactly one parameter")
            }
        }
        Compiler.Release(keyword, function)
    }
    emit(variable, VmCode.STORE, declare(variable, scopeStart, readOnly, release = cleanup,
        type = type ?: if (!inferArrays && actual?.startsWith("Array<") == true) "Array" else actual,
        annotated = type != null))
}

internal fun Compiler.assignment() {
    val token = name()
    val variable = slot(token)
    var target = variable.type
    var access: Subscript? = null
    val indexed = current.text == "[" || current.text == "."
    if (indexed) {
        emit(token, variable.load, variable.index)
        while (true) {
            if (methodTarget(target) != null) {
                if (tokens.getOrNull(pos + 2)?.text !in listOf("(", "{")) current.fail("Expected method call")
                postfix(token, target)
                emit(token, VmCode.DROP)
                return
            }
            access = subscript(target, assignment = true)
            target = access.type
            if (current.text != "[" && current.text != ".") break
            emit(token, access.read, access.operand)
        }
    }
    val destination = access?.operand ?: variable.index
    val store = access?.write ?: run {
        variable.store ?: token.fail("Cannot assign to constant '${token.text}'")
    }
    val op = current
    if (match("=")) {
        val value = expression()
        if (typed || indexed || variable.annotated || target in records || target == "String") {
            checkType(token, target, value)
        }
    } else {
        val increment = op.text == "+" || op.text == "-"
        val operation = when (op.text) {
            "+", "-" -> op.text
            "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>=" -> op.text.dropLast(1)
            else -> op.fail("Expected assignment or increment")
        }
        pos++
        if (access != null) {
            // Evaluate the receiver and any dynamic index only once, before the RHS.
            emit(token, if (access.field == null) VmCode.DUP2 else VmCode.DUP)
            emit(token, access.read, access.operand)
        } else emit(token, variable.load, variable.index)
        if (increment) {
            expect(op.text)
            emit(op, VmCode.PUSH, if (target == "Float") 1f.toRawBits() else 1)
            if (target == "Long") emit(op, VmCode.I2L)
        } else {
            val right = expression()
            if (target == "String" && operation == "+") {
                checkType(op, "String", right)
                emit(op, VmCode.CONCAT)
                emit(token, store, destination)
                return
            }
            if (target == "Long" && operation in shifts) checkType(op, "Int", right)
            else if (target in arithmetic) checkType(op, target, right)
            else if (typed || indexed || variable.annotated) checkType(op, "Int", right)
        }
        if (target in arithmetic) {
            wideOperation(op, checkNotNull(target), operation)
            emit(token, store, destination)
            return
        }
        if (typed || indexed || variable.annotated || target in records || target == "String") {
            checkType(op, "Int", target)
        }
        emit(op, binary.getValue(operation))
    }
    builder.assign(token, store, destination)
}

internal fun Compiler.forLoop(token: Token) {
    val scopeStart = locals.size
    expect("(")
    val pair = match("(")
    val binding = current.text in listOf("let", "const", "val", "var") &&
        tokens.getOrNull(pos + 2)?.text in listOf("in", ",")
    val implicit = tokens.getOrNull(pos + 1)?.text in listOf("in", ",") &&
        tokens.getOrNull(pos + 2)?.text != "="
    if (pair || binding || implicit) {
        val readOnly = pair || !binding || tokens[pos++].text in listOf("const", "val")
        val first = name()
        val index = if (pair) {
            expect(",")
            first
        } else if (match(",")) first else null
        val item = if (index == null) first else name()
        if (pair) expect(")")
        expect("in")
        val iterable = expression(forSource = true)
        iterable.requirePresent(item)
        if (current.text in rangeOperators || current.text == ".") {
            if (index != null) index.fail("Indexed iteration requires an array")
            if (typed && current.text != ".") checkType(item, "Int", iterable)
            rangeLoop(token, scopeStart, item, readOnly)
        } else {
            expect(")")
            forEachLoop(token, scopeStart, item, readOnly, index, elementType(item, iterable))
        }
        return
    }
    if (!match(";")) {
        when {
            match("let") || localDeclarationKeyword("var") -> declaration(scopeStart)
            localDeclarationKeyword("const") || localDeclarationKeyword("val") -> declaration(scopeStart, readOnly = true)
            else -> assignmentList()
        }
        expect(";")
    }
    val test = label()
    val body = label()
    val loop = Control()
    loopHeader(test, loop, scopeStart)
    if (!match(";")) {
        predicate()
        expect(";")
        branch(token, VmCode.JZ, loop.end)
    }
    val update = pos
    if (optimize) {
        // Compile the update after the body to make both edges fall through.
        var depth = 1
        while (depth > 0) {
            when (current.text) {
                "" -> current.fail("Expected ')' after loop update")
                "(" -> depth++
                ")" -> depth--
            }
            pos++
        }
    } else {
        branch(token, VmCode.JMP, body)
        builder.label(loop.start)
        loopUpdate()
        branch(token, VmCode.JMP, test)
        builder.label(body)
    }
    controls.addLast(loop)
    val stops = block()
    controls.removeLast()
    if (optimize) {
        val afterBody = pos
        pos = update
        builder.label(loop.start)
        loopUpdate()
        branch(token, VmCode.JMP, test)
        pos = afterBody
    } else if (!stops) branch(token, VmCode.JMP, loop.start)
    builder.label(loop.end)
    if (locals.size > scopeStart) emit(token, VmCode.CLEAR, scopeStart)
    leaveScope(scopeStart)
}

// Evaluate the iterable once. Load each element when its iteration starts so updates are visible.
internal fun Compiler.forEachLoop(token: Token, scopeStart: Int, item: Token, readOnly: Boolean, indexName: Token?, element: String?) {
    val array = declare(item.copy(text = "@array$scopeStart"), scopeStart)
    emit(token, VmCode.STORE, array)
    emit(token, VmCode.PUSH, 0)
    val index = declare(indexName ?: item.copy(text = "@index$scopeStart"), scopeStart, readOnly = true, type = "Int")
    emit(token, VmCode.STORE, index)
    val test = label()
    val loop = Control()
    loopHeader(test, loop, scopeStart)
    emit(token, VmCode.LOAD, index)
    emit(token, VmCode.LOAD, array)
    emit(token, VmCode.LEN)
    emit(token, VmCode.LT)
    branch(token, VmCode.JZ, loop.end)
    emit(token, VmCode.LOAD, array)
    emit(token, VmCode.LOAD, index)
    emit(token, VmCode.AGET)
    emit(item, VmCode.STORE, declare(item, scopeStart, readOnly, type = element))
    controls.addLast(loop)
    block()
    controls.removeLast()
    leaveScope(scopeStart)
    builder.label(loop.start)
    emit(token, VmCode.LOAD, index)
    emit(token, VmCode.PUSH, 1)
    emit(token, VmCode.ADD)
    emit(token, VmCode.STORE, index)
    branch(token, VmCode.JMP, test)
    builder.label(loop.end)
    emit(token, VmCode.CLEAR, scopeStart)
}

internal fun Compiler.rangeLoop(token: Token, scopeStart: Int, item: Token, readOnly: Boolean) {
    fun save(name: String): Int {
        val slot = declare(item.copy(text = "@$name$scopeStart"), scopeStart)
        emit(token, VmCode.STORE, slot)
        return slot
    }
    // Evaluate each bound once, before the iteration variable can shadow an outer name.
    val operator = tokens[pos++]
    val down = operator.text == "downTo"
    val inclusive = down || operator.text == ".."
    val indices = operator.text == "."
    if (indices) {
        expect("indices")
        emit(operator, VmCode.LEN)
        emit(operator, VmCode.PUSH, 0)
    }
    val cursor = save("cursor")
    if (!indices) integerExpression()
    val limit = save("limit")
    val stepToken = current
    val step = if (match("step")) {
        integerExpression()
        emit(stepToken, VmCode.DUP)
        if (down || indices || operator.text == "until") {
            emit(stepToken, VmCode.PUSH, 0)
            emit(stepToken, VmCode.GT)
        }
        emit(stepToken, VmCode.ASSERT)
        if (down) emit(stepToken, VmCode.NEG)
        save("step")
    } else null
    expect(")")

    val loop = Control()
    val test = label()
    loopHeader(test, loop, scopeStart)
    fun compare(op: VmCode) {
        emit(token, VmCode.LOAD, cursor)
        emit(token, VmCode.LOAD, limit)
        emit(token, op)
        branch(token, VmCode.JZ, loop.end)
    }
    if (step == null) {
        compare(if (down) VmCode.GE else if (inclusive) VmCode.LE else VmCode.LT)
    } else {
        val descending = label()
        val body = label()
        emit(token, VmCode.LOAD, step)
        emit(token, VmCode.PUSH, 0)
        emit(token, VmCode.GT)
        branch(token, VmCode.JZ, descending)
        compare(if (inclusive) VmCode.LE else VmCode.LT)
        branch(token, VmCode.JMP, body)
        builder.label(descending)
        compare(if (inclusive) VmCode.GE else VmCode.GT)
        builder.label(body)
    }
    if (readOnly) {
        locals[cursor] = Compiler.Local(item.text, true, builder.size, null, "Int")
    } else {
        emit(token, VmCode.LOAD, cursor)
        emit(item, VmCode.STORE, declare(item, scopeStart, type = "Int"))
    }
    controls.addLast(loop)
    block()
    controls.removeLast()
    leaveScope(scopeStart)

    builder.label(loop.start)
    // A nonzero step must move in its own direction. Stop on signed wraparound, including MIN_VALUE.
    val checkOverflow = step != null || inclusive
    if (checkOverflow) emit(token, VmCode.LOAD, cursor)
    emit(token, VmCode.LOAD, cursor)
    if (step == null) emit(token, VmCode.PUSH, if (down) -1 else 1) else emit(token, VmCode.LOAD, step)
    emit(token, VmCode.ADD)
    emit(token, VmCode.STORE, cursor)
    if (checkOverflow) {
        emit(token, VmCode.LOAD, cursor)
        emit(token, if (down && step == null) VmCode.GT else VmCode.LT)
        if (step != null) {
            emit(token, VmCode.LOAD, step)
            emit(token, VmCode.PUSH, 0)
            emit(token, VmCode.GT)
            emit(token, VmCode.EQ)
        }
        branch(token, VmCode.JZ, loop.end)
    }
    branch(token, VmCode.JMP, test)
    builder.label(loop.end)
    emit(token, VmCode.CLEAR, scopeStart)
}

internal fun Compiler.assignmentList() {
    do { assignment() } while (match(","))
}

internal fun Compiler.loopUpdate() {
    if (!match(")")) {
        assignmentList()
        expect(")")
    }
}

// Keep calls to existing functions named switch and when valid.
internal fun Compiler.hasParenthesizedBlock(): Boolean {
    if (tokens[pos + 1].text != "(") return false
    var depth = 0
    for (i in pos + 1 until tokens.size) {
        when (tokens[i].text) {
            "(" -> depth++
            ")" -> if (--depth == 0) return tokens[i + 1].text == "{"
        }
    }
    return false
}

internal fun Compiler.constantValue(): Int {
    val parser = ReadOnlyExpression(tokens, pos) { token, _ ->
        val value = constants.values[token.text]
        if (value == null || locals.any { it.name == token.text }) {
            token.fail("Expected a top-level constant, got '${token.text}'")
        }
        value
    }
    val value = parser.parse()
    pos = parser.pos
    return value
}

internal fun Compiler.caseLabel(body: String, seen: TreeMap<Int, Int>) {
    val key = current
    val first = if (key.text in enums) {
        pos++
        expect(".")
        val variant = name()
        constants.values["${key.text}.${variant.text}"] ?: variant.fail("Unknown enum variant")
    } else constantValue()
    val range = when {
        match("..") -> first..constantValue()
        match("..<") -> first until constantValue()
        else -> first..first
    }
    if (range.isEmpty()) key.fail("Empty case range")

    // Disjoint intervals have increasing ends, so checking the last start <= range.last is enough.
    val previous = seen.floorEntry(range.last)
    if (previous != null && previous.value >= first) {
        key.fail("Duplicate case value ${maxOf(first, previous.key)}")
    }
    seen[first] = range.last
    branchOnRange(key, range, body)
}

internal fun Compiler.branchOnRange(key: Token, range: IntRange, body: String) {
    // Keep the selector on the stack until a branch consumes it. JZ jumps on a false comparison.
    fun compare(bound: Int, op: VmCode, target: String) {
        emit(key, VmCode.DUP)
        emit(key, VmCode.PUSH, bound)
        emit(key, op)
        branch(key, VmCode.JZ, target)
    }
    if (range.first == range.last) {
        compare(range.first, VmCode.NE, body)
    } else {
        val skip = label()
        compare(range.first, VmCode.GE, skip)
        compare(range.last, VmCode.GT, body)
        builder.label(skip)
    }
}

internal fun Compiler.switchStatement(token: Token): Boolean {
    enterSyntax()
    expect("switch")
    expect("(")
    val selector = expression()
    if (typed && selector != "Int" && selector !in enums) token.fail("Expected Int or enum selector")
    expect(")")
    expect("{")
    val selection = Control(isLoop = false)
    controls.addLast(selection)
    val seen = TreeMap<Int, Int>()
    var hasDefault = false
    var allTerminate = true
    while (!match("}")) {
        val arm = current
        if (hasDefault) arm.fail("default must be the last switch branch")
        val next = label()
        if (match("default")) {
            hasDefault = true
            expect(":")
        } else {
            val body = label()
            do {
                expect("case")
                do {
                    if (typed && (selector in enums || current.text in enums) && current.text != selector) {
                        current.fail("Expected case of type $selector")
                    }
                    caseLabel(body, seen)
                } while (match(","))
                expect(":")
            } while (current.text == "case")
            branch(arm, VmCode.JMP, next)
            builder.label(body)
        }
        emit(arm, VmCode.DROP)
        val stops = if (current.text == "{") block() else statements(locals.size, insideCase = true)
        if (!stops) {
            allTerminate = false
            branch(arm, VmCode.JMP, selection.end)
        }
        builder.label(next)
    }
    if (!hasDefault) emit(token, VmCode.DROP)
    builder.label(selection.end)
    controls.removeLast()
    nesting--
    return hasDefault && allTerminate && !selection.hasBreak
}

internal fun Compiler.whenLabel(selector: String?, body: String) {
    val key = current
    emit(key, VmCode.DUP)
    if (key.isMembership()) {
        pos++
        membership(key, selector, whenLabel = true)
    } else {
        val candidate = expression(hint = selector)
        equality(key, selector, candidate, negate = true)
    }
    branch(key, VmCode.JZ, body)
}

// The subject is already on the stack. Evaluate both bounds once, in source order,
// and compare directly so exclusive and descending bounds never need +/- 1.
internal fun Compiler.membership(op: Token, subject: String?, whenLabel: Boolean = false) {
    val level = precedence.getValue(op.text) + 1
    val start = pos
    emit(op, VmCode.DUP)
    val owner = expression(level, forSource = true)
    val range = current
    when {
        range.text in rangeOperators -> {
            checkType(op, "Int", subject)
            checkType(tokens[start], "Int", owner)
            val separator = pos++
            val down = range.text == "downTo"
            emit(op, if (down) VmCode.LE else VmCode.GE)
            emit(op, VmCode.SWAP)
            checkType(current, "Int", expression(level))
            if (whenLabel) {
                val first = constantBound(start, separator)
                val last = constantBound(separator + 1, pos)
                if (first != null && last != null && !range.rangeContains(first, first, last)) {
                    op.fail("Empty when range")
                }
            }
            emit(op, when {
                down -> VmCode.GE
                range.text == ".." -> VmCode.LE
                else -> VmCode.LT
            })
            emit(op, VmCode.AND)
        }
        match(".") -> {
            expect("indices")
            checkType(op, "Int", subject)
            emit(op, VmCode.LEN)
            emit(op, VmCode.LT)
            emit(op, VmCode.SWAP)
            emit(op, VmCode.PUSH, 0)
            emit(op, VmCode.GE)
            emit(op, VmCode.AND)
        }
        subject == "String" && owner == "String" -> {
            // [needle, needle, text] -> [text, needle]. Keep left-to-right evaluation.
            emit(op, VmCode.SWAP)
            emit(op, VmCode.DROP)
            emit(op, VmCode.SWAP)
            branch(op, VmCode.CALL, symbols.extensions.getValue("contains"))
        }
        owner == "String" || owner == "Array" || owner?.startsWith("Array<") == true -> {
            val element = elementType(op, owner)
            checkType(op, element, subject)
            containsElement(op, element ?: subject)
        }
        else -> range.fail("Expected '..', '..<', 'until', 'downTo', an array or a string")
    }
    // A when arm branches on zero, so it consumes the inverse predicate.
    if ((op.text == "!in") != whenLabel) {
        emit(op, VmCode.PUSH, 0)
        emit(op, VmCode.EQ)
    }
}

internal fun Compiler.constantBound(start: Int, end: Int): Int? {
    // Retain the diagnostic for statically empty when arms without evaluating calls.
    for (i in start until end) {
        val word = tokens[i].text
        if (word.firstOrNull()?.isDigit() == true || word in binary || word in listOf("(", ")", "~")) continue
        if (word !in constants.values || locals.any { it.name == word }) return null
    }
    val reader = ReadOnlyExpression(tokens, start) { token, _ -> constants.values.getValue(token.text) }
    val result = reader.parse(precedence.getValue("in") + 1)
    return result.takeIf { reader.pos == end }
}

// Keep both operands rooted while scanning. Use the same equality as == for
// text, boxed Long, Float and ordinary values. Stop on the first match.
internal fun Compiler.containsElement(op: Token, type: String?) {
    val scope = locals.size
    fun save(name: String): Int {
        val slot = declare(op.copy(text = "@$name$scope"), scope)
        emit(op, VmCode.STORE, slot)
        return slot
    }
    val array = save("haystack")
    emit(op, VmCode.DROP)
    val needle = save("needle")
    emit(op, VmCode.PUSH, 0)
    val index = save("index")
    val test = label()
    val found = label()
    val missing = label()
    val end = label()
    builder.label(test)
    emit(op, VmCode.LOAD, index)
    emit(op, VmCode.LOAD, array)
    emit(op, VmCode.LEN)
    emit(op, VmCode.LT)
    branch(op, VmCode.JZ, missing)
    emit(op, VmCode.LOAD, needle)
    emit(op, VmCode.LOAD, array)
    emit(op, VmCode.LOAD, index)
    emit(op, VmCode.AGET)
    equality(op, type, type, negate = true)
    branch(op, VmCode.JZ, found)
    emit(op, VmCode.LOAD, index)
    emit(op, VmCode.PUSH, 1)
    emit(op, VmCode.ADD)
    emit(op, VmCode.STORE, index)
    branch(op, VmCode.JMP, test)
    builder.label(found)
    emit(op, VmCode.PUSH, 1)
    branch(op, VmCode.JMP, end)
    builder.label(missing)
    emit(op, VmCode.PUSH, 0)
    builder.label(end)
    emit(op, VmCode.CLEAR, scope)
    leaveScope(scope)
}

// A new arm such as "-1 -> ..." must not be parsed as subtraction from the previous value.
internal fun Compiler.startsWhenArm(): Boolean {
    if (!inWhenResult || current.line == tokens[pos - 1].line) return false
    var depth = 0
    for (i in pos until tokens.size) {
        val token = tokens[i]
        if (depth == 0 && token.text == "->") return true
        if (depth == 0 && i > pos && token.line != tokens[i - 1].line) return false
        when (token.text) {
            "(", "[" -> depth++
            ")", "]" -> if (--depth < 0) return false
            ";", "{", "}" -> return false
        }
    }
    return false
}

internal fun Compiler.whenValue(hint: String?): String? {
    expect("when")
    val hasSubject = match("(")
    val selector = if (hasSubject) expression().also { expect(")") } else null
    expect("{")
    val end = label()
    var first = true
    var result: String? = null
    while (true) {
        val arm = current
        if (arm.text == "}" || arm.text.isEmpty()) arm.fail("Expected 'else' in when expression")
        val fallback = match("else")
        val next = label()
        if (!fallback) {
            if (hasSubject) {
                val body = label()
                do {
                    whenLabel(selector, body)
                } while (match(","))
                branch(arm, VmCode.JMP, next)
                builder.label(body)
            } else {
                predicate()
                branch(arm, VmCode.JZ, next)
            }
        }
        expect("->")
        if (hasSubject) emit(arm, VmCode.DROP)
        val value = current
        val outer = inWhenResult
        inWhenResult = true
        val actual = expression(hint = hint)
        inWhenResult = outer
        result = if (first) actual else joinTypes(value, result, actual)
        first = false
        endStatement()
        if (fallback) {
            if (!match("}")) current.fail("else must be the last when branch")
            builder.label(end)
            return result
        }
        branch(arm, VmCode.JMP, end)
        builder.label(next)
    }
}
