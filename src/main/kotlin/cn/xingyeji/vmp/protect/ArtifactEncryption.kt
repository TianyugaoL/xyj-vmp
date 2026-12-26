package cn.xingyeji.vmp.protect

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password-protected storage. The caller publishes the output only after all records authenticate. */
internal object ArtifactEncryption {
    private const val MAGIC = 0x564D4501 // VME, version 1
    private const val HEADER = 4 + 1 + 8 + 16 + 8
    private const val CHUNK = 1024 * 1024
    private const val TAG = 16
    private val random = SecureRandom()

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try {
                SecretKeySpec(bytes, "AES")
            } finally {
                bytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    fun transform(source: File, output: OutputStream, password: CharArray, decrypt: Boolean, extension: String) {
        require(source.isFile) { "Expected a regular file: $source" }
        val type: Byte = when (extension.lowercase()) {
            "dex" -> 1
            "jar" -> 2
            else -> throw IllegalArgumentException("Expected a .dex or .jar artifact")
        }
        if (!decrypt) ArtifactFormat.check(source)
        source.inputStream().use { input ->
            val header = if (decrypt) {
                input.readNBytes(HEADER)
            } else {
                ByteBuffer.allocate(HEADER).putInt(MAGIC).put(type).putLong(input.channel.size())
                    .put(ByteArray(24).also(random::nextBytes)).array()
            }
            val fields = ByteBuffer.wrap(header)
            require(header.size == HEADER && fields.int == MAGIC) { "Invalid encrypted artifact header" }
            require(fields.get() == type) { "Output type does not match encrypted artifact" }
            val length = fields.long
            require(length in 1..(Int.MAX_VALUE * CHUNK.toLong())) { "Invalid artifact length" }
            val chunks = ((length - 1) / CHUNK + 1).toInt()
            if (decrypt) {
                require(input.channel.size() == HEADER + length + chunks.toLong() * TAG) {
                    "Truncated encrypted artifact or trailing data"
                }
            } else {
                output.write(header)
            }
            val salt = ByteArray(16)
            fields.get(salt)
            val key = deriveKey(password, salt)
            val nonce = ByteBuffer.allocate(12).putLong(fields.long)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val mode = if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE
            val buffer = ByteArray(CHUNK + TAG)
            // The authenticated length fixes the record count. Each record has its own nonce and tag.
            repeat(chunks) { index ->
                nonce.putInt(8, index)
                cipher.init(mode, key, GCMParameterSpec(TAG * 8, nonce.array()))
                cipher.updateAAD(header)
                val size = minOf(CHUNK.toLong(), length - index.toLong() * CHUNK).toInt()
                val n = size + if (decrypt) TAG else 0
                require(input.readNBytes(buffer, 0, n) == n) { "Truncated input" }
                val result = try {
                    cipher.doFinal(buffer, 0, n)
                } catch (_: AEADBadTagException) {
                    throw IllegalArgumentException("Incorrect password or modified encrypted artifact")
                }
                output.write(result)
            }
            require(input.read() == -1) { "Unexpected trailing data" }
        }
    }
}
