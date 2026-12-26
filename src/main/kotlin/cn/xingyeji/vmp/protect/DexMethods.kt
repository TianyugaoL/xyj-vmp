package cn.xingyeji.vmp.protect

import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.Opcode.*
import org.jf.dexlib2.dexbacked.DexBackedDexFile
import org.jf.dexlib2.iface.Method
import org.jf.dexlib2.iface.ClassDef
import org.jf.dexlib2.iface.instruction.*
import org.jf.dexlib2.iface.instruction.formats.Instruction31t
import org.jf.dexlib2.iface.reference.MethodReference
import org.jf.dexlib2.iface.reference.TypeReference
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.instruction.*
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.jf.dexlib2.immutable.reference.ImmutableStringReference
import org.jf.dexlib2.immutable.reference.ImmutableTypeReference
import org.jf.dexlib2.writer.io.MemoryDataStore
import org.jf.dexlib2.writer.pool.DexPool
import java.io.File
import java.io.OutputStream

internal object DexMethods {
    private const val RUNTIME = "L${MethodProtection.RUNTIME};"

    private fun readDex(file: File): DexBackedDexFile {
        val version = file.inputStream().use { String(it.readNBytes(7), Charsets.US_ASCII).takeLast(3) }
        require(version in setOf("035", "037", "038", "039")) { "Unsupported DEX version for VMP: $version" }
        val dex = DexBackedDexFile(null, file.readBytes())
        require(dex.classes.none { it.type == RUNTIME }) { "VMP runtime already present" }
        return dex
    }

    private fun MethodReference.target(): MethodTarget {
        val desc = parameterTypes.joinToString("", "(", ")$returnType")
        return MethodTarget(definingClass.removeSurrounding("L", ";"), name, desc)
    }

    // D8 desugars a lambda into a synthetic class that forwards to a static implementation.
    private fun resolve(target: MethodTarget, classes: Map<String, ClassDef>): MethodTarget {
        val factory = classes["L${target.owner};"]?.methods?.singleOrNull { it.target() == target }
        val body = factory?.implementation
        val ops = body?.instructions?.take(4).orEmpty()
        require(factory != null && AccessFlags.STATIC.isSet(factory.accessFlags) && body != null &&
            body.tryBlocks.isEmpty() && ops.size == 3 && ops[0].opcode == NEW_INSTANCE &&
            (ops[1].opcode == INVOKE_DIRECT || ops[1].opcode == INVOKE_DIRECT_RANGE) &&
            ops[2].opcode == RETURN_OBJECT) { "Expected a direct D8 lambda or method reference: $target" }

        val type = ((ops[0] as ReferenceInstruction).reference as TypeReference).type
        val instance = (ops[0] as OneRegisterInstruction).registerA
        val ctor = (ops[1] as ReferenceInstruction).reference as MethodReference
        val receiver = when (val init = ops[1]) {
            is FiveRegisterInstruction -> init.registerC
            is RegisterRangeInstruction -> init.startRegister
            else -> error("Unexpected constructor invoke format")
        }
        val adapter = classes[type]
        require(ctor.definingClass == type && ctor.name == "<init>" && receiver == instance &&
            (ops[2] as OneRegisterInstruction).registerA == instance && adapter != null &&
            AccessFlags.SYNTHETIC.isSet(adapter.accessFlags) && target.result in adapter.interfaces) {
            "Expected a synthetic D8 lambda adapter: $target"
        }

        val delegate = adapter.virtualMethods.singleOrNull()?.implementation
        val code = delegate?.instructions?.toList().orEmpty()
        val index = code.indexOfFirst { it.opcode == INVOKE_STATIC || it.opcode == INVOKE_STATIC_RANGE }
        require(delegate != null && delegate.tryBlocks.isEmpty() && index >= 0 &&
            code.take(index).all { it.opcode in captureReads }) { "Unsupported D8 lambda adapter: $target" }
        val implementation = ((code[index] as ReferenceInstruction).reference as MethodReference).target()
        require(implementation.owner == target.owner && implementation.primitive) {
            "Expected a same-class static lambda implementation: $implementation"
        }
        val returnsResult = if (implementation.result == "V") {
            code.size == index + 2 && code.last().opcode == RETURN_VOID
        } else {
            code.size == index + 3 && code[index + 1].opcode == MOVE_RESULT && code.last().opcode == RETURN &&
                (code[index + 1] as OneRegisterInstruction).registerA == (code.last() as OneRegisterInstruction).registerA
        }
        require(returnsResult) { "Unsupported D8 lambda return: $target" }
        return implementation
    }

    private val captureReads = setOf(IGET, IGET_BOOLEAN, IGET_BYTE, IGET_CHAR, IGET_SHORT)

    fun inspect(file: File, owner: String?): List<MethodCheck> = buildList {
        val dex = readDex(file)
        val classes by lazy { dex.classes.associateBy { it.type } }
        var found = false
        for (cls in dex.classes) {
            if (owner != null && cls.type != "L$owner;") continue
            found = true
            for (method in cls.methods) {
                if (!AccessFlags.STATIC.isSet(method.accessFlags)) continue
                val target = method.target()
                if (target.selectable) add(target.inspect {
                    val impl = if (target.factory) resolve(target, classes) else target
                    val selected = if (impl == target) method else requireNotNull(cls.methods.singleOrNull {
                        it.target() == impl
                    }) { "Method not found: $impl" }
                    replace(cls, selected, impl)
                    impl
                })
            }
        }
        require(owner == null || found) { "Class not found: $owner" }
    }

    fun transform(file: File, output: OutputStream, targets: Set<MethodTarget>) {
        val dex = readDex(file)
        val classes by lazy { dex.classes.associateBy { it.type } }
        val runtime = checkNotNull(javaClass.getResourceAsStream("/vmp/runtime/classes.dex")).use {
            DexBackedDexFile(null, it.readBytes()).classes.single()
        }
        check(runtime.type == RUNTIME)
        val pool = DexPool(dex.opcodes)
        val pending = targets.mapTo(mutableSetOf()) { if (it.factory) resolve(it, classes) else it }
        val owners = targets.map { "L${it.owner};" }.toSet()
        for (cls in dex.classes) {
            if (cls.type !in owners) {
                pool.internClass(cls)
                continue
            }
            val methods = cls.methods.map { method ->
                val target = method.target()
                if (pending.remove(target)) replace(cls, method, target) else method
            }
            pool.internClass(ImmutableClassDef(cls.type, cls.accessFlags, cls.superclass, cls.interfaces,
                cls.sourceFile, cls.annotations, cls.fields, methods))
        }
        require(pending.isEmpty()) { "Method not found: ${pending.joinToString()}" }
        pool.internClass(runtime)
        require(!pool.hasOverflowed()) { "VMP runtime exceeds single DEX limits" }
        val store = MemoryDataStore()
        pool.writeTo(store)
        output.write(store.buffer, 0, store.size)
    }

    private fun replace(cls: ClassDef, method: Method, target: MethodTarget): Method {
        val compiled = translate(cls, method, target, HelperCalls(target))
        val program = MethodProtection.literal(compiled.program)
        val first = compiled.firstArgument
        val run = ImmutableMethodReference(RUNTIME, target.runtimeEntry,
            listOf("Ljava/lang/String;", "[I", "I"), target.result)
        // v0 = program, v1 = original registers, v2 = index/stack size. Incoming arguments start at v3.
        val body = buildList<Instruction> {
            add(ImmutableInstruction31c(CONST_STRING_JUMBO, 0, ImmutableStringReference(program)))
            add(ImmutableInstruction31i(CONST, 2, compiled.locals))
            add(ImmutableInstruction22c(NEW_ARRAY, 1, 2, ImmutableTypeReference("[I")))
            repeat(target.arity) { i ->
                if (target.descriptor[i + 1] == 'F') {
                    val bits = ImmutableMethodReference("Ljava/lang/Float;", "floatToRawIntBits", listOf("F"), "I")
                    add(ImmutableInstruction3rc(INVOKE_STATIC_RANGE, 3 + i, 1, bits))
                    add(ImmutableInstruction11x(MOVE_RESULT, 3 + i))
                }
                add(ImmutableInstruction31i(CONST, 2, first + i))
                add(ImmutableInstruction23x(APUT, 3 + i, 1, 2))
            }
            add(ImmutableInstruction31i(CONST, 2, 2))
            add(ImmutableInstruction35c(INVOKE_STATIC, 3, 0, 1, 2, 0, 0, run))
            if (target.result == "V") {
                add(ImmutableInstruction10x(RETURN_VOID))
            } else {
                add(ImmutableInstruction11x(MOVE_RESULT, 0))
                add(ImmutableInstruction11x(RETURN, 0))
            }
        }
        return ImmutableMethod(method.definingClass, method.name, method.parameters, method.returnType,
            method.accessFlags, method.annotations, method.hiddenApiRestrictions,
            ImmutableMethodImplementation(target.arity + 3, body, emptyList(), emptyList()))
    }

    private fun translate(cls: ClassDef, method: Method, target: MethodTarget, calls: HelperCalls): IntBody {
        val impl = method.implementation
        require(AccessFlags.STATIC.isSet(method.accessFlags) && impl != null && impl.tryBlocks.isEmpty()) {
            "Expected a static method without exception handlers: $target"
        }
        val first = impl.registerCount - target.arity
        require(first >= 0 && target.arity <= 253) { "Unsupported parameter count: $target" }
        var locals = impl.registerCount
        val code = VmBuilder()
        // Switch tables can occur before or after the referring instruction.
        val instructions = linkedMapOf<Int, Instruction>()
        var next = 0
        for (insn in impl.instructions) {
            instructions[next] = insn
            next += insn.codeUnits
        }
        var consumedResult = -1
        for ((address, insn) in instructions) {
            if (address == consumedResult) continue
            if (insn is SwitchPayload) continue
            code.label(address.toString())
            val op = insn.opcode
            fun destination() = (address + (insn as OffsetInstruction).codeOffset).toString()
            when (op) {
                NOP -> Unit
                INVOKE_STATIC, INVOKE_STATIC_RANGE -> {
                    val call = ((insn as ReferenceInstruction).reference as MethodReference).target()
                    val math = IntMath.match(call)
                    if (math == null && (call.owner != target.owner || !call.primitive)) throw IllegalArgumentException(
                        "$target: unsupported DEX opcode $op (call $call) at code unit $address"
                    )
                    require((insn as VariableRegisterInstruction).registerCount == call.arity) {
                        "$target: invalid argument count for $call at code unit $address"
                    }
                    val args = when (insn) {
                        is FiveRegisterInstruction -> intArrayOf(insn.registerC, insn.registerD, insn.registerE,
                            insn.registerF, insn.registerG)
                        is RegisterRangeInstruction -> IntArray(call.arity) { insn.startRegister + it }
                        else -> error("Unexpected static invoke format")
                    }
                    if (math != null) {
                        math.emit(code, address, args[0], args.getOrElse(1) { 0 })
                    } else {
                        val helper = requireNotNull(cls.methods.singleOrNull { it.target() == call }) {
                            "Missing helper: $call"
                        }
                        require(!AccessFlags.SYNCHRONIZED.isSet(helper.accessFlags) &&
                            !AccessFlags.DECLARED_SYNCHRONIZED.isSet(helper.accessFlags)) { "Synchronized helper: $call" }
                        val body = calls.compile(call) { translate(cls, helper, call, calls) }
                        val base = impl.registerCount
                        locals = maxOf(locals, base + body.locals)
                        repeat(call.arity) { code.load(args[it]).store(base + body.firstArgument + it) }
                        code.inlineBody(body, base, address)
                    }
                    // A DEX call may discard its result. Only the immediately following move-result consumes it.
                    val resultAddress = address + insn.codeUnits
                    val result = instructions[resultAddress]
                    if (result?.opcode == MOVE_RESULT) {
                        require(call.result != "V") { "Unexpected move-result after $call" }
                        code.store((result as OneRegisterInstruction).registerA)
                        consumedResult = resultAddress
                    } else code.drop()
                }
                CONST, CONST_4, CONST_16, CONST_HIGH16 ->
                    code.push((insn as NarrowLiteralInstruction).narrowLiteral).store((insn as OneRegisterInstruction).registerA)
                MOVE, MOVE_FROM16, MOVE_16, NEG_INT, NOT_INT, INT_TO_BYTE, INT_TO_SHORT, INT_TO_CHAR,
                NEG_FLOAT, INT_TO_FLOAT, FLOAT_TO_INT -> {
                    insn as TwoRegisterInstruction
                    code.load(insn.registerB)
                    when (op) {
                        NEG_INT -> code.neg()
                        NOT_INT -> code.emit(VmCode.NOT)
                        INT_TO_BYTE -> code.i2b()
                        INT_TO_SHORT -> code.i2s()
                        INT_TO_CHAR -> code.i2c()
                        INT_TO_FLOAT -> code.i2f()
                        FLOAT_TO_INT -> code.f2i()
                        NEG_FLOAT -> code.fneg()
                        else -> Unit
                    }
                    code.store(insn.registerA)
                }
                GOTO, GOTO_16, GOTO_32 -> code.jump(destination())
                PACKED_SWITCH, SPARSE_SWITCH -> {
                    insn as Instruction31t
                    val tableAddress = address + insn.codeOffset
                    val table = instructions[tableAddress]
                    val expected = if (op == PACKED_SWITCH) PACKED_SWITCH_PAYLOAD else SPARSE_SWITCH_PAYLOAD
                    require(tableAddress % 2 == 0 && table is SwitchPayload && table.opcode == expected) {
                        "$target: invalid $op table at code unit $tableAddress (switch at $address)"
                    }
                    // Case offsets are relative to the switch. Unmatched keys fall through.
                    val fallback = instructions[address + insn.codeUnits]
                    require(fallback != null && fallback !is PayloadInstruction) {
                        "$target: invalid $op fall-through at code unit $address"
                    }
                    var previous: Int? = null
                    for (element in table.switchElements) {
                        require(previous == null || element.key > previous) {
                            "$target: unordered $op keys at code unit $address"
                        }
                        previous = element.key
                        val branch = address + element.offset
                        require(branch in instructions && instructions[branch] !is PayloadInstruction) {
                            "$target: invalid $op case target $branch at code unit $address"
                        }
                        if (element.offset != insn.codeUnits) {
                            code.jumpOnCase(insn.registerA, element.key, branch.toString())
                        }
                    }
                }
                IF_EQ, IF_NE, IF_LT, IF_GE, IF_GT, IF_LE, IF_EQZ, IF_NEZ, IF_LTZ, IF_GEZ, IF_GTZ, IF_LEZ -> {
                    code.load((insn as OneRegisterInstruction).registerA)
                    if (insn is TwoRegisterInstruction) code.load(insn.registerB) else code.push(0)
                    val comparison = when (op) {
                        IF_EQ, IF_EQZ -> VmCode.EQ
                        IF_NE, IF_NEZ -> VmCode.NE
                        IF_LT, IF_LTZ -> VmCode.LT
                        IF_GE, IF_GEZ -> VmCode.GE
                        IF_GT, IF_GTZ -> VmCode.GT
                        else -> VmCode.LE
                    }
                    code.jumpWhen(comparison, destination())
                }
                RETURN_VOID -> code.push(0).ret()
                RETURN -> code.load((insn as OneRegisterInstruction).registerA).ret()
                else -> {
                    val operation = binary(op) ?: run {
                        val call = (insn as? ReferenceInstruction)?.reference as? MethodReference
                        val detail = if (call != null) " (call ${call.target()})" else ""
                        throw IllegalArgumentException("$target: unsupported DEX opcode $op$detail at code unit $address")
                    }
                    insn as TwoRegisterInstruction
                    when {
                        insn is ThreeRegisterInstruction -> code.load(insn.registerB).load(insn.registerC)
                        insn !is NarrowLiteralInstruction -> code.load(insn.registerA).load(insn.registerB)
                        op == RSUB_INT || op == RSUB_INT_LIT8 -> code.push(insn.narrowLiteral).load(insn.registerB)
                        else -> code.load(insn.registerB).push(insn.narrowLiteral)
                    }
                    code.emit(operation).store(insn.registerA)
                }
            }
        }
        return IntBody(code.build(), locals, 2, first)
    }

    private fun binary(op: Opcode): VmCode? = when (op) {
        ADD_FLOAT, ADD_FLOAT_2ADDR -> VmCode.FADD
        SUB_FLOAT, SUB_FLOAT_2ADDR -> VmCode.FSUB
        MUL_FLOAT, MUL_FLOAT_2ADDR -> VmCode.FMUL
        DIV_FLOAT, DIV_FLOAT_2ADDR -> VmCode.FDIV
        REM_FLOAT, REM_FLOAT_2ADDR -> VmCode.FREM
        CMPL_FLOAT -> VmCode.FCMPL
        CMPG_FLOAT -> VmCode.FCMPG
        ADD_INT, ADD_INT_2ADDR, ADD_INT_LIT8, ADD_INT_LIT16 -> VmCode.ADD
        SUB_INT, SUB_INT_2ADDR, RSUB_INT, RSUB_INT_LIT8 -> VmCode.SUB
        MUL_INT, MUL_INT_2ADDR, MUL_INT_LIT8, MUL_INT_LIT16 -> VmCode.MUL
        DIV_INT, DIV_INT_2ADDR, DIV_INT_LIT8, DIV_INT_LIT16 -> VmCode.DIV
        REM_INT, REM_INT_2ADDR, REM_INT_LIT8, REM_INT_LIT16 -> VmCode.MOD
        AND_INT, AND_INT_2ADDR, AND_INT_LIT8, AND_INT_LIT16 -> VmCode.AND
        OR_INT, OR_INT_2ADDR, OR_INT_LIT8, OR_INT_LIT16 -> VmCode.OR
        XOR_INT, XOR_INT_2ADDR, XOR_INT_LIT8, XOR_INT_LIT16 -> VmCode.XOR
        SHL_INT, SHL_INT_2ADDR, SHL_INT_LIT8 -> VmCode.SHL
        SHR_INT, SHR_INT_2ADDR, SHR_INT_LIT8 -> VmCode.SHR
        USHR_INT, USHR_INT_2ADDR, USHR_INT_LIT8 -> VmCode.USHR
        else -> null
    }
}
