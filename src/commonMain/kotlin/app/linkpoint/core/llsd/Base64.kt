package app.linkpoint.core.llsd

/**
 * The XML seam's common Base64 codec (design: docs/XML-SEAM-DESIGN.md —
 * `java.util.Base64` in main code lived in exactly the seam's two files,
 * so the codec moves with the seam, not with seam #9). Used only by
 * [Llsd] and [app.linkpoint.core.login.XmlRpc], for LLSD `<binary>`
 * values and XML-RPC `<base64>` values.
 *
 * Semantics are `java.util.Base64`'s, pinned empirically against the
 * JDK before this port and kept honest by a JVM parity test
 * (`Base64ParityTest`):
 * - [encode] is `Base64.getEncoder()`: standard alphabet, padded, no
 *   line breaks.
 * - [decode] is `Base64.getMimeDecoder()`: every character outside the
 *   alphabet is ignored (LLSD binary values from servers may be
 *   line-wrapped), padding must complete the final unit exactly
 *   (`xx==` or `xxx=`; trailing extra `=` after a completed unit is
 *   ignored), an unpadded final unit of 2 or 3 sextets is accepted,
 *   and anything else malformed throws [IllegalArgumentException].
 */
object Base64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val SEXTET =
        IntArray(128) { -1 }.apply {
            for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
        }

    fun encode(data: ByteArray): String {
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= data.size) {
            val n =
                (data[i].toInt() and 0xFF shl 16) or (data[i + 1].toInt() and 0xFF shl 8) or
                    (data[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[n shr 18]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63]).append(
                ALPHABET[
                    n and
                        63,
                ],
            )
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = data[i].toInt() and 0xFF shl 16
                out.append(ALPHABET[n shr 18]).append(ALPHABET[n shr 12 and 63]).append("==")
            }
            2 -> {
                val n = (data[i].toInt() and 0xFF shl 16) or (data[i + 1].toInt() and 0xFF shl 8)
                out
                    .append(
                        ALPHABET[n shr 18],
                    ).append(ALPHABET[n shr 12 and 63])
                    .append(ALPHABET[n shr 6 and 63])
                    .append('=')
            }
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        val out = ByteArray(text.length * 3 / 4 + 3)
        var outPos = 0
        var pending = 0 // sextets accumulated for the current 4-unit
        var acc = 0
        var ended = false // a padded final unit has been consumed
        var needSecondPad = false // one '=' of an "xx==" ending seen
        for (c in text) {
            if (ended) {
                if (c == '=') continue // trailing pads after a completed unit are ignored, as in the JDK
                if (c.code < 128 &&
                    SEXTET[c.code] >= 0
                ) {
                    throw IllegalArgumentException("Data after a padded ending unit")
                }
                continue // non-alphabet characters are ignored everywhere
            }
            if (needSecondPad) {
                if (c == '=') {
                    out[outPos++] = (acc shr 4).toByte()
                    pending = 0
                    acc = 0
                    needSecondPad = false
                    ended = true
                    continue
                }
                if (c.code < 128 && SEXTET[c.code] >= 0) throw IllegalArgumentException("Wrong 4-byte ending unit")
                continue
            }
            when {
                c == '=' ->
                    when (pending) {
                        2 -> needSecondPad = true
                        3 -> {
                            out[outPos++] = (acc shr 10).toByte()
                            out[outPos++] = (acc shr 2).toByte()
                            pending = 0
                            acc = 0
                            ended = true
                        }
                        else -> throw IllegalArgumentException("Wrong 4-byte ending unit")
                    }
                c.code < 128 && SEXTET[c.code] >= 0 -> {
                    acc = (acc shl 6) or SEXTET[c.code]
                    pending++
                    if (pending == 4) {
                        out[outPos++] = (acc shr 16).toByte()
                        out[outPos++] = (acc shr 8).toByte()
                        out[outPos++] = acc.toByte()
                        pending = 0
                        acc = 0
                    }
                }
                else -> Unit // ignored, as the MIME decoder ignores it
            }
        }
        if (needSecondPad) throw IllegalArgumentException("Wrong 4-byte ending unit")
        when (pending) {
            0 -> Unit
            1 -> throw IllegalArgumentException("Last unit does not have enough valid bits")
            2 -> out[outPos++] = (acc shr 4).toByte()
            3 -> {
                out[outPos++] = (acc shr 10).toByte()
                out[outPos++] = (acc shr 2).toByte()
            }
        }
        return if (outPos == out.size) out else out.copyOf(outPos)
    }
}
