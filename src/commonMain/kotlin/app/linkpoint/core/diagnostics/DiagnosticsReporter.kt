package app.linkpoint.core.diagnostics

import app.linkpoint.core.net.Http
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlin.random.Random

/**
 * Builds, queues and sends [BugReport]s (bug-reporting-spec.md,
 * Dec 1, 2026 — Joe: automated bug/log reporting on every format,
 * sent to Tinker immediately).
 *
 * The split that makes crash reporting work:
 * - [capture] is SYNCHRONOUS and never suspends, so a platform
 *   uncaught-exception handler can call it on a dying thread: it
 *   builds the report from the log buffer, redacts it, and appends
 *   its JSON to the pending queue. The shell then persists the queue
 *   (its `bug-reports/` files) before the process goes down.
 * - [flush] is the suspending send: it POSTs each queued report to
 *   [endpoint] through the core [Http] seam and drops it from the
 *   queue only on a 2xx. Shells call it on a background thread right
 *   after a capture, at launch (a crashed run's queue goes out
 *   first), and after login.
 *
 * The queue lives in memory here; persistence is the shell's job via
 * [pendingJson] / [restorePending] (the core's serialise-back
 * pattern, same as the language preference).
 */
class DiagnosticsReporter(
    private val http: Http,
    /** The public ingest endpoint (the collector Worker). Shells may override in settings. */
    val endpoint: String = DEFAULT_ENDPOINT,
    /**
     * Collector app key, supplied by the shell from its build config /
     * environment (Android: BuildConfig.BUG_REPORT_KEY from env/property/
     * .env). NEVER hardcode or commit a key value here. Sent as a Bearer
     * token only to [DEFAULT_ENDPOINT]; a user-overridden endpoint never
     * receives it. Blank = no Authorization header (collector answers
     * 401 and reports stay queued).
     */
    private val appKey: String = "",
    private val platform: String,
    private val appVersion: String,
    private val logBuffer: LogBuffer = LpLog.buffer,
) {
    private val lock = SynchronizedObject()
    private val pending = ArrayList<String>()
    private val context = HashMap<String, String>()
    private var counter = 0L

    /** Shell/session-supplied context (grid, region, avatar name). Redacted at capture. */
    fun setContext(key: String, value: String) {
        synchronized(lock) { context[key] = value }
    }

    fun clearContext() {
        synchronized(lock) { context.clear() }
    }

    /**
     * Capture a report NOW and queue it for sending. Safe to call
     * from an uncaught-exception handler. Returns the report id.
     */
    fun capture(
        kind: BugReportKind,
        title: String,
        detail: String? = null,
        throwable: Throwable? = null,
    ): String {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val id = synchronized(lock) {
            counter += 1
            "$nowMs-$platform-$counter-${Random.nextInt(0x1000000).toString(16)}"
        }
        val trace = when {
            throwable != null -> throwable.stackTraceToString()
            detail != null -> detail
            else -> ""
        }
        val ctx = synchronized(lock) { HashMap(context) }
        val report = BugReport(
            id = id,
            epochMs = nowMs,
            platform = platform,
            appVersion = appVersion,
            kind = kind,
            title = ReportRedactor.redact(title).take(TITLE_MAX),
            detail = ReportRedactor.redact(trace).take(DETAIL_MAX),
            logTail = ReportRedactor.redactLines(logBuffer.tail()),
            context = ReportRedactor.redactMap(ctx),
        )
        val text = BugReportJson.encode(report)
        synchronized(lock) { pending.add(text) }
        return id
    }

    val pendingCount: Int get() = synchronized(lock) { pending.size }

    /** The queued reports as JSON texts — the shell persists these, one file each. */
    fun pendingJson(): List<String> = synchronized(lock) { pending.toList() }

    /** Restore a queue the shell persisted earlier (at launch). Duplicates by id are skipped. */
    fun restorePending(jsonTexts: List<String>) {
        synchronized(lock) {
            val have = pending.mapNotNull { runCatching { BugReportJson.decode(it).id }.getOrNull() }.toHashSet()
            for (text in jsonTexts) {
                val id = runCatching { BugReportJson.decode(text).id }.getOrNull() ?: continue
                if (have.add(id)) pending.add(text)
            }
        }
    }

    /**
     * Send every queued report, oldest first. A report leaves the
     * queue only when the collector answers 2xx; any failure (network,
     * 5xx) keeps it queued for the next flush. Returns how many were
     * sent.
     */
    suspend fun flush(): Int {
        var sent = 0
        while (true) {
            val next = synchronized(lock) { pending.firstOrNull() } ?: break
            val headers = if (endpoint == DEFAULT_ENDPOINT && appKey.isNotBlank()) {
                mapOf("Authorization" to "Bearer $appKey")
            } else {
                emptyMap()
            }
            val ok = try {
                http.post(endpoint, next.encodeToByteArray(), "application/json", headers, FLUSH_TIMEOUT_MS).ok
            } catch (t: Throwable) {
                false
            }
            if (!ok) break
            synchronized(lock) { pending.remove(next) }
            sent += 1
        }
        return sent
    }

    companion object {
        /**
         * The public ingest endpoint: the collector Worker (same one
         * Android ships against). It requires the Bearer app key above
         * and forwards accepted reports to Tinker; secrets live only
         * server-side / in shell build config — never in this
         * open-source tree. The old Vercel endpoint is dead; do not
         * point shells back at it.
         */
        const val DEFAULT_ENDPOINT = "https://bug-report-endpoint.kalaeon.workers.dev/report"
        const val TITLE_MAX = 300
        const val DETAIL_MAX = 24_000
        const val FLUSH_TIMEOUT_MS = 10_000
    }
}
