package cn.xingyeji.vmp.vm.model

data class VmStats(val steps: Long, val stackPeak: Int, val callPeak: Int, val heapUsed: Int, val heapPeak: Int)

data class VmStackFrame(val entryPc: Int, val pc: Int, val locals: List<Int>)

data class VmSnapshot(
    val pc: Int,
    val steps: Long,
    val instruction: VmCode?,
    val operand: Int?,
    val stack: List<Int>,
    val locals: List<Int>,
    val returnAddresses: List<Int>,
    val result: Int?
)
