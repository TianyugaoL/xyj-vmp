package cn.xingyeji.vmp.report

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmFileInfo
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.model.VmStackInfo
import cn.xingyeji.vmp.vm.model.VmStats
import cn.xingyeji.vmp.vm.model.VmVerificationException
import cn.xingyeji.vmp.vm.runtime.VmSession
import cn.xingyeji.vmp.vm.runtime.VmLimitExceeded

internal fun VmFunction.format(): String {
    val types = parameterTypes.joinToString(", ") { it ?: "?" }
    return "$name($types) -> ${returnType ?: "?"} slots=$argumentSlots maxLocals=$maxLocals"
}

internal fun VmAssembly.verifyStack(
    path: String, argumentCount: Int? = null, requireAssignment: Boolean = false, refs: Boolean = false
): VmStackInfo = try {
    when {
        refs -> program.verifyReferences(argumentCount ?: 0, requireAssignment)
        argumentCount != null -> program.verifyLocals(argumentCount, requireAssignment)
        else -> program.verifyStack()
    }
} catch (e: VmVerificationException) {
    val index = e.pc / 2
    val file = sourceFiles.getOrNull(index) ?: path
    val line = sourceLines.getOrNull(index)?.let { ":$it" }.orEmpty()
    val status = if (e.unsupported) "UNVERIFIED" else "INVALID"
    throw IllegalArgumentException("$status $file$line ${e.message}", e)
}

internal fun VmAssembly.verifyStackReport(path: String, locals: Boolean, assigned: Boolean, refs: Boolean): String {
    val info = verifyStack(path, if (locals || assigned || refs) 0 else null, assigned, refs)
    return "OK $path reachable=${info.reachableInstructions}/${program.size / 2} maxFrameStack=${info.maxFrameStack}"
}

internal fun VmFileInfo.report(output: (String) -> Unit, storage: Boolean = false) {
    output("format=v$version fileBytes=$fileBytes headerBytes=$headerBytes bodyBytes=${fileBytes - headerBytes}")
    output("instructions=$instructions decodedBytes=$decodedBytes shortForms=$shortForms")
    if (storage) {
        output("runtimeBodyBytes=$runtimeBodyBytes indexBytes=$indexBytes storageBytes=${runtimeBodyBytes + indexBytes}")
    }
    val largestFirst = compareByDescending<Map.Entry<*, VmFileInfo.Usage>> { it.value.bytes }
    for ((op, usage) in opcodes.entries.sortedWith(largestFirst.thenBy { it.key.toString() })) {
        output("opcode=$op count=${usage.count} bytes=${usage.bytes} shortForms=${usage.shortForms}")
    }
}

internal fun VmStats.format() =
    "steps=$steps stackPeak=$stackPeak callPeak=$callPeak heapUsed=$heapUsed heapPeak=$heapPeak"

internal fun VmSession.statsReport(timing: String = ""): String {
    val base = stats().format() + timing
    val detail = heapCounters ?: return base
    return with(detail) {
        "$base allocatedSlots=$allocatedSlots collections=$collections reclaimedSlots=$reclaimedSlots" +
            " liveObjectsPeak=$liveObjectsPeak collectionNs=$collectionNs"
    }
}

internal fun VmSession.heapReport(code: VmAssembly): String {
    val sites = allocationSites()
    if (sites.isEmpty()) return "No live allocations"
    return sites.entries.joinToString(", ", limit = 16, truncated = "... (total=${sites.size})") { (handle, pc) ->
        val line = code.sourceLines.getOrNull(pc / 2)
        val file = code.sourceFiles.getOrNull(pc / 2)
        "handle=$handle length=${arrayLength(handle)} pc=$pc" +
            (if (file != null) " file=$file" else "") + (if (line != null) " line=$line" else "")
    }
}

internal fun VmSession.checkHeap(code: VmAssembly) {
    val used = stats().heapUsed
    check(used == 0) { "Heap still in use after return: $used slots, ${heapReport(code)}" }
}

internal fun VmAssembly.failure(
    session: VmSession, path: String, error: Exception, trace: Boolean,
    limitSource: (String) -> String = { "host" }
): String {
    fun location(pc: Int): String {
        val line = sourceLines.getOrNull(pc / 2)?.let { ":$it" }.orEmpty()
        val file = sourceFiles.getOrNull(pc / 2) ?: path
        return "$file$line"
    }

    val state = session.faultLocation()
    return buildString {
        append("${location(state.pc)} pc=${state.pc} ${state.instruction ?: "END"} steps=${state.steps}: ${error.message}")
        if (error is VmLimitExceeded) {
            append(" resource=${error.resource} used=${error.used} requested=${error.requested} limit=${error.limit}")
            append(" unit=${error.unit} source=${limitSource(error.option)} option=${error.option}")
        }
        if (trace) {
            val names = labels.entries.associate { it.value to it.key }
            val frames = session.backtrace(16)
            for (frame in frames) {
                val name = names[frame.entryPc] ?: if (frame.entryPc == 0) "main" else "@${frame.entryPc}"
                append("\n  at $name (${location(frame.pc)} pc=${frame.pc})")
            }
            val omitted = state.depth + 1 - frames.size
            if (omitted > 0) append("\n  ... $omitted more frames")
        }
    }
}
