package cn.xingyeji.vmp.vm.model

import cn.xingyeji.vmp.vm.model.VmCode.*
import java.util.BitSet

/** Bounds apply to a single frame. Recursion can still exhaust the total VM stack. */
data class VmStackInfo(val reachableInstructions: Int, val maxFrameStack: Int)

class VmVerificationException internal constructor(
    val pc: Int, val unsupported: Boolean, detail: String
) : IllegalArgumentException("pc=$pc $detail")

/** Propagate operand heights, never operand values, over both arms of each reachable branch. */
internal class VmStackVerifier(
    private val program: VmProgram,
    private val argumentCount: Int? = null,
    checkAssignments: Boolean = false,
    checkReferences: Boolean = false
) {
    private val heights = IntArray(program.size / 2) { -1 }
    private val widths = argumentCount?.let { IntArray(heights.size) }
    // Share immutable snapshots between instructions. Only STORE and joins can change them.
    private val missing = if (checkAssignments) arrayOfNulls<BitSet>(heights.size) else null
    private val references = if (checkReferences) arrayOfNulls<VmReferenceState>(heights.size) else null
    private val returns = if (checkReferences) VmReturnFlow(program) else null
    private val pending = ArrayDeque<Int>()
    private val queued = if (argumentCount != null) BitSet() else null

    // A queued instruction will read the latest merged state when it runs.
    private fun enqueue(pc: Int) {
        if (queued?.get(pc / 2) == true) return
        queued?.set(pc / 2)
        pending.addLast(pc)
    }

    private var peak = 0
    private var reachable = 0

    // The interpreter accepts any ENTER of matching arity. Analyze that same conservative
    // set, including ordinary functions. Revisit only when argument facts weaken.
    private fun indirectTargets(): MutableMap<Int, MutableList<Int>> {
        val targets = mutableMapOf<Int, MutableList<Int>>()
        // A packed file has no symbol table. ENTER itself is the runtime's call contract.
        if (program.functions.isEmpty()) {
            for (pc in 0 until program.size step 2) {
                val entry = program.instructionAt(pc)
                if (entry.opcode == Op.ENTER) targets.getOrPut(entry.operand) { mutableListOf() }.add(pc)
            }
            return targets
        }
        var previous = -1
        for (function in program.functions) {
            val pc = function.entryPc
            if (pc <= previous || pc !in 0 until program.size || pc % 2 != 0) {
                throw VmVerificationException(pc, false, "invalid function address for ${function.name}")
            }
            previous = pc
            if (function.kind == VmFunction.Kind.MAIN) continue
            val entry = program.instructionAt(pc)
            if (entry.opcode != Op.ENTER || entry.operand != function.argumentSlots ||
                function.maxLocals < function.argumentSlots) {
                throw VmVerificationException(pc, false, "invalid entry for ${function.name}")
            }
            targets.getOrPut(function.argumentSlots) { mutableListOf() }.add(pc)
        }
        // No indirect target may be omitted, even if another entry has the same arity.
        var index = 0
        for (pc in 0 until program.size step 2) {
            val entry = program.functions.getOrNull(index)
            if (entry?.entryPc == pc) index++
            if (program[pc] == Op.ENTER && (entry?.entryPc != pc || entry.kind == VmFunction.Kind.MAIN)) {
                throw VmVerificationException(pc, true, "missing function metadata for ENTER")
            }
        }
        return targets
    }

    private fun enter(pc: Int, from: Int, parameters: Int, callEntry: Boolean, arguments: VmReferenceState? = null) {
        // FRAME can only expose slots below LOCAL_LIMIT. Higher slots must be supplied arguments.
        val unassigned = missing?.let {
            BitSet().apply { if (parameters < VmCode.LOCAL_LIMIT) set(parameters, VmCode.LOCAL_LIMIT) }
        }
        val refs = references?.let { arguments ?: VmReferenceState.entry(parameters, callEntry) }
        visit(pc, 0, from, maxOf(VmCode.MIN_LOCALS, parameters), unassigned, refs, callEntry)
    }

    private fun visit(
        pc: Int, height: Int, from: Int, width: Int, unassigned: BitSet?,
        refs: VmReferenceState?, callEntry: Boolean = false
    ) {
        if (pc == program.size) {
            throw VmVerificationException(from, false, "control falls off the end of the program")
        }
        if (!callEntry && program[pc] == Op.ENTER) {
            throw VmVerificationException(pc, false, "ENTER requires a call, reached from pc=$from")
        }
        val previous = heights[pc / 2]
        if (previous == -1) {
            reachable++
            heights[pc / 2] = height
            widths?.set(pc / 2, width)
            missing?.set(pc / 2, unassigned)
            references?.set(pc / 2, refs)
            peak = maxOf(peak, height)
            enqueue(pc)
        } else if (height != previous) {
            throw VmVerificationException(pc, false, "inconsistent stack heights $previous and $height (from pc=$from)")
        } else if (widths != null) {
            val index = pc / 2
            var changed = width < widths[index]
            if (changed) widths[index] = width
            if (missing != null && unassigned != null) {
                val old = checkNotNull(missing[index])
                if (old != unassigned) {
                    val merged = old.clone() as BitSet
                    merged.or(unassigned)
                    if (merged != old) {
                        missing[index] = merged
                        changed = true
                    }
                }
            }
            if (references != null && refs != null) {
                val old = checkNotNull(references[index])
                val merged = old.merge(refs)
                if (merged != old) {
                    references[index] = merged
                    changed = true
                }
            }
            if (changed) enqueue(pc)
        }
    }

    fun verify(): VmStackInfo {
        val targets by lazy(LazyThreadSafetyMode.NONE) { indirectTargets() }
        val indirectArguments = mutableMapOf<Int, VmReferenceState>()
        enter(0, 0, argumentCount ?: 0, callEntry = false)
        while (pending.isNotEmpty()) {
            val pc = pending.removeFirst()
            queued?.clear(pc / 2)
            val instruction = program.instructionAt(pc)
            val op = checkNotNull(VmCode.fromCode(instruction.opcode))
            val arg = instruction.operand
            val height = heights[pc / 2]
            val width = widths?.get(pc / 2) ?: 0
            if (widths != null && (op.readsLocal || op == STORE) && arg >= width) {
                throw VmVerificationException(pc, false, "$op local index $arg outside 0..${width - 1}")
            }
            val unassigned = missing?.get(pc / 2)
            val refs = references?.get(pc / 2)
            if (op.readsLocal && unassigned?.get(arg) == true) {
                throw VmVerificationException(pc, false, "$op local $arg may be read before assignment")
            }

            fun effect(inputs: Int, outputs: Int): Int {
                if (height < inputs) {
                    throw VmVerificationException(pc, false, "$op stack underflow: need=$inputs have=$height")
                }
                return height - inputs + outputs
            }

            // Keep this exhaustive so adding an opcode requires defining its stack contract.
            val next = when (op) {
                PUSH, NULL_REF, LOAD, GLOAD, READLN, ARGC -> effect(0, 1)
                STORE, GSTORE, DROP, FREE, ASSERT, PRINT, WRITELN, FPRINT, LPRINT -> effect(1, 0)
                ASSERT_EQ, ASSERT_NE, ASSERT_ARRAY_EQ, SETFIELD, POP2 -> effect(2, 0)
                ASET -> effect(3, 0)
                SLICE -> effect(arg, 1)
                ADDI, SUBI, MULI, ALLOC, LEN, GETFIELD, ARG, NOT, NEG, I2B, I2C, I2S, I2F, F2I, FNEG,
                LNEG, LNOT, I2L, L2I, L2F, F2L, I2TEXT, B2TEXT, L2TEXT, F2TEXT -> effect(1, 1)
                ADD, SUB, MUL, DIV, MOD, AND, OR, XOR, SHL, SHR, USHR, EQ, NE, LT, LE, GT, GE,
                AGET, CONCAT, TEXT_EQ, FADD, FSUB, FMUL, FDIV, FREM, FCMPL, FCMPG,
                LBOX, LADD, LSUB, LMUL, LDIV, LREM, LCMP, LAND, LOR, LXOR, LSHL, LSHR, LUSHR -> effect(2, 1)
                SWAP -> effect(2, 2)
                DUP -> effect(1, 2)
                DUP2 -> effect(2, 4)
                DUP_X1 -> effect(2, 3)
                DUP_X2 -> effect(3, 4)
                DUP2_X1 -> effect(3, 5)
                DUP2_X2 -> effect(4, 6)
                FRAME -> {
                    visit(pc + 2, height, pc, maxOf(width, arg), unassigned, refs)
                    continue
                }
                MANAGE, CLEAR, ENTER, INC, DEC -> height
                JMP -> {
                    visit(arg, height, pc, width, unassigned, refs)
                    continue
                }
                JZ, JNZ -> effect(1, 0)
                JEQ, JNE, JLT, JLE, JGT, JGE -> effect(2, 0)
                CALL -> {
                    val entry = program.instructionAt(arg)
                    if (entry.opcode != Op.ENTER) {
                        throw VmVerificationException(pc, true, "shared-stack CALL to pc=$arg has no ENTER")
                    }
                    // ENTER moves arguments to locals. RET restores the caller with one result.
                    val after = effect(entry.operand, 1)
                    enter(arg, pc, entry.operand, callEntry = true, arguments = refs?.callee(entry.operand))
                    after
                }
                INVOKE -> {
                    val slots = arg + 1
                    val after = effect(slots, 1)
                    val candidates = targets[slots] ?: throw VmVerificationException(
                        pc, true, "no matching ENTER for INVOKE with $arg arguments"
                    )
                    // INVOKE passes the closure itself in slot zero, then the explicit arguments.
                    val previous = indirectArguments[slots]
                    val incoming = refs?.callee(slots)
                    val merged = if (previous == null) incoming else previous.merge(checkNotNull(incoming))
                    if (previous == null || merged != previous) {
                        for (target in candidates) enter(target, pc, slots, callEntry = true, arguments = merged)
                        if (merged == null) candidates.clear() else indirectArguments[slots] = merged
                    }
                    after
                }
                RET -> {
                    effect(1, 0)
                    if (refs != null) {
                        checkNotNull(returns).observe(pc, refs.returnValue) { caller ->
                            if (heights[caller / 2] >= 0) enqueue(caller)
                        }
                    }
                    continue
                }
            }
            val outgoing = if (op == STORE && unassigned?.get(arg) == true) {
                (unassigned.clone() as BitSet).apply { clear(arg) }
            } else unassigned
            val nextRefs = refs?.let {
                val result = when (op) {
                    CALL -> checkNotNull(returns).value(arg)
                    INVOKE -> checkNotNull(returns).indirectValue(arg + 1, targets.getValue(arg + 1))
                    else -> VmReferenceState.Value.UNKNOWN
                }
                it.after(op, arg, height, next, result)
            }
            if (op.isConditionalBranch) visit(arg, next, pc, width, outgoing, nextRefs)
            visit(pc + 2, next, pc, width, outgoing, nextRefs)
        }
        // A later branch may introduce a reference. Diagnose only after convergence.
        references?.forEachIndexed { index, state ->
            if (state != null) {
                val instruction = program.instructionAt(index * 2)
                state.check(index * 2, checkNotNull(VmCode.fromCode(instruction.opcode)), instruction.operand)
            }
        }
        return VmStackInfo(reachable, peak)
    }
}
