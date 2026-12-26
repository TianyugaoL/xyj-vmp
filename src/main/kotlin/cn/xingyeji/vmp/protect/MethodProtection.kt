package cn.xingyeji.vmp.protect

import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmProgram
import java.io.File
import java.io.OutputStream

/** Explicit, overload-safe selection. Every supported primitive occupies one VM slot. */
internal data class MethodTarget(val owner: String, val name: String, val descriptor: String) {
    val arity get() = descriptor.indexOf(')') - 1
    val result get() = descriptor.substringAfter(')')
    val factory get() = result.startsWith('L')
    val runtimeEntry get() = when (result) {
        "I" -> "run"
        "Z" -> "runBoolean"
        "B" -> "runByte"
        "C" -> "runChar"
        "S" -> "runShort"
        "F" -> "runFloat"
        "V" -> "runVoid"
        else -> error("Expected primitive method: $this")
    }
    val primitive get() = selectable && !factory
    val selectable get() = format.matches(toString())
    override fun toString() = "${owner.replace('/', '.')}#$name$descriptor"

    fun inspect(translate: () -> MethodTarget): MethodCheck {
        return try {
            val implementation = translate()
            MethodCheck(this, null, implementation.takeIf { it != this })
        } catch (e: IllegalArgumentException) {
            val reason = e.message ?: "Unsupported method"
            MethodCheck(this, reason.removePrefix("$this: ").removeSuffix(": $this"))
        }
    }

    companion object {
        private val format = Regex("""([^#;]+)#([^#(<>]+)(\([ZBCSIF]*\)(?:[ZBCSIFV]|L[^;()]+;))""")

        fun parse(text: String): MethodTarget {
            val (owner, name, descriptor) = requireNotNull(format.matchEntire(text)) {
                "Expected class#method with a single-slot primitive signature or lambda factory: $text"
            }.destructured
            return MethodTarget(owner.replace('.', '/'), name, descriptor)
        }
    }
}

internal data class MethodCheck(val target: MethodTarget, val reason: String?, val implementation: MethodTarget? = null)

/** Exact static calls lowered to integer instructions. Both operands are already evaluated. */
internal enum class IntMath(val target: MethodTarget) {
    ABS(MethodTarget("java/lang/Math", "abs", "(I)I")),
    MIN(MethodTarget("java/lang/Math", "min", "(II)I")),
    MAX(MethodTarget("java/lang/Math", "max", "(II)I"));

    fun emit(code: VmBuilder, site: Int, first: Int, second: Int) {
        val otherwise = "math-else-$site"
        val end = "math-end-$site"
        code.load(first)
        when (this) {
            ABS -> code.push(0).lt()
            MIN -> code.load(second).lt()
            MAX -> code.load(second).gt()
        }
        code.jumpIfZero(otherwise).load(first)
        if (this == ABS) code.neg()
        code.jump(end).label(otherwise).load(if (this == ABS) first else second).label(end)
    }

    companion object {
        fun match(call: MethodTarget) = entries.find { it.target == call }
    }
}

internal object MethodProtection {
    const val RUNTIME = "cn/xingyeji/vmp/vm/runtime/IntMethodVm"
    const val RUN_ARGS = "(Ljava/lang/String;[II)"

    fun inspect(source: File, className: String?): List<MethodCheck> {
        ArtifactFormat.check(source)
        val owner = className?.replace('.', '/')
        val checks = if (source.extension.equals("jar", true)) JarMethods.inspect(source, owner)
        else DexMethods.inspect(source, owner)
        return checks.sortedBy { it.target.toString() }
    }

    fun transform(source: File, output: OutputStream, selectors: List<String>) {
        val targets = selectors.map(MethodTarget::parse).toSet()
        require(targets.isNotEmpty() && targets.size == selectors.size) { "Specify each target method once" }
        ArtifactFormat.check(source)
        if (source.extension.equals("jar", true)) JarMethods.transform(source, output, targets)
        else DexMethods.transform(source, output, targets)
    }

    // Store a complete .vmp program in a class/DEX string, one Latin-1 character per byte.
    fun literal(program: VmProgram): String {
        val bytes = program.toByteArray()
        require(bytes.size <= 65535 && bytes.size + bytes.count { it <= 0 } <= 65535) {
            "VMP method exceeds the JVM string constant limit"
        }
        return String(bytes, Charsets.ISO_8859_1)
    }
}

// The key is evaluated once. Each comparison leaves the original operand stack intact.
internal fun VmBuilder.jumpOnCase(slot: Int, key: Int, label: String) {
    load(slot)
    if (key == 0) jumpIfZero(label) else push(key).jumpWhen(VmCode.EQ, label)
}

// The VMP branch tests for zero, so emit the inverse comparison.
internal fun VmBuilder.jumpWhen(comparison: VmCode, label: String) {
    emit(when (comparison) {
        VmCode.EQ -> VmCode.NE
        VmCode.NE -> VmCode.EQ
        VmCode.GE -> VmCode.LT
        VmCode.LE -> VmCode.GT
        VmCode.LT -> VmCode.GE
        VmCode.GT -> VmCode.LE
        else -> error("Expected comparison")
    })
    jumpIfZero(label)
}

internal data class IntBody(val program: VmProgram, val locals: Int, val stack: Int, val firstArgument: Int = 0)

/** Inline only same-class helpers with single-slot primitive signatures. Sibling calls reuse scratch slots. */
internal class HelperCalls(private val root: MethodTarget) {
    private val path = mutableListOf(root)
    private var expandedWords = 0

    fun compile(call: MethodTarget, translate: () -> IntBody): IntBody {
        require(call.owner == root.owner && call.primitive) { "Unsupported helper: $call" }
        require(call !in path) { "Recursive call: ${(path + call).joinToString(" -> ")}" }
        require(path.size < 32) { "Call depth exceeds 32: $call" }
        path.add(call)
        val before = expandedWords
        val body = translate()
        path.removeAt(path.lastIndex)
        // The translated body already includes its descendants.
        expandedWords = before + body.program.size
        require(expandedWords <= 16384) { "Expanded program too large: $root" }
        return body
    }
}

/** Remap local slots and word addresses. A helper return leaves one result on the caller stack. */
internal fun VmBuilder.inlineBody(body: IntBody, base: Int, site: Int) {
    val program = body.program
    fun location(pc: Int) = "inline-$site-$pc"
    for (pc in 0 until program.size step 2) {
        label(location(pc))
        val op = checkNotNull(VmCode.fromCode(program[pc]))
        val arg = program[pc + 1]
        when (op) {
            VmCode.LOAD, VmCode.STORE -> emit(op, base + arg)
            VmCode.JMP -> jump(location(arg))
            VmCode.JZ -> jumpIfZero(location(arg))
            VmCode.RET -> jump(location(program.size))
            else -> emit(op, arg)
        }
    }
    label(location(program.size))
}
