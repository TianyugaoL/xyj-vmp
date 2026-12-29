package cn.xingyeji.vmp.vm.source

// Separate methods before namespace resolution. Their private function names cannot
// be spelled in source. The receiver type still follows the normal module bindings.
internal fun lowerMethods(tokens: List<Token>): List<Token> {
    if (tokens.none { it.text == "class" }) return tokens
    val declarations = mutableListOf<Token>()
    val methods = mutableListOf<Token>()
    fun word(i: Int) = tokens.getOrNull(i)?.text
    fun closing(start: Int, close: String): Int {
        var depth = 1
        for (i in start + 1 until tokens.lastIndex) {
            if (word(i) == word(start)) depth++
            if (word(i) == close && --depth == 0) return i
        }
        tokens[start].fail("Expected '$close'")
    }

    var i = 0
    while (i < tokens.lastIndex) {
        if (word(i) != "class" || word(i + 1)?.firstOrNull()?.isNameStart() != true) {
            declarations += tokens[i++]
            continue
        }
        val owner = tokens[i + 1]
        val open = if (word(i + 2) == "<") closing(i + 2, ">") + 1 else i + 2
        if (word(open) != "(") {
            declarations += tokens[i++]
            continue
        }
        val end = closing(open, ")") + 1
        val receiver = tokens.subList(i + 1, open)
        declarations += tokens.subList(i, end)
        i = end
        if (word(i) != "{") continue
        val close = closing(i, "}")
        i++
        val names = mutableSetOf<String>()
        while (i < close) {
            val keyword = tokens[i++]
            if (keyword.text != "fun") keyword.fail("Expected fun in class body")
            fun typeParameters(): List<Token> {
                if (word(i) != "<") return emptyList()
                val last = closing(i, ">")
                if (last >= close) tokens[i].fail("Expected '>' after method type parameters")
                return tokens.subList(i, last + 1).also { i = last + 1 }
            }
            val prefix = typeParameters()
            val name = tokens[i++]
            if (name.text.firstOrNull()?.isNameStart() != true) name.fail("Expected method name")
            if (!names.add(name.text)) name.fail("Duplicate method '${name.text}' on ${owner.text}")
            methods += keyword.copy(text = "private")
            methods += keyword
            methods += name.copy(text = "method@${owner.text}@${name.text}", method = name.text)
            val extra = prefix.ifEmpty { typeParameters() }
            if (receiver.size > 1 && extra.isNotEmpty()) {
                methods += receiver.drop(1).dropLast(1)
                methods += name.copy(text = ",")
                methods += extra.drop(1)
            } else methods += if (extra.isEmpty()) receiver.drop(1) else extra
            if (word(i) != "(") tokens[i].fail("Expected '(' after method name")
            methods += tokens[i++]
            for (part in listOf("const", "this", ":")) methods += name.copy(text = part)
            methods += receiver
            if (word(i) != ")") methods += name.copy(text = ",")
            // Leave signature, default expressions and body parsing to the compiler.
            while (i < close && word(i) != "fun") methods += tokens[i++]
        }
        i++
    }
    return declarations + methods + tokens.last()
}
