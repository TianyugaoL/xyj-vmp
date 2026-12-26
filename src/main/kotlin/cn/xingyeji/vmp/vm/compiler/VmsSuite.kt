package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import cn.xingyeji.vmp.vm.runtime.VmSession

internal class VmsSuite(val code: VmAssembly, val names: Set<String>, private val initial: IntArray) {
    fun session(name: String, machine: VmMachine, environment: VmEnvironment): VmSession {
        require(name in names) { "Unknown test '$name'" }
        return machine.debug(code.program, environment = environment).also {
            it.startTest(code.labels.getValue(name), initial)
        }
    }
}
