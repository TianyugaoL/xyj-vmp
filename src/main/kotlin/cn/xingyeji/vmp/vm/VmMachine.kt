package cn.xingyeji.cn.xingyeji.vmp.vm

class VmMachine(
    private val maxSteps: Int = 20,
    private val stackCapacity: Int = 20
) {
    fun run(program: VmProgram, args: IntArray = IntArray(0)): Int {
        val code = program.open()
        val locals = IntArray(maxOf(10, args.size))
        args.copyInto(locals, destinationOffset = 0, startIndex = 0, endIndex = args.size)

        val stack = IntArray(stackCapacity)
        var sp = 0
        var pc = 0
        var steps = 0

        fun push(value: Int) {
            if (sp == stack.size) throw Exception("stack overflow")
            stack[sp++] = value
        }

        fun pop(): Int {
            if (sp == 0) throw Exception("stack underflow")
            return stack[--sp]
        }

        while (true) {
            if (steps++ >= maxSteps) throw Exception("steps limit")
            if (pc < 0 || pc + 1 >= code.size) throw Exception("pc(%d) out of range(codeSize: %d)".format(pc, code.size))

            val rawCode = code[pc]
            val operand = code[pc + 1]
            val vmCode = VmCode.fromCode(rawCode)
                ?: throw Exception("unknown vmCode 0x%02X at %d".format(rawCode, pc))

            val nextPc = pc + 2

            when (vmCode) {
                VmCode.PUSH -> push(operand)
                VmCode.ADD -> {
                    val right = pop()
                    val left = pop()
                    push(right + left)
                }
                VmCode.MUL -> {
                    val right = pop()
                    val left = pop()
                    push(right * left)
                }
                VmCode.RET -> return pop()
            }

            pc = nextPc
        }
    }
}