package cn.xingyeji.vmp.protect

import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.model.VmCode
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.*
import java.io.File
import java.io.OutputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

internal object JarMethods {
    private const val RUNTIME = "${MethodProtection.RUNTIME}.class"
    private const val VERSIONS = "META-INF/versions/"
    private val signed = Regex("META-INF/([^/]+\\.(SF|RSA|DSA|EC)|SIG-[^/]+)", RegexOption.IGNORE_CASE)
    private val comparisons = listOf(VmCode.EQ, VmCode.NE, VmCode.LT, VmCode.GE, VmCode.GT, VmCode.LE)

    private fun checkArchive(jar: JarFile): Set<String> {
        require(jar.getJarEntry(RUNTIME) == null) { "VMP runtime already present" }
        val versioned = mutableSetOf<String>()
        for (entry in jar.entries()) {
            require(!signed.matches(entry.name)) { "Transform the unsigned JAR before signing" }
            if (entry.name.startsWith(VERSIONS)) {
                versioned.add(entry.name.removePrefix(VERSIONS).substringAfter('/'))
            }
        }
        require(RUNTIME !in versioned) { "Versioned class is not supported: $RUNTIME" }
        return versioned
    }

    private fun ClassNode.find(target: MethodTarget): MethodNode {
        require(name == target.owner) { "Class name mismatch: $target" }
        return requireNotNull(methods.singleOrNull { it.name == target.name && it.desc == target.descriptor }) {
            "Method not found or ambiguous: $target"
        }
    }

    // Leave the functional object and its captures to LambdaMetafactory. Translate the implementation handle.
    private fun resolve(node: ClassNode, target: MethodTarget): MethodTarget {
        if (!target.factory) return target
        val factory = node.find(target)
        val ops = factory.instructions.filter { it.opcode >= 0 }
        val site = ops.getOrNull(ops.size - 2) as? InvokeDynamicInsnNode
        require(factory.access and ACC_STATIC != 0 && factory.tryCatchBlocks.isEmpty() &&
            site != null && ops.last().opcode == ARETURN && ops.dropLast(2).all { it.opcode == ILOAD || it.opcode == FLOAD } &&
            site.desc.substringAfter(')') == target.result &&
            site.bsm.owner == "java/lang/invoke/LambdaMetafactory" && site.bsm.name == "metafactory") {
            "Expected a direct lambda or method reference: $target"
        }
        val handle = site.bsmArgs.getOrNull(1) as? Handle
        require(handle != null && handle.tag == H_INVOKESTATIC && handle.owner == target.owner) {
            "Expected a same-class static lambda implementation: $target"
        }
        val implementation = MethodTarget(handle.owner, handle.name, handle.desc)
        require(implementation.primitive) { "Unsupported lambda implementation: $implementation" }
        return implementation
    }

    fun inspect(file: File, owner: String?): List<MethodCheck> = JarFile(file, false).use { jar ->
        val versioned = checkArchive(jar)
        if (owner != null) require(jar.getJarEntry("$owner.class") != null) { "Class not found: $owner" }
        buildList {
            for (entry in jar.entries()) {
                val path = entry.name
                if (!path.endsWith(".class") || path.startsWith(VERSIONS)) continue
                if (owner != null && path != "$owner.class") continue
                val node = ClassNode()
                jar.getInputStream(entry).use { ClassReader(it).accept(node, 0) }
                for (method in node.methods) {
                    if (method.access and ACC_STATIC == 0) continue
                    val target = MethodTarget(node.name, method.name, method.desc)
                    if (!target.selectable) continue
                    add(target.inspect {
                        require(path == "${node.name}.class") { "Class name mismatch: $path" }
                        require(path !in versioned) { "Versioned class is not supported: $path" }
                        val impl = resolve(node, target)
                        MethodProtection.literal(translate(node, if (impl == target) method else node.find(impl), impl).program)
                        impl
                    })
                }
            }
        }
    }

    fun transform(file: File, output: OutputStream, targets: Set<MethodTarget>) {
        val classes = targets.groupBy { "${it.owner}.class" }
        JarFile(file, false).use { jar ->
            val versioned = checkArchive(jar)
            for (path in classes.keys) {
                require(path !in versioned) { "Versioned class is not supported: $path" }
                require(jar.getJarEntry(path) != null) { "Class not found: $path" }
            }
            JarOutputStream(output).use { out ->
                for (entry in jar.entries()) {
                    val selected = classes[entry.name]
                    // Some loaders require nested archives to remain uncompressed.
                    val copy = if (selected == null && entry.method == JarEntry.STORED) {
                        JarEntry(entry)
                    } else {
                        JarEntry(entry.name).apply { time = entry.time }
                    }
                    out.putNextEntry(copy)
                    jar.getInputStream(entry).use { input ->
                        if (selected == null) input.copyTo(out)
                        else out.write(transformClass(input.readBytes(), selected))
                    }
                    out.closeEntry()
                }
                out.putNextEntry(JarEntry(RUNTIME).apply { time = 0 })
                checkNotNull(javaClass.getResourceAsStream("/$RUNTIME")).use { it.copyTo(out) }
                out.closeEntry()
            }
        }
    }

    private fun transformClass(bytes: ByteArray, targets: List<MethodTarget>): ByteArray {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        // Translate all selected methods before replacing any helper body.
        val plans = targets.map { resolve(node, it) }.distinct().associateWith { target ->
            translate(node, node.find(target), target)
        }
        for ((target, program) in plans) {
            val method = node.find(target)
            method.instructions.clear()
            method.localVariables?.clear()
            method.visibleLocalVariableAnnotations = null
            method.invisibleLocalVariableAnnotations = null
            method.visitLdcInsn(MethodProtection.literal(program.program))
            method.visitLdcInsn(program.locals)
            method.visitIntInsn(NEWARRAY, T_INT)
            repeat(target.arity) { index ->
                method.visitInsn(DUP)
                method.visitLdcInsn(index)
                if (target.descriptor[index + 1] == 'F') {
                    method.visitVarInsn(FLOAD, index)
                    method.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false)
                } else method.visitVarInsn(ILOAD, index)
                method.visitInsn(IASTORE)
            }
            method.visitLdcInsn(program.stack)
            method.visitMethodInsn(INVOKESTATIC, MethodProtection.RUNTIME, target.runtimeEntry,
                MethodProtection.RUN_ARGS + target.result, false)
            method.visitInsn(when (target.result) {
                "V" -> RETURN
                "F" -> FRETURN
                else -> IRETURN
            })
        }
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        node.accept(writer)
        return writer.toByteArray()
    }

    private fun translate(
        node: ClassNode, method: MethodNode, target: MethodTarget, calls: HelperCalls = HelperCalls(target)
    ): IntBody {
        require(method.access and (ACC_STATIC or ACC_NATIVE or ACC_ABSTRACT) == ACC_STATIC &&
            method.tryCatchBlocks.isEmpty()) { "Expected a static method without exception handlers: $target" }
        val code = VmBuilder()
        val instructions = method.instructions
        var locals = method.maxLocals
        var extraStack = 0
        fun emitSwitch(labels: List<LabelNode>, default: LabelNode, key: (Int) -> Int) {
            // Pop only the selector. Values below it can belong to an enclosing expression.
            val slot = method.maxLocals
            locals = maxOf(locals, slot + 1)
            code.store(slot)
            for ((i, label) in labels.withIndex()) {
                if (label != default) code.jumpOnCase(slot, key(i), instructions.indexOf(label).toString())
            }
            code.jump(instructions.indexOf(default).toString())
        }
        for ((index, insn) in instructions.withIndex()) {
            fun unsupported(): Nothing {
                val detail = if (insn is MethodInsnNode) " (call ${MethodTarget(insn.owner, insn.name, insn.desc)})" else ""
                throw IllegalArgumentException("$target: unsupported JVM opcode ${insn.opcode}$detail at instruction $index")
            }
            when (val op = insn.opcode) {
                -1 -> if (insn is LabelNode) code.label(index.toString())
                NOP -> Unit
                in ICONST_M1..ICONST_5 -> code.push(op - ICONST_0)
                in FCONST_0..FCONST_2 -> code.push((op - FCONST_0).toFloat().toRawBits())
                BIPUSH, SIPUSH -> code.push((insn as IntInsnNode).operand)
                LDC -> when (val constant = (insn as LdcInsnNode).cst) {
                    is Int -> code.push(constant)
                    is Float -> code.push(constant.toRawBits())
                    else -> unsupported()
                }
                ILOAD, FLOAD -> code.load((insn as VarInsnNode).`var`)
                ISTORE, FSTORE -> code.store((insn as VarInsnNode).`var`)
                IINC -> (insn as IincInsnNode).let { code.load(it.`var`).push(it.incr).add().store(it.`var`) }
                DUP -> code.dup()
                DUP2 -> code.dup2()
                DUP_X1 -> code.dupX1()
                DUP_X2 -> code.dupX2()
                DUP2_X1 -> code.dup2X1()
                DUP2_X2 -> code.dup2X2()
                SWAP -> code.swap()
                POP2 -> code.pop2()
                POP -> code.drop()
                IADD -> code.add()
                ISUB -> code.sub()
                IMUL -> code.mul()
                IDIV -> code.div()
                IREM -> code.mod()
                INEG -> code.neg()
                IAND -> code.and()
                IOR -> code.or()
                IXOR -> code.xor()
                ISHL -> code.shl()
                ISHR -> code.shr()
                IUSHR -> code.ushr()
                I2B -> code.i2b()
                I2S -> code.i2s()
                I2C -> code.i2c()
                I2F -> code.i2f()
                F2I -> code.f2i()
                FNEG -> code.fneg()
                FADD -> code.fadd()
                FSUB -> code.fsub()
                FMUL -> code.fmul()
                FDIV -> code.fdiv()
                FREM -> code.frem()
                FCMPL -> code.fcmpl()
                FCMPG -> code.fcmpg()
                INVOKESTATIC -> {
                    insn as MethodInsnNode
                    val call = MethodTarget(insn.owner, insn.name, insn.desc)
                    val math = IntMath.match(call)
                    val slot = method.maxLocals
                    if (math == null) {
                        if (call.owner != target.owner || !call.primitive) unsupported()
                        val helper = node.methods.singleOrNull { it.name == call.name && it.desc == call.descriptor }
                            ?: unsupported()
                        require(helper.access and ACC_SYNCHRONIZED == 0) { "Synchronized helper: $call" }
                        val body = calls.compile(call) { translate(node, helper, call, calls) }
                        locals = maxOf(locals, slot + body.locals)
                        extraStack = maxOf(extraStack, body.stack)
                        for (i in call.arity - 1 downTo 0) code.store(slot + i)
                        code.inlineBody(body, slot, index)
                        if (call.result == "V") code.drop()
                        continue
                    }
                    locals = maxOf(locals, slot + math.target.arity)
                    // Pop arguments in reverse order, leaving any enclosing expression in place.
                    if (math.target.arity == 2) code.store(slot + 1)
                    code.store(slot)
                    math.emit(code, index, slot, slot + 1)
                }
                TABLESWITCH -> (insn as TableSwitchInsnNode).let { table ->
                    emitSwitch(table.labels, table.dflt) { table.min + it }
                }
                LOOKUPSWITCH -> (insn as LookupSwitchInsnNode).let { table ->
                    emitSwitch(table.labels, table.dflt) { table.keys[it] }
                }
                GOTO -> code.jump(instructions.indexOf((insn as JumpInsnNode).label).toString())
                in IFEQ..IF_ICMPLE -> {
                    val label = instructions.indexOf((insn as JumpInsnNode).label).toString()
                    if (op < IF_ICMPEQ) code.push(0)
                    code.jumpWhen(comparisons[(op - IFEQ) % 6], label)
                }
                IRETURN -> {
                    // Preserve JVM return narrowing even when the helper is inlined.
                    when (target.result) {
                        "B" -> code.i2b()
                        "C" -> code.i2c()
                        "S" -> code.i2s()
                        "Z" -> code.push(1).and()
                    }
                    code.ret()
                }
                FRETURN -> code.ret()
                RETURN -> code.push(0).ret()
                else -> unsupported()
            }
        }
        return IntBody(code.build(), locals, method.maxStack + 2 + extraStack)
    }
}
