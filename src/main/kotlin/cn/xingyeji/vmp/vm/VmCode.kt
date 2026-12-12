package cn.xingyeji.cn.xingyeji.vmp.vm

enum class VmCode(val code: Int, val hasOperand: Boolean) {
    ADD(0x01, false),
    MUL(0x02, false),
    PUSH(0x03, true),
    RET(0x00, false);

    companion object {
        private val byteCode = entries.associateBy { it.code }
        fun fromCode(code: Int) : VmCode? = byteCode[code]
    }
}