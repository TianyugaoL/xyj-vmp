package cn.xingyeji.vmp.vm.model

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** One linked program. Module names are metadata only and never become filesystem paths. */
internal object VmArchive {
    private const val MANIFEST = "META-INF/MANIFEST.MF"
    private const val CODE = "classes/main.vmp"
    private const val SYMBOLS = "classes/main.sym"
    private const val LIMIT = 64 * 1024 * 1024

    data class Image(val assembly: VmAssembly, val level: String, val modules: List<String>)

    private fun manifest(level: String) =
        "Manifest-Version: 1.0\r\nXYJ-Version: 1\r\nXYJ-Entry: main\r\nXYJ-Code: $CODE\r\nXYJ-Optimization: $level\r\n\r\n".toByteArray()

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

    fun encode(assembly: VmAssembly, entry: String, level: String): ByteArray {
        require(level == "-O0" || level == "-O1")
        val code = assembly.program.toByteArray()
        val modules = (listOf(null) + assembly.sourceFiles).distinct().withIndex().associate { it.value to it.index }
        val symbols = ByteArrayOutputStream()
        DataOutputStream(symbols).use { out ->
            out.writeInt(crc(code).toInt())
            out.writeInt(modules.size)
            for (name in modules.keys) out.writeUTF(name ?: entry)
            out.writeInt(assembly.program.functions.size)
            for (fn in assembly.program.functions) {
                out.writeUTF(fn.name)
                out.writeUTF(fn.kind.name)
                out.writeInt(fn.entryPc)
                out.writeInt(fn.maxLocals)
                out.writeUTF(fn.returnType.orEmpty())
                out.writeInt(fn.parameterTypes.size)
                for (type in fn.parameterTypes) out.writeUTF(type.orEmpty())
            }
            for (i in assembly.sourceLines.indices) {
                out.writeInt(modules.getValue(assembly.sourceFiles[i]))
                out.writeInt(assembly.sourceLines[i])
            }
        }
        val header = manifest(level)
        require(code.size.toLong() + symbols.size() + header.size <= LIMIT) { "XYJ archive too large" }
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun add(name: String, data: ByteArray) {
                val member = ZipEntry(name)
                member.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0))
                zip.putNextEntry(member)
                zip.write(data)
                zip.closeEntry()
            }
            add(MANIFEST, header)
            add(CODE, code)
            add(SYMBOLS, symbols.toByteArray())
        }
        require(bytes.size() <= LIMIT) { "XYJ archive too large" }
        return bytes.toByteArray()
    }

    fun read(file: File, maxBytes: Long = LIMIT.toLong(), maxWords: Int = Int.MAX_VALUE): Image =
        readCode(file, maxBytes, maxWords) { image, _ -> image }

    fun inspect(file: File): Pair<Image, VmFileInfo> =
        readCode(file, LIMIT.toLong(), Int.MAX_VALUE) { image, code -> image to VmProgram.inspect(code) }

    private fun <T> readCode(file: File, maxBytes: Long, maxWords: Int, result: (Image, ByteArray) -> T): T {
        require(file.isFile && file.length() <= maxBytes) { "Invalid or oversized XYJ archive: $file" }
        return ZipFile(file).use { zip ->
            require(zip.size() == 3) { "Expected three XYJ archive entries" }
            var remaining = maxBytes
            fun readEntry(name: String): ByteArray {
                val entry = requireNotNull(zip.getEntry(name)) { "Missing $name" }
                require(entry.size in 0..remaining) { "Invalid or oversized $name" }
                remaining -= entry.size
                val data = zip.getInputStream(entry).use { it.readNBytes(entry.size.toInt() + 1) }
                require(data.size.toLong() == entry.size && crc(data) == entry.crc) { "Corrupt $name" }
                return data
            }
            val header = readEntry(MANIFEST)
            val level = listOf("-O0", "-O1").singleOrNull { header.contentEquals(manifest(it)) }
                ?: throw IllegalArgumentException("Invalid XYJ manifest or unsupported archive version")
            val code = readEntry(CODE)
            require(code.size >= 16 && ByteBuffer.wrap(code).getInt(8) in 1..maxWords) { "Invalid XYJ program size" }
            val program = VmProgram.fromByteArray(code)
            result(readSymbols(readEntry(SYMBOLS), program, crc(code).toInt(), level), code)
        }
    }

    private fun readSymbols(bytes: ByteArray, program: VmProgram, checksum: Int, level: String): Image {
        val input = DataInputStream(bytes.inputStream())
        var section = "code checksum"
        try {
            require(input.readInt() == checksum) { "XYJ symbols do not match program" }
            val count = program.size / 2
            fun size(limit: Int): Int = input.readInt().also {
                require(it in 0..limit && it <= input.available()) { "Invalid XYJ metadata count" }
            }
            section = "module table"
            val modules = List(size(minOf(65536, count + 1))) { input.readUTF() }
            require(modules.isNotEmpty() && modules.all { it.isNotBlank() }) { "Invalid module table" }
            val names = HashSet<String>()
            var previous = -1
            section = "function table"
            val functions = List(size(minOf(count, input.available() / 16))) {
                section = "function $it"
                val name = input.readUTF()
                require(name.isNotBlank() && names.add(name)) { "Invalid or duplicate function name: $name" }
                val kind = VmFunction.Kind.valueOf(input.readUTF())
                val pc = input.readInt()
                val width = input.readInt()
                val result = input.readUTF().ifEmpty { null }
                val params = List(size(VmCode.LOCAL_LIMIT)) { input.readUTF().ifEmpty { null } }
                val fn = VmFunction(name, pc, kind, params, result, width)
                require(pc > previous && pc in 0 until program.size && pc % 2 == 0 &&
                    width in fn.argumentSlots..VmCode.LOCAL_LIMIT) { "Invalid function $name" }
                if (kind != VmFunction.Kind.MAIN) {
                    require(program[pc] == Op.ENTER && program[pc + 1] == fn.argumentSlots) { "Invalid entry $name" }
                }
                previous = pc
                fn
            }
            val main = functions.singleOrNull { it.kind == VmFunction.Kind.MAIN }
            require(main != null && main.name == "main") { "Missing XYJ main" }
            // Code starts at main or jumps over functions emitted before it.
            if (main.entryPc != 0) {
                require(program[0] == Op.JMP && program[1] == main.entryPc &&
                    functions.first().entryPc == 2 && functions.first() != main) { "Invalid XYJ main entry" }
            }
            require(input.available().toLong() == count * 8L) {
                "Invalid $SYMBOLS line table at byte " + (bytes.size - input.available())
            }
            val files = ArrayList<String?>(count)
            val lines = ArrayList<Int>(count)
            repeat(count) {
                val module = input.readInt()
                val line = input.readInt()
                require(module in modules.indices && line >= 0) { "Invalid XYJ source location" }
                files.add(modules[module])
                lines.add(line)
            }
            val linked = program.withFunctions(functions)
            val labels = functions.associate { it.name to it.entryPc }
            val assembly = VmAssembly(linked, labels, lines, files, entryFile = modules.first())
            return Image(assembly, level, modules)
        } catch (e: IOException) {
            val offset = bytes.size - input.available()
            throw IllegalArgumentException("Invalid $SYMBOLS $section at byte $offset", e)
        }
    }
}
