package cn.xingyeji.vmp.report

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.Op
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.runtime.VmSession

/** Aggregate visited instruction addresses across sessions of the same compiled file. */
internal class VmCoverage(
    private val code: VmAssembly, private val path: String, tests: Set<String> = emptySet(), detail: Boolean = false
) {
    private val edges = if (detail) ByteArray(code.sourceLines.size) else null
    private val visited = BooleanArray(code.sourceLines.size)
    private val testHeaders = tests.mapTo(mutableSetOf()) { code.labels.getValue(it) / 2 }

    fun finish(session: VmSession) = session.finishWithCoverage(visited, edges)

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
        if (edges != null) reportDetails(edges, output)
        return belowMinimum
    }

    private fun reportDetails(hits: ByteArray, output: (String) -> Unit) {
        fun bundled(index: Int) = code.sourceFiles.getOrNull(index)?.startsWith("std:") == true
        val functions = code.program.functions.filter {
            it.entryPc / 2 !in testHeaders && it.kind != VmFunction.Kind.HELPER && !bundled(it.entryPc / 2)
        }
        val functionCount = if (code.program.functions.isEmpty()) "unknown" else {
            val entered = functions.count { visited[it.entryPc / 2] }
            "$entered/${functions.size}"
        }
        var total = 0
        var covered = 0
        val missing = mutableListOf<String>()
        for (index in hits.indices) {
            val pc = index * 2
            if (bundled(index) || VmCode.fromCode(code.program[pc])?.isConditionalBranch != true) continue
            val target = code.program[pc + 1]
            fun edge(bit: Int, destination: Int) {
                total++
                if (hits[index].toInt() and bit != 0) covered++
                else if (missing.size < 50) missing += "$pc->$destination"
            }
            edge(1, pc + 2)
            if (target != pc + 2) edge(2, target)
        }
        val missed = missing.joinToString(",").ifEmpty { "-" }
        output("COVERAGE $path functions=$functionCount branches=$covered/$total missedEdges=$missed")
    }
}
