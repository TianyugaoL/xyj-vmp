package cn.xingyeji.vmp.vm.model

import cn.xingyeji.vmp.vm.model.VmCode.*
import java.math.BigInteger

/**
 * Track definite scalars and definite nonzero values independently across all paths.
 * Bit zero is the stack top. Bound both masks independently of untrusted operands.
 */
@ConsistentCopyVisibility
internal data class VmReferenceState private constructor(
    private val stack: Facts,
    private val locals: Facts
) {
    enum class Value(val scalar: Boolean, val nonzero: Boolean) {
        UNKNOWN(false, false),
        SCALAR(true, false),
        NONZERO(false, true),
        NONZERO_SCALAR(true, true);

        fun merge(other: Value) = of(scalar && other.scalar, nonzero && other.nonzero)

        companion object {
            fun of(scalar: Boolean, nonzero: Boolean) = when {
                scalar && nonzero -> NONZERO_SCALAR
                scalar -> SCALAR
                nonzero -> NONZERO
                else -> UNKNOWN
            }
        }
    }

    private data class Facts(val scalar: BigInteger, val nonzero: BigInteger = BigInteger.ZERO) {
        inline fun map(transform: (BigInteger) -> BigInteger) = Facts(transform(scalar), transform(nonzero))

        fun merge(other: Facts) = if (this == other) this
            else Facts(scalar.and(other.scalar), nonzero.and(other.nonzero))

        operator fun get(index: Int) = Value.of(scalar.testBit(index), nonzero.testBit(index))

        fun withSlot(index: Int, value: Value): Facts {
            if (this[index] == value) return this
            return Facts(
                if (value.scalar) scalar.setBit(index) else scalar.clearBit(index),
                if (value.nonzero) nonzero.setBit(index) else nonzero.clearBit(index)
            )
        }

        fun result(consumed: Int, value: Value): Facts {
            fun push(bits: BigInteger, set: Boolean): BigInteger {
                val rest = bits.shiftRight(consumed).shiftLeft(1).and(mask)
                return if (set) rest.setBit(0) else rest
            }
            return Facts(push(scalar, value.scalar), push(nonzero, value.nonzero))
        }
    }

    companion object {
        private val mask = BigInteger.ONE.shiftLeft(VmCode.LOCAL_LIMIT).subtract(BigInteger.ONE)

        fun entry(parameters: Int, called: Boolean): VmReferenceState {
            // CLI arguments are integers. Callee parameters may carry handles.
            val unknown = if (called) minOf(parameters, VmCode.LOCAL_LIMIT) else 0
            return VmReferenceState(Facts(BigInteger.ZERO), Facts(mask.shiftLeft(unknown).and(mask)))
        }
    }

    fun merge(other: VmReferenceState): VmReferenceState {
        if (this == other) return this
        return VmReferenceState(stack.merge(other.stack), locals.merge(other.locals))
    }

    val returnValue get() = stack[0]

    fun callee(parameters: Int): VmReferenceState {
        // ENTER copies the deepest argument to slot zero. Untracked arguments remain unknown.
        val limit = minOf(parameters, VmCode.LOCAL_LIMIT)
        var slots = Facts(mask.shiftLeft(limit).and(mask))
        for (slot in maxOf(0, parameters - VmCode.LOCAL_LIMIT) until limit) {
            val depth = parameters - 1 - slot
            slots = slots.withSlot(slot, stack[depth])
        }
        return VmReferenceState(Facts(BigInteger.ZERO), slots)
    }

    fun after(op: VmCode, arg: Int, height: Int, next: Int, callResult: Value): VmReferenceState {
        val delta = next - height
        return when (op) {
            INC, DEC -> if (arg >= VmCode.LOCAL_LIMIT) this
                else copy(locals = locals.withSlot(arg, Value.SCALAR))
            STORE -> {
                val updated = if (arg >= VmCode.LOCAL_LIMIT) locals
                    else locals.withSlot(arg, stack[0])
                VmReferenceState(stack.map { it.shiftRight(1) }, updated)
            }
            SWAP -> copy(stack = stack.map {
                if (it.testBit(0) == it.testBit(1)) it else it.flipBit(0).flipBit(1)
            })
            DUP, DUP2, DUP_X1, DUP_X2, DUP2_X1, DUP2_X2 -> {
                val inputs = when (op) {
                    DUP -> 1
                    DUP2, DUP_X1 -> 2
                    DUP_X2, DUP2_X1 -> 3
                    else -> 4
                }
                // Insert a copy of the top delta bits just below the input group.
                copy(stack = stack.map {
                    val group = it.toInt() and ((1 shl inputs) - 1)
                    val duplicate = group and ((1 shl delta) - 1)
                    val reordered = BigInteger.valueOf((group or (duplicate shl inputs)).toLong())
                    it.shiftRight(inputs).shiftLeft(inputs + delta).or(reordered).and(mask)
                })
            }
            MANAGE, CLEAR, ENTER, FRAME, JMP -> this
            GSTORE, DROP, FREE, ASSERT, PRINT, WRITELN, FPRINT, LPRINT, ASSERT_EQ, ASSERT_NE,
            ASSERT_ARRAY_EQ, POP2, ASET, SETFIELD, JZ, JNZ,
            JEQ, JNE, JLT, JLE, JGT, JGE -> copy(stack = stack.map { it.shiftRight(-delta) })
            else -> {
                // All other fall-through instructions produce a single result.
                val value = when (op) {
                    PUSH -> Value.of(true, arg != 0)
                    LOAD -> if (arg < VmCode.LOCAL_LIMIT) locals[arg] else Value.UNKNOWN
                    CALL, INVOKE -> callResult
                    NEG -> Value.of(true, stack.nonzero.testBit(0))
                    GLOAD, AGET, GETFIELD, READLN, NULL_REF -> Value.UNKNOWN
                    ARG, ALLOC, SLICE, CONCAT, I2TEXT, B2TEXT, L2TEXT, F2TEXT, I2L, F2L, LBOX,
                    LNEG, LNOT, LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR, LSHL, LSHR, LUSHR -> Value.NONZERO
                    else -> Value.SCALAR
                }
                copy(stack = stack.result(1 - delta, value))
            }
        }
    }

    fun check(pc: Int, op: VmCode, arg: Int) {
        fun requireReference(depth: Int) {
            if (stack.scalar.testBit(depth)) {
                throw VmVerificationException(pc, false, "$op expects a reference at stack depth $depth, found scalar")
            }
        }
        when (op) {
            LEN, GETFIELD, FREE, WRITELN, LNEG, LNOT, L2I, L2F, L2TEXT, LPRINT -> requireReference(0)
            AGET, SETFIELD, LSHL, LSHR, LUSHR -> requireReference(1)
            SLICE -> requireReference(arg - 1)
            ASET -> requireReference(2)
            INVOKE -> requireReference(arg)
            CONCAT, ASSERT_ARRAY_EQ, LCMP, LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR -> {
                requireReference(0)
                requireReference(1)
            }
            // The interpreter skips both heap lookups if either operand is EOF.
            TEXT_EQ -> if (stack.nonzero.testBit(0) && stack.nonzero.testBit(1)) {
                requireReference(0)
                requireReference(1)
            }
            else -> Unit
        }
    }
}
