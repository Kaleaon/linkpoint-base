package app.linkpoint.base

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
