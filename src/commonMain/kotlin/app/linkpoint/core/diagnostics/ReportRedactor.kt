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
 * Deliberately narrow: only key-shaped assignments, auth/cookie
 * headers, capability URL tokens, MD5 password hashes, and sensitive
 * XML-RPC/LLSD fields are rewritten, so ordinary log text and stack
 * traces survive untouched. Chat/IM content is excluded by the shells
 * never putting it in the log buffer, not by this redactor.
 */
object ReportRedactor {
    private const val REDACTED = "REDACTED"

    private const val XML_SECRET_KEYS =
        "passwd|password|mfa_hash|mfa_token|session_id|secure_session_id|seed_capability|token|secret"

    // password=hunter2 / token: abc / session-id = xyz / api_key "…" / mfa_hash=abc
    private val assignment = Regex(
        "(?i)(password|passwd|pwd|token|secret|api[-_ ]?key|session[-_ ]?id|secure[-_ ]?session[-_ ]?id|mfa[-_ ]?hash)" +
            "(\\s*[\"']?\\s*[:=]\\s*[\"']?|\\s+[\"'])([^\\s\"'&,\\]]+)",
    )

    // Authorization: Bearer abc.def / Authorization: Basic …
    private val authHeader = Regex("(?i)(authorization\\s*:\\s*)(\\S+(\\s+\\S+)?)")

    // Cookie: sid=abc; other=def / Set-Cookie: sid=abc; Path=/; HttpOnly
    private val cookieHeader = Regex("(?i)\\b((?:set-)?cookie\\s*:\\s*)([^\\r\\n]+)")

    // Second Life capability URLs: https://sim.example.test:12043/cap/<uuid>
    private val capabilityUrl = Regex(
        "(?i)(/cap/)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
    )

    // Second Life login MD5 password hash: $1$<32-hex>
    private val md5PasswordHash = Regex("""(?i)\$1\$[0-9a-f]{32}""")

    // XML-RPC: <name>passwd</name><value><string>...</string></value>
    private val xmlRpcSecret = Regex(
        "(?i)(<name>\\s*(?:$XML_SECRET_KEYS)\\s*</name>\\s*<value>\\s*<string>)([^<]+)(</string>\\s*</value>)",
    )

    // XML-RPC bare value shorthand: <name>passwd</name><value>...</value>
    private val xmlRpcBareSecret = Regex(
        "(?i)(<name>\\s*(?:$XML_SECRET_KEYS)\\s*</name>\\s*<value>)([^<]+)(</value>)",
    )

    // LLSD: <key>seed_capability</key><string>...</string> (also <uri> / <uuid>)
    private val llsdSecret = Regex(
        "(?i)(<key>\\s*(?:$XML_SECRET_KEYS)\\s*</key>\\s*<(?:string|uri|uuid)>)([^<]+)(</(?:string|uri|uuid)>)",
    )

    fun redact(text: String): String {
        var out = assignment.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]}$REDACTED" }
        out = authHeader.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = cookieHeader.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = capabilityUrl.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        out = xmlRpcSecret.replace(out) { m -> "${m.groupValues[1]}$REDACTED${m.groupValues[3]}" }
        out = xmlRpcBareSecret.replace(out) { m -> "${m.groupValues[1]}$REDACTED${m.groupValues[3]}" }
        out = llsdSecret.replace(out) { m -> "${m.groupValues[1]}$REDACTED${m.groupValues[3]}" }
        out = md5PasswordHash.replace(out, REDACTED)
        return out
    }

    fun redactLines(lines: List<String>): List<String> = lines.map { redact(it) }

    fun redactMap(map: Map<String, String>): Map<String, String> =
        map.mapValues { (k, v) -> if (isSecretKey(k)) REDACTED else redact(v) }

    private fun isSecretKey(key: String): Boolean {
        val k = key.lowercase()
        return k.contains("password") || k.contains("passwd") || k.contains("pwd") ||
            k.contains("token") || k.contains("secret") || k.contains("session") ||
            k.contains("api_key") || k.contains("apikey") || k.contains("mfa") ||
            k.contains("cookie") || k.contains("auth") || k.contains("capability") ||
            k.contains("cap_url")
    }
}
