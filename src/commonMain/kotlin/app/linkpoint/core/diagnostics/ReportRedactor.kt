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
 * Deliberately narrow: only key-shaped assignments and auth headers
 * are rewritten, so ordinary log text and stack traces survive
 * untouched. Chat/IM content is excluded by the shells never putting
 * it in the log buffer, not by this redactor.
 */
object ReportRedactor {
    private const val REDACTED = "REDACTED"

    // password=hunter2 / token: abc / session-id = xyz / api_key "…"
    private val assignment = Regex(
        "(?i)(password|passwd|pwd|token|secret|api[-_ ]?key|session[-_ ]?id|secure[-_ ]?session[-_ ]?id)" +
            "(\\s*[\"']?\\s*[:=]\\s*[\"']?|\\s+[\"'])([^\\s\"'&,\\]]+)",
    )

    // Authorization: Bearer abc.def / Authorization: Basic …
    private val authHeader = Regex("(?i)(authorization\\s*:\\s*)(\\S+(\\s+\\S+)?)")

    fun redact(text: String): String {
        var out = assignment.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]}$REDACTED" }
        out = authHeader.replace(out) { m -> "${m.groupValues[1]}$REDACTED" }
        return out
    }

    fun redactLines(lines: List<String>): List<String> = lines.map { redact(it) }

    fun redactMap(map: Map<String, String>): Map<String, String> =
        map.mapValues { (k, v) -> if (isSecretKey(k)) REDACTED else redact(v) }

    private fun isSecretKey(key: String): Boolean {
        val k = key.lowercase()
        return k.contains("password") || k.contains("token") || k.contains("secret") ||
            k.contains("session") || k.contains("api_key") || k.contains("apikey")
    }
}
