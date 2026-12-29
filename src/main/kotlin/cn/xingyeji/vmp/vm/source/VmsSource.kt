package cn.xingyeji.vmp.vm.source

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal fun isXyjPath(path: String) = path.endsWith(".xyj", true)

// Scan a non-quoted token. Validate the full numeric spelling in one place.
private fun tokenEnd(line: String, start: Int): Int {
    val first = line[start]
    var i = start + 1
    if (i == line.length) return i
    val second = line[i]
    when {
        first in '0'..'9' && !(first == '0' && second in "xXbB") -> {
            while (i < line.length && (line[i].isDigit() || line[i] == '_')) i++
            if (line.getOrNull(i) == '.' && line.getOrNull(i + 1)?.isDigit() == true) {
                i++
                while (i < line.length && (line[i].isDigit() || line[i] == '_')) i++
            }
            if (line.getOrNull(i)?.lowercaseChar() == 'e') {
                i++
                if (line.getOrNull(i) == '+' || line.getOrNull(i) == '-') i++
            }
            while (i < line.length && (line[i].isNameStart() || line[i].isDigit())) i++
        }
        first.isNameStart() || first in '0'..'9' ->
            while (i < line.length && (line[i].isNameStart() || line[i] in '0'..'9')) i++
        first == '.' && second == '.' -> {
            i++
            if (i < line.length && line[i] == '<') i++
        }
        first == '?' && second == ':' -> i++
        first == '-' && second == '>' -> i++
        first == '!' && line.startsWith("!in", start) &&
            line.getOrNull(start + 3)?.let { it.isNameStart() || it.isDigit() } != true -> i += 2
        second == '=' && first in "=!<>+-*/%&|^" -> i++
        first == second && first in "<>&|" -> {
            i++
            if (first == '>' && i < line.length && line[i] == '>') i++
            if (first in "<>" && i < line.length && line[i] == '=') i++
        }
    }
    return i
}

internal fun tokenize(source: String, file: String? = null): List<Token> = buildList {
    var comment: Token? = null
    var commentDepth = 0
    var end = Token("", 1, 1, file)
    source.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, line ->
        var i = 0
        // Each open template expression tracks braces belonging to lambdas and when.
        val templates = ArrayDeque<Int>()
        fun mark(text: String, at: Int = i) = Token(text, index + 1, at + 1, file)
        while (i < line.length) {
            if (line.startsWith("/*", i)) {
                if (commentDepth++ == 0) comment = Token("/*", index + 1, i + 1, file)
                i += 2
                continue
            }
            if (commentDepth > 0) {
                if (line.startsWith("*/", i)) {
                    commentDepth--
                    i += 2
                } else i++
                continue
            }
            if (line[i].isWhitespace()) {
                i++
                continue
            }
            if (line[i] == '#' || line.startsWith("//", i)) break
            val start = i
            val opening = line.startsWith("f\"", i)
            val resume = line[i] == '}' && templates.lastOrNull() == 0
            if (opening) {
                add(mark("@template"))
                add(mark("(", i + 1))
                i++
            } else if (resume) {
                templates.removeLast()
                add(mark(")"))
            } else if (templates.isNotEmpty() && line[i] in "{}") {
                val depth = templates.removeLast()
                templates.addLast(if (line[i] == '{') depth + 1 else depth - 1)
            }
            var template = opening || resume
            val quote = if (resume) '"' else line[i]
            if (quote != '"' && quote != '\'') {
                i = tokenEnd(line, start)
                add(Token(line.substring(start, i), index + 1, start + 1, file))
                continue
            }
            val value = StringBuilder()
            i++
            var part = start
            var firstPart = opening
            var interpolating = false
            fun appendPart() {
                if (value.isEmpty() && !firstPart) return
                if (!firstPart) add(mark(",", part))
                firstPart = false
                add(mark("\"" + value + "\"", part).copy(literal = value.toString()))
                value.clear()
            }
            while (i < line.length && line[i] != quote) {
                val ch = line[i++]
                if (quote == '"' && ch == '$' && i < line.length && (line[i] == '{' || line[i].isNameStart())) {
                    if (!template) {
                        template = true
                        firstPart = true
                        add(mark("@template", start))
                        add(mark("(", start))
                    }
                    appendPart()
                    add(mark(",", i - 1))
                    if (line[i] == '{') {
                        add(mark("("))
                        templates.addLast(0)
                        interpolating = true
                        i++
                        break
                    }
                    val endName = tokenEnd(line, i)
                    add(mark(line.substring(i, endName)))
                    i = endName
                    part = i
                } else if (ch != '\\') value.append(ch)
                else {
                    val escape = Token("", index + 1, i, file)
                    if (i == line.length) escape.fail("Incomplete escape")
                    value.append(when (val next = line[i++]) {
                        '"', '\'', '\\', '$' -> next
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        '0' -> '\u0000'
                        else -> escape.fail("Unknown escape \\$next")
                    })
                }
            }
            if (template) {
                if (interpolating) continue
                if (i == line.length) mark("").fail("Unterminated string template")
                appendPart()
                add(mark(")"))
                i++
                continue
            }
            val token = Token(line.substring(start, minOf(i + 1, line.length)), index + 1, start + 1, file)
            if (i == line.length) token.fail("Unterminated literal")
            i++
            if (quote == '"') add(token.copy(literal = value.toString()))
            else {
                if (value.codePointCount(0, value.length) != 1 || value.codePointAt(0) in 0xD800..0xDFFF) {
                    token.fail("Expected one Unicode character")
                }
                add(token.copy(text = value.codePointAt(0).toString()))
            }
        }
        if (templates.isNotEmpty()) mark("").fail("Unterminated template expression")
        end = Token("", index + 1, line.length + 1, file)
    }
    if (commentDepth > 0) comment?.fail("Unterminated block comment")
    add(end)
}

internal fun sourceUnits(source: String) = resolveUnits(null, tokenize(source))

internal fun sourceUnits(entry: File, sources: MutableMap<String?, String>? = null): List<List<Token>> {
    val main = entry.toPath().toRealPath()
    val text = Files.readString(main)
    sources?.put(null, text)
    return resolveUnits(main, tokenize(text), sources)
}

internal fun dependencyGraph(entry: File, output: (String) -> Unit) {
    val main = entry.toPath().toRealPath()
    require(isXyjPath(main.fileName.toString())) { "Expected an .xyj entry" }
    resolveUnits(main, tokenize(Files.readString(main)), onEdge = { parent, target, kind ->
        output("${parent ?: main.fileName} -> ${target ?: main.fileName} [$kind]")
    })
}

internal fun bufferUnits(
    entry: File, source: String, projectRoot: File, onImport: ((String, Token) -> Unit)? = null,
    onTokens: ((List<Token>) -> Unit)? = null
): List<List<Token>> {
    val file = entry.absoluteFile
    val root = projectRoot.toPath().toRealPath()
    val path = file.parentFile.toPath().toRealPath().resolve(file.name)
    require(path.startsWith(root)) { "Buffer is outside the project directory" }
    val tokens = tokenize(source)
    onTokens?.invoke(tokens)
    return resolveUnits(path, tokens, root = root, onImport = onImport)
}

/** Only file-backed units may import from disk. Bundled modules use a fixed resource list. */
private fun resolveUnits(
    main: Path?, entry: List<Token>, sources: MutableMap<String?, String>? = null,
    root: Path? = main?.parent, onImport: ((String, Token) -> Unit)? = null,
    onEdge: ((String?, String?, String) -> Unit)? = null
): List<List<Token>> {
    val units = linkedMapOf<String?, List<Token>>()
    val active = linkedSetOf<String?>()
    val namespaces = VmsNamespaces()
    data class Dependency(val token: Token, val spec: String, val alias: Token?, val lastPart: Token?)

    fun visit(filename: String?, path: Path?, origin: Token?, verified: String? = null, implicit: Boolean = false) {
        if (filename in active) {
            val chain = (active.toList() + filename).joinToString(" -> ") { it ?: main?.fileName.toString() }
            checkNotNull(origin).fail("Circular import: $chain")
        }
        if (filename in units) return
        if (active.size >= 128) checkNotNull(origin).fail("Import nesting too deep")
        active.add(filename)
        val tokens = when {
            filename == null -> entry
            path == null -> VmsLibrary.tokens(filename, sources)
            else -> {
                val text = verified ?: Files.readString(path)
                sources?.put(filename, text)
                tokenize(text, filename)
            }
        }
        var i = 0
        val dependencies = mutableListOf<Dependency>()
        while (tokens[i].text == "import") {
            val target = tokens[++i]
            var defaultAlias: Token? = null
            val spec = if (target.literal != null) {
                i++
                target.literal
            } else {
                val parts = mutableListOf<String>()
                while (true) {
                    val part = tokens[i++]
                    if (part.text.firstOrNull()?.isNameStart() != true) part.fail("Expected module name")
                    parts += part.text
                    defaultAlias = part
                    if (tokens[i].text != ".") break
                    i++
                }
                parts.joinToString("/") + ".xyj"
            }
            val alias = if (tokens[i].text == "as") {
                val name = tokens[++i]
                if (name.text.firstOrNull()?.isNameStart() != true) name.fail("Expected module alias")
                i++
                name
            } else defaultAlias
            if (tokens[i].text == ";") i++
            else if (tokens[i].text.isNotEmpty() && tokens[i].line == tokens[i - 1].line) {
                tokens[i].fail("Expected ';' or newline after import")
            }
            dependencies += Dependency(target, spec, alias, defaultAlias)
        }
        units[filename] = lowerMethods(if (i == 0) tokens else tokens.subList(i, tokens.size))
        for ((token, spec, alias, lastPart) in dependencies) {
            if (spec.startsWith("std:")) {
                if (spec !in VmsLibrary.modules) token.fail("Unknown library '$spec'")
                if (implicit) namespaces.bindDefault(spec) else namespaces.bind(filename, spec, alias)
                onEdge?.invoke(filename, spec, "builtin")
                visit(spec, null, token, implicit = implicit)
                continue
            }
            if (path == null || root == null) token.fail("Local imports require a source file")
            if (spec.startsWith("pkg:")) {
                try {
                    val (child, source) = VmsPackages(root).resolve(spec.removePrefix("pkg:"))
                    val name = if (child == main) null else root.relativize(child).toString().replace(File.separatorChar, '/')
                    if (name != null) namespaces.bind(filename, name, alias)
                    onEdge?.invoke(filename, name, spec)
                    visit(name, child, token, source)
                } catch (error: IOException) {
                    token.fail("Cannot read package '$spec': ${error.message}")
                }
                continue
            }
            if (!isXyjPath(spec) || spec.any { it.isISOControl() }) token.fail("Expected a relative .xyj path")
            val relative = try {
                Path.of(spec)
            } catch (_: java.nio.file.InvalidPathException) {
                token.fail("Invalid import path")
            }
            if (relative.isAbsolute) token.fail("Expected a relative .xyj path")
            try {
                // Preserve existing module imports. Only a missing final file can denote a member.
                val requested = (if (lastPart != null) root else path.parent).resolve(relative)
                val owner = if (lastPart != null && relative.nameCount > 1 && Files.notExists(requested)) {
                    root.resolve(spec.substringBeforeLast('/') + ".xyj").takeIf { Files.isRegularFile(it) }
                } else null
                val child = (owner ?: requested).toRealPath()
                if (!child.startsWith(root) || !isXyjPath(child.fileName.toString()) ||
                    !Files.isRegularFile(child)) token.fail("Import must be a .xyj file under the entry directory")
                val name = if (child == main) null else root.relativize(child).toString().replace(File.separatorChar, '/')
                if (name != null) namespaces.bind(filename, name, alias, if (owner == null) null else lastPart)
                onEdge?.invoke(filename, name, "local")
                visit(name, child, token)
            } catch (_: IOException) {
                token.fail("Cannot read import '$spec'")
            }
        }
        active.remove(filename)
    }
    visit(null, main, null)
    for (module in namespaces.defaultModules(units)) {
        namespaces.bindDefault(module)
        visit(module, null, null, implicit = true)
    }
    return namespaces.resolve(units, onImport)
}
