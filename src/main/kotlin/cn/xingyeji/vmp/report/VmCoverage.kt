package cn.xingyeji.vmp.report

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.Op
import cn.xingyeji.vmp.vm.runtime.VmSession

/** Aggregate visited instruction addresses across sessions of the same compiled file. */
internal class VmCoverage(private val code: VmAssembly, private val path: String, tests: Set<String> = emptySet()) {
    private val visited = BooleanArray(code.sourceLines.size)
    private val testHeaders = tests.mapTo(mutableSetOf()) { code.labels.getValue(it) / 2 }

    fun finish(session: VmSession) = session.finishWithCoverage(visited)

    fun report(output: (String) -> Unit, minimum: Int = 0): Int {
        var belowMinimum = 0
        val files = linkedMapOf<String?, MutableMap<Int, Boolean>>()
        for (index in visited.indices) {
            val file = code.sourceFiles.getOrNull(index)
            if (file?.startsWith("std:") == true || index in testHeaders) continue
            if (code.labels.isNotEmpty() && code.sourceFiles.isNotEmpty()) {
                when (code.program[index * 2]) {
                    Op.MANAGE, Op.CLEAR, Op.FRAME -> continue
                }
            }
            val lines = files.getOrPut(file) { sortedMapOf() }
            val line = code.sourceLines[index]
            lines[line] = visited[index] || lines[line] == true
        }
        for ((file, lines) in files) {
            val missed = lines.filterValues { !it }.keys
            val hits = lines.size - missed.size
            val count = "$hits/${lines.size}"
            val numbers = missed.joinToString(",", limit = 50, truncated = "...(total=${missed.size})").ifEmpty { "-" }
            output("COVERAGE ${file ?: path} lines=$count missed=$numbers")
            if (hits * 100L < minimum * lines.size.toLong()) {
                belowMinimum++
                output("LOW COVERAGE ${file ?: path} lines=$count required=$minimum%")
            }
        }
        return belowMinimum
    }
}
