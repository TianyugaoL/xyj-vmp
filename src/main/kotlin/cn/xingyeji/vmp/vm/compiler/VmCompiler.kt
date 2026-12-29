package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import cn.xingyeji.vmp.vm.source.*
import java.io.File
import java.util.TreeMap

/** Compile integer functions to ordinary VMP instructions. Each compilation owns its state. */
class VmCompiler(private val optimize: Boolean = true) {
    fun compile(source: String): VmProgram = compileWithSource(source).program

    fun compile(file: File): VmProgram = compileWithSource(file).program

    internal fun checkBuffer(
        file: File, source: String, projectRoot: File = file.absoluteFile.parentFile,
        onTokens: ((List<Token>) -> Unit)? = null, onImport: ((String, Token) -> Unit)? = null
    ) {
        Compiler(bufferUnits(file, source, projectRoot, onImport, onTokens), optimize).compile()
    }

    internal fun compileWithSource(source: String) = Compiler(sourceUnits(source), optimize).compile()
    internal fun compileWithSource(file: File, debug: Boolean = false): VmAssembly {
        if (!debug) return Compiler(sourceUnits(file), optimize).compile()
        val sources = mutableMapOf<String?, String>()
        return Compiler(sourceUnits(file, sources), optimize, true).compile().copy(sources = sources)
    }

    internal fun compileMapped(file: File) =
        Compiler(sourceUnits(file), optimize, recordScopes = true).compile()

    internal fun compileTests(file: File, debug: Boolean = false): VmsSuite {
        val sources = if (debug) mutableMapOf<String?, String>() else null
        val entries = TestEntries()
        val code = Compiler(sourceUnits(file, sources), optimize, debug, entries).compile()
        return VmsSuite(if (sources == null) code else code.copy(sources = sources), entries.names, entries.initial)
    }

    internal fun compileTests(source: String): VmsSuite {
        val entries = TestEntries()
        val code = Compiler(sourceUnits(source), optimize, tests = entries).compile()
        return VmsSuite(code, entries.names, entries.initial)
    }
}

internal class TestEntries {
    val names = linkedSetOf<String>()
    val initial = IntArray(VmCode.GLOBAL_COUNT)
}

internal val keywords = setOf("import", "global", "fun", "let", "return", "if", "else", "while", "for", "break", "continue", "true", "false", "null")
internal val commands = mapOf("print" to VmCode.PRINT, "writeln" to VmCode.WRITELN, "free" to VmCode.FREE)
internal val builtins = mapOf("alloc" to VmCode.ALLOC, "len" to VmCode.LEN, "readln" to VmCode.READLN)
internal val comparisons = mapOf(
    "assertEq" to VmCode.ASSERT_EQ, "assertNe" to VmCode.ASSERT_NE, "assertArrayEq" to VmCode.ASSERT_ARRAY_EQ
)

internal class Compiler(
    internal val units: List<List<Token>>,
    internal val optimize: Boolean,
    internal val debug: Boolean = false,
    internal val tests: TestEntries? = null,
    parent: Compiler? = null,
    private val recordScopes: Boolean = debug
) {
    internal val symbols: Symbols = parent?.symbols ?: Symbols()

    internal class Symbols {
        val enums = mutableMapOf<String, List<String>>()
        val recordParams = mutableMapOf<String, List<String>>()
        val records = mutableMapOf<String, List<Field>>()
        val signatures = mutableMapOf<String, Signature>()
        val methods = mutableMapOf<String, MutableMap<String, String>>()
        val extensions = mutableMapOf<String, String>()
        val constants = VmsConstants()
        val globals = mutableMapOf<String, Int>()
        val globalTypes = mutableMapOf<String, String>()
        val bodies = linkedMapOf<String, Pair<List<Token>, Int>>()
        val checked = mutableSetOf<String>()
        val visiting = mutableSetOf<String>()
    }

    internal val enums get() = symbols.enums
    internal val recordParams get() = symbols.recordParams
    internal val records get() = symbols.records
    internal val signatures get() = symbols.signatures
    internal val constants get() = symbols.constants
    internal val globals get() = symbols.globals
    internal val globalTypes get() = symbols.globalTypes
    internal val bodies get() = symbols.bodies
    internal val checked get() = symbols.checked
    internal val visiting get() = symbols.visiting

    internal var tokens = units.first()
    internal var pos = 0
    internal var suffix: Token? = null
    internal val current get() = suffix ?: tokens[pos]
    // The original untyped standard modules operate on raw slots (including EOF = 0).
    internal fun checkTypes(unit: List<Token>): Boolean {
        val module = unit.first().file
        return module !in VmsLibrary.modules || module == "std:functional"
    }

    internal var typed = true
    internal var generics = emptyList<String>()
    internal val builder = VmsEmitter(optimize, debug)
    internal val entries = mutableMapOf<String, Int>()
    internal data class Parameter(
        val name: Token, val readOnly: Boolean, var type: String?, val defaultStart: Int?, val constant: Int?
    )
    internal data class Signature(
        val parameters: List<Parameter>, val body: Int, var result: String?, val types: List<String>, val typed: Boolean,
        val libraryResult: String?, val declaredResult: String? = result
    ) {
        val required = parameters.count { it.defaultStart == null }
        val runtimeDefaults = parameters.any { it.defaultStart != null && it.constant == null }
    }
    internal data class Field(val name: String, val type: String, val readOnly: Boolean)
    internal var resultType: String? = null
    internal data class Release(val keyword: Token, val function: Token?)
    internal data class Local(
        val name: String, val readOnly: Boolean, val first: Int, val release: Release?,
        val type: String? = null, val annotated: Boolean = false
    )
    internal val locals = mutableListOf<Local>()
    internal val booleanNames = mutableMapOf<String, Token>()
    internal var startupJump: Int? = null
    internal val controls = ArrayDeque<Control>()
    internal inner class Control(val isLoop: Boolean = true) {
        val start = label()
        val end = label()
        val scopeStart = locals.size
        var hasBreak = false
    }
    internal var serial = 0
    internal var peakLocals = 0
    internal var nesting = 0
    internal var inWhenResult = false

    internal fun label() = "@$serial".also { serial++ }

    internal fun match(text: String): Boolean {
        if (text == ">" && current.text.startsWith(">") && current.text.length > 1) {
            suffix = current.copy(text = current.text.drop(1), column = current.column + 1)
            return true
        }
        if (current.text != text) return false
        suffix = null
        pos++
        return true
    }

    internal fun expect(text: String) {
        if (!match(text)) current.fail("Expected '$text'")
    }

    // Only consider a newline after the parser has consumed the complete statement.
    internal fun endStatement() {
        if (match(";") || current.text == "}" || current.text.isEmpty()) return
        if (current.line == tokens[pos - 1].line) current.fail("Expected ';' or newline")
    }

    // Keep const, val and var usable as identifiers outside declaration positions.
    internal fun localDeclarationKeyword(word: String) = current.text == word &&
        (tokens[pos + 1].text.firstOrNull()?.isNameStart() == true || tokens.startsDestructuring(pos)) && match(word)

    internal fun name(): Token {
        val token = current
        if (token.text.firstOrNull()?.isNameStart() != true || token.text in keywords ||
            token.text in commands || token.text in builtins) token.fail("Expected an identifier")
        pos++
        return token
    }

    internal fun emit(token: Token, op: VmCode, arg: Int = 0) = builder.emit(token, op, arg)

    internal fun branch(token: Token, op: VmCode, target: String) {
        val inLoop = optimize && op == VmCode.CALL && environment == null && controls.any { it.isLoop }
        builder.branch(token, op, target, inLoop)
    }

    internal fun loopHeader(name: String, loop: Control, outerSlots: Int = locals.size) {
        builder.loopHeader(name, loop.end) { slot -> slot < outerSlots && locals[slot].readOnly }
    }

    fun compile(): VmAssembly {
        for (unit in units) for (i in 0 until unit.size - 2) {
            if (unit[i].text in listOf("struct", "class", "enum") && unit[i + 1].text.firstOrNull()?.isNameStart() == true &&
                (unit[i + 2].text in listOf("{", "<") || unit[i].text == "class" && unit[i + 2].text == "(")) {
                val type = unit[i + 1]
                if (type.text in primitiveTypes || type.text in records || type.text in enums) {
                    type.fail("Duplicate type '${type.text}'")
                }
                if (unit[i].text == "enum") enums[type.text] = emptyList()
                else {
                    records[type.text] = emptyList()
                    tokens = unit
                    pos = i + 2
                    recordParams[type.text] = typeParameters()
                }
            }
        }
        // Assign slots and emit initializers once before any function, even for imported globals.
        val starts = units.map { unit ->
            tokens = unit
            pos = 0
            if (current.text == "strict") current.fail("Remove 'strict': fun declarations are checked automatically")
            // Global initializers are checked before signatures and function bodies are emitted.
            typed = checkTypes(unit)
            while (true) {
                when {
                    match("struct") -> recordDeclaration(false)
                    match("class") -> recordDeclaration(true)
                    match("enum") -> enumDeclaration()
                    match("global") -> globalDeclaration(false)
                    match("const") -> globalDeclaration(true)
                    else -> break
                }
            }
            pos
        }
        // Resolve after collecting all units so a name may refer to a later or imported constant.
        constants.initialize { variable, value ->
            if (globalTypes[variable.text] == "Bool" && value !in 0..1) {
                variable.fail("Expected a boolean initializer")
            }
            if (tests != null) {
                tests.initial[globals.getValue(variable.text)] = value
            } else if (value != 0) {
                emit(variable, VmCode.PUSH, value)
                emit(variable, VmCode.GSTORE, globals.getValue(variable.text))
            }
        }
        for ((name, value) in constants.values) {
            if (globalTypes[name] == "Bool" && value !in 0..1) {
                booleanNames.getValue(name).fail("Expected a boolean initializer")
            }
        }
        checkInitializers()
        // Collect headers before emitting any calls, including calls into later source units.
        for ((index, unit) in units.withIndex()) {
            tokens = unit
            for (i in starts[index] until unit.size) {
                if (unit[i].text == "fun") {
                    pos = i + 1
                    typed = checkTypes(unit)
                    readSignature()
                    bodies[unit[i + 1].text] = unit to i
                }
            }
        }
        // Start with declared inputs. Calls bind unknown parameters before checking a callee.
        for ((name, signature) in signatures) {
            if (signature.typed && signature.parameters.all { it.type != null || it.defaultStart != null }) {
                infer(name)
            }
        }
        for ((index, unit) in units.withIndex()) {
            tokens = unit
            pos = starts[index]
            while (current.text.isNotEmpty()) {
                if (current.text == "fn") current.fail("Use fun to declare a function")
                if (current.text == "import") current.fail("Imports require a source file and must precede functions")
                if (current.text == "global" || current.text == "const") {
                    current.fail("Globals and constants must precede functions")
                }
                typed = checkTypes(unit)
                function()
            }
            if (tests == null && "main" !in entries) current.fail("Missing fun main in entry file")
        }
        if (tests != null && tests.names.isEmpty()) units.first().last().fail("No test_ functions in entry file")
        emitNamedEntries()
        tabulateSource?.let(::emitTabulate)
        val roots = tests?.names?.map { entries.getValue(it) } ?: listOf(0)
        return builder.build(entries, globals, if (debug) constants.values else emptyMap(), roots)
    }

    // Type passes share declarations only. Each pass uses a disposable emitter, so checking a
    // forward call cannot change the caller's frame, labels, breakpoints or optimizer state.

    internal fun infer(name: String) {
        if (name in checked) return
        val signature = signatures.getValue(name)
        val (unit, start) = bodies.getValue(name)
        val fn = unit[start + 1]
        if (!visiting.add(name)) {
            if (signature.typed && signature.result == null) fn.fail("Recursive function needs an explicit return type")
            return
        }
        if (visiting.size > 64) fn.fail("Type inference nesting too deep")
        val pass = Compiler(listOf(unit), false, parent = this)
        pass.typed = signature.typed
        pass.pos = start
        pass.function()
        visiting.remove(name)
        checked += name
    }

    internal data class Initializer(val token: Token, val source: List<Token>, val start: Int)
    internal val initializers = mutableMapOf<String, Initializer>()

    internal fun checkInitializers() {
        // The constant evaluator has already ruled out cycles and non-constant operations.
        fun visit(name: String, depth: Int) {
            val init = initializers.remove(name) ?: return
            if (depth > 128) init.token.fail("Initializer nesting too deep")
            var i = init.start
            while (init.source[i].text != ";") visit(init.source[i++].text, depth + 1)
            val pass = Compiler(listOf(init.source), false, parent = this)
            pass.typed = true
            pass.pos = init.start
            val actual = pass.expression()
            pass.checkType(init.token, globalTypes[name], actual)
            globalTypes[name] = checkNotNull(actual)
        }
        for (name in initializers.keys.toList()) visit(name, 0)
    }

    private val booleanOperators = setOf("==", "!=", "<", ">", "<=", ">=", "!", "&&", "||", "!in")
    internal val primitiveTypes = setOf("Int", "Bool", "String", "Array", "Long", "Float", "Fn")

    internal fun typeParameters(): List<String> {
        if (!match("<")) return emptyList()
        val params = mutableListOf<String>()
        do {
            val param = name()
            if (param.text in params || param.text in primitiveTypes) param.fail("Invalid type parameter")
            params += param.text
        } while (match(","))
        expect(">")
        return params
    }

    internal fun typeName(depth: Int = 0): String {
        if (depth >= 64) current.fail("Type nesting too deep")
        if (match("(")) {
            val types = mutableListOf<String>()
            if (!match(")")) {
                do { types += typeName(depth + 1) } while (match(",") && current.text != ")")
                expect(")")
            }
            expect("->")
            types += typeName(depth + 1)
            return types.joinToString(",", "Fn<", ">")
        }
        val type = name()
        val base = type.text
        if (base !in primitiveTypes && base !in records && base !in enums && base !in generics) {
            type.fail("Unknown type '$base'")
        }
        val args = mutableListOf<String>()
        if (match("<")) {
            do { args += typeName(depth + 1) } while (match(","))
            expect(">")
        }
        val valid = when (base) {
            "Fn" -> args.isNotEmpty()
            "Array" -> args.size <= 1
            else -> args.size == recordParams[base].orEmpty().size
        }
        if (!valid) type.fail("Invalid type arguments for $base")
        val spelling = if (args.isEmpty()) base else args.joinToString(",", "$base<", ">")
        if (!match("?")) return spelling
        if (!isHandle(spelling)) type.fail("Only String, Array and record types can be nullable, got $spelling")
        return "$spelling?"
    }

    internal fun enumDeclaration() {
        val type = name()
        expect("{")
        val variants = mutableListOf<String>()
        do {
            val variant = name()
            if (variant.text in variants) variant.fail("Duplicate variant '${variant.text}'")
            variants += variant.text
            constants.values["${type.text}.${variant.text}"] = variants.lastIndex
        } while (match(",") && current.text != "}")
        expect("}")
        match(";")
        enums[type.text] = variants
    }

    internal fun annotation() = if (match(":")) typeName() else null

    // A missing type is a legacy dynamic slot. Known types are checked at typed boundaries.
    internal fun textComparison(left: String?, right: String?) =
        (left == "String" && (right == null || right == "String")) ||
            (right == "String" && left == null)

    internal fun checkType(token: Token, expected: String?, actual: String?) {
        if (expected == actual || expected == null || actual == null) return
        if (expected.endsWith('?') && (actual == "null" || actual == expected.dropLast(1))) return
        if (expected == "Array?" && actual.startsWith("Array<")) return
        if (expected == "Array" && actual.startsWith("Array<") && !actual.isNullable()) return
        token.fail("Expected $expected, got $actual")
    }

    private fun recordDeclaration(constructor: Boolean) {
        val type = name()
        generics = typeParameters()
        expect(if (constructor) "(" else "{")
        val close = if (constructor) ")" else "}"
        val fields = mutableListOf<Field>()
        if (current.text != close) {
            do {
                val readOnly = constructor && match("val")
                if (constructor && !readOnly && !match("var")) current.fail("Expected val or var before field")
                val field = name()
                if (fields.any { it.name == field.text }) field.fail("Duplicate field '${field.text}'")
                expect(":")
                fields += Field(field.text, typeName(), readOnly)
            } while (match(",") && current.text != close)
        }
        expect(close)
        match(";")
        records[type.text] = fields
        generics = emptyList()
    }

    internal fun globalDeclaration(readOnly: Boolean) {
        val variable = name()
        val type = annotation()
        // Mutable global slots already start at zero. Do not treat null as an integer constant.
        if (!readOnly && type.isNullable() && current.text == "=" && tokens[pos + 1].text == "null") pos += 2
        if (type != null) {
            if (type != "Int" && type != "Bool" && (readOnly || current.text == "=")) {
                variable.fail("Initialize global references inside a function")
            }
            if (type == "Bool") booleanNames[variable.text] = variable
            globalTypes[variable.text] = type
        }
        var unit = tokens
        val initializer = if (readOnly || current.text == "=") {
            expect("=")
            val start = pos
            while (current.text != ";" && current.text.isNotEmpty()) {
                if (current.line > tokens[pos - 1].line &&
                    current.text in listOf("fun", "global", "const", "struct", "class", "enum")) break
                pos++
            }
            // Constant evaluation and type inference share a semicolon-delimited slice.
            if (current.text == ";") start else {
                unit = tokens.subList(start, pos) + current.copy(text = ";")
                0
            }
        } else null
        endStatement()
        if (typed) {
            if (initializer != null) initializers[variable.text] = Initializer(variable, unit, initializer)
        }
        constants.declare(variable, readOnly, unit, initializer)
        if (!readOnly) {
            if (globals.size >= VmCode.GLOBAL_COUNT) variable.fail("Too many globals")
            globals[variable.text] = globals.size
        }
    }

    internal fun readSignature() {
        val fn = name()
        if (fn.text in records) fn.fail("Function conflicts with struct")
        if (fn.text in signatures) fn.fail("Duplicate function '${fn.text}'")
        generics = typeParameters()
        expect("(")
        val parameters = mutableListOf<Parameter>()
        if (!match(")")) {
            do {
                val readOnly = localDeclarationKeyword("const")
                val parameter = name()
                if (parameters.size >= VmCode.LOCAL_LIMIT) {
                    parameter.fail("At most ${VmCode.LOCAL_LIMIT} active locals including parameters")
                }
                if (parameters.any { it.name.text == parameter.text }) {
                    parameter.fail("Duplicate variable '${parameter.text}'")
                }
                val type = annotation() ?: if (typed && fn.text == "main") "Int" else null
                if (fn.text == "main" && type != null && type != "Int") {
                    parameter.fail("main accepts integer parameters only")
                }
                val start = if (match("=")) pos else null
                var constant: Int? = null
                if (start != null) {
                    if (type == null && current.text == "null" && tokens[pos + 1].text in listOf(",", ")")) {
                        parameter.fail("Specify a nullable type for '${parameter.text}'")
                    }
                    if (fn.text == "main") parameter.fail("main parameters cannot have defaults")
                    // Locate the delimiter without evaluating calls or looking up later signatures.
                    val delimiters = ArrayDeque<String>()
                    var dynamic = type != null
                    while (delimiters.isNotEmpty() || (current.text != "," && current.text != ")")) {
                        val text = current.text
                        when (text) {
                            "" -> current.fail("Expected end of default expression")
                            ";" -> if ("}" !in delimiters) current.fail("Expected end of default expression")
                            "(" -> delimiters.addLast(")")
                            "[" -> delimiters.addLast("]")
                            "{" -> delimiters.addLast("}")
                            ")", "]", "}" -> if (delimiters.removeLastOrNull() != text) current.fail("Unexpected '$text'")
                        }
                        // Only fold integer defaults here. Boolean operators need typed expression checking.
                        if (text in booleanOperators ||
                            current.isFloatLiteral() || current.isLongLiteral() || current.literal != null || text == "[" ||
                            (text.firstOrNull()?.isNameStart() == true &&
                                (text !in constants.values || globalTypes[text] == "Bool" || parameters.any { it.name.text == text }))) dynamic = true
                        pos++
                    }
                    if (start == pos) current.fail("Expected default expression")
                    if (!dynamic) {
                        val end = pos
                        pos = start
                        constant = constantValue()
                        if (pos != end) current.fail("Invalid default expression")
                    }
                } else if (parameters.lastOrNull()?.defaultStart != null) {
                    parameter.fail("Required parameter cannot follow a default parameter")
                }
                parameters += Parameter(parameter, readOnly, if (constant == null) type else "Int", start, constant)
            } while (match(",") && current.text != ")")
            expect(")")
        }
        val result = annotation()
        if (fn.text == "main" && result != null && result != "Int" && result != "Bool") {
            fn.fail("main must return an integer or boolean")
        }
        fn.method?.let { member ->
            val owner = parameters.first().type!!.substringBefore('<')
            if (records.getValue(owner).any { it.name == member }) {
                fn.fail("Method '$member' conflicts with a field on $owner")
            }
            symbols.methods.getOrPut(owner) { mutableMapOf() }[member] = fn.text
        }
        signatures[fn.text] = Signature(parameters, pos, result, generics, typed,
            VmsLibrary.legacyResult(fn.file, fn.text))
        if (fn.file in VmsLibrary.modules) {
            val member = fn.text.substringAfterLast('.').removePrefix("builtin@")
            if (member in VmsLibrary.extensionTargets && VmsLibrary.providers[member] == fn.file) {
                symbols.extensions[member] = fn.text
            }
        }
        generics = emptyList()
    }

    internal fun signature(token: Token) =
        signatures[token.text] ?: token.fail("Unknown function '${token.text}'")

    internal fun function() {
        expect("fun")
        val fn = name()
        val signature = signature(fn)
        if (fn.text in globals || fn.text in constants.values) fn.fail("Function conflicts with global '${fn.text}'")
        if (tests != null && fn.text == "main" && fn.file != null) fn.fail("Only the entry file can declare main")
        if (tests == null && entries.isEmpty() && fn.text != "main") {
            startupJump = builder.size
            branch(fn, VmCode.JMP, "main")
        }
        // The startup jump belongs to main, not to the first helper's source line.
        if (fn.text == "main") startupJump?.let { builder.setSource(it, fn) }
        val entryStart = builder.size
        entries[fn.text] = entryStart
        builder.label(fn.text)
        locals.clear()
        peakLocals = 0
        resultType = signature.declaredResult
        generics = signature.types
        val params = signature.parameters
        if (tests != null && fn.file == null && fn.text.startsWith("test_")) {
            if (fn.text == "test_") fn.fail("Expected a name after test_")
            if (params.isNotEmpty()) fn.fail("Test '${fn.text}' must take no arguments")
            tests.names += fn.text
        }
        if (fn.text != "main") emit(fn, VmCode.ENTER, params.size)
        val frames = mutableListOf(builder.size)
        emit(fn, VmCode.FRAME)
        if (fn.text == "main" || fn.text in tests?.names.orEmpty()) emit(fn, VmCode.MANAGE)
        // Each arity enters its own frame, then joins the shared suffix of missing initializers.
        val body = label()
        val defaults = if (signature.runtimeDefaults) params.map { label() } else emptyList()
        if (signature.runtimeDefaults) {
            branch(fn, VmCode.JMP, body)
            for (i in signature.required until params.size) {
                val entry = "${fn.text}@$i"
                entries[entry] = builder.size
                builder.label(entry)
                emit(fn, VmCode.ENTER, i)
                frames.add(builder.size)
                emit(fn, VmCode.FRAME)
                branch(fn, VmCode.JMP, defaults[i])
            }
        }
        for ((i, parameter) in params.withIndex()) {
            if (signature.runtimeDefaults && parameter.defaultStart != null) {
                builder.label(defaults[i])
                pos = parameter.defaultStart
                val actual = expression()
                checkType(parameter.name, parameter.type, actual)
                if (typed && parameter.type == null) parameter.type = actual
                if (current.text != "," && current.text != ")") current.fail("Invalid default expression")
                emit(parameter.name, VmCode.STORE, i)
            }
            declare(parameter.name, 0, parameter.readOnly, builder.size, type = parameter.type)
        }
        if (signature.runtimeDefaults) {
            // Function breakpoints stop after all defaults have been initialized, for every arity.
            entries["${fn.text}@${params.size}"] = entries.getValue(fn.text)
            entries[fn.text] = builder.size
        }
        builder.label(body)
        pos = signature.body
        if (match("=")) {
            val result = current
            val actual = expression(hint = resultType)
            returned(result, actual)
            endStatement()
            emit(result, VmCode.RET)
            leaveScope(0)
        } else if (!block(0)) {
            if (resultType != null) fn.fail("Function '${fn.text}' must return on every path")
            resultType = "Int"
            emit(tokens[pos - 1], VmCode.PUSH, 0)
            emit(tokens[pos - 1], VmCode.RET)
        }
        if (typed) signature.result = resultType
        if (fn.text == "main" && resultType != null && resultType !in listOf("Int", "Bool")) {
            fn.fail("main must return an integer or boolean")
        }
        generics = emptyList()
        for (frame in frames) builder.setFrame(frame, peakLocals)
        functionBodies[fn.text] = body to peakLocals
        val kind = if (fn.text == "main") VmFunction.Kind.MAIN else VmFunction.Kind.FUNCTION
        val parameterTypes = params.map { it.type }
        if (signature.runtimeDefaults) {
            for (arity in signature.required..params.size) {
                val name = "${fn.text}@$arity"
                builder.function(name, entries.getValue(name), kind, parameterTypes.take(arity), resultType, peakLocals)
            }
        } else {
            if (kind == VmFunction.Kind.FUNCTION && fn.text !in tests?.names.orEmpty()) {
                builder.lowerTailCalls(fn.text, entryStart, params.size)
            }
            builder.function(fn.text, entryStart, kind, parameterTypes, resultType, peakLocals)
        }
    }

    private val functionBodies = mutableMapOf<String, Pair<String, Int>>()
    private data class NamedEntry(val name: String, val order: List<Int>)
    private val namedEntries = mutableMapOf<NamedEntry, String>()
    private val pendingEntries = ArrayDeque<NamedEntry>()

    internal fun namedTarget(name: String, order: List<Int>): String {
        val entry = NamedEntry(name, order.toList())
        return namedEntries.getOrPut(entry) {
            pendingEntries.addLast(entry)
            "$name@named${namedEntries.size}"
        }
    }

    // Each distinct argument order shares one entry. Evaluate explicit expressions
    // in the caller's source order, then rearrange slots in the callee's own frame.
    // Defaults can themselves request more entries, including a recursive call.
    private fun emitNamedEntries() {
        while (pendingEntries.isNotEmpty()) {
            val entry = pendingEntries.removeFirst()
            val (name, order) = entry
            val target = namedEntries.getValue(entry)
            val (unit, start) = bodies.getValue(name)
            val fn = unit[start + 1]
            val signature = signatures.getValue(name)
            val params = signature.parameters
            val (body, slots) = functionBodies.getValue(name)
            tokens = unit
            typed = signature.typed
            generics = signature.types
            resultType = signature.result
            locals.clear()
            peakLocals = slots
            val pc = builder.size
            entries[target] = pc
            builder.shareBody(name)
            builder.label(target)
            emit(fn, VmCode.ENTER, order.size)
            val frame = builder.size
            emit(fn, VmCode.FRAME)
            val supplied = BooleanArray(params.size)
            for ((index, slot) in order.withIndex()) {
                supplied[slot] = true
                if (index != slot) emit(fn, VmCode.LOAD, index)
            }
            for (index in order.indices.reversed()) {
                if (order[index] != index) emit(fn, VmCode.STORE, order[index])
            }
            // Reserve later arguments against temporary slots in default expressions.
            // Only earlier parameters are visible by name.
            for (i in params.indices) declare(fn.copy(text = "@arg$i"), 0)
            for ((i, param) in params.withIndex()) {
                if (!supplied[i]) {
                    if (param.constant != null) {
                        emit(param.name, VmCode.PUSH, param.constant)
                    } else {
                        pos = checkNotNull(param.defaultStart)
                        checkType(param.name, param.type, expression())
                    }
                    emit(param.name, VmCode.STORE, i)
                }
                locals[i] = Local(param.name.text, param.readOnly, builder.size, null, param.type, param.type != null)
            }
            branch(fn, VmCode.JMP, body)
            builder.setFrame(frame, peakLocals)
            builder.function(target, pc, VmFunction.Kind.FUNCTION, order.map { params[it].type }, signature.result, peakLocals)
            leaveScope(0)
        }
    }

    internal fun returned(token: Token, actual: String?) {
        checkType(token, resultType, actual)
        if (typed && resultType == null) resultType = actual
    }

    // For declarations the next instruction stores the initializer. Names become visible after it.
    internal fun declare(
        token: Token, scopeStart: Int, readOnly: Boolean = false, first: Int = builder.size + 1,
        release: Release? = null, type: String? = null, annotated: Boolean = type != null
    ): Int {
        if (locals.indexOfLast { it.name == token.text } >= scopeStart) token.fail("Duplicate variable '${token.text}'")
        if (locals.size >= VmCode.LOCAL_LIMIT) token.fail("At most ${VmCode.LOCAL_LIMIT} active locals including parameters")
        locals += Local(token.text, readOnly, first, release, type, annotated)
        peakLocals = maxOf(peakLocals, locals.size)
        return locals.lastIndex
    }

    internal fun leaveScope(scopeStart: Int) {
        if (recordScopes) {
            for (slot in scopeStart until locals.size) {
                val local = locals[slot]
                if (!local.name.startsWith("@")) builder.endLocal(local.name, slot, local.first)
            }
        }
        locals.subList(scopeStart, locals.size).clear()
    }

    internal data class Slot(
        val index: Int, val load: VmCode, val store: VmCode?,
        val type: String? = null, val annotated: Boolean = false
    )

    internal fun slot(token: Token): Slot {
        val index = locals.indexOfLast { it.name == token.text }
        if (index >= 0) return Slot(index, VmCode.LOAD, if (locals[index].readOnly) null else VmCode.STORE,
            locals[index].type, locals[index].annotated)
        val type = globalTypes[token.text]
        constants.values[token.text]?.let { return Slot(it, VmCode.PUSH, null, type ?: "Int") }
        val global = globals[token.text] ?: token.fail("Unknown variable '${token.text}'")
        return Slot(global, VmCode.GLOAD, VmCode.GSTORE, type, type != null)
    }

    internal fun enterSyntax() {
        if (++nesting > 128) current.fail("Syntax nesting too deep")
    }

    // Only the scopes crossed by this edge release their arrays. Zero is readln's EOF sentinel.
    internal fun releaseSince(scopeStart: Int) {
        for (slot in locals.lastIndex downTo scopeStart) {
            val release = locals[slot].release ?: continue
            val token = release.function ?: release.keyword
            val skip = label()
            emit(token, VmCode.LOAD, slot)
            branch(token, VmCode.JZ, skip)
            emit(token, VmCode.LOAD, slot)
            if (release.function == null) {
                emit(token, VmCode.FREE)
            } else {
                branch(token, VmCode.CALL, token.text)
                emit(token, VmCode.DROP)
            }
            builder.label(skip)
        }
    }

    // Catch direct ownership mistakes. Aliases are plain integers and cannot be tracked here.
    internal fun checkManagedUse(value: Token, action: String, cleanup: String? = null) {
        val release = locals.lastOrNull { it.name == value.text }?.release ?: return
        if (cleanup == null || release.function?.text == cleanup) {
            value.fail("Cannot $action '${value.text}' directly because using frees it on scope exit")
        }
    }


    // Nested lambdas resolve captures through each enclosing environment.
    internal class Environment(val outer: Environment?, val bindings: List<Local>) {
        val captures = linkedMapOf<String, String>()

        fun contains(name: String): Boolean =
            bindings.any { it.name == name } || outer?.contains(name) == true

        fun capture(token: Token): String? {
            val local = bindings.lastOrNull { it.name == token.text }
            if (local?.release != null) token.fail("Cannot capture a using binding")
            val type = if (local != null) local.type ?: token.fail("Capture requires a type")
                else outer?.capture(token) ?: return null
            captures[token.text] = type
            return type
        }
    }

    internal var environment: Environment? = null
    internal var tabulateSource: Token? = null
}
