package cn.xingyeji.vm

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.protect.ArtifactFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.Adler32
import java.util.zip.CRC32
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ArtifactProtectionTest {
    private fun inDirectory(block: (File) -> Unit) {
        val dir = createTempDirectory("vmp protect ").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun protect(vararg args: String, password: String? = null): String {
        val output = mutableListOf<String>()
        VmCli({ password }) { output.add(it) }.execute(listOf("protect") + args)
        return output.single()
    }

    // Empty DEX with a map containing the header and the map itself.
    private fun dex(version: String = "035", count: Int = 1): ByteArray {
        val header = if (version == "041") 120 else 112
        val length = header + 28
        val data = ByteBuffer.allocate(length * count).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { index ->
            val start = index * length
            data.position(start)
            data.put("dex\n$version\u0000".toByteArray())
            data.position(start + 32)
            data.putInt(length).putInt(header).putInt(0x12345678)
            data.putInt(start + 52, start + header)
            if (version == "041") {
                data.putInt(start + 112, data.capacity()).putInt(start + 116, start)
            } else {
                data.putInt(start + 104, 28).putInt(start + 108, header)
            }
            data.position(start + header)
            data.putInt(2).putInt(0).putInt(1).putInt(start)
            data.putInt(0x1000).putInt(1).putInt(start + header)
            val digest = MessageDigest.getInstance("SHA-1")
            digest.update(data.array(), start + 32, length - 32)
            data.position(start + 12)
            data.put(digest.digest())
            val checksum = Adler32().apply { update(data.array(), start + 12, length - 12) }
            data.putInt(start + 8, checksum.value.toInt())
        }
        return data.array()
    }

    private fun jar(file: File, vararg entries: Pair<String, ByteArray>) {
        JarOutputStream(file.outputStream()).use { out ->
            for ((name, bytes) in entries) {
                out.putNextEntry(JarEntry(name).apply {
                    method = JarEntry.STORED
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                })
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    @Test fun checksMixedInputsWithoutRunningCodeAndReportsAllFailures() = inDirectory { dir ->
        val dex = dir.resolve("classes.DEX").apply { writeBytes(dex("041", 2)) }
        val jar = dir.resolve("library.jar")
        val classBytes = javaClass.getResourceAsStream("ArtifactProtectionTest.class")!!.use { it.readBytes() }
        jar(jar, "Example.class" to classBytes)
        val badDex = dir.resolve("bad.dex").apply { writeBytes(dex().apply { this[8]++ }) }
        val badJar = dir.resolve("bad.jar").apply { writeText("not an archive") }
        val messages = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val cli = VmCli({ null }, { messages.add(it) }, { errors.add(it) })
        val failure = assertFailsWith<IllegalArgumentException> {
            cli.execute(listOf("check", badDex.path, dex.path, badJar.path, jar.path, "src/test/fixtures/sum.xyj"))
        }
        assertEquals("2 of 5 checks failed", failure.message)
        assertContains(errors[0], "DEX checksum mismatch")
        assertContains(errors[1], badJar.name)
        assertContains(messages, "OK $dex DEX headers=2")
        assertContains(messages, "OK $jar JAR files=1 classes=1")
        assertEquals(3, messages.size)
        assertContains(protect("check", dex.path), "DEX headers=2")
        assertFails { cli.execute(listOf("check", "-O1", dex.path)) }
    }

    @Test fun rejectsBrokenDexHeadersMapsAndDigests() = inDirectory { dir ->
        val file = dir.resolve("classes.dex")
        for ((reason, bytes) in listOf(
            "Truncated DEX header" to dex().copyOf(100),
            "Invalid DEX magic" to dex("099"),
            "Invalid DEX header or file size" to dex().apply { this[32]++ },
            "Invalid DEX endian" to dex().apply { this[40]++ },
            "Invalid DEX map offset" to dex().apply { this[52]++ },
            "Missing DEX map entry for table 1" to dex().apply { this[56]++ },
            "Invalid DEX data section" to dex().apply { this[104]++ },
            "Invalid DEX map length" to dex().apply { this[112]++ },
            "Invalid DEX map entry" to dex().apply { this[129] = 0 },
            "Invalid DEX container bounds" to dex("041", 2).apply { this[148 + 116]++ },
            "DEX SHA-1 field mismatch" to dex().apply {
                this[12]++
                val checksum = Adler32()
                checksum.update(this, 12, size - 12)
                ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(8, checksum.value.toInt())
            }
        )) {
            file.writeBytes(bytes)
            val failure = assertFailsWith<IllegalArgumentException>(reason) { ArtifactFormat.check(file) }
            assertContains(failure.message.orEmpty(), reason)
        }
    }

    @Test fun rejectsUnsafeJarPathsBrokenClassHeadersAndBadCrc() = inDirectory { dir ->
        val file = dir.resolve("test.jar")
        for (name in listOf("../outside", "/absolute", "dir\\file", "a//b", "bad.class")) {
            jar(file, name to byteArrayOf(1))
            assertFailsWith<IllegalArgumentException>(name) { ArtifactFormat.check(file) }
        }
        jar(file, "item/" to byteArrayOf(), "item" to byteArrayOf(1))
        assertContains(assertFails { ArtifactFormat.check(file) }.message.orEmpty(), "Duplicate JAR entry")
        jar(file, "data" to "payload".toByteArray())
        val bytes = file.readBytes()
        val offset = bytes.toString(Charsets.ISO_8859_1).indexOf("payload")
        bytes[offset]++
        file.writeBytes(bytes)
        assertContains(assertFails { ArtifactFormat.check(file) }.message.orEmpty(), "CRC mismatch")
    }

    @Test fun encryptedArtifactsRoundTripWithoutOverwritingExistingFiles() = inDirectory { dir ->
        val dexFile = dir.resolve("classes.dex").apply { writeBytes(dex()) }
        val jarFile = dir.resolve("large.jar")
        jar(jarFile, "data" to ByteArray(1024 * 1024 + 7) { it.toByte() })
        for (source in listOf(dexFile, jarFile)) {
            val encrypted = dir.resolve("${source.name}.vme")
            val restored = dir.resolve("restored.${source.extension}")
            val original = source.readBytes()
            val pass = "test only 🌍"
            protect("encrypt", "--password-stdin", source.path, encrypted.path, password = pass)
            protect("decrypt", "--password-stdin", encrypted.path, restored.path, password = pass)
            assertContentEquals(original, restored.readBytes())
            assertFails { protect("decrypt", "--password-stdin", encrypted.path, source.path, password = pass) }
            assertContentEquals(original, source.readBytes())
            assertTrue(restored.delete())
            val saved = encrypted.readBytes()
            for (modified in listOf(saved.copyOf(saved.size - 1), saved + 0, saved.copyOf().apply { this[lastIndex]++ })) {
                encrypted.writeBytes(modified)
                assertFails { protect("decrypt", "--password-stdin", encrypted.path, restored.path, password = pass) }
                assertFalse(restored.exists())
                assertFalse(dir.list()!!.any { it.startsWith(".vmp-") })
            }
        }
    }

    @Test fun encryptionUsesFreshRandomnessAndRejectsWrongPasswordOrType() = inDirectory { dir ->
        val file = dir.resolve("classes.dex").apply { writeBytes(dex()) }
        val a = dir.resolve("a.vme")
        val b = dir.resolve("b.vme")
        for (out in listOf(a, b)) {
            protect("encrypt", "--password-stdin", file.path, out.path, password = "test password")
        }
        assertFalse(a.readBytes().contentEquals(b.readBytes()))
        for (target in listOf("new.dex", "new.jar")) {
            val result = dir.resolve(target)
            assertFails { protect("decrypt", "--password-stdin", a.path, result.path, password = "wrong") }
            assertFalse(result.exists())
        }
        assertFails { protect("encrypt", "--password-stdin", file.path, dir.resolve("c.vme").path, password = "") }
    }

    @Test fun detachedSignaturesRequireTheTrustedKeyAndUnchangedBytes() = inDirectory { dir ->
        val keys = dir.resolve("release.p12")
        val cert = dir.resolve("trusted.cer")
        val pass = "test key password"
        val tool = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/$tool").path, "-genkeypair", "-alias", "release",
            "-keystore", keys.path, "-storetype", "PKCS12", "-storepass:env", "TEST_PASS",
            "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=Test"
        ).apply { environment()["TEST_PASS"] = pass }.redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), log)
        val store = KeyStore.getInstance("PKCS12")
        keys.inputStream().use { store.load(it, pass.toCharArray()) }
        cert.writeBytes(store.getCertificate("release").encoded)
        val dexFile = dir.resolve("classes.dex").apply { writeBytes(dex()) }
        val jarFile = dir.resolve("example.jar")
        jar(jarFile, "resource" to byteArrayOf(7))
        for (source in listOf(dexFile, jarFile)) {
            val original = source.readBytes()
            val signature = File("$source.sig")
            val sign = arrayOf("sign", "--password-stdin", keys.path, "release", source.path)
            assertFails { protect(*sign, password = "wrong") }
            assertFalse(signature.exists())
            protect(*sign, password = pass)
            assertContentEquals(original, source.readBytes())
            assertFails { protect(*sign, password = pass) }
            assertEquals("Verified $source", protect("verify", cert.path, source.path))
            source.appendBytes(byteArrayOf(1))
            assertContains(assertFails { protect("verify", cert.path, source.path) }.message.orEmpty(), "verification failed")
            source.writeBytes(original)
            signature.writeBytes(byteArrayOf(1))
            assertFails { protect("verify", cert.path, source.path) }
        }
    }
}
