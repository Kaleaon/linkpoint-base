package app.linkpoint.core.digest

/**
 * Platform-neutral one-shot digests (WORK-QUEUE seam #5;
 * docs/MESSAGE-DIGEST-SEAM-DESIGN.md). Hand-rolled pure-Kotlin MD5
 * (RFC 1321) and SHA-256 (FIPS 180-4) in common code: no expect/actual,
 * no third-party library, no platform crypto API, so every target —
 * JVM today, the native targets as they come online — hashes
 * identically. Correctness is pinned by the published known-answer
 * vectors in `DigestsTest`, not by agreement with a platform
 * implementation.
 *
 * The two algorithms serve different masters (design §2) and must not
 * be conflated:
 *
 * - MD5 is protocol-mandated, not a security choice. The grid expects
 *   `"$1$"` + lowercase-hex MD5 for the login password hash and MD5
 *   hex for the `mac` / `id0` / `viewer_digest` login fields. MD5's
 *   cryptographic breakage is irrelevant here; "upgrading" the hash
 *   would break the wire. (A future linter flagging MD5 use should be
 *   answered with this paragraph, per design §8.)
 * - SHA-256 is a storage key (see `AccountKey`), never a credential:
 *   its only contract is determinism.
 *
 * One-shot only, deliberately: no streaming `update()` API exists. If
 * a future consumer needs one, that is a new design, not a quiet
 * extension of this one (design §4 rule 6).
 */
object Digests {

    fun md5(bytes: ByteArray): ByteArray {
        val bitLength = bytes.size.toLong() * 8
        val padded = pad(bytes, littleEndianLength = true, bitLength = bitLength)
        var a0 = 0x67452301
        var b0 = 0xefcdab89.toInt()
        var c0 = 0x98badcfe.toInt()
        var d0 = 0x10325476
        val m = IntArray(16)
        for (blockStart in padded.indices step 64) {
            for (i in 0 until 16) {
                val j = blockStart + i * 4
                m[i] = (padded[j].toInt() and 0xFF) or
                    ((padded[j + 1].toInt() and 0xFF) shl 8) or
                    ((padded[j + 2].toInt() and 0xFF) shl 16) or
                    ((padded[j + 3].toInt() and 0xFF) shl 24)
            }
            var a = a0
            var b = b0
            var c = c0
            var d = d0
            for (i in 0 until 64) {
                val f: Int
                val g: Int
                when (i / 16) {
                    0 -> { f = (b and c) or (b.inv() and d); g = i }
                    1 -> { f = (d and b) or (d.inv() and c); g = (5 * i + 1) % 16 }
                    2 -> { f = b xor c xor d; g = (3 * i + 5) % 16 }
                    else -> { f = c xor (b or d.inv()); g = (7 * i) % 16 }
                }
                val previousD = d
                d = c
                c = b
                b += (a + f + MD5_K[i] + m[g]).rotateLeft(MD5_S[i])
                a = previousD
            }
            a0 += a
            b0 += b
            c0 += c
            d0 += d
        }
        val out = ByteArray(16)
        for ((index, value) in listOf(a0, b0, c0, d0).withIndex()) {
            for (i in 0 until 4) out[index * 4 + i] = (value ushr (8 * i)).toByte()
        }
        return out
    }

    fun sha256(bytes: ByteArray): ByteArray {
        val bitLength = bytes.size.toLong() * 8
        val padded = pad(bytes, littleEndianLength = false, bitLength = bitLength)
        val h = SHA256_H.copyOf()
        val w = IntArray(64)
        for (blockStart in padded.indices step 64) {
            for (i in 0 until 16) {
                val j = blockStart + i * 4
                w[i] = ((padded[j].toInt() and 0xFF) shl 24) or
                    ((padded[j + 1].toInt() and 0xFF) shl 16) or
                    ((padded[j + 2].toInt() and 0xFF) shl 8) or
                    (padded[j + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h[0]
            var b = h[1]
            var c = h[2]
            var d = h[3]
            var e = h[4]
            var f = h[5]
            var g = h[6]
            var hh = h[7]
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + SHA256_K[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                hh = g
                g = f
                f = e
                e = d + t1
                d = c
                c = b
                b = a
                a = t1 + t2
            }
            h[0] += a
            h[1] += b
            h[2] += c
            h[3] += d
            h[4] += e
            h[5] += f
            h[6] += g
            h[7] += hh
        }
        val out = ByteArray(32)
        for (index in 0 until 8) {
            for (i in 0 until 4) out[index * 4 + i] = (h[index] ushr (24 - 8 * i)).toByte()
        }
        return out
    }

    /** Lowercase hex MD5 of the string's UTF-8 bytes — the login wire form. */
    fun md5Hex(text: String): String = md5(text.encodeToByteArray()).toHex()

    /** Lowercase hex SHA-256 of the string's UTF-8 bytes. */
    fun sha256Hex(text: String): String = sha256(text.encodeToByteArray()).toHex()

    /** Lowercase hex, two chars per byte, leading zeros kept — byte-identical to the old JVM `"%02x"` form. */
    fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (byte in this) {
            val value = byte.toInt() and 0xFF
            sb.append(digits[value ushr 4])
            sb.append(digits[value and 0x0F])
        }
        return sb.toString()
    }

    /**
     * The padding both algorithms share (design §4 rule 4): a `0x80`
     * byte, zeros up to 56 mod 64, then the 64-bit bit length —
     * little-endian for MD5, big-endian for SHA-256. The length field
     * is the part the 56/64-byte test vectors exist to catch.
     */
    private fun pad(bytes: ByteArray, littleEndianLength: Boolean, bitLength: Long): ByteArray {
        val zeroCount = (56 - (bytes.size + 1) % 64 + 64) % 64
        val padded = ByteArray(bytes.size + 1 + zeroCount + 8)
        bytes.copyInto(padded)
        padded[bytes.size] = 0x80.toByte()
        for (i in 0 until 8) {
            val shift = if (littleEndianLength) 8 * i else 8 * (7 - i)
            padded[padded.size - 8 + i] = (bitLength ushr shift).toByte()
        }
        return padded
    }

    // RFC 1321: K[i] = floor(2^32 * abs(sin(i + 1))), i = 0..63.
    private val MD5_K = intArrayOf(
        0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db, 0xc1bdceee.toInt(),
        0xf57c0faf.toInt(), 0x4787c62a, 0xa8304613.toInt(), 0xfd469501.toInt(),
        0x698098d8.toInt(), 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(),
        0x6b901122, 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821,
        0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51, 0xe9b6c7aa.toInt(),
        0xd62f105d.toInt(), 0x02441453, 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
        0x21e1cde6, 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed,
        0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9, 0x8d2a4c8a.toInt(),
        0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122, 0xfde5380c.toInt(),
        0xa4beea44.toInt(), 0x4bdecfa9, 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
        0x289b7ec6, 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05,
        0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8, 0xc4ac5665.toInt(),
        0xf4292244.toInt(), 0x432aff97, 0xab9423a7.toInt(), 0xfc93a039.toInt(),
        0x655b59c3, 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
        0x6fa87e4f, 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1,
        0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb, 0xeb86d391.toInt(),
    )

    // RFC 1321 per-round rotation amounts, rounds 1–4.
    private val MD5_S = intArrayOf(
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
        5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
        4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
        6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
    )

    // FIPS 180-4 §4.2.2: first 32 bits of the fractional parts of the
    // cube roots of the first 64 primes.
    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    // FIPS 180-4 §5.3.3: first 32 bits of the fractional parts of the
    // square roots of the first 8 primes.
    private val SHA256_H = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
}
