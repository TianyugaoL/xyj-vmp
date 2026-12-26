package cn.xingyeji.vmp.protect

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.zip.Adler32
import java.util.zip.CRC32

/** Basic packaging checks only. Never load classes or extract archive contents. */
internal object ArtifactFormat {
    private const val MAX_JAR_BYTES = 512L * 1024 * 1024
    private val versions = setOf("035", "037", "038", "039", "040", "041")

    fun check(file: File): String {
        require(file.isFile) { "Expected a regular file: $file" }
        return when (file.extension.lowercase()) {
            "dex" -> checkDex(file)
            "jar" -> checkJar(file)
            else -> throw IllegalArgumentException("Expected a .dex or .jar file: $file")
        }
    }

    private fun checkJar(file: File): String = JarFile(file, false).use { jar ->
        require(jar.size() <= 100_000) { "Too many JAR entries (limit 100000)" }
        val names = mutableSetOf<String>()
        val buffer = ByteArray(65536)
        var remaining = MAX_JAR_BYTES
        var files = 0
        var classes = 0
        for (entry in jar.entries()) {
            val name = entry.name
            val path = name.removeSuffix("/")
            require('\\' !in path && ':' !in path && path.none { it.isISOControl() } &&
                path.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                "Invalid JAR entry path"
            }
            require(names.add(path)) { "Duplicate JAR entry: $name" }
            require(entry.size in 0..remaining) { "Invalid size or JAR exceeds 512 MiB expanded: $name" }
            require(!entry.isDirectory || entry.size == 0L) { "JAR directory contains data: $name" }
            val crc = CRC32()
            val isClass = name.endsWith(".class")
            jar.getInputStream(entry).use { data ->
                var size = 0L
                while (true) {
                    val n = data.readNBytes(buffer, 0, buffer.size)
                    if (n == 0) break
                    if (size == 0L && isClass) {
                        val header = ByteBuffer.wrap(buffer)
                        require(n >= 24 && header.int == 0xCAFEBABE.toInt() &&
                            (header.getShort(6).toInt() and 0xffff) >= 45 && header.getShort(8).toInt() != 0) {
                            "Invalid class header: $name"
                        }
                    }
                    size += n
                    require(size <= entry.size) { "JAR entry exceeds declared size: $name" }
                    crc.update(buffer, 0, n)
                }
                require(size == entry.size && crc.value == entry.crc) { "JAR size or CRC mismatch: $name" }
                require(!isClass || size > 0) { "Empty class: $name" }
            }
            remaining -= entry.size
            if (!entry.isDirectory) files++
            if (isClass) classes++
        }
        require(files > 0) { "Empty JAR" }
        "JAR files=$files classes=$classes"
    }

    private fun checkDex(file: File): String = RandomAccessFile(file, "r").use { input ->
        val size = input.length()
        val header = ByteBuffer.allocate(120)
        val buffer = ByteArray(65536)
        fun uint(offset: Int) = Integer.toUnsignedLong(header.getInt(offset))
        var offset = 0L
        var count = 0
        do {
            input.seek(offset)
            require(size - offset >= 112) { "Truncated DEX header at $offset" }
            input.readFully(header.array(), 0, 112)
            val magic = String(header.array(), 0, 8, Charsets.US_ASCII)
            val version = magic.substring(4, 7)
            require(magic == "dex\n$version\u0000" && version in versions) { "Invalid DEX magic or version at $offset" }
            header.order(ByteOrder.LITTLE_ENDIAN)
            if (header.getInt(40) == 0x78563412) header.order(ByteOrder.BIG_ENDIAN)
            require(header.getInt(40) == 0x12345678) { "Invalid DEX endian tag at $offset" }
            val length = uint(32)
            val headerSize = if (version == "041") 120 else 112
            require(header.getInt(36) == headerSize && length in headerSize.toLong()..(size - offset)) {
                "Invalid DEX header or file size at $offset"
            }
            if (version == "041") {
                // A DEX 041 container may contain several logical files with absolute offsets.
                input.readFully(header.array(), 112, 8)
                require(uint(112) == size && uint(116) == offset) { "Invalid DEX container bounds at $offset" }
            } else {
                require(offset == 0L && length == size) { "Invalid DEX file size" }
            }
            val map = uint(52)
            require(map % 4 == 0L && map in (offset + headerSize)..(size - 4)) { "Invalid DEX map offset at $offset" }
            if (version != "041") {
                val dataStart = uint(108)
                val dataSize = uint(104)
                require(dataStart >= headerSize && dataSize % 4 == 0L && dataStart + dataSize <= size &&
                    map in dataStart..(dataStart + dataSize - 4)) { "Invalid DEX data section" }
            }
            checkMap(input, header, offset, map, size)

            // These two fields are mandated by DEX. Publisher authentication uses a separate signature.
            val checksum = Adler32()
            checksum.update(header.array(), 12, 20)
            val digest = MessageDigest.getInstance("SHA-1")
            input.seek(offset + 32)
            var remaining = length - 32
            while (remaining > 0) {
                val n = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, n)
                checksum.update(buffer, 0, n)
                digest.update(buffer, 0, n)
                remaining -= n
            }
            require(checksum.value == uint(8)) { "DEX checksum mismatch at $offset" }
            require(digest.digest().contentEquals(header.array().copyOfRange(12, 32))) {
                "DEX SHA-1 field mismatch at $offset"
            }
            offset += length
            count++
        } while (offset < size)
        "DEX headers=$count"
    }

    private fun checkMap(input: RandomAccessFile, header: ByteBuffer, start: Long, map: Long, end: Long) {
        val item = ByteBuffer.allocate(12).order(header.order())
        input.seek(map)
        input.readFully(item.array(), 0, 4)
        val count = item.getInt(0)
        require(count in 2..65536 && map + 4 + count * 12L <= end) { "Invalid DEX map length" }
        val types = mutableSetOf<Int>()
        // The first six table types also have count/offset pairs in the DEX header.
        val widths = intArrayOf(header.getInt(36), 4, 4, 12, 8, 8, 32, 4, 8)
        var next = start
        repeat(count) {
            input.readFully(item.array())
            val type = item.getShort(0).toInt() and 0xffff
            val entries = Integer.toUnsignedLong(item.getInt(4))
            val offset = Integer.toUnsignedLong(item.getInt(8))
            require(types.add(type) && entries > 0 && offset >= next && offset < end) { "Invalid DEX map entry $it" }
            if (type == 0) require(entries == 1L && offset == start) { "Invalid DEX header map entry" }
            if (type in 1..6) {
                val field = 56 + (type - 1) * 8
                require(header.getInt(field) == entries.toInt() && header.getInt(field + 4) == offset.toInt()) {
                    "DEX table $type does not match its header"
                }
            }
            if (type in widths.indices) require(offset % 4 == 0L) { "Misaligned DEX table $type" }
            next = if (type == 0x1000) {
                require(entries == 1L && offset == map) { "Invalid DEX map reference" }
                map + 4 + count * 12L
            } else {
                // Variable-size items occupy at least one byte each.
                offset + entries * (widths.getOrNull(type) ?: 1)
            }
            require(next <= end) { "DEX section exceeds file bounds" }
        }
        require(0 in types && 0x1000 in types) { "Missing DEX header or map entry" }
        for (type in 1..6) {
            val field = 56 + (type - 1) * 8
            require(type in types || header.getInt(field) == 0 && header.getInt(field + 4) == 0) {
                "Missing DEX map entry for table $type"
            }
        }
    }
}
