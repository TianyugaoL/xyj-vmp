package cn.xingyeji.cn.xingyeji.vmp

import cn.xingyeji.cn.xingyeji.vmp.vm.VmBuilder
import cn.xingyeji.cn.xingyeji.vmp.vm.VmMachine

fun main() {
    val program = VmBuilder()
        .push(1)
        .push(2)
        .add()
        .push(3)
        .mul()
        .build()
    //  (1 + 2) * 3 = 9
    println(VmMachine().run(program))
}