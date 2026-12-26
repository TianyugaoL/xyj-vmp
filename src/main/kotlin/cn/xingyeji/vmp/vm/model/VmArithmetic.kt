package cn.xingyeji.vmp.vm.model

internal fun divide(a: Int, b: Int, pc: Int, remainder: Boolean): Int {
    if (b == 0) {
        val op = if (remainder) VmCode.MOD else VmCode.DIV
        throw ArithmeticException("$op at pc=$pc: division by zero")
    }
    return if (remainder) a % b else a / b
}

// Constant folding must match the interpreter's signed Int arithmetic.
internal fun evaluateBinary(op: VmCode, a: Int, b: Int, pc: Int): Int = when (op) {
    VmCode.ADD -> a + b
    VmCode.SUB -> a - b
    VmCode.MUL -> a * b
    VmCode.DIV, VmCode.MOD -> divide(a, b, pc, op == VmCode.MOD)
    VmCode.AND -> a and b
    VmCode.OR -> a or b
    VmCode.XOR -> a xor b
    VmCode.SHL -> a shl b
    VmCode.SHR -> a shr b
    VmCode.USHR -> a ushr b
    VmCode.EQ -> if (a == b) 1 else 0
    VmCode.NE -> if (a != b) 1 else 0
    VmCode.LT -> if (a < b) 1 else 0
    VmCode.LE -> if (a <= b) 1 else 0
    VmCode.GT -> if (a > b) 1 else 0
    VmCode.GE -> if (a >= b) 1 else 0
    else -> error("Expected binary operation, got $op")
}
