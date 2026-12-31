package app.linkpoint.core.llsd

import app.linkpoint.base.Uuid
import app.linkpoint.core.io.ByteCursor

/**
 * LLSD in its binary and notation encodings. Mesh assets carry their header in one of these and
 * their geometry in zlib-compressed binary LLSD. Binary maps/arrays/strings/binaries map to the
 * same Kotlin types as [Llsd].
 */
object LlsdBinary {
    class Parsed(
        val value: Any?,
        val end: Int,
    )

    private const val SENTINEL = "<? llsd/binary ?>"
    internal const val MAX_NESTING_DEPTH = 128

    /** Parse one value starting at [start]. Detects the optional `<? LLSD/Binary ?>` header and notation. */
    fun parse(
        data: ByteArray,
        start: Int = 0,
    ): Parsed {
        var pos = start
        // Skip an optional sentinel line.
        if (data.size - pos > SENTINEL.length && data[pos].toInt() == '<'.code) {
            val head = data.decodeToString(pos, pos + minOf(SENTINEL.length + 4, data.size - pos)).lowercase()
            if (head.startsWith("<?") && head.contains("llsd/binary")) {
                val nl =
                    (pos until data.size).firstOrNull { data[it].toInt() == '\n'.code }
                        ?: throw IllegalArgumentException("Unterminated LLSD header")
                pos = nl + 1
            }
        }
        require(pos < data.size) { "Empty LLSD" }
        // Notation maps open with { followed by a quote; binary maps with { followed by a 4-byte count.
        val notation =
            data[pos].toInt() == '{'.code &&
                pos + 1 < data.size &&
                Char(data[pos + 1].toInt() and 0xFFFF) in "'\" \n\r\t}"
        return if (notation) {
            LlsdNotation(data, pos).parseTop()
        } else {
            // Seam #6: the common cursor replaces the BE ByteBuffer; its guard
            // throws "Truncated LLSD" directly, so no underflow catch remains.
            val cur = ByteCursor(data, pos, truncatedMessage = "Truncated LLSD")
            val v = read(cur)
            Parsed(v, cur.pos)
        }
    }

    private fun read(
        b: ByteCursor,
        depth: Int = 0,
    ): Any? {
        require(depth <= MAX_NESTING_DEPTH) { "LLSD nesting depth exceeded" }
        require(b.remaining > 0) { "Truncated LLSD" }
        // Char(b.s8() and 0xFFFF) preserves signed 16-bit truncation for bytes >= 0x80,
        // including the 'Unknown LLSD type' message.
        return when (val t = Char(b.s8() and 0xFFFF)) {
            '!' -> null
            '1' -> true
            '0' -> false
            'i' -> b.s32BE()
            'r' -> b.f64BE()
            'u' -> {
                val msb = b.u64BE()
                val lsb = b.u64BE()
                Uuid(msb, lsb)
            }
            'b' -> bytes(b, b.s32BE())
            's', 'l' -> bytes(b, b.s32BE()).decodeToString()
            'd' -> LlsdDate(b.f64BE().toString())
            '[' -> {
                val n = b.s32BE()
                require(n in 0..1_000_000) { "Bad array length" }
                val list = ArrayList<Any?>(minOf(n, 1024))
                repeat(n) { list += read(b, depth + 1) }
                require(Char(b.s8() and 0xFFFF) == ']') { "Missing ]" }
                list
            }
            '{' -> {
                val n = b.s32BE()
                require(n in 0..1_000_000) { "Bad map length" }
                val map = LinkedHashMap<String, Any?>()
                repeat(n) {
                    require(Char(b.s8() and 0xFFFF) == 'k') { "Expected map key" }
                    val key = bytes(b, b.s32BE()).decodeToString()
                    map[key] = read(b, depth + 1)
                }
                require(Char(b.s8() and 0xFFFF) == '}') { "Missing }" }
                map
            }
            else -> throw IllegalArgumentException("Unknown LLSD type '$t'")
        }
    }

    private fun bytes(
        b: ByteCursor,
        n: Int,
    ): ByteArray {
        require(n >= 0 && n <= b.remaining) { "Truncated LLSD data" }
        return b.bytes(n)
    }
}

/** A small recursive-descent parser for LLSD notation (maps, arrays, scalars). */
internal class LlsdNotation(
    private val d: ByteArray,
    private var p: Int,
) {
    fun parseTop(): LlsdBinary.Parsed {
        val v = value()
        return LlsdBinary.Parsed(v, p)
    }

    private fun ws() {
        while (p < d.size && Char(d[p].toInt() and 0xFFFF).isWhitespace()) p++
    }

    private fun peek(): Char {
        require(p < d.size) { "Truncated LLSD notation" }
        return Char(d[p].toInt() and 0xFFFF)
    }

    private fun value(depth: Int = 0): Any? {
        require(depth <= LlsdBinary.MAX_NESTING_DEPTH) { "LLSD nesting depth exceeded" }
        ws()
        return when (val c = peek()) {
            '{' -> readMap(depth)
            '[' -> readArray(depth)
            else -> readScalar(c)
        }
    }

    private fun readScalar(c: Char): Any? =
        when (c) {
            '!' -> {
                p++
                null
            }
            '\'', '"' -> scalarString()
            'i' -> {
                p++
                number().toLong().toInt()
            }
            'r' -> {
                p++
                number().toDouble()
            }
            't', 'T' -> {
                word()
                true
            }
            'f', 'F' -> {
                word()
                false
            }
            '1' -> {
                p++
                true
            }
            '0' -> {
                p++
                false
            }
            'u' -> {
                p++
                Uuid.fromString(d.decodeToString(p, p + 36)).also { p += 36 }
            }
            'b' -> {
                p++
                if (peek() == '(') {
                    p++
                    val n = number().toInt()
                    require(peek() == ')') { "Expected ')'" }
                    p++
                    require(peek() == '"') { "Expected '\"'" }
                    p++
                    require(p + n <= d.size) { "Truncated binary" }
                    val out = d.copyOfRange(p, p + n)
                    p += n
                    require(peek() == '"') { "Expected closing '\"'" }
                    p++
                    out
                } else {
                    throw IllegalArgumentException("Unsupported base-encoded binary in notation")
                }
            }
            else -> throw IllegalArgumentException("Unexpected '$c' in LLSD notation")
        }

    private fun readMap(depth: Int): Map<String, Any?> {
        p++
        val m = LinkedHashMap<String, Any?>()
        ws()
        while (peek() != '}') {
            val k = scalarString()
            ws()
            require(peek() == ':') { "Expected ':' in notation map" }
            p++
            m[k] = value(depth + 1)
            ws()
            if (peek() == ',') {
                p++
                ws()
            }
        }
        p++
        return m
    }

    private fun readArray(depth: Int): List<Any?> {
        p++
        val l = ArrayList<Any?>()
        ws()
        while (peek() != ']') {
            l += value(depth + 1)
            ws()
            if (peek() == ',') {
                p++
                ws()
            }
        }
        p++
        return l
    }

    private fun word() {
        while (p < d.size && Char(d[p].toInt() and 0xFFFF).isLetter()) p++
    }

    private fun number(): String {
        val s = p
        while (p < d.size && Char(d[p].toInt() and 0xFFFF).let { it.isDigit() || it in "+-.eE" }) p++
        return d.decodeToString(s, p)
    }

    private fun scalarString(): String {
        val q = peek()
        p++
        val sb = StringBuilder()
        while (true) {
            val c = peek()
            if (c == q) {
                p++
                break
            }
            if (c == '\\') {
                p++
                sb.append(peek())
                p++
            } else {
                sb.append(c)
                p++
            }
        }
        return sb.toString()
    }
}
