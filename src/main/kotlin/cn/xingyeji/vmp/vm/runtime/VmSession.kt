package cn.xingyeji.vmp.vm.runtime

import cn.xingyeji.vmp.vm.model.Op
import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmInstruction
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.model.VmSnapshot
import cn.xingyeji.vmp.vm.model.VmStackFrame
import cn.xingyeji.vmp.vm.model.VmStats
import cn.xingyeji.vmp.vm.model.divide
import java.util.BitSet

class VmSession internal constructor(
    private val code: VmProgram,
    args: IntArray,
    maxSteps: Long?,
    private val stackCapacity: Int,
    private val maxCallDepth: Int,
    private val environment: VmEnvironment
) {
    private class Call {
        var entryPc = 0
        var returnPc = 0
        var callerBase = 0
        var callerLocals: IntArray? = null
        var buffer: IntArray? = null
        var expanded: IntArray? = null
        var refBuffer: BitSet? = null
        var entered = false
        var callerRefs: BitSet? = null
    }

    private var locals = args.copyOf(maxOf(VmCode.MIN_LOCALS, args.size))
    private val globals = IntArray(VmCode.GLOBAL_COUNT)
    private var stack = IntArray(minOf(64, stackCapacity))
    // Allocate on first use at each depth. Only [0, depth) belongs to the active trace.
    private val calls = ArrayList<Call>()
    // One displaced expansion buffer per session, never an active frame.
    private var spareExpansion: IntArray? = null
    private var depth = 0
    private var base = 0
    private var sp = 0
    private var rootEntryPc = 0
    private var pc = 0
    private val timer = environment.timeoutMs?.let { ExecutionTimer(it, environment.nanoTime) }

    private inline fun <T> timed(action: () -> T): T {
        val budget = timer ?: return action()
        budget.start()
        try {
            return action()
        } finally {
            budget.pause()
        }
    }

    private val stepLimit = maxSteps ?: Long.MAX_VALUE
    private val unlimited = maxSteps == null
    private var steps = 0L
    private var decoded: IntArray? = null
    private var stackPeak = 0
    private var callPeak = 0
    private val heap = VmHeap(environment.heapSize, adaptive = environment.adaptiveHeap)
        .apply { if (environment.detailedStats) counters = VmHeap.Counters() }
    internal val heapCounters get() = heap.counters

    // Tags move with values. An integer equal to a live handle must not keep it alive.
    private var stackRefs: BitSet? = null
    private var localRefs: BitSet? = null
    private var globalRefs: BitSet? = null

    private fun manage() {
        if (stackRefs != null) return
        check(depth == 0 && heap.used == 0) { "MANAGE requires a fresh root heap" }
        stackRefs = BitSet()
        localRefs = BitSet()
        globalRefs = BitSet()
        heap.collect = ::collect
    }

    private fun collect() {
        fun scan(values: IntArray, refs: BitSet?, end: Int = values.size) {
            if (refs == null) return
            var i = refs.nextSetBit(0)
            while (i in 0 until end) {
                heap.mark(values[i])
                i = refs.nextSetBit(i + 1)
            }
        }
        scan(stack, stackRefs, sp)
        scan(globals, globalRefs)
        scan(locals, localRefs)
        for (i in 0 until depth) {
            val call = calls[i]
            if (call.entered) scan(checkNotNull(call.callerLocals), call.callerRefs)
        }
        heap.sweep()
    }

    private var pendingLine: String? = null
    private var result: Int? = null
    private var pausedAtBreakpoint = false
    @Volatile
    private var cancelled = false

    /** Request cooperative cancellation at the next instruction boundary. */
    fun cancel() {
        cancelled = true
    }

    // Test functions already have a fresh root frame. Skip their zero-argument ENTER.
    internal fun startTest(entryPc: Int, initialGlobals: IntArray) {
        check(steps == 0L && code[entryPc] == Op.ENTER && code[entryPc + 1] == 0)
        initialGlobals.copyInto(globals)
        rootEntryPc = entryPc
        pc = entryPc + 2
    }

    internal var breakpointFilter: ((Int) -> Boolean)? = null

    internal fun trackAllocations() {
        heap.allocationPc = { pc }
    }

    internal fun allocationSites() = heap.allocationSites()

    fun stats() = VmStats(steps, stackPeak, callPeak, heap.used, heap.peak)

    fun inspectArray(handle: Int): IntArray = heap.array(handle).copyOf()

    fun arrayLength(handle: Int): Int = heap.array(handle).size

    internal fun inspectLocal(slot: Int): Int {
        require(slot in locals.indices) { "Invalid local index $slot" }
        return locals[slot]
    }

    internal fun inspectStack(offset: Int): Int {
        require(offset in 0 until (sp - base)) { "Invalid stack offset $offset" }
        return peek(offset)
    }

    internal fun inspectElement(handle: Int, index: Int) = heap.get(handle, index)

    /** Copy at most count elements, starting at offset. No full-array copy for debugger pages. */
    fun inspectArray(handle: Int, offset: Int, count: Int): IntArray {
        val data = heap.array(handle)
        require(offset in 0..data.size && count >= 0) { "Invalid array range: offset=$offset count=$count length=${data.size}" }
        return data.copyOfRange(offset, offset + minOf(count, data.size - offset))
    }

    fun inspectGlobal(index: Int): Int {
        require(index in globals.indices) { "Invalid global index $index" }
        return globals[index]
    }

    internal data class FaultLocation(val pc: Int, val steps: Long, val instruction: VmCode?, val depth: Int)

    internal fun faultLocation(): FaultLocation {
        val op = if (result == null && pc in 0 until code.size) VmCode.fromCode(fetch(pc).opcode) else null
        return FaultLocation(pc, steps, op, depth)
    }

    fun snapshot(): VmSnapshot {
        val op = if (result == null && pc in 0 until code.size) VmCode.fromCode(code[pc]) else null
        return VmSnapshot(
            pc, steps, op, if (op?.hasOperand == true) code[pc + 1] else null,
            List(sp - base) { stack[base + it] }, locals.toList(), List(depth) { calls[it].returnPc }, result
        )
    }

    /** Innermost call first. Suspended callers point to their CALL instruction. */
    fun backtrace(): List<VmStackFrame> = backtrace(Int.MAX_VALUE)

    internal fun backtrace(limit: Int): List<VmStackFrame> = (depth downTo maxOf(0, depth - limit + 1)).map { index ->
        val child = if (index < depth) calls[index] else null
        val entry = calls.getOrNull(index - 1)?.entryPc ?: rootEntryPc
        val location = if (child == null) pc else child.returnPc - 2
        VmStackFrame(entry, location, (child?.callerLocals ?: locals).toList())
    }

    fun step(): VmSnapshot {
        check(result == null) { "Program already returned" }
        timed { executeObserved() }
        return snapshot()
    }

    fun stepOver(breakpoints: Set<Int> = emptySet()) = advanceToDepth(depth, breakpoints)

    fun stepOut(breakpoints: Set<Int> = emptySet()) = advanceToDepth(depth - 1, breakpoints)

    private fun advanceToDepth(target: Int, breakpoints: Set<Int>): VmSnapshot {
        check(result == null) { "Program already returned" }
        runUntil(breakpoints) { depth <= target }
        return snapshot()
    }

    internal fun stepLine(assembly: VmAssembly, over: Boolean, breakpoints: Set<Int>) {
        check(result == null) { "Program already returned" }
        val start = pc / 2
        val startDepth = depth
        val line = assembly.sourceLines[start]
        val file = assembly.sourceFiles.getOrNull(start)
        runUntil(breakpoints) {
            when {
                depth > startDepth -> !over
                depth < startDepth -> true
                else -> assembly.sourceLines.getOrNull(pc / 2) != line ||
                    assembly.sourceFiles.getOrNull(pc / 2) != file
            }
        }
    }

    fun resume(breakpoints: Set<Int> = emptySet()): VmSnapshot {
        runUntil(breakpoints)
        return snapshot()
    }

    internal fun finish(): Int = timed {
        // Amortize decoding only on repeated execution. Bound the session cache to 64 KiB.
        if (decoded == null && code.encodedSize != null && code.size <= 16384) {
            val threshold = maxOf(256L, code.size * 4L)
            while (result == null && steps < threshold) {
                timer?.checkTime(steps)
                execute(batch = true)
            }
            if (result == null) {
                val words = IntArray(code.size)
                for (address in words.indices step 2) {
                    val instruction = code.instructionAt(address)
                    words[address] = instruction.opcode
                    words[address + 1] = instruction.operand
                }
                decoded = words
            }
        }
        // Avoid timer polling on the default path, even after the step count saturates.
        if (timer == null) {
            while (result == null) execute(batch = true)
        } else {
            while (result == null) {
                timer.checkTime(steps)
                execute(batch = true)
            }
        }
        checkNotNull(result)
    }

    private fun fetch(address: Int): VmInstruction {
        val words = decoded ?: return code.instructionAt(address)
        return VmInstruction(words[address], words[address + 1])
    }

    // Coverage needs individual PCs, so only the opt-in runner takes the single-instruction path.
    internal fun finishWithCoverage(visited: BooleanArray, edges: ByteArray? = null): Int = timed {
        while (result == null) {
            val before = pc
            executeObserved(visited)
            if (edges != null) {
                val index = before / 2
                val edge = if (pc == before + 2) 1 else 2
                edges[index] = (edges[index].toInt() or edge).toByte()
            }
        }
        checkNotNull(result)
    }

    private fun runUntil(breakpoints: Set<Int>, stopAfterStep: (() -> Boolean)? = null) = timed {
        for (address in breakpoints) {
            require(address in 0 until code.size && address % 2 == 0) { "Invalid breakpoint: $address" }
        }
        // Stepping always executes the current instruction first.
        if (stopAfterStep != null) executeObserved()
        while (result == null) {
            // Skip the current stop once, including when a loop jumps back to this address.
            if (!pausedAtBreakpoint && pc in breakpoints && breakpointFilter?.invoke(pc) != false) {
                pausedAtBreakpoint = true
                return
            }
            if (stopAfterStep?.invoke() == true) return
            executeObserved()
        }
    }

    private fun stackOverflow(count: Int): Nothing = throw VmLimitExceeded(
        "stack overflow", "--stack-size", "stack", "slots", sp.toLong(), count.toLong(), stackCapacity.toLong()
    )

    private fun push(value: Int, reference: Boolean = false) {
        if (sp >= stackCapacity) stackOverflow(1)
        if (sp == stack.size) stack = stack.copyOf(sp + minOf(sp, stackCapacity - sp))
        stackRefs?.set(sp, reference)
        stack[sp++] = value
        stackPeak = maxOf(stackPeak, sp)
    }

    private fun peek(offset: Int = 0): Int {
        check(sp - base > offset) { "stack underflow" }
        return stack[sp - 1 - offset]
    }

    private fun pop(): Int {
        check(sp > base) { "stack underflow" }
        return stack[--sp]
    }

    // Duplicate the top one or two words beneath the preceding words of this frame.
    private fun duplicate(copies: Int, beneath: Int) {
        peek(copies + beneath - 1)
        if (stackCapacity - sp < copies) stackOverflow(copies)
        val start = sp - copies - beneath
        val first = peek(copies - 1)
        val last = peek()
        push(first, stackRefs?.get(sp - copies) == true)
        if (copies == 2) push(last, stackRefs?.get(sp - 2) == true)
        if (beneath > 0) {
            stackRefs?.let { refs ->
                val top = refs.get(sp - copies, sp)
                for (i in start + beneath - 1 downTo start) refs[i + copies] = refs[i]
                for (i in 0 until copies) refs[start + i] = top[i]
            }
            stack.copyInto(stack, start + copies, start, start + beneath)
            stack[start] = first
            if (copies == 2) stack[start + 1] = last
        }
    }

    private fun readLine() {
        if (sp >= stackCapacity) stackOverflow(1)
        // A failed allocation must not consume the next input line when the debugger retries.
        val line = pendingLine ?: environment.readLine()
        pendingLine = line
        push(if (line == null) 0 else heap.fromText(line), line != null)
        pendingLine = null
    }

    private fun enter(count: Int) {
        val call = calls.getOrNull(depth - 1)
        check(call != null && pc == call.entryPc && !call.entered) {
            "ENTER at pc=$pc must be the first instruction of a CALL"
        }
        check(count <= sp - base) { "ENTER at pc=$pc needs $count arguments, found ${sp - base}" }
        val nextLocals = if (count > VmCode.LOCAL_LIMIT) IntArray(count) else {
            val buffer = call.buffer
            // Array length is observable through bounds checks and debugger snapshots.
            val size = maxOf(VmCode.MIN_LOCALS, count)
            if (buffer == null || buffer.size != size) IntArray(size).also { call.buffer = it }
            else buffer.apply { fill(0, count, this.size) }
        }
        stack.copyInto(nextLocals, startIndex = sp - count, endIndex = sp)
        call.callerRefs = localRefs
        localRefs = stackRefs?.let { source ->
            val refs = call.refBuffer ?: BitSet().also { call.refBuffer = it }
            refs.clear()
            val start = sp - count
            var index = source.nextSetBit(start)
            while (index in start until sp) {
                refs.set(index - start)
                index = source.nextSetBit(index + 1)
            }
            refs
        }
        call.entered = true
        locals = nextLocals
        sp -= count
        base = sp
    }

    private fun expandFrame(size: Int) {
        // Plain calls share the nearest ENTER frame, or the root if there is none.
        var owner = depth - 1
        while (owner >= 0 && !calls[owner].entered) owner--
        val frame = calls.getOrNull(owner)
        val previous = frame?.expanded
        val cached = when {
            previous?.size == size -> previous
            frame != null && spareExpansion?.size == size -> spareExpansion
            else -> null
        }
        locals = if (cached != null) {
            locals.copyInto(cached)
            cached.fill(0, locals.size)
            cached
        } else {
            locals.copyOf(size)
        }
        for (i in owner + 1 until depth) calls[i].callerLocals = locals
        if (frame != null && previous !== locals) {
            if (previous != null || cached != null) spareExpansion = previous
            frame.expanded = locals
        }
    }

    private fun returnToCaller(): Int {
        val call = calls[depth - 1]
        // A plain CALL shares its caller's data. ENTER created a new locals array and stack boundary.
        if (call.entered) {
            check(sp > base) { "Missing return value at pc=$pc" }
            stackRefs?.let { it[base] = it[sp - 1] }
            localRefs = call.callerRefs
            call.callerRefs = null
            stack[base] = stack[sp - 1]
            sp = base + 1
            base = call.callerBase
            locals = checkNotNull(call.callerLocals)
        }
        call.callerLocals = null
        depth--
        return call.returnPc
    }

    private fun call(target: Int, returnPc: Int) {
        if (depth >= maxCallDepth) throw VmLimitExceeded(
            "call stack overflow at pc=$pc", "--max-depth", "callDepth", "frames",
            depth.toLong(), 1, maxCallDepth.toLong()
        )
        val frame = if (depth < calls.size) calls[depth] else Call().also { calls.add(it) }
        frame.entryPc = target
        frame.returnPc = returnPc
        frame.callerBase = base
        frame.callerLocals = locals
        frame.entered = false
        depth++
        callPeak = maxOf(callPeak, depth)
    }

    private fun localIndex(index: Int, op: Int): Int {
        require(index in locals.indices) {
            "${VmCode.fromCode(op)} at pc=$pc: local index $index outside ${locals.indices}"
        }
        return index
    }

    private fun compareJump(op: Int, left: Int, right: Int): Boolean = when (op) {
        Op.JEQ -> left == right
        Op.JNE -> left != right
        Op.JLT -> left < right
        Op.JLE -> left <= right
        Op.JGT -> left > right
        Op.JGE -> left >= right
        else -> error("Invalid comparison branch $op")
    }

    private fun immediate(op: Int, left: Int, right: Int): Int = when (op) {
        Op.ADDI -> left + right
        Op.SUBI -> left - right
        Op.MULI -> left * right
        else -> error("Invalid immediate operation $op")
    }

    private fun binaryIndex(): Int {
        check(sp - base >= 2) { "stack underflow" }
        return sp - 2
    }

    private inline fun binary(operation: (Int, Int) -> Int) {
        val index = binaryIndex()
        stack[index] = operation(stack[index], stack[index + 1])
        stackRefs?.clear(index)
        sp--
    }

    // DUP followed by a consuming test leaves the original value and tag intact.
    // Fall back to single steps whenever the intermediate state can be observed.
    private fun tryDuplicateTest(): Boolean {
        if (!code.validated || cancelled || pc > code.size - 4 || stepLimit - steps < 2 ||
            sp == base || sp == stackCapacity) return false
        val test = fetch(pc + 2)
        if (test.opcode != Op.JZ && test.opcode != Op.JNZ) return false
        stackPeak = maxOf(stackPeak, sp + 1)
        pc = if ((peek() == 0) == (test.opcode == Op.JZ)) test.operand else pc + 4
        steps += 2
        pausedAtBreakpoint = false
        return true
    }

    // Run-only shortcut for local updates and loop tests. On any potential fault,
    // execute normally so the failing instruction and partial stack remain observable.
    private fun tryLocalSequence(left: Int): Boolean {
        if (cancelled || pc > code.size - 6 || stepLimit - steps < 3 || sp == stackCapacity) return false
        val second = fetch(pc + 2)
        val arg = second.operand
        if (second.opcode in Op.ADDI..Op.MULI) {
            val store = fetch(pc + 4)
            if (store.opcode != Op.STORE || store.operand !in locals.indices) return false
            locals[store.operand] = immediate(second.opcode, left, arg)
            localRefs?.clear(store.operand)
            pc += 6
            stackPeak = maxOf(stackPeak, sp + 1)
            steps += 3
            pausedAtBreakpoint = false
            return true
        }
        if (stackCapacity - sp < 2) return false
        val right = when (second.opcode) {
            Op.PUSH -> arg
            Op.LOAD -> if (arg in locals.indices) locals[arg] else return false
            else -> return false
        }
        val third = fetch(pc + 4)
        val op = third.opcode
        if (op in Op.JEQ..Op.JGE) {
            if (!code.validated) return false
            pc = if (compareJump(op, left, right)) third.operand else pc + 6
            stackPeak = maxOf(stackPeak, sp + 2)
            steps += 3
            pausedAtBreakpoint = false
            return true
        }
        if (pc > code.size - 8 || stepLimit - steps < 4) return false
        val last = fetch(pc + 6)
        val end = last.opcode
        if (end != Op.STORE && end != Op.JZ) return false
        val target = last.operand
        if (end == Op.STORE) {
            if (target !in locals.indices) return false
            locals[target] = when (op) {
                Op.ADD -> left + right
                Op.SUB -> left - right
                Op.MUL -> left * right
                Op.AND -> left and right
                Op.OR -> left or right
                Op.XOR -> left xor right
                Op.SHL -> left shl right
                Op.SHR -> left shr right
                Op.USHR -> left ushr right
                else -> return false
            }
            localRefs?.clear(target)
            pc += 8
            // Only look ahead in validated, fixed-width storage. Preserve a stop after STORE.
            if (pc < code.size && stepLimit - steps >= 5 && !cancelled &&
                (decoded != null || (code.validated && code.encodedSize == null))) {
                val jump = fetch(pc)
                if (jump.opcode == Op.JMP) {
                    pc = jump.operand
                    steps++
                }
            }
        } else {
            if (!code.validated) return false
            val condition = when (op) {
                Op.LT -> left < right
                Op.LE -> left <= right
                Op.GT -> left > right
                Op.GE -> left >= right
                Op.EQ -> left == right
                Op.NE -> left != right
                else -> return false
            }
            pc = if (condition) pc + 8 else target
        }
        stackPeak = maxOf(stackPeak, sp + 2)
        steps += 4
        pausedAtBreakpoint = false
        return true
    }

    private fun executeObserved(visited: BooleanArray? = null) {
        timer?.checkTime(steps)
        if (visited != null && !cancelled && (unlimited || steps < stepLimit)) visited[pc / 2] = true
        execute(batch = false)
    }

    private fun execute(batch: Boolean) {
        check(!cancelled) { "Execution cancelled" }
        if (!unlimited && steps >= stepLimit) throw VmLimitExceeded(
            "steps limit", "--max-steps", "steps", "instructions", steps, 1, stepLimit
        )
        check(pc in 0 until code.size) { "pc($pc) out of range(codeSize: ${code.size})" }
        val instruction = fetch(pc)
        val rawCode = instruction.opcode
        val operand = instruction.operand
        if (!code.validated) VmCode.fromCode(rawCode)?.checkOperand(operand, pc, code.size)
        // Keep common loop instructions in a small dispatch shared by run and debug.
        var nextPc = pc + 2
        when (rawCode) {
            Op.PUSH -> push(operand)
            Op.NULL_REF -> push(0)
            Op.DUP -> {
                if (batch && tryDuplicateTest()) return
                push(peek(), stackRefs?.get(sp - 1) == true)
            }
            Op.LOAD -> {
                val value = locals[localIndex(operand, rawCode)]
                if (batch && tryLocalSequence(value)) return
                push(value, localRefs?.get(operand) == true)
            }
            Op.INC, Op.DEC -> {
                val slot = localIndex(operand, rawCode)
                locals[slot] += if (rawCode == Op.INC) 1 else -1
                localRefs?.clear(slot)
            }
            Op.STORE -> {
                locals[localIndex(operand, rawCode)] = pop()
                localRefs?.set(operand, stackRefs!![sp])
            }
            Op.GETFIELD -> {
                val handle = peek()
                stack[sp - 1] = heap.get(handle, operand)
                stackRefs?.set(sp - 1, heap.isReference(handle, operand))
            }
            Op.SETFIELD -> {
                heap.set(peek(1), operand, peek(), stackRefs?.get(sp - 1) == true)
                sp -= 2
            }
            Op.AGET -> {
                val handle = peek(1)
                val index = peek()
                stack[sp - 2] = heap.get(handle, index)
                stackRefs?.set(sp - 2, heap.isReference(handle, index))
                sp--
            }
            Op.ASET -> {
                heap.set(peek(2), peek(1), peek(), stackRefs?.get(sp - 1) == true)
                sp -= 3
            }
            in Op.ADDI..Op.MULI -> {
                val left = peek()
                stack[sp - 1] = immediate(rawCode, left, operand)
                stackRefs?.clear(sp - 1)
            }
            Op.ADD -> binary { a, b -> a + b }
            Op.SUB -> binary { a, b -> a - b }
            Op.JMP -> nextPc = operand
            Op.JZ -> if (pop() == 0) nextPc = operand
            Op.JNZ -> if (pop() != 0) nextPc = operand
            in Op.JEQ..Op.JGE -> {
                val index = binaryIndex()
                if (compareJump(rawCode, stack[index], stack[index + 1])) nextPc = operand
                sp = index
            }
            else -> nextPc = executeOther(rawCode, operand, nextPc)
        }
        pc = nextPc
        if (steps < Long.MAX_VALUE) steps++
        pausedAtBreakpoint = false
    }

    private fun executeOther(rawCode: Int, operand: Int, fallthrough: Int): Int {
        var nextPc = fallthrough
        when (rawCode) {
            Op.DROP -> pop()
            Op.ASSERT -> {
                check(peek() != 0) { "Assertion failed at pc=$pc" }
                sp--
            }
            Op.ASSERT_EQ, Op.ASSERT_NE, Op.ASSERT_ARRAY_EQ -> {
                val expected = peek(1)
                val actual = peek()
                when (rawCode) {
                    Op.ASSERT_EQ -> check(expected == actual) { "Expected $expected, got $actual" }
                    Op.ASSERT_NE -> check(expected != actual) { "Expected a value different from $expected, got $actual" }
                    else -> heap.assertArrayEq(expected, actual)
                }
                sp -= 2
            }
            Op.DUP2 -> duplicate(2, 0)
            Op.DUP_X1 -> duplicate(1, 1)
            Op.DUP_X2 -> duplicate(1, 2)
            Op.DUP2_X1 -> duplicate(2, 1)
            Op.DUP2_X2 -> duplicate(2, 2)
            Op.POP2 -> sp = binaryIndex()
            Op.SWAP -> {
                val index = binaryIndex()
                stackRefs?.let {
                    val ref = it[index]
                    it[index] = it[index + 1]
                    it[index + 1] = ref
                }
                val top = stack[index + 1]
                stack[index + 1] = stack[index]
                stack[index] = top
            }
            Op.GLOAD -> push(globals[operand], globalRefs?.get(operand) == true)
            Op.GSTORE -> {
                globals[operand] = pop()
                globalRefs?.set(operand, stackRefs!![sp])
            }
            Op.FRAME -> {
                if (operand > locals.size) {
                    expandFrame(operand)
                }
            }
            Op.MANAGE -> manage()
            Op.CLEAR -> localRefs?.let { if (operand < it.length()) it.clear(operand, it.length()) }
            Op.I2TEXT, Op.B2TEXT, Op.L2TEXT, Op.F2TEXT -> {
                val value = peek()
                val text = when (rawCode) {
                    Op.I2TEXT -> value.toString()
                    Op.B2TEXT -> (value != 0).toString()
                    Op.L2TEXT -> heap.unbox(value).toString()
                    else -> Float.fromBits(value).toString()
                }
                stack[sp - 1] = heap.fromText(text)
                stackRefs?.set(sp - 1)
            }
            Op.SLICE -> {
                val depth = operand - 1
                val handle = peek(depth)
                val end = if (operand == 3) peek() else heap.array(handle).size
                val result = heap.slice(handle, peek(depth - 1), end)
                sp -= depth
                stack[sp - 1] = result
                stackRefs?.set(sp - 1)
            }
            Op.CONCAT -> {
                binary(heap::concat)
                stackRefs?.set(sp - 1)
            }
            Op.TEXT_EQ -> binary { a, b ->
                // READLN uses zero for EOF, distinct from a valid empty string.
                if (a == 0 || b == 0) {
                    if (a == b) 1 else 0
                } else if (heap.array(a).contentEquals(heap.array(b))) 1 else 0
            }
            Op.ENTER -> enter(operand)
            Op.ALLOC -> {
                val length = peek()
                stack[sp - 1] = heap.allocate(length)
                stackRefs?.set(sp - 1)
            }
            Op.FREE -> {
                heap.free(peek())
                sp--
            }
            Op.LEN -> {
                val handle = peek()
                stack[sp - 1] = heap.array(handle).size
                stackRefs?.clear(sp - 1)
            }
            Op.ARGC -> push(environment.arguments.size)
            Op.ARG -> {
                val index = peek()
                val args = environment.arguments
                require(index in args.indices) { "Argument index $index outside count ${args.size}" }
                stack[sp - 1] = heap.fromText(args[index])
                stackRefs?.set(sp - 1)
            }
            Op.READLN -> readLine()
            Op.WRITELN, Op.PRINT -> {
                val value = peek()
                environment.writeLine(if (rawCode == Op.PRINT) value.toString() else heap.asText(value))
                sp--
            }
            Op.NEG -> stack[sp - 1] = -peek()
            Op.I2B -> stack[sp - 1] = peek().toByte().toInt()
            Op.I2C -> stack[sp - 1] = peek() and 0xffff
            Op.I2S -> stack[sp - 1] = peek().toShort().toInt()
            Op.I2F -> stack[sp - 1] = peek().toFloat().toRawBits()
            Op.F2I -> stack[sp - 1] = Float.fromBits(peek()).toInt()
            Op.FNEG -> stack[sp - 1] = peek() xor Int.MIN_VALUE
            Op.INVOKE -> {
                val target = heap.get(peek(operand), 0)
                val targetInstruction = if (target in 0 until code.size && target % 2 == 0) fetch(target) else null
                require(targetInstruction != null &&
                    targetInstruction.opcode == Op.ENTER && targetInstruction.operand == operand + 1) {
                    "Invalid closure at pc=$pc"
                }
                call(target, nextPc)
                nextPc = target
            }
            Op.LSHL, Op.LSHR, Op.LUSHR -> {
                binary { left, shift ->
                    val value = heap.unbox(left)
                    heap.box(when (rawCode) {
                        Op.LSHL -> value shl shift
                        Op.LSHR -> value shr shift
                        else -> value ushr shift
                    })
                }
                stackRefs?.set(sp - 1)
            }
            Op.LAND, Op.LOR, Op.LXOR, Op.LBOX, Op.LADD, Op.LSUB, Op.LMUL, Op.LDIV, Op.LREM -> {
                binary { left, right ->
                    if (rawCode == Op.LBOX) {
                        heap.box((left.toLong() shl 32) or (right.toLong() and 0xffffffffL))
                    } else {
                        val a = heap.unbox(left)
                        val b = heap.unbox(right)
                        heap.box(when (rawCode) {
                            Op.LAND -> a and b
                            Op.LOR -> a or b
                            Op.LXOR -> a xor b
                            Op.LADD -> a + b
                            Op.LSUB -> a - b
                            Op.LMUL -> a * b
                            Op.LDIV -> a / b
                            else -> a % b
                        })
                    }
                }
                stackRefs?.set(sp - 1)
            }
            Op.LCMP -> binary { a, b -> heap.unbox(a).compareTo(heap.unbox(b)) }
            Op.I2L, Op.F2L, Op.LNOT, Op.LNEG -> {
                val value = peek()
                stack[sp - 1] = heap.box(when (rawCode) {
                    Op.LNOT -> heap.unbox(value).inv()
                    Op.I2L -> value.toLong()
                    Op.F2L -> Float.fromBits(value).toLong()
                    else -> -heap.unbox(value)
                })
                stackRefs?.set(sp - 1)
            }
            Op.L2I, Op.L2F -> {
                val value = heap.unbox(peek())
                stack[sp - 1] = if (rawCode == Op.L2I) value.toInt() else value.toFloat().toRawBits()
                stackRefs?.clear(sp - 1)
            }
            Op.LPRINT, Op.FPRINT -> {
                environment.writeLine(if (rawCode == Op.LPRINT) heap.unbox(peek()).toString() else Float.fromBits(peek()).toString())
                sp--
            }
            Op.FADD -> binary { a, b -> (Float.fromBits(a) + Float.fromBits(b)).toRawBits() }
            Op.FSUB -> binary { a, b -> (Float.fromBits(a) - Float.fromBits(b)).toRawBits() }
            Op.FMUL -> binary { a, b -> (Float.fromBits(a) * Float.fromBits(b)).toRawBits() }
            Op.FDIV -> binary { a, b -> (Float.fromBits(a) / Float.fromBits(b)).toRawBits() }
            Op.FREM -> binary { a, b -> (Float.fromBits(a) % Float.fromBits(b)).toRawBits() }
            Op.FCMPL, Op.FCMPG -> binary { a, b ->
                val x = Float.fromBits(a)
                val y = Float.fromBits(b)
                when {
                    x == y -> 0
                    x < y -> -1
                    x > y -> 1
                    rawCode == Op.FCMPL -> -1
                    else -> 1
                }
            }
            Op.NOT -> stack[sp - 1] = peek().inv()
            Op.MUL -> binary { a, b -> a * b }
            Op.AND -> binary { a, b -> a and b }
            Op.OR -> binary { a, b -> a or b }
            Op.XOR -> binary { a, b -> a xor b }
            Op.SHL -> binary { a, b -> a shl b }
            Op.SHR -> binary { a, b -> a shr b }
            Op.USHR -> binary { a, b -> a ushr b }
            Op.EQ -> binary { a, b -> if (a == b) 1 else 0 }
            Op.NE -> binary { a, b -> if (a != b) 1 else 0 }
            Op.LT -> binary { a, b -> if (a < b) 1 else 0 }
            Op.LE -> binary { a, b -> if (a <= b) 1 else 0 }
            Op.GT -> binary { a, b -> if (a > b) 1 else 0 }
            Op.GE -> binary { a, b -> if (a >= b) 1 else 0 }
            Op.DIV -> binary { a, b -> divide(a, b, pc, false) }
            Op.MOD -> binary { a, b -> divide(a, b, pc, true) }
            Op.CALL -> {
                call(operand, nextPc)
                nextPc = operand
            }
            Op.RET -> {
                if (depth == 0) {
                    result = pop()
                    if (stackRefs != null) heap.clear()
                    nextPc = pc
                } else {
                    nextPc = returnToCaller()
                }
            }
            else -> throw Exception("unknown vmCode 0x%02X at %d".format(rawCode, pc))
        }

        if (stackRefs != null && (rawCode == Op.NOT || rawCode in Op.NEG..Op.FNEG)) stackRefs?.clear(sp - 1)
        return nextPc
    }
}
