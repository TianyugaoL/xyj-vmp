package cn.xingyeji.vmp.vm.model

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** Optional debugging metadata. Names are display labels and never used for file access. */
internal object VmSourceMap {
    private const val MAGIC = 0x58594d01 // XYM, version 1
    private const val LIMIT = 16 * 1024 * 1024

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun module(name: String): String {
        if (name.startsWith("std:") && name.drop(4).matches(Regex("[a-z]+"))) return name
        require(name.isNotBlank() && !name.startsWith('/') && '\\' !in name && ':' !in name &&
            ".." !in name.split('/') && name.none { it.isISOControl() }) { "Invalid module name" }
        return name
    }

    fun encode(code: VmAssembly, bytes: ByteArray, entry: String, level: String): ByteArray {
        val files = (listOf(entry) + code.sourceFiles.filterNotNull()).distinct()
        require(files.size <= 65536 && code.locals.size <= 262144) { "Too many source map entries" }
        val indices = files.withIndex().associate { it.value to it.index }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.write(digest(bytes))
            out.writeUTF(level)
            out.writeInt(files.size)
            files.forEach { out.writeUTF(module(it)) }
            out.writeInt(code.sourceLines.size)
            code.sourceLines.forEachIndexed { index, line ->
                out.writeInt(indices.getValue(code.sourceFiles[index] ?: entry))
                out.writeInt(line)
            }
            out.writeInt(code.locals.size)
            for (local in code.locals) {
                out.writeUTF(local.name)
                out.writeInt(local.slot)
                out.writeInt(local.fromPc)
                out.writeInt(local.untilPc)
            }
        }
        require(buffer.size() <= LIMIT - 32) { "Source map too large" }
        val body = buffer.toByteArray()
        return body + digest(body)
    }

    fun read(file: File, bytes: ByteArray, program: VmProgram): VmAssembly {
        require(file.isFile) { "Missing source map" }
        val data = file.inputStream().use { it.readNBytes(LIMIT + 1) }
        require(data.size in 32..LIMIT) { "Invalid source map size" }
        val body = data.copyOf(data.size - 32)
        require(digest(body).contentEquals(data.copyOfRange(body.size, data.size))) { "Corrupt source map" }
        return DataInputStream(body.inputStream()).use { input ->
            require(input.readInt() == MAGIC) { "Unsupported source map" }
            require(input.readNBytes(32).contentEquals(digest(bytes))) { "Source map does not match bytecode" }
            require(input.readUTF() in setOf("-O0", "-O1"))
            val count = input.readInt()
            require(count in 1..minOf(program.size / 2 + 1, 65536))
            val files = List(count) { module(input.readUTF()) }
            val size = input.readInt()
            require(size == program.size / 2 && size <= input.available() / 8)
            val names = ArrayList<String>(size)
            val lines = List(size) {
                names.add(files[input.readInt().also { require(it in files.indices) }])
                input.readInt().also { require(it >= 0) }
            }
            val scopes = input.readInt()
            require(scopes in 0..minOf(input.available() / 14, 262144))
            val locals = List(scopes) {
                val name = input.readUTF()
                val slot = input.readInt()
                val start = input.readInt()
                val end = input.readInt()
                require(name.isNotBlank() && name.none { it.isISOControl() })
                require(slot in 0 until VmCode.LOCAL_LIMIT && start in 0 until end && end <= program.size)
                require(start % 2 == 0 && end % 2 == 0)
                VmLocal(name, slot, start, end)
            }
            require(input.available() == 0)
            VmAssembly(program, emptyMap(), lines, names, locals = locals, entryFile = files.first())
        }
    }
}
