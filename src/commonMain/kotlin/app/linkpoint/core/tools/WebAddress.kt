package app.linkpoint.core.tools

/**
 * A minimal web-address parser — the common replacement for the
 * `java.net.URI` use in Contacts' WEB link validation (seam #9,
 * docs/STREAMS-SEAM-DESIGN.md §2 9d). Validation-only: nothing is
 * resolved or normalised; the pieces the validator reads (scheme,
 * userInfo, host, rawPath) reproduce `java.net.URI`'s answers, and
 * [text] is the effective input string, which is what `URI.toString()`
 * returns for every well-formed input (both pinned against the JDK
 * over the design's §6 V4 corpus at landing).
 *
 * The JDK behaviours reproduced, each verified by probe:
 *  - a missing scheme defaults to https (the caller's rule, kept here);
 *  - the scheme is case-sensitive (`HTTPS://…` parses with scheme
 *    "HTTPS" and is then rejected by the caller's comparison);
 *  - illegal characters (space, controls, `"<>\^`{|}`) and malformed
 *    %-escapes make the constructor throw — here, [parse] returns null;
 *  - userInfo is the part before the authority's LAST '@', but it is
 *    only reported when the whole server authority parses: a bad host
 *    or port makes the authority registry-based and BOTH userInfo and
 *    host come back null;
 *  - the port is digits (or empty) with no range check (99999 is
 *    accepted by the JDK); a non-numeric port voids the authority;
 *  - a host whose last label is all digits must be a valid dotted
 *    quad (four 1–3-digit octets ≤ 255, leading zeros allowed) —
 *    `foo.123`, `1.2.3` and `9.9.9.999` all yield a null host;
 *  - hostname labels are ASCII letters/digits with hyphens inside,
 *    never empty, never starting or ending with a hyphen; one
 *    trailing dot is allowed and kept (`a.com.` stays `a.com.`);
 *  - bracketed IP literals keep their brackets (`[::1]`).
 */
class WebAddress private constructor(
    val scheme: String,
    val userInfo: String?,
    val host: String?,
    val rawPath: String,
    val text: String,
) {
    companion object {
        private val SCHEME_PREFIX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

        /** Parse [input], or null where `java.net.URI`'s constructor would throw. */
        fun parse(input: String): WebAddress? {
            val text = if (SCHEME_PREFIX.containsMatchIn(input)) input else "https://$input"
            for (c in text) {
                if (c <= ' ' || c == '\u007F' || c in "\"<>\\^`{|}") return null
            }
            var i = 0
            while (i < text.length) {
                if (text[i] == '%') {
                    if (i + 2 >= text.length || !isHex(text[i + 1]) || !isHex(text[i + 2])) return null
                    i += 3
                } else {
                    i++
                }
            }
            val colon = text.indexOf(':')
            val scheme = text.substring(0, colon)
            val rest = text.substring(colon + 1)
            if (!rest.startsWith("//")) {
                // Opaque or relative remainder: no authority, hence no
                // userInfo and no host (the path is the scheme-specific
                // part, which URI reports as a null rawPath → "").
                return WebAddress(scheme, null, null, "", text)
            }
            val afterSlashes = rest.substring(2)
            val authEnd = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) afterSlashes.length else it }
            val authority = afterSlashes.substring(0, authEnd)
            val rawPath = afterSlashes.substring(authEnd).substringBefore('?').substringBefore('#')
            val at = authority.lastIndexOf('@')
            val userInfoCandidate = if (at >= 0) authority.substring(0, at) else null
            val hostPort = if (at >= 0) authority.substring(at + 1) else authority
            val host = parseHost(hostPort)
            // Registry-based authority: the JDK reports no userInfo either.
            return WebAddress(scheme, if (host != null) userInfoCandidate else null, host, rawPath, text)
        }

        private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun isAlnum(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'

        /** The host (brackets kept for IP literals), or null where `URI.getHost()` is null. */
        private fun parseHost(hostPort: String): String? {
            if (hostPort.isEmpty()) return null
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) return null
                val inner = hostPort.substring(1, close)
                if (inner.isEmpty() || inner.any { !(isAlnum(it) || it == ':' || it == '.' || it == '%') }) return null
                val tail = hostPort.substring(close + 1)
                if (tail.isNotEmpty() && !(tail.startsWith(":") && tail.substring(1).all { it in '0'..'9' })) return null
                return hostPort.substring(0, close + 1)
            }
            val colonIdx = hostPort.indexOf(':')
            val host: String
            if (colonIdx >= 0) {
                val port = hostPort.substring(colonIdx + 1)
                if (!port.all { it in '0'..'9' }) return null // an empty port is fine
                host = hostPort.substring(0, colonIdx)
            } else {
                host = hostPort
            }
            return if (isValidHostname(host)) host else null
        }

        private fun isValidHostname(host: String): Boolean {
            val h = if (host.endsWith('.')) host.dropLast(1) else host
            if (h.isEmpty()) return false
            val labels = h.split('.')
            for (label in labels) {
                if (label.isEmpty()) return false
                if (!isAlnum(label.first()) || !isAlnum(label.last())) return false
                if (!label.all { isAlnum(it) || it == '-' }) return false
            }
            val last = labels.last()
            if (last.all { it in '0'..'9' }) {
                // A numeric final label makes the JDK demand a dotted quad.
                if (labels.size != 4) return false
                return labels.all { it.length <= 3 && it.all { c -> c in '0'..'9' } && it.toInt() <= 255 }
            }
            return true
        }
    }
}
