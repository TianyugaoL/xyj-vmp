package cn.xingyeji.vmp.vm.runtime

import cn.xingyeji.vmp.vm.model.VmProgram

class VmMachine private constructor(
    private val maxSteps: Long?,
    private val stackCapacity: Int,
    private val maxCallDepth: Int
) {
    constructor(maxSteps: Int = 20, stackCapacity: Int = 20, maxCallDepth: Int) :
        this(maxSteps.toLong(), stackCapacity, maxCallDepth)

    companion object {
        /** Null leaves the corresponding resource without a host-specified limit. */
        @JvmStatic
        fun withLimits(steps: Long?, stack: Int?, depth: Int?) =
            VmMachine(steps, stack ?: Int.MAX_VALUE, depth ?: Int.MAX_VALUE)
    }

    // Keep the two-argument constructor and its Kotlin default-argument bridge for compiled clients.
    @JvmOverloads
    constructor(maxSteps: Int = 20, stackCapacity: Int = 20) : this(maxSteps, stackCapacity, stackCapacity)

    init {
        require(maxSteps == null || maxSteps > 0) { "maxSteps must be positive" }
        require(stackCapacity > 0) { "stackCapacity must be positive" }
        require(maxCallDepth > 0) { "maxCallDepth must be positive" }
    }

    fun run(program: VmProgram, args: IntArray = IntArray(0)): Int =
        debug(program, args).finish()

    fun run(program: VmProgram, args: IntArray = IntArray(0), environment: VmEnvironment): Int =
        debug(program, args, environment).finish()

    fun debug(program: VmProgram, args: IntArray = IntArray(0)) =
        debug(program, args, VmEnvironment())

    fun debug(program: VmProgram, args: IntArray = IntArray(0), environment: VmEnvironment) =
        VmSession(program, args, maxSteps, stackCapacity, maxCallDepth, environment)
}
