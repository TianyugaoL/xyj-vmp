package cn.xingyeji.vmp.vm.model

import cn.xingyeji.vmp.vm.model.VmCode.*

/** Bounds apply to a single frame. Recursion can still exhaust the total VM stack. */
data class VmStackInfo(val reachableInstructions: Int, val maxFrameStack: Int)

class VmVerificationException internal constructor(
    val pc: Int, val unsupported: Boolean, detail: String
) : IllegalArgumentException("pc=$pc $detail")

/** Propagate operand heights, never operand values, over both arms of each reachable branch. */
internal class VmStackVerifier(private val program: VmProgram) {
    private val heights = IntArray(program.size / 2) { -1 }
    private val pending = ArrayDeque<Int>()
    private var peak = 0

    // The interpreter accepts any ENTER of matching arity. Analyze that same conservative
    // set, including ordinary functions, once per invoked arity.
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

    private fun visit(pc: Int, height: Int, from: Int, callEntry: Boolean = false) {
        if (pc == program.size) {
            throw VmVerificationException(from, false, "control falls off the end of the program")
        }
        if (!callEntry && program[pc] == Op.ENTER) {
            throw VmVerificationException(pc, false, "ENTER requires a call, reached from pc=$from")
        }
        val previous = heights[pc / 2]
        if (previous == -1) {
            heights[pc / 2] = height
            peak = maxOf(peak, height)
            pending.addLast(pc)
        } else if (height != previous) {
            throw VmVerificationException(pc, false, "inconsistent stack heights $previous and $height (from pc=$from)")
        }
    }

    fun verify(): VmStackInfo {
        val targets by lazy(LazyThreadSafetyMode.NONE) { indirectTargets() }
        visit(0, 0, 0)
        var reachable = 0
        while (pending.isNotEmpty()) {
            val pc = pending.removeFirst()
            reachable++
            val instruction = program.instructionAt(pc)
            val op = checkNotNull(VmCode.fromCode(instruction.opcode))
            val arg = instruction.operand
            val height = heights[pc / 2]

            fun effect(inputs: Int, outputs: Int): Int {
                if (height < inputs) {
                    throw VmVerificationException(pc, false, "$op stack underflow: need=$inputs have=$height")
                }
                return height - inputs + outputs
            }

            // Keep this exhaustive so adding an opcode requires defining its stack contract.
            val next = when (op) {
                PUSH, LOAD, GLOAD, READLN, ARGC -> effect(0, 1)
                STORE, GSTORE, DROP, FREE, ASSERT, PRINT, WRITELN, FPRINT, LPRINT -> effect(1, 0)
                ASSERT_EQ, ASSERT_NE, ASSERT_ARRAY_EQ, POP2 -> effect(2, 0)
                ASET -> effect(3, 0)
                ALLOC, LEN, ARG, NOT, NEG, I2B, I2C, I2S, I2F, F2I, FNEG,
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
                FRAME, MANAGE, CLEAR, ENTER -> height
                JMP -> {
                    visit(arg, height, pc)
                    continue
                }
                JZ -> effect(1, 0).also { visit(arg, it, pc) }
                CALL -> {
                    val entry = program.instructionAt(arg)
                    if (entry.opcode != Op.ENTER) {
                        throw VmVerificationException(pc, true, "shared-stack CALL to pc=$arg has no ENTER")
                    }
                    // ENTER moves arguments to locals. RET restores the caller with one result.
                    val after = effect(entry.operand, 1)
                    visit(arg, 0, pc, callEntry = true)
                    after
                }
                INVOKE -> {
                    val slots = arg + 1
                    val after = effect(slots, 1)
                    val candidates = targets[slots] ?: throw VmVerificationException(
                        pc, true, "no matching ENTER for INVOKE with $arg arguments"
                    )
                    for (target in candidates) visit(target, 0, pc, callEntry = true)
                    candidates.clear()
                    after
                }
                RET -> {
                    effect(1, 0)
                    continue
                }
            }
            visit(pc + 2, next, pc)
        }
        return VmStackInfo(reachable, peak)
    }
}
