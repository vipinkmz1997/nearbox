package app.nearbox.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec

/** One P-256 key and self-signed certificate per install. Device ID = SHA-256 of the SubjectPublicKeyInfo. */
class Identity(val certDer: ByteArray, val privateKey: PrivateKey) {
    val cert: X509Certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(certDer.inputStream()) as X509Certificate
    val deviceId: String = Der.deviceIdFromCert(certDer) ?: throw IllegalArgumentException("invalid certificate")
    val shortId: String get() = shortId(deviceId)

    companion object {
        fun shortId(id: String) = if (id.length >= 8) "${id.substring(0, 4)}-${id.substring(4, 8)}" else id

        fun generate(): Identity {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val kp = kpg.generateKeyPair()
            return Identity(Der.selfSignedCert(kp.public.encoded, kp.private), kp.private)
        }

        fun fromParts(certDer: ByteArray, pkcs8: ByteArray): Identity {
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            return Identity(certDer, key)
        }

        /** Loads identity.cert / identity.key from [dir], creating them on first run. */
        fun loadOrCreate(dir: File): Identity {
            val c = File(dir, "identity.cert")
            val k = File(dir, "identity.key")
            if (c.isFile && k.isFile) {
                runCatching { return fromParts(c.readBytes(), k.readBytes()) }
            }
            dir.mkdirs()
            val id = generate()
            c.writeBytes(id.certDer)
            k.writeBytes(id.privateKey.encoded)
            return id
        }
    }
}

/** Just enough DER to build a self-signed certificate and read a SubjectPublicKeyInfo. */
object Der {
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }

    fun tlv(tag: Int, vararg content: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().also { o -> content.forEach { o.write(it) } }.toByteArray()
        return ByteArrayOutputStream().also { o ->
            o.write(tag)
            o.write(len(body.size))
            o.write(body)
        }.toByteArray()
    }

    private fun seq(vararg c: ByteArray) = tlv(0x30, *c)
    private val ECDSA_SHA256 = seq(byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02))

    private fun name(cn: String) = seq(
        tlv(0x31, seq(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0c, cn.toByteArray(Charsets.UTF_8)))),
    )

    fun selfSignedCert(spki: ByteArray, key: PrivateKey): ByteArray {
        val serialBytes = Crypto.randomBytes(16)
        serialBytes[0] = ((serialBytes[0].toInt() and 0x7f) or 0x40).toByte() // positive, no leading zero
        val serial = tlv(0x02, BigInteger(1, serialBytes).toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it })
        val validity = seq(
            tlv(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)),
            tlv(0x18, "20991231235959Z".toByteArray(Charsets.US_ASCII)),
        )
        val tbs = seq(
            tlv(0xa0, tlv(0x02, byteArrayOf(2))),
            serial,
            ECDSA_SHA256,
            name("nearbox"),
            validity,
            name("nearbox"),
            spki,
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(key)
            update(tbs)
        }.sign()
        return seq(tbs, ECDSA_SHA256, tlv(0x03, byteArrayOf(0), sig))
    }

    /** Returns (tag, contentStart, contentEnd, elementEnd) of the element at [off]. */
    private fun read(b: ByteArray, off: Int, end: Int): IntArray? {
        if (off + 2 > end) return null
        val tag = b[off].toInt() and 0xff
        val l0 = b[off + 1].toInt() and 0xff
        var p = off + 2
        val len: Int
        if (l0 < 0x80) {
            len = l0
        } else {
            val n = l0 and 0x7f
            if (n == 0 || n > 3 || p + n > end) return null
            var l = 0
            for (k in 0 until n) l = (l shl 8) or (b[p + k].toInt() and 0xff)
            p += n
            len = l
        }
        if (p + len > end) return null
        return intArrayOf(tag, p, p + len, p + len)
    }

    fun deviceIdFromCert(cert: ByteArray): String? {
        val c = read(cert, 0, cert.size) ?: return null
        val tbs = read(cert, c[1], c[2]) ?: return null
        var p = tbs[1]
        val first = read(cert, p, tbs[2]) ?: return null
        if (first[0] == 0xa0) p = first[3]
        repeat(5) {
            val e = read(cert, p, tbs[2]) ?: return null
            p = e[3]
        }
        val spki = read(cert, p, tbs[2]) ?: return null
        if (spki[0] != 0x30) return null
        return Crypto.sha256Hex(cert.copyOfRange(p, spki[3]))
    }
}
