package cn.xingyeji.vmp.cli

import cn.xingyeji.vmp.protect.ArtifactEncryption
import cn.xingyeji.vmp.protect.ArtifactFormat
import cn.xingyeji.vmp.protect.ArtifactSignature
import cn.xingyeji.vmp.protect.MethodProtection
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class VmProtection(private val input: () -> String?, private val output: (String) -> Unit) {
    companion object {
        val usage = """
            vmp protect <input.jar|input.dex> <output> 'pkg.Class#method(II)I' ...
            Select static methods by exact JVM descriptor. Use unsigned input.
            Parameters: Z B C S I F. Returns: same types, V or a direct lambda/method-reference factory.
            Factory selection virtualizes its same-class static implementation, leaving the factory intact.
            vmp protect list <input.jar|input.dex> [pkg.Class]
            Check static methods for translation support without writing an output file.
            vmp protect check <file.dex|file.jar> ...
            vmp protect sign [--password-stdin] <keys.p12> <alias> <file> [signature]
            vmp protect verify <trusted.cer> <file> [signature]
            vmp protect encrypt [--password-stdin] <file.dex|file.jar> <output.vme>
            vmp protect decrypt [--password-stdin] <input.vme> <output.dex|output.jar>
            Signatures default to <file>.sig. Passwords are read from the console or one line of stdin.
        """.trimIndent()
    }

    fun run(args: List<String>) {
        val action = args.firstOrNull()
        if (args.size <= 1 && action in listOf(null, "help", "--help", "-h")) return output(usage)
        if (action != null && File(action).extension.lowercase() in setOf("dex", "jar")) {
            require(args.size >= 3) { usage }
            val source = File(action)
            val target = File(args[1])
            require(source.extension.equals(target.extension, true)) { "Expected matching .jar or .dex paths" }
            return create(target, validate = true) { stream ->
                MethodProtection.transform(source, stream, args.drop(2))
            }
        }
        val stdin = args.getOrNull(1) == "--password-stdin"
        val values = args.drop(if (stdin) 2 else 1)
        require(values.none { it.startsWith("--") || it.isBlank() }) { usage }
        when (action) {
            "list" -> {
                require(!stdin && values.size in 1..2) { usage }
                val checks = MethodProtection.inspect(File(values.first()), values.getOrNull(1))
                for ((target, reason, implementation) in checks) {
                    output(when {
                        reason != null -> "SKIP $target $reason"
                        implementation != null -> "OK $target -> $implementation"
                        else -> "OK $target"
                    })
                }
                if (checks.isEmpty()) output("No matching static methods found")
            }
            "sign" -> {
                require(values.size in 3..4) { usage }
                val source = File(values[2])
                val target = File(values.getOrNull(3) ?: "$source.sig")
                create(target) { stream ->
                    password(stdin) { secret ->
                        stream.write(ArtifactSignature.sign(source, File(values[0]), values[1], secret))
                    }
                }
            }
            "verify" -> {
                require(!stdin && values.size in 2..3) { usage }
                val source = File(values[1])
                val signature = File(values.getOrNull(2) ?: "$source.sig")
                ArtifactSignature.verify(source, File(values[0]), signature)
                output("Verified $source")
            }
            "encrypt", "decrypt" -> {
                require(values.size == 2) { usage }
                val source = File(values[0])
                val target = File(values[1])
                val decrypt = action == "decrypt"
                val artifact = if (decrypt) target else source
                create(target) { stream ->
                    password(stdin, confirm = !decrypt) { secret ->
                        ArtifactEncryption.transform(source, stream, secret, decrypt, artifact.extension)
                    }
                }
            }
            else -> throw IllegalArgumentException(usage)
        }
    }

    private fun password(stdin: Boolean, confirm: Boolean = false, use: (CharArray) -> Unit) {
        val console = if (stdin) null else requireNotNull(System.console()) {
            "No console. Use --password-stdin to supply a password through a pipe."
        }
        val secret = if (console == null) input()?.toCharArray() else console.readPassword("Password: ")
        require(secret != null && secret.isNotEmpty()) { "Missing password" }
        try {
            if (confirm && console != null) {
                val repeat = console.readPassword("Confirm password: ")
                try {
                    require(secret.contentEquals(repeat)) { "Passwords do not match" }
                } finally {
                    repeat?.fill('\u0000')
                }
            }
            use(secret)
        } finally {
            secret.fill('\u0000')
        }
    }

    private fun create(target: File, validate: Boolean = false, write: (OutputStream) -> Unit) {
        val path = target.toPath().toAbsolutePath()
        require(!Files.exists(path, NOFOLLOW_LINKS)) { "Output already exists: $target" }
        val temp = Files.createTempFile(path.parent, ".vmp-", if (validate) ".${target.extension}" else ".tmp")
        try {
            Files.newOutputStream(temp).use(write)
            if (validate) ArtifactFormat.check(temp.toFile())
            Files.move(temp, path)
        } finally {
            Files.deleteIfExists(temp)
        }
        output("Created $target")
    }
}
