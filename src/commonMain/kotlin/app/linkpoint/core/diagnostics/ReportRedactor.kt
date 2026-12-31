package app.linkpoint.core.diagnostics

/**
 * Strips secrets from any text before it enters a bug report
 * (bug-reporting-spec.md, Dec 1, 2026). Reports travel to Tinker's
 * collector over the tailnet and are read by an agent — they must
 * never carry a credential, a session key, or an auth header, even
 * when a stack trace or a log line happens to contain one (the login
 * path logs URLs and form fields; an exception message can quote a
 * payload).
 *
 * Deliberately targeted: key-shaped assignments, auth/cookie headers,
 * capability bearer UUIDs, MD5 password hashes, and XML-RPC/LLSD secret
 * elements are rewritten, so ordinary log text, URL hosts, and stack
 * traces survive untouched. Chat/IM content is excluded by the shells
 * never putting it in the log buffer, not by this redactor.
 */
object ReportRedactor {
    private const val REDACTED = "REDACTED"

    private const val XML_SECRET_KEYS =
        "passwd|password|mfa_hash|mfa_token|session_id|secure_session_id|seed_capability|token|secret"

    private val secretKeySubstrings =
        listOf(
            "password",
            "passwd",
            "pwd",
            "token",
            "secret",
            "session",
            "api_key",
            "apikey",
            "mfa",
            "cookie",
            "auth",
            "capability",
            "cap_url",
        )

    // password=hunter2 / token: abc / session-id = xyz / mfa_hash=abc / api_key "…"
    private val assignment =
        Regex(
            "(password|passwd|pwd|token|secret|api[-_ ]?key|session[-_ ]?id|secure[-_ ]?session[-_ ]?id|" +
                "mfa[-_ ]?hash|mfa[-_ ]?token)" +
                "(\\s*[\"']?\\s*[:=]\\s*[\"']?|\\s+[\"'])([^\\s\"'&,\\]]+)",
            RegexOption.IGNORE_CASE,
        )

    // Authorization: Bearer abc.def / Authorization: Basic …
    private val authHeader = Regex("(authorization\\s*:\\s*)(\\S+(\\s+\\S+)?)", RegexOption.IGNORE_CASE)

    // Cookie: sid=abc; other=def / Set-Cookie: sid=abc; Path=/; HttpOnly
    private val cookieHeader = Regex("\\b((?:set-)?cookie\\s*:\\s*)([^\\r\\n]+)", RegexOption.IGNORE_CASE)

    // Second Life capability URLs: https://sim.example.test:12043/cap/<uuid> -> .../cap/REDACTED
    private val capabilityUrl =
        Regex(
            "(/cap/)(?:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{32})\\b",
            RegexOption.IGNORE_CASE,
        )

    // Second Life MD5 password hashes: $1$<32-hex>
    private val md5PasswordHash = Regex("\\$1\\$[0-9a-f]{32}\\b", RegexOption.IGNORE_CASE)

    // XML-RPC: <name>passwd</name><value><string>...</string></value> (single-line or multiline)
    private val xmlRpcSecret =
        Regex(
            "(<name>\\s*(?:$XML_SECRET_KEYS)\\s*</name>\\s*<value>\\s*<string>)([^<]*)(</string>\\s*</value>)",
            RegexOption.IGNORE_CASE,
        )

    // LLSD: <key>seed_capability</key><string>...</string> (single-line or multiline)
    private val llsdSecret =
        Regex(
            "(<key>\\s*(?:$XML_SECRET_KEYS)\\s*</key>\\s*<(string|uuid|uri)>)([^<]*)(</\\2>)",
            RegexOption.IGNORE_CASE,
        )

    fun redact(text: String): String {
        var out =
            xmlRpcSecret.replace(text) { m ->
                val (prefix, _, suffix) = m.destructured
                "$prefix$REDACTED$suffix"
            }
        out = llsdSecret.replace(out) { m -> "${m.groupValues[1]}$REDACTED${m.groupValues.last()}" }
        out = assignment.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}$REDACTED" }
        out = authHeader.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = cookieHeader.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = capabilityUrl.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = md5PasswordHash.replace(out, REDACTED)
        return out
    }

    fun redactLines(lines: List<String>): List<String> = lines.map { redact(it) }

    fun redactMap(map: Map<String, String>): Map<String, String> =
        map.mapValues { (k, v) -> if (isSecretKey(k)) REDACTED else redact(v) }

    private fun isSecretKey(key: String): Boolean {
        val k = key.lowercase()
        return secretKeySubstrings.any { k.contains(it) }
    }
}
