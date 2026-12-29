package cn.xingyeji.vmp.vm.model

// Shared by the public enum and the interpreter’s integer tableswitch.
internal object Op {
    const val ADD = 0x01
    const val MUL = 0x02
    const val PUSH = 0x03
    const val LOAD = 0x04
    const val STORE = 0x05
    const val SUB = 0x06
    const val DIV = 0x07
    const val MOD = 0x08
    const val JMP = 0x09
    const val JZ = 0x0A
    const val CALL = 0x0B
    const val AND = 0x0C
    const val OR = 0x0D
    const val XOR = 0x0E
    const val NOT = 0x0F
    const val SHL = 0x10
    const val SHR = 0x11
    const val USHR = 0x12
    const val EQ = 0x13
    const val NE = 0x14
    const val LT = 0x15
    const val LE = 0x16
    const val GT = 0x17
    const val GE = 0x18
    const val ENTER = 0x19
    const val ALLOC = 0x1A
    const val FREE = 0x1B
    const val LEN = 0x1C
    const val AGET = 0x1D
    const val ASET = 0x1E
    const val READLN = 0x1F
    const val WRITELN = 0x20
    const val PRINT = 0x21
    const val DUP = 0x22
    const val GLOAD = 0x23
    const val GSTORE = 0x24
    const val DUP2 = 0x25
    const val DROP = 0x26
    const val ASSERT = 0x27
    const val ARGC = 0x28
    const val ARG = 0x29
    const val ASSERT_EQ = 0x2A
    const val ASSERT_NE = 0x2B
    const val ASSERT_ARRAY_EQ = 0x2C
    const val POP2 = 0x2D
    const val SWAP = 0x2E
    const val DUP_X1 = 0x2F
    const val DUP_X2 = 0x30
    const val DUP2_X1 = 0x31
    const val DUP2_X2 = 0x32
    const val NEG = 0x33
    const val I2B = 0x34
    const val I2C = 0x35
    const val I2S = 0x36
    const val I2F = 0x37
    const val F2I = 0x38
    const val FNEG = 0x39
    const val FADD = 0x3A
    const val FSUB = 0x3B
    const val FMUL = 0x3C
    const val FDIV = 0x3D
    const val FREM = 0x3E
    const val FCMPL = 0x3F
    const val FCMPG = 0x40
    const val FRAME = 0x41
    const val MANAGE = 0x42
    const val CLEAR = 0x43
    const val CONCAT = 0x44
    const val TEXT_EQ = 0x45
    const val LBOX = 0x46
    const val LADD = 0x47
    const val LSUB = 0x48
    const val LMUL = 0x49
    const val LDIV = 0x4A
    const val LREM = 0x4B
    const val LNEG = 0x4C
    const val LCMP = 0x4D
    const val I2L = 0x4E
    const val L2I = 0x4F
    const val L2F = 0x50
    const val F2L = 0x51
    const val LPRINT = 0x52
    const val FPRINT = 0x53
    const val INVOKE = 0x54
    const val LAND = 0x55
    const val LOR = 0x56
    const val LXOR = 0x57
    const val LSHL = 0x58
    const val LSHR = 0x59
    const val LUSHR = 0x5A
    const val LNOT = 0x5B
    const val I2TEXT = 0x5C
    const val B2TEXT = 0x5D
    const val L2TEXT = 0x5E
    const val F2TEXT = 0x5F
    const val GETFIELD = 0x60
    const val SETFIELD = 0x61
    const val JNZ = 0x62
    const val JEQ = 0x63
    const val JNE = 0x64
    const val JLT = 0x65
    const val JLE = 0x66
    const val JGT = 0x67
    const val JGE = 0x68
    const val INC = 0x69
    const val DEC = 0x6A
    const val ADDI = 0x6B
    const val SUBI = 0x6C
    const val MULI = 0x6D
    const val NULL_REF = 0x6E
    const val SLICE = 0x6F
    const val RET = 0x00
}

enum class VmCode(val code: Int, val hasOperand: Boolean) {
    ADD(Op.ADD, false),
    MUL(Op.MUL, false),
    PUSH(Op.PUSH, true),
    LOAD(Op.LOAD, true),
    STORE(Op.STORE, true),
    SUB(Op.SUB, false),
    DIV(Op.DIV, false),
    MOD(Op.MOD, false),
    JMP(Op.JMP, true),
    JZ(Op.JZ, true),
    CALL(Op.CALL, true),
    AND(Op.AND, false),
    OR(Op.OR, false),
    XOR(Op.XOR, false),
    NOT(Op.NOT, false),
    SHL(Op.SHL, false),
    SHR(Op.SHR, false),
    USHR(Op.USHR, false),
    EQ(Op.EQ, false),
    NE(Op.NE, false),
    LT(Op.LT, false),
    LE(Op.LE, false),
    GT(Op.GT, false),
    GE(Op.GE, false),
    ENTER(Op.ENTER, true),
    ALLOC(Op.ALLOC, false),
    FREE(Op.FREE, false),
    LEN(Op.LEN, false),
    AGET(Op.AGET, false),
    ASET(Op.ASET, false),
    READLN(Op.READLN, false),
    WRITELN(Op.WRITELN, false),
    PRINT(Op.PRINT, false),
    DUP(Op.DUP, false),
    GLOAD(Op.GLOAD, true),
    GSTORE(Op.GSTORE, true),
    RET(Op.RET, false),
    DUP2(Op.DUP2, false),
    DROP(Op.DROP, false),
    ASSERT(Op.ASSERT, false),
    ARGC(Op.ARGC, false),
    ARG(Op.ARG, false),
    ASSERT_EQ(Op.ASSERT_EQ, false),
    ASSERT_NE(Op.ASSERT_NE, false),
    ASSERT_ARRAY_EQ(Op.ASSERT_ARRAY_EQ, false),
    POP2(Op.POP2, false),
    SWAP(Op.SWAP, false),
    DUP_X1(Op.DUP_X1, false),
    DUP_X2(Op.DUP_X2, false),
    DUP2_X1(Op.DUP2_X1, false),
    DUP2_X2(Op.DUP2_X2, false),
    NEG(Op.NEG, false),
    I2B(Op.I2B, false),
    I2C(Op.I2C, false),
    I2S(Op.I2S, false),
    I2F(Op.I2F, false),
    F2I(Op.F2I, false),
    FNEG(Op.FNEG, false),
    FADD(Op.FADD, false),
    FSUB(Op.FSUB, false),
    FMUL(Op.FMUL, false),
    FDIV(Op.FDIV, false),
    FREM(Op.FREM, false),
    FCMPL(Op.FCMPL, false),
    FCMPG(Op.FCMPG, false),
    FRAME(Op.FRAME, true),
    MANAGE(Op.MANAGE, false),
    CLEAR(Op.CLEAR, true),
    CONCAT(Op.CONCAT, false),
    TEXT_EQ(Op.TEXT_EQ, false),
    LBOX(Op.LBOX, false),
    LADD(Op.LADD, false),
    LSUB(Op.LSUB, false),
    LMUL(Op.LMUL, false),
    LDIV(Op.LDIV, false),
    LREM(Op.LREM, false),
    LNEG(Op.LNEG, false),
    LCMP(Op.LCMP, false),
    I2L(Op.I2L, false),
    L2I(Op.L2I, false),
    L2F(Op.L2F, false),
    F2L(Op.F2L, false),
    LPRINT(Op.LPRINT, false),
    FPRINT(Op.FPRINT, false),
    INVOKE(Op.INVOKE, true),
    LAND(Op.LAND, false),
    LOR(Op.LOR, false),
    LXOR(Op.LXOR, false),
    LSHL(Op.LSHL, false),
    LSHR(Op.LSHR, false),
    LUSHR(Op.LUSHR, false),
    LNOT(Op.LNOT, false),
    I2TEXT(Op.I2TEXT, false),
    B2TEXT(Op.B2TEXT, false),
    L2TEXT(Op.L2TEXT, false),
    F2TEXT(Op.F2TEXT, false),
    GETFIELD(Op.GETFIELD, true),
    SETFIELD(Op.SETFIELD, true),
    JNZ(Op.JNZ, true),
    JEQ(Op.JEQ, true),
    JNE(Op.JNE, true),
    JLT(Op.JLT, true),
    JLE(Op.JLE, true),
    JGT(Op.JGT, true),
    JGE(Op.JGE, true),
    INC(Op.INC, true),
    DEC(Op.DEC, true),
    ADDI(Op.ADDI, true),
    SUBI(Op.SUBI, true),
    MULI(Op.MULI, true),
    NULL_REF(Op.NULL_REF, false),
    SLICE(Op.SLICE, true);

    internal val isImmediateArithmetic get() = code in Op.ADDI..Op.MULI
    internal val hasSignedOperand get() = this == PUSH || isImmediateArithmetic

    internal val readsLocal get() = this == LOAD || this == INC || this == DEC
    internal val isComparisonBranch get() = code in Op.JEQ..Op.JGE
    internal val isConditionalBranch get() = this == JZ || this == JNZ || isComparisonBranch
    internal val isBranch get() = this == JMP || isConditionalBranch || this == CALL

    internal enum class Operand(val range: IntRange? = null) {
        NONE, SIGNED, TARGET,
        LOCAL(0..Int.MAX_VALUE), FIELD(0..Int.MAX_VALUE), SLOTS(0..LOCAL_LIMIT),
        SLICE_ARITY(2..3), INVOKE_ARITY(0 until LOCAL_LIMIT), ENTER_ARITY(0..Int.MAX_VALUE), GLOBAL(0 until GLOBAL_COUNT)
    }

    internal val operandKind: Operand
        get() = when {
            !hasOperand -> Operand.NONE
            hasSignedOperand -> Operand.SIGNED
            isBranch -> Operand.TARGET
            readsLocal || this == STORE -> Operand.LOCAL
            this == GETFIELD || this == SETFIELD -> Operand.FIELD
            this == FRAME || this == CLEAR -> Operand.SLOTS
            this == SLICE -> Operand.SLICE_ARITY
            this == INVOKE -> Operand.INVOKE_ARITY
            this == ENTER -> Operand.ENTER_ARITY
            this == GLOAD || this == GSTORE -> Operand.GLOBAL
            else -> error("Missing operand rule for $this")
        }

    internal fun checkOperand(operand: Int, pc: Int, size: Int) {
        val kind = operandKind
        if (kind == Operand.TARGET) {
            require(operand in 0 until size && operand % 2 == 0) {
                "$this at pc=$pc: invalid target $operand (code size $size)"
            }
        }
        val range = kind.range ?: return
        require(operand in range) {
            when (kind) {
                Operand.LOCAL -> "$this at pc=$pc: negative local index $operand"
                Operand.FIELD -> "$this at pc=$pc: negative field index $operand"
                Operand.SLOTS -> "$this at pc=$pc: invalid local count $operand"
                Operand.INVOKE_ARITY -> "Invalid INVOKE arity $operand"
                Operand.ENTER_ARITY -> "ENTER at pc=$pc: negative argument count $operand"
                Operand.GLOBAL -> "$this at pc=$pc: invalid global index $operand"
                else -> "Invalid $this operand $operand"
            }
        }
    }

    companion object {
        internal const val MIN_LOCALS = 10
        const val LOCAL_LIMIT = 256
        const val GLOBAL_COUNT = 256
        private val byteCode = arrayOfNulls<VmCode>(entries.maxOf { it.code } + 1).also { table ->
            for (op in entries) {
                check(table[op.code] == null) { "Duplicate opcode $op" }
                table[op.code] = op
            }
        }
        fun fromCode(code: Int): VmCode? = byteCode.getOrNull(code)
    }
}
