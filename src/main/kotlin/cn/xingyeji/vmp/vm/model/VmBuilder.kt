package cn.xingyeji.vmp.vm.model

class VmBuilder {
    private val words = ArrayList<Int>()
    private val labels = mutableMapOf<String, Int>()
    private val references = mutableMapOf<Int, String>()
    private var built = false

    private fun checkMutable() = check(!built) { "VmBuilder already built" }

    fun emit(vmCode: VmCode, operand: Int = 0): VmBuilder {
        checkMutable()
        words += vmCode.code
        words += operand
        return this
    }

    fun pushNull(): VmBuilder = emit(VmCode.NULL_REF)
    fun push(value: Int): VmBuilder = emit(VmCode.PUSH, value)
    fun increment(index: Int): VmBuilder = emit(VmCode.INC, index)
    fun decrement(index: Int): VmBuilder = emit(VmCode.DEC, index)
    fun load(index: Int): VmBuilder = emit(VmCode.LOAD, index)
    fun store(index: Int): VmBuilder = emit(VmCode.STORE, index)
    fun loadGlobal(index: Int): VmBuilder = emit(VmCode.GLOAD, index)
    fun storeGlobal(index: Int): VmBuilder = emit(VmCode.GSTORE, index)
    fun enter(argumentCount: Int): VmBuilder = emit(VmCode.ENTER, argumentCount)
    fun frame(slots: Int) = emit(VmCode.FRAME, slots)
    fun manage() = emit(VmCode.MANAGE)
    fun clear(first: Int) = emit(VmCode.CLEAR, first)
    fun slice() = emit(VmCode.SLICE, 3)
    fun sliceFrom() = emit(VmCode.SLICE, 2)
    fun concat() = emit(VmCode.CONCAT)
    fun textEq() = emit(VmCode.TEXT_EQ)
    fun intToText() = emit(VmCode.I2TEXT)
    fun boolToText() = emit(VmCode.B2TEXT)
    fun longToText() = emit(VmCode.L2TEXT)
    fun floatToText() = emit(VmCode.F2TEXT)
    fun alloc(): VmBuilder = emit(VmCode.ALLOC)
    fun free(): VmBuilder = emit(VmCode.FREE)
    fun len(): VmBuilder = emit(VmCode.LEN)
    fun getField(index: Int): VmBuilder = emit(VmCode.GETFIELD, index)
    fun setField(index: Int): VmBuilder = emit(VmCode.SETFIELD, index)
    fun aget(): VmBuilder = emit(VmCode.AGET)
    fun aset(): VmBuilder = emit(VmCode.ASET)
    fun argumentCount(): VmBuilder = emit(VmCode.ARGC)
    fun argument(): VmBuilder = emit(VmCode.ARG)
    fun readLine(): VmBuilder = emit(VmCode.READLN)
    fun writeLine(): VmBuilder = emit(VmCode.WRITELN)
    fun printInt(): VmBuilder = emit(VmCode.PRINT)
    fun longPrint(): VmBuilder = emit(VmCode.LPRINT)
    fun floatPrint(): VmBuilder = emit(VmCode.FPRINT)
    fun lbox(): VmBuilder = emit(VmCode.LBOX)
    fun ladd(): VmBuilder = emit(VmCode.LADD)
    fun lsub(): VmBuilder = emit(VmCode.LSUB)
    fun lmul(): VmBuilder = emit(VmCode.LMUL)
    fun ldiv(): VmBuilder = emit(VmCode.LDIV)
    fun lrem(): VmBuilder = emit(VmCode.LREM)
    fun lneg(): VmBuilder = emit(VmCode.LNEG)
    fun lcmp(): VmBuilder = emit(VmCode.LCMP)
    fun land(): VmBuilder = emit(VmCode.LAND)
    fun lor(): VmBuilder = emit(VmCode.LOR)
    fun lxor(): VmBuilder = emit(VmCode.LXOR)
    fun lshl(): VmBuilder = emit(VmCode.LSHL)
    fun lshr(): VmBuilder = emit(VmCode.LSHR)
    fun lushr(): VmBuilder = emit(VmCode.LUSHR)
    fun lnot(): VmBuilder = emit(VmCode.LNOT)
    fun i2l(): VmBuilder = emit(VmCode.I2L)
    fun l2i(): VmBuilder = emit(VmCode.L2I)
    fun l2f(): VmBuilder = emit(VmCode.L2F)
    fun f2l(): VmBuilder = emit(VmCode.F2L)
    fun invoke(arity: Int): VmBuilder = emit(VmCode.INVOKE, arity)
    fun dup(): VmBuilder = emit(VmCode.DUP)
    fun dup2(): VmBuilder = emit(VmCode.DUP2)
    fun pop2(): VmBuilder = emit(VmCode.POP2)
    fun swap(): VmBuilder = emit(VmCode.SWAP)
    fun dupX1(): VmBuilder = emit(VmCode.DUP_X1)
    fun dupX2(): VmBuilder = emit(VmCode.DUP_X2)
    fun dup2X1(): VmBuilder = emit(VmCode.DUP2_X1)
    fun dup2X2(): VmBuilder = emit(VmCode.DUP2_X2)
    fun neg(): VmBuilder = emit(VmCode.NEG)
    fun i2b(): VmBuilder = emit(VmCode.I2B)
    fun i2c(): VmBuilder = emit(VmCode.I2C)
    fun i2s(): VmBuilder = emit(VmCode.I2S)
    fun i2f(): VmBuilder = emit(VmCode.I2F)
    fun f2i(): VmBuilder = emit(VmCode.F2I)
    fun fneg(): VmBuilder = emit(VmCode.FNEG)
    fun fadd(): VmBuilder = emit(VmCode.FADD)
    fun fsub(): VmBuilder = emit(VmCode.FSUB)
    fun fmul(): VmBuilder = emit(VmCode.FMUL)
    fun fdiv(): VmBuilder = emit(VmCode.FDIV)
    fun frem(): VmBuilder = emit(VmCode.FREM)
    fun fcmpl(): VmBuilder = emit(VmCode.FCMPL)
    fun fcmpg(): VmBuilder = emit(VmCode.FCMPG)
    fun drop(): VmBuilder = emit(VmCode.DROP)
    fun assertTrue(): VmBuilder = emit(VmCode.ASSERT)
    fun assertEq(): VmBuilder = emit(VmCode.ASSERT_EQ)
    fun assertNe(): VmBuilder = emit(VmCode.ASSERT_NE)
    fun assertArrayEq(): VmBuilder = emit(VmCode.ASSERT_ARRAY_EQ)
    fun ret(): VmBuilder = emit(VmCode.RET)
    fun addImmediate(value: Int): VmBuilder = emit(VmCode.ADDI, value)
    fun subtractImmediate(value: Int): VmBuilder = emit(VmCode.SUBI, value)
    fun multiplyImmediate(value: Int): VmBuilder = emit(VmCode.MULI, value)
    fun add(): VmBuilder = emit(VmCode.ADD)
    fun mul(): VmBuilder = emit(VmCode.MUL)
    fun sub(): VmBuilder = emit(VmCode.SUB)
    fun div(): VmBuilder = emit(VmCode.DIV)
    fun mod(): VmBuilder = emit(VmCode.MOD)
    fun and(): VmBuilder = emit(VmCode.AND)
    fun or(): VmBuilder = emit(VmCode.OR)
    fun xor(): VmBuilder = emit(VmCode.XOR)
    fun not(): VmBuilder = emit(VmCode.NOT)
    fun shl(): VmBuilder = emit(VmCode.SHL)
    fun shr(): VmBuilder = emit(VmCode.SHR)
    fun ushr(): VmBuilder = emit(VmCode.USHR)
    fun eq(): VmBuilder = emit(VmCode.EQ)
    fun ne(): VmBuilder = emit(VmCode.NE)
    fun lt(): VmBuilder = emit(VmCode.LT)
    fun le(): VmBuilder = emit(VmCode.LE)
    fun gt(): VmBuilder = emit(VmCode.GT)
    fun ge(): VmBuilder = emit(VmCode.GE)

    fun label(name: String) = apply {
        checkMutable()
        require(name.isNotBlank()) { "Empty label" }
        require(name !in labels) { "Duplicate label: $name" }
        labels[name] = words.size
    }

    private fun branch(op: VmCode, name: String) = apply {
        require(name.isNotBlank()) { "Empty label" }
        emit(op)
        references[words.lastIndex] = name
    }

    fun jump(name: String) = branch(VmCode.JMP, name)
    fun jumpIfEqual(name: String) = branch(VmCode.JEQ, name)
    fun jumpIfNotEqual(name: String) = branch(VmCode.JNE, name)
    fun jumpIfLess(name: String) = branch(VmCode.JLT, name)
    fun jumpIfLessOrEqual(name: String) = branch(VmCode.JLE, name)
    fun jumpIfGreater(name: String) = branch(VmCode.JGT, name)
    fun jumpIfGreaterOrEqual(name: String) = branch(VmCode.JGE, name)
    fun jumpIfNonzero(name: String) = branch(VmCode.JNZ, name)
    fun jumpIfZero(name: String) = branch(VmCode.JZ, name)
    fun call(name: String) = branch(VmCode.CALL, name)

    fun build(): VmProgram {
        checkMutable()
        check(words.isNotEmpty()) { "There must be at least one word!" }
        val code = ArrayList(words)
        // A trailing label needs its own return address even after an explicit RET.
        if (code[code.size - 2] != VmCode.RET.code || code.size in labels.values) {
            code += VmCode.RET.code
            code += 0
        }
        for ((index, name) in references) {
            code[index] = labels[name] ?: error("Undefined label '$name' at pc=${index - 1}")
        }
        val program = VmProgram.checked(code)
        built = true
        return program
    }
}
