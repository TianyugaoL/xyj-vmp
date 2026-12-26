package cn.xingyeji.vmp.protect

import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.SignatureException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECKey
import java.security.interfaces.RSAKey

/** Raw detached signatures over the entire artifact. Trust comes from a separately supplied certificate. */
internal object ArtifactSignature {
    private fun signature(cert: X509Certificate): Signature {
        cert.checkValidity()
        require(cert.keyUsage?.firstOrNull() != false) { "Certificate does not allow digital signatures" }
        val algorithm = when (val key = cert.publicKey) {
            is ECKey -> {
                require(key.params.order.bitLength() >= 256) { "EC key must be at least 256 bits" }
                "SHA256withECDSA"
            }
            is RSAKey -> {
                require(key.modulus.bitLength() >= 2048) { "RSA key must be at least 2048 bits" }
                "SHA256withRSA"
            }
            else -> throw IllegalArgumentException("Expected an EC or RSA signing certificate")
        }
        return Signature.getInstance(algorithm)
    }

    private fun Signature.updateFrom(file: File) {
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                update(buffer, 0, n)
            }
        }
    }

    fun sign(file: File, store: File, alias: String, password: CharArray): ByteArray {
        ArtifactFormat.check(file)
        val keys = KeyStore.getInstance("PKCS12")
        store.inputStream().use { keys.load(it, password) }
        val key = keys.getKey(alias, password) as? PrivateKey
            ?: throw IllegalArgumentException("No private key for alias '$alias'")
        val cert = keys.getCertificate(alias) as? X509Certificate
            ?: throw IllegalArgumentException("Missing signing certificate for '$alias'")
        return signature(cert).run {
            initSign(key)
            updateFrom(file)
            sign()
        }
    }

    fun verify(file: File, certificate: File, detached: File) {
        require(file.isFile && certificate.isFile && detached.isFile) {
            "Expected regular files for the artifact, trusted certificate and signature"
        }
        val cert = certificate.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        val bytes = detached.inputStream().use { it.readNBytes(4097) }
        require(bytes.size in 1..4096) { "Invalid signature size" }
        val verifier = signature(cert)
        verifier.initVerify(cert)
        verifier.updateFrom(file)
        val valid = try {
            verifier.verify(bytes)
        } catch (_: SignatureException) {
            false
        }
        require(valid) { "Signature verification failed: $file" }
        ArtifactFormat.check(file)
    }
}
