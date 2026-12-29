package cn.xingyeji.vmp.vm.source

private val declarations = setOf("class", "struct", "enum", "fun", "let", "var", "val", "const", "global")

// val and var can also be function names. Only a binding list followed by
// an initializer or type annotation starts a destructuring declaration.
internal fun List<Token>.startsDestructuring(index: Int): Boolean {
    if (getOrNull(index - 1)?.text == "fun" || getOrNull(index + 1)?.text != "(") return false
    var i = index + 2
    while (i < size && (this[i].text == "," || this[i].text.firstOrNull()?.isNameStart() == true)) i++
    return getOrNull(i)?.text == ")" && getOrNull(i + 1)?.text in listOf("=", ":")
}

/** Lexical declarations and scope boundaries remain useful even when type checking fails. */
internal fun bufferSymbols(tokens: List<Token>, emit: (String, Token, Token) -> Unit) {
    for ((index, token) in tokens.withIndex()) {
        if (token.text == "{" || token.text == "}") {
            emit(token.text, token, token)
            continue
        }
        if (token.text !in declarations) continue
        var cursor = index + 1
        if (token.text in listOf("let", "const", "val", "var") && tokens.startsDestructuring(index)) {
            cursor++
            while (tokens[cursor].text != ")") {
                val item = tokens[cursor++]
                if (item.text != "," && item.text != "_") emit(token.text, token, item)
            }
            continue
        }
        if (token.text == "fun" && tokens.getOrNull(cursor)?.text == "<") {
            while (cursor < tokens.size && tokens[cursor].text !in setOf(">", "{", ";", "(")) cursor++
            if (tokens.getOrNull(cursor)?.text != ">") continue
            cursor++
        }
        val name = tokens.getOrNull(cursor) ?: continue
        if (name.text.firstOrNull()?.isNameStart() == true) emit(token.text, token, name)
    }
}
