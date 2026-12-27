package cn.xingyeji.vmp.vm.model

import cn.xingyeji.vmp.vm.model.VmReferenceState.Value
import java.util.BitSet

/**
 * Walk backwards from RET to every ENTER sharing that return path. A CALL has a
 * fall-through edge within its caller, never an edge into the callee's frame.
 */
internal class VmReturnFlow(private val program: VmProgram) {
    private val branches = mutableMapOf<Int, MutableList<Int>>()
    private val callers = mutableMapOf<Int, MutableList<Int>>()
    private val invokes = mutableMapOf<Int, MutableList<Int>>()
    private val summaries = mutableMapOf<Int, Value>()
    private val returns = BitSet()
    private val mayReference = BitSet()
    private val mayBeZero = BitSet()
    private val work = ArrayDeque<Int>()

    init {
        for (pc in 0 until program.size step 2) {
            val instruction = program.instructionAt(pc)
            when (instruction.opcode) {
                Op.JZ, Op.JNZ, Op.JMP, in Op.JEQ..Op.JGE -> branches.getOrPut(instruction.operand) { mutableListOf() }.add(pc)
                Op.CALL -> callers.getOrPut(instruction.operand) { mutableListOf() }.add(pc)
                Op.INVOKE -> invokes.getOrPut(instruction.operand + 1) { mutableListOf() }.add(pc)
                Op.RET -> work.addLast(pc)
            }
        }
        if (callers.isEmpty() && invokes.isEmpty()) work.clear() else propagate(returns) {}
    }

    // Each guarantee can only be lost once per instruction. A function with no
    // return path provides neither guarantee, even in a recursive call chain.
    fun value(entry: Int): Value {
        val index = entry / 2
        if (!returns[index]) return Value.UNKNOWN
        return Value.of(!mayReference[index], !mayBeZero[index])
    }

    // Cache one intersection per arity, without materializing a caller × target graph.
    fun indirectValue(slots: Int, targets: List<Int>): Value = summaries.getOrPut(slots) {
        targets.fold(Value.NONZERO_SCALAR) { result, entry -> result.merge(value(entry)) }
    }

    fun observe(pc: Int, result: Value, revisit: (Int) -> Unit) {
        if (callers.isEmpty() && invokes.isEmpty()) return
        fun invalidate(seen: BitSet) {
            if (seen[pc / 2]) return
            work.addLast(pc)
            propagate(seen) { entry ->
                callers[entry]?.forEach(revisit)
                val slots = program.instructionAt(entry).operand
                val old = summaries[slots] ?: return@propagate
                val merged = old.merge(value(entry))
                if (merged != old) {
                    summaries[slots] = merged
                    invokes[slots]?.forEach(revisit)
                }
            }
        }
        if (!result.scalar) invalidate(mayReference)
        if (!result.nonzero) invalidate(mayBeZero)
    }

    private inline fun propagate(seen: BitSet, onEntry: (Int) -> Unit) {
        while (work.isNotEmpty()) {
            val pc = work.removeLast()
            if (seen[pc / 2]) continue
            seen.set(pc / 2)
            if (program[pc] == Op.ENTER) {
                onEntry(pc)
                continue
            }
            branches[pc]?.let { work.addAll(it) }
            if (pc > 0) {
                val previous = program[pc - 2]
                if (previous != Op.JMP && previous != Op.RET) work.addLast(pc - 2)
            }
        }
    }
}
