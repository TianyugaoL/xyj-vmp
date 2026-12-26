package cn.xingyeji.vmp.vm.model

internal data class VmLocal(val name: String, val slot: Int, val fromPc: Int, val untilPc: Int)

/** Compiler metadata. Parameter types exclude the hidden closure environment. */
@ConsistentCopyVisibility
data class VmFunction internal constructor(
    val name: String,
    val entryPc: Int,
    val kind: Kind,
    val parameterTypes: List<String?>,
    val returnType: String?,
    val maxLocals: Int
) {
    enum class Kind { MAIN, FUNCTION, CLOSURE, HELPER }

    val argumentSlots get() = parameterTypes.size + if (kind == Kind.CLOSURE) 1 else 0
}

/** Source information is available while debugging text, never required by the binary format. */
internal data class VmAssembly(
    val program: VmProgram,
    val labels: Map<String, Int>,
    val sourceLines: List<Int>,
    val sourceFiles: List<String?> = emptyList(),
    val globals: Map<String, Int> = emptyMap(),
    val constants: Map<String, Int> = emptyMap(),
    val locals: List<VmLocal> = emptyList(),
    val sources: Map<String?, String> = emptyMap(),
    val entryFile: String? = null
)
