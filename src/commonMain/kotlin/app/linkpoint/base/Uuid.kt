package app.linkpoint.base

import kotlin.random.Random

/**
 * A 128-bit UUID as used throughout the Second Life / OpenSim protocol
 * (agent IDs, asset IDs, inventory IDs, parcel IDs, ...).
 *
 * Pure common Kotlin — no platform APIs — so every linkpoint-base target
 * compiles this file unchanged.
 */
public class Uuid(
    public val mostSignificantBits: Long,
    public val leastSignificantBits: Long,
) {
    /** Canonical 8-4-4-4-12 lowercase hex form. */
    override fun toString(): String {
        val sb = StringBuilder(36)
        fun hex(value: Long, digits: Int) {
            for (shift in (digits - 1) * 4 downTo 0 step 4) {
                sb.append(HEX_DIGITS[((value ushr shift) and 0xF).toInt()])
            }
        }
        hex(mostSignificantBits ushr 32, 8); sb.append('-')
        hex(mostSignificantBits ushr 16, 4); sb.append('-')
        hex(mostSignificantBits, 4); sb.append('-')
        hex(leastSignificantBits ushr 48, 4); sb.append('-')
        hex(leastSignificantBits, 12)
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean =
        other is Uuid &&
            other.mostSignificantBits == mostSignificantBits &&
            other.leastSignificantBits == leastSignificantBits

    override fun hashCode(): Int {
        val folded = mostSignificantBits xor leastSignificantBits
        return (folded xor (folded ushr 32)).toInt()
    }

    public companion object {
        private const val HEX_DIGITS = "0123456789abcdef"

        public val ZERO: Uuid = Uuid(0L, 0L)

        /**
         * Generates a version-4 (random) UUID: 122 random bits, the
         * version nibble set to 4 and the variant bits to `10xx`
         * (RFC 4122). Common code via [kotlin.random.Random], so every
         * target generates one the same way. Replaces the core's
         * `java.util.UUID.randomUUID()` call sites (see
         * docs/UUID-DECISION.md).
         */
        public fun random(): Uuid {
            val bytes = ByteArray(16)
            Random.nextBytes(bytes)
            bytes[6] = (bytes[6].toInt() and 0x0F or 0x40).toByte()
            bytes[8] = (bytes[8].toInt() and 0x3F or 0x80).toByte()
            var msb = 0L
            var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (bytes[i].toLong() and 0xFF)
            for (i in 8 until 16) lsb = (lsb shl 8) or (bytes[i].toLong() and 0xFF)
            return Uuid(msb, lsb)
        }

        /**
         * Parses the canonical 36-character form; throws
         * [IllegalArgumentException] on malformed input. Same throwing
         * contract as `java.util.UUID.fromString`, but strict-canonical:
         * the lenient forms java accepts (short fields such as
         * `1-2-3-4-5`, over-long fields) are rejected — see
         * docs/UUID-DECISION.md for the audit showing no core call site
         * depends on them.
         */
        public fun fromString(text: String): Uuid =
            parse(text) ?: throw IllegalArgumentException("Invalid UUID string: $text")

        /** Parses the canonical 36-character form; returns null on malformed input. */
        public fun parse(text: String): Uuid? {
            if (text.length != 36) return null
            if (text[8] != '-' || text[13] != '-' || text[18] != '-' || text[23] != '-') return null
            fun field(start: Int, length: Int): Long? {
                var v = 0L
                for (i in start until start + length) {
                    val d = text[i].digitToIntOrNull(16) ?: return null
                    v = (v shl 4) or d.toLong()
                }
                return v
            }
            val a = field(0, 8) ?: return null
            val b = field(9, 4) ?: return null
            val c = field(14, 4) ?: return null
            val d = field(19, 4) ?: return null
            val e = field(24, 12) ?: return null
            return Uuid((a shl 32) or (b shl 16) or c, (d shl 48) or e)
        }
    }
}
