package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.source.ReadOnlyExpression
import cn.xingyeji.vmp.vm.source.Token

/** Resolve once per compilation, without running user code or reserving slots for constants. */
internal class VmsConstants {
    private class Declaration(val name: Token, val readOnly: Boolean, val unit: List<Token>, val start: Int?)
    private val declarations = linkedMapOf<String, Declaration>()
    private val active = mutableSetOf<String>()
    val values = mutableMapOf<String, Int>()

    fun declare(name: Token, readOnly: Boolean, unit: List<Token>, start: Int?) {
        if (name.text in declarations) name.fail("Duplicate global '${name.text}'")
        declarations[name.text] = Declaration(name, readOnly, unit, start)
    }

    fun initialize(store: (Token, Int) -> Unit) {
        for (decl in declarations.values) {
            if (decl.readOnly) resolve(decl.name, 0)
            else if (decl.start != null) store(decl.name, evaluate(decl, 0))
        }
    }

    private fun resolve(token: Token, depth: Int): Int {
        values[token.text]?.let { return it }
        val decl = declarations[token.text]
        if (decl == null || !decl.readOnly) token.fail("Expected a top-level constant, got '${token.text}'")
        if (!active.add(token.text)) token.fail("Circular constant reference '${token.text}'")
        val value = evaluate(decl, depth)
        active.remove(token.text)
        values[token.text] = value
        return value
    }

    private fun evaluate(decl: Declaration, depth: Int): Int {
        val parser = ReadOnlyExpression(decl.unit, checkNotNull(decl.start), resolve = ::resolve)
        val value = parser.parse(depth = depth)
        if (parser.current.text != ";") parser.current.fail("Expected ';' after constant expression")
        return value
    }
}
