package cn.xingyeji.vmp.vm.source

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

/** Locked paths are relative to the entry directory, under the same boundary as ordinary imports. */
internal class VmsPackages(private val root: Path) {
    private val lock = root.resolve("xyj.lock")
    private val namePattern = Regex("[a-zA-Z_][a-zA-Z_0-9-]*")
    private data class Entry(val path: String, val digest: String)
    private val entries = sortedMapOf<String, Entry>()

    init {
        require(!Files.isSymbolicLink(lock)) { "Expected a regular xyj.lock" }
        if (Files.exists(lock)) for (line in Files.readAllLines(lock)) {
            val parts = line.split(' ', limit = 3)
            require(parts.size == 3 && namePattern.matches(parts[0]) &&
                parts[1].matches(Regex("[0-9a-f]{64}")) && parts[0] !in entries) { "Invalid xyj.lock entry" }
            entries[parts[0]] = Entry(parts[2], parts[1])
        }
    }

    private fun module(path: String): Path {
        require(path.none { it.isISOControl() } && !Path.of(path).isAbsolute) { "Expected a relative package path" }
        val file = root.resolve(path).toRealPath()
        require(file.startsWith(root) && Files.isRegularFile(file) && isXyjPath(file.toString())) {
            "Package must be a .xyj file inside the project"
        }
        return file
    }

    private fun digest(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun resolve(name: String): Pair<Path, String> {
        val entry = requireNotNull(entries[name]) { "Unknown package '$name' in xyj.lock" }
        val path = module(entry.path)
        val data = Files.readAllBytes(path)
        require(digest(data) == entry.digest) { "Package checksum mismatch for '$name'" }
        return path to data.decodeToString(throwOnInvalidSequence = true)
    }

    fun command(args: List<String>, output: (String) -> Unit) {
        val usage = "pkg init | add NAME PATH.xyj | remove NAME | list | check | diff | graph ENTRY.xyj"
        when (args.firstOrNull()) {
            "graph" -> {
                require(args.size == 2) { usage }
                dependencyGraph(module(args[1]).toFile(), output)
                return
            }
            "diff" -> {
                require(args.size == 1 && Files.exists(lock)) { "Expected xyj.lock and $usage" }
                var changed = 0
                for ((name, entry) in entries) {
                    val actual = try {
                        digest(Files.readAllBytes(module(entry.path)))
                    } catch (_: java.nio.file.NoSuchFileException) {
                        "missing"
                    }
                    if (actual != entry.digest) {
                        output("$name ${entry.path} expected=${entry.digest} actual=$actual")
                        changed++
                    }
                }
                require(changed == 0) { "$changed packages differ from xyj.lock" }
                return
            }
            "init" -> {
                require(args.size == 1) { usage }
                Files.createFile(lock)
                return output("Created xyj.lock")
            }
            "add" -> {
                require(args.size == 3 && namePattern.matches(args[1])) { usage }
                val file = module(args[2])
                val relative = root.relativize(file).toString().replace(java.io.File.separatorChar, '/')
                entries[args[1]] = Entry(relative, digest(Files.readAllBytes(file)))
            }
            "remove" -> {
                require(args.size == 2 && entries.remove(args[1]) != null) { usage }
            }
            "list", "check" -> {
                require(args.size == 1 && Files.exists(lock)) { "Expected xyj.lock and $usage" }
                for ((name, entry) in entries) {
                    if (args.first() == "check") resolve(name)
                    output("$name ${entry.path} ${entry.digest}")
                }
                return
            }
            else -> error(usage)
        }
        val temp = Files.createTempFile(root, ".xyj", ".lock")
        try {
            Files.write(temp, entries.map { (name, entry) -> "$name ${entry.digest} ${entry.path}" })
            Files.move(temp, lock, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        output("Updated xyj.lock")
    }
}
