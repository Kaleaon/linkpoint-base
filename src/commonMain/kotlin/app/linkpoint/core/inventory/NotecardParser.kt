package app.linkpoint.core.inventory

/**
 * Decodes Second Life / OpenSim notecard assets (`AT_NOTECARD = 7`).
 *
 * Official `LLNotecard::importStream` wire format (`llnotecard.cpp`):
 * ```
 * Linden text version 2
 * {
 * LLEmbeddedItems version 1
 * {
 * count 0
 * }
 * Text length <byte_count>
 * <byte_count UTF-8 bytes>}
 * ```
 * Notice `Text length` specifies the UTF-8 **byte** length of the body, not UTF-16 code units.
 * If the asset is raw UTF-8 text without a `Linden text version` header (e.g. a custom OpenSim
 * text asset), the full UTF-8 string is returned directly.
 */
/**
 * Canonical notecard codec for every Linkpoint shell (base consolidation,
 * 2026-12-10, Joe's order). This is the live Android upload path's encoder
 * moved to commonMain: [encodeLindenNotecard] does NOT normalize CR/CRLF in
 * the body (byte length is the UTF-8 length as given), while
 * [extractBodyText] normalizes CRLF to LF on decode. The dead Android
 * `NotecardEncoder` twin (which normalized CR on encode) is superseded by
 * this object; shells must not re-implement either direction.
 */
object NotecardParser {
    private val HEADER_PREFIX = "Linden text version ".encodeToByteArray()
    private val TEXT_LENGTH_MARKER = "Text length ".encodeToByteArray()

    fun extractBodyText(assetBytes: ByteArray): String {
        if (assetBytes.isEmpty()) return ""
        val startOffset = skipUtf8Bom(assetBytes)
        val headerStart = skipHorizontalWhitespace(assetBytes, startOffset, assetBytes.size)
        if (!startsWithAt(assetBytes, headerStart, HEADER_PREFIX)) {
            return decodeCleanUtf8(assetBytes, startOffset, assetBytes.size - startOffset)
        }

        // Scan line-by-line in raw bytes for the outer `Text length <N>` header so multi-byte UTF-8
        // inside embedded item names or body text never skews byte offsets.
        var cursor = startOffset
        var braceDepth = 0
        while (cursor < assetBytes.size) {
            val lineEnd = indexOfByte(assetBytes, '\n'.code.toByte(), cursor)
            val contentEnd = when {
                lineEnd == -1 -> assetBytes.size
                lineEnd > cursor && assetBytes[lineEnd - 1] == '\r'.code.toByte() -> lineEnd - 1
                else -> lineEnd
            }
            val trimmedStart = skipHorizontalWhitespace(assetBytes, cursor, contentEnd)
            // Outer notecard block is braceDepth == 1 (`Linden text version N` followed by `{`).
            // Embedded items live at braceDepth >= 2, so checking braceDepth == 1 avoids mistaking
            // an embedded item's description for the outer `Text length` header.
            if (braceDepth <= 1 && startsWithAt(assetBytes, trimmedStart, TEXT_LENGTH_MARKER, contentEnd)) {
                val lengthStr = assetBytes
                    .copyOfRange(trimmedStart + TEXT_LENGTH_MARKER.size, contentEnd)
                    .decodeToString()
                    .trim()
                val byteLength = lengthStr.toIntOrNull()
                if (byteLength != null && lineEnd != -1) {
                    val bodyStart = lineEnd + 1
                    val safeLen = byteLength.coerceAtLeast(0).coerceAtMost(assetBytes.size - bodyStart)
                    return decodeCleanUtf8(assetBytes, bodyStart, safeLen)
                }
            }

            // Track `{` and `}` depth on header lines prior to `Text length`.
            for (i in trimmedStart until contentEnd) {
                when (assetBytes[i]) {
                    '{'.code.toByte() -> braceDepth++
                    '}'.code.toByte() -> if (braceDepth > 0) braceDepth--
                }
            }
            if (lineEnd == -1) break
            cursor = lineEnd + 1
        }

        return decodeCleanUtf8(assetBytes, startOffset, assetBytes.size - startOffset)
    }

    /** Encodes a plain UTF-8 string into a standard `Linden text version 2` notecard payload. */
    fun encodeLindenNotecard(bodyText: String): ByteArray {
        val utf8Body = bodyText.encodeToByteArray()
        val header = buildString {
            append("Linden text version 2\n")
            append("{\n")
            append("LLEmbeddedItems version 1\n")
            append("{\n")
            append("count 0\n")
            append("}\n")
            append("Text length ${utf8Body.size}\n")
        }.encodeToByteArray()
        val trailer = "\n}\n".encodeToByteArray()
        return header + utf8Body + trailer
    }

    private fun decodeCleanUtf8(bytes: ByteArray, offset: Int, length: Int): String {
        if (length <= 0) return ""
        // Strip trailing NUL terminator if present in legacy assets.
        var actualLen = length
        while (actualLen > 0 && bytes[offset + actualLen - 1] == 0.toByte()) {
            actualLen--
        }
        return bytes.copyOfRange(offset, offset + actualLen).decodeToString().replace("\r\n", "\n")
    }

    private fun skipUtf8Bom(bytes: ByteArray): Int =
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) 3 else 0

    private fun skipHorizontalWhitespace(bytes: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i < to && (bytes[i] == ' '.code.toByte() || bytes[i] == '\t'.code.toByte())) i++
        return i
    }

    private fun indexOfByte(bytes: ByteArray, target: Byte, from: Int): Int {
        for (i in from until bytes.size) {
            if (bytes[i] == target) return i
        }
        return -1
    }

    private fun startsWithAt(bytes: ByteArray, offset: Int, prefix: ByteArray, limit: Int = bytes.size): Boolean {
        if (offset < 0 || offset + prefix.size > limit) return false
        for (i in prefix.indices) {
            if (bytes[offset + i] != prefix[i]) return false
        }
        return true
    }
}
