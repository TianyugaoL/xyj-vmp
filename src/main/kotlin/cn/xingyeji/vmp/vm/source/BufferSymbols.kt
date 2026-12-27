package cn.xingyeji.vmp.vm.source

private val declarations = setOf("class", "struct", "enum", "fun", "let", "var", "val", "const", "global")

/** Lexical declarations and scope boundaries remain useful even when type checking fails. */
internal fun bufferSymbols(tokens: List<Token>, emit: (String, Token, Token) -> Unit) {
    for ((index, token) in tokens.withIndex()) {
        if (token.text == "{" || token.text == "}") {
            emit(token.text, token, token)
            continue
        }
        if (token.text !in declarations) continue
        var cursor = index + 1
        if (token.text == "fun" && tokens.getOrNull(cursor)?.text == "<") {
            while (cursor < tokens.size && tokens[cursor].text !in setOf(">", "{", ";", "(")) cursor++
            if (tokens.getOrNull(cursor)?.text != ">") continue
            cursor++
        }
        val name = tokens.getOrNull(cursor) ?: continue
        if (name.text.firstOrNull()?.isNameStart() == true) emit(token.text, token, name)
    }
}
