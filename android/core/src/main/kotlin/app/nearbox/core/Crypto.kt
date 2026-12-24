package app.nearbox.core

import java.security.MessageDigest
import java.security.SecureRandom

object Crypto {
    private val rng = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }
    fun randomHex(n: Int): String = hex(randomBytes(n))

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    fun sha256Hex(b: ByteArray): String = hex(sha256(b))

    private val HEX = "0123456789abcdef".toCharArray()
    fun hex(b: ByteArray): String {
        val c = CharArray(b.size * 2)
        for (i in b.indices) {
            val v = b[i].toInt() and 0xff
            c[i * 2] = HEX[v ushr 4]
            c[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(c)
    }

    fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun eqHex(a: String?, b: String?): Boolean {
        if (a == null || b == null || a.length != b.length) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].lowercaseChar().code xor b[i].lowercaseChar().code)
        return r == 0
    }

    /** Six-digit pairing code (protocol section 4). */
    fun sas(idSender: String, idReceiver: String, nonceA: String, nonceB: String): String? {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("NEARBOX-SAS-1".toByteArray(Charsets.US_ASCII))
        for (h in listOf(idSender, idReceiver, nonceA, nonceB)) {
            val b = unhex(h) ?: return null
            if (b.size != 32) return null
            md.update(b)
        }
        val d = md.digest()
        val n = ((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or
            ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)
        return String.format("%06d", n % 1_000_000L)
    }
}

/** Streaming SHA-256 whose intermediate value can be read without ending it. */
class Hasher private constructor(private val md: MessageDigest) {
    constructor() : this(MessageDigest.getInstance("SHA-256"))

    fun update(b: ByteArray, off: Int = 0, len: Int = b.size) = md.update(b, off, len)

    /** Hex digest of what has been hashed so far; this hasher can keep going. */
    fun peekHex(): String = Crypto.hex((md.clone() as MessageDigest).digest())

    fun copy(): Hasher = Hasher(md.clone() as MessageDigest)

    fun hex(): String = Crypto.hex(md.digest())
}
