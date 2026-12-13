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
    fun parse(xml: String, maxDepth: Int): Element {
        require(maxDepth >= 1) { "maxDepth must be at least 1" }
        return Parser(xml, maxDepth).parseDocument()
    }

    private class Parser(private val s: String, private val maxDepth: Int) {
        private var pos = 0
        private val len: Int get() = s.length

        private fun fail(reason: String): Nothing =
            throw IllegalArgumentException("$reason (at offset $pos)")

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
            val attributes = LinkedHashMap<String, String>()
            // Start-tag: attributes up to '>' or '/>'.
            while (true) {
                skipTagWhitespace()
                if (pos >= len) fail("Unterminated start-tag <$tag>")
                when {
                    startsWith("/>") -> {
                        pos += 2
                        return Element(tag, attributes, emptyList(), "")
                    }
                    s[pos] == '>' -> {
                        pos++
                        return parseContent(tag, attributes, depth)
                    }
                    else -> {
                        val name = readName()
                        if (name.isEmpty()) fail("Expected an attribute name in <$tag>")
                        skipTagWhitespace()
                        if (pos >= len || s[pos] != '=') fail("Expected '=' after attribute $name")
                        pos++
                        skipTagWhitespace()
                        if (pos >= len || (s[pos] != '"' && s[pos] != '\'')) fail("Expected a quoted value for attribute $name")
                        val quote = s[pos++]
                        attributes[name] = readAttributeValue(quote)
                    }
                }
            }
        }

        private fun parseContent(tag: String, attributes: Map<String, String>, depth: Int): Element {
            val children = ArrayList<Element>()
            val text = StringBuilder()
            while (true) {
                if (pos >= len) fail("Unclosed element <$tag>")
                when {
                    startsWith("</") -> {
                        pos += 2
                        val close = readName()
                        skipTagWhitespace()
                        if (pos >= len || s[pos] != '>') fail("Expected '>' in closing tag </$close>")
                        pos++
                        if (close != tag) fail("Mismatched closing tag </$close> for <$tag>")
                        return Element(tag, attributes, children, text.toString())
                    }
                    startsWith("<!--") -> skipComment()
                    startsWith("<![CDATA[") -> {
                        val end = s.indexOf("]]>", pos + 9)
                        if (end < 0) fail("Unterminated CDATA section")
                        appendText(text, pos + 9, end)
                        pos = end + 3
                    }
                    startsWith("<?") -> skipPi()
                    startsWith("<!") -> fail("DOCTYPE is not allowed")
                    s[pos] == '<' -> {
                        val child = parseElement(depth + 1)
                        children.add(child)
                    }
                    else -> appendTextRun(text)
                }
            }
        }

        /** A raw text run up to the next '<' or '&', with entity decoding and line-ending normalisation. */
        private fun appendTextRun(text: StringBuilder) {
            var i = pos
            while (i < len && s[i] != '<' && s[i] != '&') i++
            appendText(text, pos, i)
            pos = i
            if (pos < len && s[pos] == '&') {
                text.append(readEntity())
            }
        }

        /** Append s[from, until) with XML line-ending normalisation (\r\n and \r become \n). */
        private fun appendText(text: StringBuilder, from: Int, until: Int) {
            var i = from
            while (i < until) {
                val c = s[i]
                if (c == '\r') {
                    text.append('\n')
                    i++
                    if (i < until && s[i] == '\n') i++
                } else {
                    text.append(c)
                    i++
                }
            }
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
                    val cp = when {
                        name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)
                        name.startsWith("#") -> name.substring(1).toIntOrNull()
                        else -> null
                    } ?: fail("Undefined entity &$name;")
                    if (cp < 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) fail("Bad character reference &$name;")
                    if (cp < 0x10000) {
                        cp.toChar().toString()
                    } else {
                        val v = cp - 0x10000
                        charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
                    }
                }
            }
        }

        private fun readName(): String {
            val start = pos
            while (pos < len) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '/' || c == '>' || c == '=' || c == '<') break
                pos++
            }
            return s.substring(start, pos)
        }

        private fun skipTagWhitespace() {
            while (pos < len && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) pos++
        }
    }
}
