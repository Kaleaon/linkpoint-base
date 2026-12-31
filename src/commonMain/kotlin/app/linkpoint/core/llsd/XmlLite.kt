package app.linkpoint.core.llsd

/**
 * A minimal hand-rolled XML parser in common code — the XML seam's
 * replacement for `DocumentBuilderFactory` + `org.w3c.dom` (design:
 * docs/XML-SEAM-DESIGN.md). It exists because the seam's two readers
 * ([Llsd.parseXml], [app.linkpoint.core.login.XmlRpc.parseResponse])
 * use exactly three DOM operations — element children, `tagName`,
 * `textContent` — so one deterministic parser gives one behaviour on
 * every target instead of four platform DOMs diverging.
 *
 * The tree is deliberately tiny: [Element.tag], [Element.attributes]
 * (parsed past correctly; the readers never read them),
 * [Element.children] (elements only, in document order) and
 * [Element.text] — the element's direct text nodes (entities decoded,
 * CDATA included), without duplicating descendant text into ancestors.
 *
 * Behaviour contract (audited from the two readers, not a wish list):
 * - Elements, self-closing tags, attributes (quoted values may contain
 *   `>`), text, comments `<!-- … -->` (skipped), processing
 *   instructions `<? … ?>` (skipped, incl. the `<?xml …?>`
 *   declaration), CDATA `<![CDATA[…]]>` (kept as text).
 * - Entity decoding in text and attribute values: the five predefined
 *   (`&amp; &lt; &gt; &quot; &apos;`) plus numeric refs (`&#…;`,
 *   `&#x…;`). Anything else throws — there is no DTD, no external
 *   entity, no entity expansion, ever.
 * - XXE hardening is stronger than the DOM setup it replaces: any
 *   `<!DOCTYPE` is rejected outright and nothing external is ever
 *   fetched. (`LoginTest.llsdRejectsDoctype` asserted the throw under
 *   the DOM parser; the ported common test keeps asserting it.)
 * - Whitespace is preserved verbatim inside text (the readers own
 *   trimming, as under the DOM); line endings are normalised
 *   (`\r\n` / `\r` → `\n`) exactly as an XML parser does (spec §2.11),
 *   which the DOM readers relied on. Character references bypass that
 *   normalisation, also as in the DOM.
 * - Every malformed input throws [IllegalArgumentException]: DOCTYPE
 *   anywhere, undefined entity, mismatched or unclosed tag, junk after
 *   the root element, empty input, or nesting deeper than [DEFAULT_MAX_DEPTH]
 *   (or the caller-supplied `maxDepth`).
 */
object XmlLite {
    const val DEFAULT_MAX_DEPTH: Int = 128

    data class Element(
        val tag: String,
        val attributes: Map<String, String>,
        val children: List<Element>,
        val text: String,
    )

    /** Parse [xml] and return the root element. Throws [IllegalArgumentException] on malformed input. */
    fun parse(xml: String): Element = parse(xml, DEFAULT_MAX_DEPTH)

    /**
     * Parse [xml] with a custom [maxDepth] element nesting limit and return the root element.
     * Throws [IllegalArgumentException] on malformed input or if nesting exceeds [maxDepth].
     */
    fun parse(
        xml: String,
        maxDepth: Int,
    ): Element {
        require(maxDepth >= 1) { "maxDepth must be at least 1" }
        return Parser(xml, maxDepth).parseDocument()
    }

    private class Parser(
        private val s: String,
        private val maxDepth: Int,
    ) {
        private var pos = 0
        private val len: Int get() = s.length

        private fun fail(reason: String): Nothing = throw IllegalArgumentException("$reason (at offset $pos)")

        fun parseDocument(): Element {
            if (pos < len && s[pos] == '\uFEFF') pos++ // U+FEFF BOM, as the DOM byte path accepts
            skipMisc()
            if (pos >= len) fail("Empty XML document")
            val root = parseElement(depth = 1)
            skipMisc()
            if (pos < len) fail("Junk after the root element")
            return root
        }

        /** Skip whitespace, comments and processing instructions around the root. A DOCTYPE fails. */
        private fun skipMisc() {
            while (pos < len) {
                when {
                    s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n' -> pos++
                    startsWith("<!--") -> skipComment()
                    startsWith("<?") -> skipPi()
                    startsWith("<!") -> fail("DOCTYPE is not allowed")
                    else -> return
                }
            }
        }

        private fun startsWith(prefix: String): Boolean = s.startsWith(prefix, pos)

        private fun skipComment() {
            val end = s.indexOf("-->", pos + 4)
            if (end < 0) fail("Unterminated comment")
            pos = end + 3
        }

        private fun skipPi() {
            val end = s.indexOf("?>", pos + 2)
            if (end < 0) fail("Unterminated processing instruction")
            pos = end + 2
        }

        private fun parseElement(depth: Int): Element {
            if (depth > maxDepth) fail("XML nesting depth exceeds limit of $maxDepth")
            if (pos >= len || s[pos] != '<') fail("Expected '<'")
            pos++
            val tag = readName()
            if (tag.isEmpty()) fail("Expected a tag name")
            var attributes: LinkedHashMap<String, String>? = null
            // Start-tag: attributes up to '>' or '/>'.
            while (true) {
                skipTagWhitespace()
                if (pos >= len) fail("Unterminated start-tag <$tag>")
                when {
                    startsWith("/>") -> {
                        pos += 2
                        return Element(tag, attributes ?: emptyMap(), emptyList(), "")
                    }
                    s[pos] == '>' -> {
                        pos++
                        return parseContent(tag, attributes ?: emptyMap(), depth)
                    }
                    else -> {
                        val name = readName()
                        if (name.isEmpty()) fail("Expected an attribute name in <$tag>")
                        skipTagWhitespace()
                        if (pos >= len || s[pos] != '=') fail("Expected '=' after attribute $name")
                        pos++
                        skipTagWhitespace()
                        if (pos >= len || (s[pos] != '"' && s[pos] != '\'')) {
                            fail("Expected a quoted value for attribute $name")
                        }
                        val quote = s[pos++]
                        val map = attributes ?: LinkedHashMap<String, String>().also { attributes = it }
                        map[name] = readAttributeValue(quote)
                    }
                }
            }
        }

        private fun parseContent(
            tag: String,
            attributes: Map<String, String>,
            depth: Int,
        ): Element {
            var children: ArrayList<Element>? = null
            var textStart = -1
            var textEnd = -1
            var textBuf: StringBuilder? = null
            while (true) {
                if (pos >= len) fail("Unclosed element <$tag>")
                when {
                    startsWith("</") -> {
                        consumeClosingTag(tag)
                        val text = buildElementText(textBuf, textStart, textEnd)
                        return Element(tag, attributes, children ?: emptyList(), text)
                    }
                    startsWith("<!--") -> skipComment()
                    startsWith("<![CDATA[") -> {
                        val buf = ensureTextBuf(textBuf, textStart, textEnd)
                        textBuf = buf
                        textStart = -1
                        consumeCdata(buf)
                    }
                    startsWith("<?") -> skipPi()
                    startsWith("<!") -> fail("DOCTYPE is not allowed")
                    s[pos] == '<' -> {
                        val child = parseElement(depth + 1)
                        val list = children ?: ArrayList<Element>().also { children = it }
                        list.add(child)
                    }
                    else -> {
                        val start = pos
                        val end = scanTextEnd(start)
                        if (isCleanSingleRun(textBuf, textStart, end)) {
                            pos = end
                            textStart = start
                            textEnd = end
                        } else {
                            val buf = ensureTextBuf(textBuf, textStart, textEnd)
                            textBuf = buf
                            textStart = -1
                            appendTextInto(buf, start, end)
                        }
                    }
                }
            }
        }

        private fun isCleanSingleRun(
            textBuf: StringBuilder?,
            textStart: Int,
            end: Int,
        ): Boolean = textBuf == null && textStart < 0 && (end >= len || s[end] == '<')

        private fun appendTextInto(
            buf: StringBuilder,
            start: Int,
            end: Int,
        ) {
            if (end > start) buf.append(s, start, end)
            appendRemainingText(buf, end)
        }

        private fun buildElementText(
            textBuf: StringBuilder?,
            textStart: Int,
            textEnd: Int,
        ): String =
            when {
                textBuf != null -> textBuf.toString()
                textStart >= 0 -> s.substring(textStart, textEnd)
                else -> ""
            }

        private fun ensureTextBuf(
            buf: StringBuilder?,
            textStart: Int,
            textEnd: Int,
        ): StringBuilder =
            buf ?: StringBuilder().also { sb ->
                if (textStart >= 0) sb.append(s, textStart, textEnd)
            }

        private fun consumeClosingTag(tag: String) {
            pos += 2
            val closeStart = pos
            skipName()
            val closeEnd = pos
            skipTagWhitespace()
            if (pos >= len || s[pos] != '>') {
                fail("Expected '>' in closing tag </${s.substring(closeStart, closeEnd)}>")
            }
            pos++
            val lengthMatches = (closeEnd - closeStart) == tag.length
            if (!lengthMatches || !s.regionMatches(closeStart, tag, 0, tag.length)) {
                fail("Mismatched closing tag </${s.substring(closeStart, closeEnd)}> for <$tag>")
            }
        }

        private fun consumeCdata(buf: StringBuilder) {
            val end = s.indexOf("]]>", pos + 9)
            if (end < 0) fail("Unterminated CDATA section")
            appendText(buf, pos + 9, end)
            pos = end + 3
        }

        private fun scanTextEnd(start: Int): Int {
            var i = start
            while (i < len) {
                val c = s[i]
                if (c == '<' || c == '&' || c == '\r') break
                i++
            }
            return i
        }

        private fun appendRemainingText(
            buf: StringBuilder,
            from: Int,
        ) {
            var i = from
            while (i < len) {
                val c = s[i]
                if (c == '<' || c == '&') break
                i++
            }
            if (i > from) appendText(buf, from, i)
            pos = i
            if (pos < len && s[pos] == '&') {
                buf.append(readEntity())
            }
        }

        /** Append s[from, until) with XML line-ending normalisation (\r\n and \r become \n). */
        private fun appendText(
            text: StringBuilder,
            from: Int,
            until: Int,
        ) {
            var i = from
            var runStart = from
            while (i < until) {
                if (s[i] == '\r') {
                    if (i > runStart) text.append(s, runStart, i)
                    text.append('\n')
                    i++
                    if (i < until && s[i] == '\n') i++
                    runStart = i
                } else {
                    i++
                }
            }
            if (i > runStart) text.append(s, runStart, i)
        }

        private fun readAttributeValue(quote: Char): String {
            val out = StringBuilder()
            while (true) {
                if (pos >= len) fail("Unterminated attribute value")
                val c = s[pos]
                when {
                    c == quote -> {
                        pos++
                        return out.toString()
                    }
                    c == '&' -> out.append(readEntity())
                    c == '\r' -> {
                        out.append('\n')
                        pos++
                        if (pos < len && s[pos] == '\n') pos++
                    }
                    else -> {
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        /** Decode one entity or character reference at the current '&'. Anything undefined throws. */
        private fun readEntity(): String {
            val semi = s.indexOf(';', pos + 1)
            if (semi < 0 || semi - pos > 12) fail("Unterminated entity reference")
            val name = s.substring(pos + 1, semi)
            pos = semi + 1
            return when (name) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> {
                    val cp =
                        when {
                            name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)
                            name.startsWith("#") -> name.substring(1).toIntOrNull()
                            else -> null
                        } ?: fail("Undefined entity &$name;")
                    if (cp < 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) fail("Bad character reference &$name;")
                    if (cp < 0x10000) {
                        Char(cp).toString()
                    } else {
                        val v = cp - 0x10000
                        charArrayOf(Char(0xD800 + (v shr 10)), Char(0xDC00 + (v and 0x3FF))).concatToString()
                    }
                }
            }
        }

        private fun skipName() {
            while (pos < len) {
                val c = s[pos]
                if (c == ' ' ||
                    c == '\t' ||
                    c == '\r' ||
                    c == '\n' ||
                    c == '/' ||
                    c == '>' ||
                    c == '=' ||
                    c == '<'
                ) {
                    break
                }
                pos++
            }
        }

        private fun readName(): String {
            val start = pos
            skipName()
            return s.substring(start, pos)
        }

        private fun skipTagWhitespace() {
            while (pos < len && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) pos++
        }
    }
}
