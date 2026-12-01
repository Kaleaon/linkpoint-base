package app.linkpoint.core.diagnostics

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What a report is about (bug-reporting-spec.md, Dec 1, 2026). */
@Serializable
enum class BugReportKind { CRASH, ERROR, MANUAL }

/**
 * One bug report, schema v1. Serialized to JSON, queued on the
 * device by the shell (one file per report in `bug-reports/`), and
 * POSTed verbatim to Tinker's collector by [DiagnosticsReporter].
 *
 * The context map is small and shell-curated (grid, region, avatar
 * name, shell-specific state). Credentials, session keys and chat
 * content must never be put in it — [ReportRedactor] runs over every
 * field at capture time as the second line of defence.
 */
@Serializable
data class BugReport(
    val schema: Int = SCHEMA,
    val id: String,
    val epochMs: Long,
    /** "android" / "windows" / "ios" / "macos" / "linux". */
    val platform: String,
    val appVersion: String,
    val kind: BugReportKind,
    val title: String,
    /** Message + stack trace, redacted. Empty when there is none. */
    val detail: String = "",
    /** The log buffer's tail at capture time, redacted, oldest first. */
    val logTail: List<String> = emptyList(),
    val context: Map<String, String> = emptyMap(),
) {
    companion object { const val SCHEMA = 1 }
}

object BugReportJson {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(report: BugReport): String = json.encodeToString(BugReport.serializer(), report)

    fun decode(text: String): BugReport = json.decodeFromString(BugReport.serializer(), text)
}
