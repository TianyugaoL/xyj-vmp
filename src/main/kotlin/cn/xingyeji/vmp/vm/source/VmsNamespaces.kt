package cn.xingyeji.vmp.vm.source

/** Alias bindings belong to the importing file. One canonical file owns one set of globals. */
internal class VmsNamespaces {
    private data class Binding(val module: String, val alias: Token, val member: Token?)

    // Scoped to one resolution. Implicit imports can add units after the first scan.
    private val members = mutableMapOf<String?, Members>()
    private val aliases = mutableMapOf<String?, MutableMap<String, Binding>>()
    private val shared = mutableSetOf<String>()
    private val prefixes = mutableMapOf<String, String>()
    private val defaults = mutableMapOf<String, String>()
    private val implicit = mutableSetOf<String>()

    // A for binding also uses "in", but does not require substring search.
    // Recognize the same one-name and indexed headers accepted by forLoop.
    private fun isIteration(tokens: List<Token>, index: Int): Boolean {
        fun word(i: Int) = tokens.getOrNull(i)?.text
        var first = index - 1
        if (word(first) == ")") {
            if (word(first - 2) != "," || word(first - 4) != "(") return false
            first -= 4
        } else {
            if (word(first - 1) == ",") first -= 2
            if (word(first - 1) in listOf("val", "var", "const", "let")) first--
        }
        return word(first - 1) == "(" && word(first - 2) == "for"
    }

    // Resolve explicit declarations first. A default import must never replace user code.
    fun defaultModules(units: Map<String?, List<Token>>): Set<String> {
        val declared = mutableSetOf<String>()
        val calls = mutableSetOf<String>()
        val extensions = mutableSetOf<String>()
        for ((file, tokens) in units) {
            val own = members.getOrPut(file) { declarations(tokens) }
            if (file == null || file in shared) declared += own.names - own.hidden
            if (file in VmsLibrary.modules) continue
            for (i in 0 until tokens.lastIndex) {
                val name = tokens[i].text
                val next = tokens[i + 1].text
                val call = next == "(" || next == "{"
                // Receiver types are resolved after module discovery. The emitter
                // links contains only for a String needle and a String haystack.
                if (name == "!in" || name == "in" && !isIteration(tokens, i)) extensions += "std:text"
                if (tokens.getOrNull(i - 1)?.text == ".") {
                    val extension = VmsLibrary.arrayExtensions[name] ?: VmsLibrary.stringExtensions[name]
                    if (extension != null && call &&
                        !VmsLibrary.isLengthCall(tokens, i)) {
                        extensions += VmsLibrary.providers.getValue(extension)
                    }
                    continue
                }
                if (name in own.names || aliases[file]?.get(name)?.member != null) continue
                val cleanup = tokens.getOrNull(i - 1)?.text == "with"
                if ((cleanup || call) && name.firstOrNull()?.isNameStart() == true) {
                    calls += name
                }
            }
        }
        for (name in calls - declared) VmsLibrary.providers[name]?.let { defaults[name] = it }
        return defaults.values.toSet() + extensions
    }

    fun bindDefault(module: String) {
        if (module !in shared && module !in prefixes) implicit += module
    }

    fun bind(owner: String?, module: String, alias: Token?, member: Token? = null) {
        if (alias == null) {
            shared += module
            return
        }
        val names = aliases.getOrPut(owner) { mutableMapOf() }
        val previous = names.put(alias.text, Binding(module, alias, member))
        if (previous != null) {
            val kind = if (member == null && previous.member == null) "module alias" else "import name"
            alias.fail("Duplicate $kind '${alias.text}' (first imported on line ${previous.alias.line})")
        }
        prefixes.getOrPut(module) {
            val base = if (member == null) alias.text else module.substringAfterLast('/').substringBeforeLast('.')
            if ("$base." in prefixes.values) "$base@${prefixes.size}." else "$base."
        }
    }

    private class Members {
        val symbols = mutableMapOf<String, Token>()
        val names get() = symbols.keys
        val hidden = mutableSetOf<String>()
        val modifiers = mutableSetOf<Int>()
        val declarations = mutableMapOf<Int, String>()
        val genericNames = mutableMapOf<Int, Int>()
    }

    private fun declarations(tokens: List<Token>) = Members().apply {
        var functions = false
        var braces = 0
        for (i in 0 until tokens.lastIndex) {
            val token = tokens[i]
            val next = tokens[i + 1]
            val word = if (braces == 0 && next.text.firstOrNull()?.isNameStart() == true) {
                when {
                    !functions && token.text == "val" -> "const"
                    !functions && token.text == "var" -> "global"
                    else -> token.text
                }
            } else token.text
            if (word != token.text) declarations[i] = word
            if (braces == 0 && (word == "fun" || !functions && word in setOf("struct", "class", "enum", "const", "global"))) {
                var nameIndex = i + 1
                if (word == "fun" && next.text == "<") {
                    while (nameIndex < tokens.lastIndex && tokens[nameIndex].text != ">") nameIndex++
                    if (nameIndex >= tokens.lastIndex) next.fail("Expected '>' after type parameters")
                    nameIndex++
                    if (nameIndex >= tokens.size || tokens[nameIndex].text.isEmpty()) next.fail("Expected function name")
                    genericNames[i] = nameIndex
                }
                val name = tokens[nameIndex].text
                symbols[name] = tokens[nameIndex]
                if (word == "fun") functions = true
                val modifier = tokens.getOrNull(i - 1)?.text
                if (modifier == "private" || modifier == "public") {
                    modifiers += i - 1
                    if (modifier == "private") hidden += name
                }
            }
            if (word == "{" || word == "(") braces++
            if ((word == "}" || word == ")") && braces > 0) braces--
        }
    }

    fun resolve(units: Map<String?, List<Token>>, onImport: ((String, Token) -> Unit)? = null): List<List<Token>> {
        for ((file, tokens) in units) members.getOrPut(file) { declarations(tokens) }
        val privatePrefixes = units.keys.withIndex().associate { it.value to "private@${it.index}." }
        fun qualified(module: String?, name: String) = when {
            name in members.getValue(module).hidden -> privatePrefixes.getValue(module) + name
            module == null || module in shared -> name
            defaults[name] == module -> name
            module in implicit -> "builtin@$name"
            else -> prefixes.getValue(module) + name
        }

        fun exported(module: String, member: Token, label: String): String {
            val exports = members.getValue(module)
            if (member.text in exports.hidden) member.fail("Private member '${member.text}' of module '$label'")
            if (member.text !in exports.names) member.fail("Unknown member '${member.text}' of module '$label'")
            return qualified(module, member.text)
        }

        return units.map { (file, tokens) ->
            val own = members.getValue(file)
            val names = aliases[file].orEmpty()
            val selected = mutableMapOf<String, String>()
            for ((name, binding) in names) {
                val (module, alias, member) = binding
                val exports = members.getValue(module)
                if (member != null) {
                    if (name in own.names) alias.fail("Import '$name' conflicts with a declaration in this file")
                    selected[name] = exported(module, member, module)
                }
                if (file == null && onImport != null && module !in VmsLibrary.modules) {
                    if (member != null) onImport(name, exports.symbols.getValue(member.text))
                    else for ((symbol, declaration) in exports.symbols) {
                        if (symbol !in exports.hidden) onImport("$name.$symbol", declaration)
                    }
                }
            }
            val result = ArrayList<Token>(tokens.size)
            var fields = false
            var i = 0
            while (i < tokens.size) {
                if (own.modifiers.isNotEmpty() && i in own.modifiers) {
                    i++
                    continue
                }
                // Both generic spellings share the same header parser and namespace rules.
                val genericName = if (own.genericNames.isEmpty()) null else own.genericNames[i]
                if (genericName != null) {
                    result += tokens[i]
                    val name = tokens[genericName]
                    result += name.copy(text = qualified(file, name.text))
                    result += tokens.subList(i + 1, genericName)
                    i = genericName + 1
                    continue
                }
                val keyword = if (own.declarations.isEmpty()) null else own.declarations[i]
                val token = tokens[i++]
                if (keyword != null) {
                    result += token.copy(text = keyword)
                    continue
                }
                if (token.text == "struct" || token.text == "enum") fields = true
                if (token.text == "}") fields = false
                val fieldName = tokens.getOrNull(i)?.text == ":" &&
                    (fields || tokens.getOrNull(i - 2)?.text in setOf("val", "var"))
                val binding = names[token.text]
                val afterDot = tokens.getOrNull(i - 2)?.text == "."
                if (!afterDot && binding != null && binding.member == null && tokens.getOrNull(i)?.text == ".") {
                    val member = tokens.getOrNull(i + 1)?.takeIf { it.text.isNotEmpty() }
                        ?: token.fail("Expected member name after '${token.text}.'")
                    result += member.copy(text = exported(binding.module, member, token.text))
                    i += 2
                } else if (!afterDot && token.text in selected && !fieldName) {
                    result += token.copy(text = selected.getValue(token.text))
                } else if (token.text in own.names && token.text != "main" && !afterDot &&
                    !fieldName) {
                    val name = qualified(file, token.text)
                    result += if (name == token.text) token else token.copy(text = name)
                } else if (file in implicit && !afterDot &&
                    (tokens.getOrNull(i)?.text == "(" || tokens.getOrNull(i - 2)?.text == "with")) {
                    val provider = VmsLibrary.providers[token.text]
                    result += if (provider != null && provider in units) {
                        token.copy(text = qualified(provider, token.text))
                    } else token
                } else result += token
            }
            result
        }
    }
}
