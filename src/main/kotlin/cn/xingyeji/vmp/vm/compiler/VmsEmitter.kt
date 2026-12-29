package cn.xingyeji.vmp.vm.compiler

import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmFunction
import cn.xingyeji.vmp.vm.model.VmLocal
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.model.evaluateBinary
import cn.xingyeji.vmp.vm.source.Token
import cn.xingyeji.vmp.vm.source.VmsLibrary

/** Only VMS source passes through this emitter. Hand-written assembly retains its exact addresses. */
internal class VmsEmitter(private val optimize: Boolean, private val debug: Boolean) {
    private class Instruction(
        var source: Token, val op: VmCode, var arg: Int = 0, val target: String? = null,
        val tailArity: Int = -1
    )

    private data class Scope(val name: String, val slot: Int, val first: Int, val end: Int)
    private val scopes = mutableListOf<Scope>()

    fun endLocal(name: String, slot: Int, first: Int) {
        if (first < size) scopes += Scope(name, slot, first, size)
    }

    private val instructions = ArrayList<Instruction>()
    private val labels = mutableMapOf<String, Int>()
    private val functions = mutableListOf<VmFunction>()
    private val loopCalls = mutableListOf<Int>()
    private val sharedEntries = mutableMapOf<Int, Int>()

    // A late named entry branches into an earlier body. Retain its ENTER and
    // symbol too, so optimized archives never begin with an orphaned body.
    fun shareBody(owner: String) {
        sharedEntries[size] = labels.getValue(owner)
    }

    // Keep instruction indices until dead code and redundant frame setup have been removed.
    fun function(
        name: String, start: Int, kind: VmFunction.Kind, parameters: List<String?>, result: String?, slots: Int
    ) {
        val types = java.util.Collections.unmodifiableList(parameters.toList())
        functions += VmFunction(name, start, kind, types, result, slots)
    }

    // Called after emitting a single-entry function. A nested closure has its own
    // frame and return sites, so leave functions containing closures alone.
    fun lowerTailCalls(name: String, start: Int, arity: Int) {
        if (!optimize || debug || (functions.lastOrNull()?.entryPc ?: -1) >= start) return
        for (i in start + 1 until size - 1) {
            val call = instructions[i]
            if (call.op != VmCode.CALL || call.target != name) continue
            val next = instructions[i + 1]
            val returns = next.op == VmCode.RET || next.op == VmCode.JMP &&
                labels[next.target]?.let { instructions.getOrNull(it)?.op } == VmCode.RET
            if (!returns) continue
            val body = "@body$start"
            labels[body] = start + 1 // Skip ENTER but retain FRAME for wide locals.
            instructions[i] = Instruction(call.source, VmCode.JMP, target = body, tailArity = arity)
        }
    }

    private val constants = arrayOfNulls<Int>(VmCode.LOCAL_LIMIT)
    private var trackedSlots = 0
    private var blockStart = 0
    val size get() = instructions.size

    fun setFrame(index: Int, slots: Int) {
        check(instructions[index].op == VmCode.FRAME)
        instructions[index].arg = slots
    }

    fun setSource(index: Int, source: Token) {
        instructions[index].source = source
    }

    // Array elements are parsed once, in evaluation order. ALLOC protects the placeholder from folding.
    fun setArrayLength(index: Int, length: Int) {
        check(instructions[index].op == VmCode.PUSH && instructions[index + 1].op == VmCode.ALLOC)
        instructions[index].arg = length
    }

    // Only structured, forward-only joins have all predecessors known at label time.
    // Loops, function entries and arbitrary labels must discard local facts.
    private val forward = mutableMapOf<String, Array<Int?>?>()
    private val loopExits = mutableMapOf<String, Array<Int?>>()
    private var fallsThrough = true

    fun forwardTarget(name: String): String {
        if (optimize) forward[name] = null
        return name
    }

    private fun mergeIncoming(name: String) {
        val incoming = forward[name]
        if (incoming == null) {
            forward[name] = constants.copyOf(trackedSlots)
        } else {
            for (i in incoming.indices) {
                if (incoming[i] != constants[i]) incoming[i] = null
            }
        }
    }

    private fun forgetFrom(slot: Int) {
        if (slot < trackedSlots) {
            constants.fill(null, slot, trackedSlots)
            trackedSlots = slot
        }
    }

    // A back edge may update any mutable binding, including compiler-generated
    // cursors. Retain only constants the caller knows cannot change in this loop.
    fun loopHeader(name: String, exit: String, invariant: (Int) -> Boolean) {
        check(labels.put(name, size) == null)
        blockStart = size
        for (i in 0 until trackedSlots) {
            if (constants[i] != null && !invariant(i)) constants[i] = null
        }
        if (trackedSlots > 0) loopExits[exit] = constants.copyOf(trackedSlots)
        fallsThrough = true
    }

    fun label(name: String) {
        check(labels.put(name, size) == null)
        blockStart = size
        val incoming = if (optimize && name in forward) {
            if (fallsThrough) mergeIncoming(name)
            forward.remove(name)
        } else loopExits.remove(name)
        forgetFrom(0)
        if (incoming != null) {
            incoming.copyInto(constants)
            trackedSlots = incoming.size
        }
        fallsThrough = true
    }

    private fun topConstant(): Int? =
        if (size > blockStart && instructions.last().op == VmCode.PUSH) instructions.last().arg else null

    fun branch(token: Token, op: VmCode, target: String, inLoop: Boolean = false) {
        var actual = op
        // Test the original value directly, preserving calls and potential faults.
        if (optimize && op == VmCode.JZ && size - blockStart >= 2) {
            val comparison = instructions.last().op
            val rhs = instructions[size - 2]
            if (comparison == VmCode.EQ || comparison == VmCode.NE) {
                // NULL_REF compares as zero. Only commute it past a single independent producer.
                val zero = when {
                    rhs.op == VmCode.NULL_REF || (rhs.op == VmCode.PUSH && rhs.arg == 0) -> size - 2
                    size - blockStart >= 3 && instructions[size - 3].op == VmCode.NULL_REF &&
                        (rhs.op == VmCode.LOAD || rhs.op == VmCode.READLN) -> size - 3
                    else -> -1
                }
                if (zero >= 0) {
                    if (comparison == VmCode.EQ) actual = VmCode.JNZ
                    instructions.removeAt(size - 1)
                    instructions.removeAt(zero)
                }
            }
        }
        // JZ follows the false edge. Do not fold a comparison across a label.
        if (optimize && actual == VmCode.JZ && size > blockStart) {
            actual = when (instructions.last().op) {
                VmCode.EQ -> VmCode.JNE
                VmCode.NE -> VmCode.JEQ
                VmCode.LT -> VmCode.JGE
                VmCode.LE -> VmCode.JGT
                VmCode.GT -> VmCode.JLE
                VmCode.GE -> VmCode.JLT
                else -> actual
            }
            if (actual.isComparisonBranch) instructions.removeAt(size - 1)
        }
        val condition = if (optimize && (actual == VmCode.JZ || actual == VmCode.JNZ)) topConstant() else null
        if (condition != null) {
            instructions.removeAt(size - 1)
            if ((condition == 0) != (actual == VmCode.JZ)) return
            actual = VmCode.JMP
        }
        if (inLoop && optimize && !debug && op == VmCode.CALL) loopCalls += size
        if (optimize && fallsThrough && target in forward) mergeIncoming(target)
        instructions += Instruction(token, actual, target = target)
        // XYJ calls enter a separate frame. Local integers survive calls, but folding
        // stack operands across a call or a branch would skip evaluation.
        blockStart = size
        if (actual == VmCode.JMP) fallsThrough = false
    }

    // Only assignments to existing bindings can disappear. Initial stores establish
    // the debugger's scope and must overwrite any previous occupant of the slot.
    fun assign(token: Token, op: VmCode, slot: Int) {
        if (optimize && op == VmCode.STORE && size > blockStart) {
            val value = instructions.last()
            val sameLocal = value.op == VmCode.LOAD && value.arg == slot
            val sameConstant = value.op == VmCode.PUSH && value.arg == constants[slot]
            if (sameLocal || sameConstant) {
                instructions.removeAt(size - 1)
                return
            }
        }
        emit(token, op, slot)
    }

    fun emit(token: Token, op: VmCode, arg: Int = 0) {
        if (optimize) {
            when (op) {
                VmCode.RET -> fallsThrough = false
                VmCode.CLEAR -> forgetFrom(arg)
                VmCode.LOAD -> constants[arg]?.let {
                    instructions += Instruction(token, VmCode.PUSH, it)
                    return
                }
                VmCode.STORE -> {
                    constants[arg] = topConstant()
                    trackedSlots = maxOf(trackedSlots, arg + 1)
                    if (foldLocalUpdate(token, arg)) return
                }
                VmCode.I2B, VmCode.I2S, VmCode.I2C -> {
                    topConstant()?.let {
                        instructions.last().arg = when (op) {
                            VmCode.I2B -> it.toByte().toInt()
                            VmCode.I2S -> it.toShort().toInt()
                            else -> it and 0xffff
                        }
                        return
                    }
                    if (size > blockStart && instructions.last().op == op) return
                }
                VmCode.NEG -> topConstant()?.let {
                    instructions.last().arg = -it
                    return
                }
                VmCode.NOT -> topConstant()?.let {
                    instructions.last().arg = it.inv()
                    return
                }
                VmCode.ADD, VmCode.SUB, VmCode.MUL, VmCode.DIV, VmCode.MOD,
                VmCode.AND, VmCode.OR, VmCode.XOR, VmCode.SHL, VmCode.SHR, VmCode.USHR,
                VmCode.EQ, VmCode.NE, VmCode.LT, VmCode.LE, VmCode.GT, VmCode.GE ->
                    if (foldBinary(token, op)) return
                else -> Unit
            }
        }
        instructions += Instruction(token, op, arg)
    }

    // Only combine a complete update within one basic block. Labels may enter at blockStart.
    private fun foldLocalUpdate(token: Token, slot: Int): Boolean {
        if (size - blockStart < 2) return false
        val first = size - 2
        val load = instructions[first]
        if (load.op != VmCode.LOAD || load.arg != slot) return false
        val operation = instructions.last()
        val delta = when (operation.op) {
            VmCode.ADDI -> operation.arg
            VmCode.SUBI -> -operation.arg
            else -> return false
        }
        val update = when (delta) {
            1 -> VmCode.INC
            -1 -> VmCode.DEC
            else -> return false
        }
        instructions[first] = Instruction(token, update, slot)
        instructions.removeAt(size - 1)
        return true
    }

    private fun foldBinary(token: Token, op: VmCode): Boolean {
        val rhs = topConstant() ?: return false
        // Keep faults at their original source location, including in short-circuited expressions.
        if (rhs == 0 && (op == VmCode.DIV || op == VmCode.MOD)) return false
        val left = if (size - blockStart >= 2) instructions[size - 2] else null
        if (left?.op == VmCode.PUSH) {
            left.arg = evaluateBinary(op, left.arg, rhs, 0)
            left.source = token
        } else {
            if (op == VmCode.AND && rhs == 0xffff) {
                instructions.removeAt(size - 1)
                emit(token, VmCode.I2C)
                return true
            }
            // (x << k) >> k sign-extends the low 8 or 16 bits. Both shifts
            // must be literal and inside the same block, and SHR must be signed.
            if (op == VmCode.SHR && left?.op == VmCode.SHL && size - blockStart >= 3) {
                val shift = instructions[size - 3]
                val bits = rhs and 31
                if (shift.op == VmCode.PUSH && (shift.arg and 31) == bits && (bits == 24 || bits == 16)) {
                    repeat(3) { instructions.removeAt(size - 1) }
                    emit(token, if (bits == 24) VmCode.I2B else VmCode.I2S)
                    return true
                }
            }
            // Removing the RHS and operation must never discard evaluation of the LHS.
            val identity = when (op) {
                VmCode.ADD, VmCode.SUB, VmCode.OR, VmCode.XOR -> rhs == 0
                VmCode.MUL, VmCode.DIV -> rhs == 1
                VmCode.AND -> rhs == -1
                VmCode.SHL, VmCode.SHR, VmCode.USHR -> (rhs and 31) == 0
                else -> false
            }
            if (!identity && !foldComparison(left, op, rhs)) {
                val immediate = when (op) {
                    VmCode.ADD -> VmCode.ADDI
                    VmCode.SUB -> VmCode.SUBI
                    VmCode.MUL -> VmCode.MULI
                    else -> return false
                }
                instructions[size - 1] = Instruction(token, immediate, rhs)
                return true
            }
        }
        instructions.removeAt(size - 1)
        return true
    }

    // Comparison results are always 0 or 1. This also handles !(a < b) and !!x.
    private fun foldComparison(left: Instruction?, op: VmCode, rhs: Int): Boolean {
        if (left == null || rhs !in 0..1 || (op != VmCode.EQ && op != VmCode.NE)) return false
        val inverse = when (left.op) {
            VmCode.LT -> VmCode.GE
            VmCode.LE -> VmCode.GT
            VmCode.GT -> VmCode.LE
            VmCode.GE -> VmCode.LT
            VmCode.EQ -> VmCode.NE
            VmCode.NE -> VmCode.EQ
            else -> return false
        }
        val negate = if (op == VmCode.EQ) rhs == 0 else rhs == 1
        if (negate) instructions[size - 2] = Instruction(left.source, inverse)
        return true
    }

    // A conditional branch with identical successors still consumes a value. Discard only
    // simple, non-throwing tests; a call or a division must still execute.
    private fun discardTest(index: Int, live: BooleanArray, targets: Set<Int>) {
        var first = index
        val pair = instructions[index].op.isComparisonBranch
        var needed = if (pair) 2 else 1
        while (needed > 0 && first > 0 && first !in targets && live[first - 1]) {
            val value = instructions[first - 1]
            when (value.op) {
                VmCode.PUSH, VmCode.LOAD, VmCode.GLOAD -> needed--
                VmCode.EQ, VmCode.NE, VmCode.LT, VmCode.LE, VmCode.GT, VmCode.GE -> needed++
                else -> break
            }
            first--
        }
        if (needed == 0) {
            live.fill(false, first, index + 1)
        } else {
            instructions[index] = Instruction(instructions[index].source, if (pair) VmCode.POP2 else VmCode.DROP)
        }
    }

    // Walk straight-line regions backwards. Unknown successors can read any slot.
    // Removing a write on a managed heap could keep an old reference alive.
    private fun discardDeadStores(live: BooleanArray, targets: Set<Int>) {
        val dead = java.util.BitSet(VmCode.LOCAL_LIMIT)
        for (i in instructions.indices.reversed()) {
            if (!live[i]) continue
            val ins = instructions[i]
            when (ins.op) {
                VmCode.RET -> dead.set(0, VmCode.LOCAL_LIMIT)
                VmCode.JMP, VmCode.ENTER -> dead.clear()
                in VmCode.JEQ..VmCode.JGE, VmCode.JZ, VmCode.JNZ -> dead.clear()
                VmCode.LOAD, VmCode.INC, VmCode.DEC -> dead.clear(ins.arg)
                VmCode.STORE -> {
                    if (dead[ins.arg] && i > 0 && live[i - 1] && i !in targets) {
                        val value = instructions[i - 1]
                        if (value.op == VmCode.PUSH && value.target == null) {
                            live[i - 1] = false
                            live[i] = false
                        }
                    }
                    dead.set(ins.arg)
                }
                else -> Unit
            }
        }
    }

    // The evaluated argument is already on the stack. Only copy one or two
    // non-throwing integer operations with literal right operands. No new slots,
    // extra argument evaluations, nested calls or relocations are needed.
    private fun inlineLoopCalls(): Map<Int, List<Instruction>> {
        if (loopCalls.isEmpty()) return emptyMap()
        val bodies = mutableMapOf<Int, List<Instruction>>()
        for (site in loopCalls) {
            if (instructions[site].op != VmCode.CALL) continue
            val entry = instructions[site].arg
            val enter = instructions[entry]
            if (enter.op != VmCode.ENTER || enter.arg != 1) continue
            val frame = instructions.getOrNull(entry + 1) ?: continue
            if (frame.op != VmCode.FRAME || frame.arg != 1) continue
            val load = instructions.getOrNull(entry + 2) ?: continue
            if (load.op != VmCode.LOAD || load.arg != 0) continue
            val first = entry + 3
            var end = first
            for (operation in 1..2) {
                val ins = instructions.getOrNull(end) ?: break
                if (ins.op.isImmediateArithmetic || ins.op == VmCode.I2B || ins.op == VmCode.I2C || ins.op == VmCode.I2S) {
                    end++
                } else {
                    if (ins.op != VmCode.PUSH || ins.target != null) break
                    when (instructions.getOrNull(end + 1)?.op) {
                        VmCode.AND, VmCode.OR, VmCode.XOR, VmCode.SHL, VmCode.SHR, VmCode.USHR -> end += 2
                        else -> break
                    }
                }
                if (instructions.getOrNull(end)?.op == VmCode.RET) {
                    bodies[site] = instructions.subList(first, end)
                    break
                }
            }
        }
        return bodies
    }

    private fun reachable(roots: List<Int>, inlined: Map<Int, List<Instruction>>): BooleanArray {
        val live = BooleanArray(size)
        val pending = IntArray(size)
        var count = 0
        fun visit(index: Int) {
            if (!live[index]) {
                live[index] = true
                pending[count++] = index
            }
        }
        // O0 keeps every user instruction, including uncalled functions. Link only the
        // bundled routines they reference: an unrelated higher-order helper may
        // otherwise introduce INVOKE arities with no corresponding closure.
        if (!optimize) {
            for (i in instructions.indices) {
                if (instructions[i].source.file !in VmsLibrary.modules) visit(i)
            }
        }
        for (root in roots) visit(root)
        while (count > 0) {
            val index = pending[--count]
            if (sharedEntries.isNotEmpty()) sharedEntries[index]?.let(::visit)
            val ins = instructions[index]
            if (ins.target != null && (ins.op != VmCode.CALL || index !in inlined)) visit(ins.arg)
            if (ins.op != VmCode.RET && ins.op != VmCode.JMP && index + 1 < size) visit(index + 1)
        }
        return live
    }

    fun build(
        entries: Map<String, Int>, globals: Map<String, Int>, namedConstants: Map<String, Int>,
        roots: List<Int> = listOf(0)
    ): VmAssembly {
        // Resolve in instruction units first. Assign word addresses only after compaction.
        for (ins in instructions) if (ins.target != null) ins.arg = labels.getValue(ins.target)
        if (optimize) {
            // Resolve forward chains in reverse order, in one bounded pass even for cycles.
            // CALL and address literals must continue to point at their original entries.
            for (i in instructions.indices.reversed()) {
                val ins = instructions[i]
                if (!ins.op.isConditionalBranch && ins.op != VmCode.JMP) continue
                val target = instructions.getOrNull(ins.arg) ?: continue
                if (target.op == VmCode.JMP && target.tailArity < 0) ins.arg = target.arg
            }
        }
        val inlined = inlineLoopCalls()
        val live = reachable(roots, inlined)
        val liveLabels = entries.filterValues { live[it] }
        val liveFunctions = functions.filter { live[it.entryPc] }
        val managed = instructions.indices.any { i ->
            live[i] && when (instructions[i].op) {
                VmCode.LBOX, VmCode.I2L, VmCode.F2L, VmCode.ALLOC, VmCode.ARG, VmCode.READLN, VmCode.CONCAT,
                VmCode.SLICE,
                VmCode.I2TEXT, VmCode.B2TEXT, VmCode.L2TEXT, VmCode.F2TEXT -> true
                else -> false
            }
        }
        val address = IntArray(size + 1) // A scope may end just past the final instruction.
        val targets by lazy(LazyThreadSafetyMode.NONE) { labels.values.toSet() }
        if (optimize && !debug && !managed) discardDeadStores(live, targets)
        var words = 0
        for (i in instructions.indices.reversed()) {
            val ins = instructions[i]
            if (ins.op == VmCode.FRAME && ins.arg <= VmCode.MIN_LOCALS) live[i] = false
            if (!managed && (ins.op == VmCode.MANAGE || ins.op == VmCode.CLEAR)) live[i] = false
            if (optimize && live[i] && ins.tailArity < 0 && ins.arg > i && ins.target != null && address[ins.arg] == words) {
                if (ins.op == VmCode.JMP) live[i] = false
                else if (ins.op.isConditionalBranch) discardTest(i, live, targets)
            }
            if (live[i]) {
                val count = when {
                    ins.tailArity >= 0 -> ins.tailArity + 1 + (if (managed) 1 else 0)
                    ins.op == VmCode.CALL -> inlined[i]?.size ?: 1
                    else -> 1
                }
                words += 2 * count
            }
            address[i] = words
        }
        val lines = ArrayList<Int>(words / 2)
        val files = ArrayList<String?>(words / 2)
        val program = VmProgram.generate(words) { code ->
            var pc = 0
            fun write(ins: Instruction) {
                code[pc++] = ins.op.code
                code[pc++] = if (ins.target == null) ins.arg else words - address[ins.arg]
                lines += ins.source.line
                files += ins.source.file
            }
            for (i in instructions.indices) {
                if (!live[i]) continue
                val ins = instructions[i]
                if (ins.tailArity >= 0) {
                    // Arguments are already on the stack in evaluation order. Drop old
                    // local roots, then transfer values and reference tags in reverse.
                    if (managed) write(Instruction(ins.source, VmCode.CLEAR))
                    for (slot in ins.tailArity - 1 downTo 0) write(Instruction(ins.source, VmCode.STORE, slot))
                }
                val body = if (ins.op == VmCode.CALL) inlined[i] else null
                if (body == null) write(ins) else for (part in body) write(part)
            }
        }
        val locals = scopes.mapNotNull { scope ->
            val from = words - address[scope.first]
            val until = words - address[scope.end]
            if (from >= until) null else VmLocal(scope.name, scope.slot, from, until)
        }.sortedWith(compareBy<VmLocal> { it.fromPc }.thenByDescending { it.untilPc }.thenBy { it.slot }) // Innermost shadowed binding comes last.
        val table = liveFunctions.map { it.copy(entryPc = words - address[it.entryPc]) }.sortedBy { it.entryPc }
        return VmAssembly(program.withFunctions(table), liveLabels.mapValues { words - address[it.value] }, lines, files,
            globals, namedConstants, locals)
    }
}
