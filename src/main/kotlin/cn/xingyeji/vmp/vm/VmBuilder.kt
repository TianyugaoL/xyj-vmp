package cn.xingyeji.cn.xingyeji.vmp.vm

class VmBuilder {
    private var words = ArrayList<Int>()
    private var labels = LinkedHashMap<String, Int>()
    private var build = false

    fun emit(vmCode: VmCode, operand: Int = 0): VmBuilder {
        check(!build) { "VmBuilder already build! Please check the function you built" }
        words += vmCode.code
        words += operand
        return this
    }

    fun push(value: Int): VmBuilder = emit(VmCode.PUSH, value)
    fun add(): VmBuilder = emit(VmCode.ADD)
    fun mul(): VmBuilder = emit(VmCode.MUL)

    fun build(): VmProgram {
        check(!build) { "VmBuilder already build! Please check the function you built" }
        build = true
        check(words.isNotEmpty()) { "There must be at least one word!" }

        // 如果最后一条不是 RET，就补一个
        if (words.isNotEmpty() && words[words.size - 2] != VmCode.RET.code) {
            words += VmCode.RET.code
            words += 0
        }

        return VmProgram(words)
    }
}