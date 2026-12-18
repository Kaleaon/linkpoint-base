package app.linkpoint.core.diagnostics

import app.linkpoint.core.FakeHttp
import app.linkpoint.core.net.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Diagnostics (bug reporting, Dec 1, 2026): the buffer wraps, the
 * redactor strips secrets, capture queues synchronously, flush sends
 * through the Http seam and only drops a report on a 2xx.
 */
class DiagnosticsTest {

    private fun reporter(http: FakeHttp, buffer: LogBuffer = LogBuffer()) = DiagnosticsReporter(
        http = http,
        endpoint = "http://collector.test/report",
        platform = "windows",
        appVersion = "6.0.3",
        logBuffer = buffer,
    )

    @Test
    fun bufferWrapsAtCapacityAndTailIsOldestFirst() {
        val b = LogBuffer(capacity = 5)
        for (i in 1..8) b.add("line$i")
        assertEquals(5, b.size)
        assertEquals(listOf("line4", "line5", "line6", "line7", "line8"), b.tail())
        assertEquals(listOf("line7", "line8"), b.tail(2))
    }

    @Test
    fun lpLogFacadeWritesLevelledLines() {
        LpLog.buffer.clear()
        LpLog.i("boot", "started")
        LpLog.w("net", "slow")
        LpLog.e("render", "frame failed")
        val reporter = DiagnosticsReporter(
            http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
            endpoint = "http://collector.test/report",
            platform = "android",
            appVersion = "1.0",
            logBuffer = LpLog.buffer,
        )
        reporter.capture(BugReportKind.MANUAL, "note")
        val report = BugReportJson.decode(reporter.pendingJson().single())
        assertEquals(
            listOf("I/boot: started", "W/net: slow", "E/render: frame failed"),
            report.logTail,
        )
        LpLog.buffer.clear()
    }

    @Test
    fun redactorStripsAssignmentsAndAuthHeaders() {
        val dirty = "login failed password=hunter2 token: abc123 Authorization: Bearer xyz.session " +
            "session-id=deadbeef secure-session-id = cafef00d api_key \"k-1\" normal=visible"
        val clean = ReportRedactor.redact(dirty)
        assertFalse(clean.contains("hunter2"), clean)
        assertFalse(clean.contains("abc123"), clean)
        assertFalse(clean.contains("xyz.session"), clean)
        assertFalse(clean.contains("deadbeef"), clean)
        assertFalse(clean.contains("cafef00d"), clean)
        assertFalse(clean.contains("k-1"), clean)
        assertTrue(clean.contains("normal=visible"), clean)
        assertTrue(clean.contains("login failed"), clean)
    }

    @Test
    fun redactorLeavesOrdinaryTextUntouched() {
        val text = "E/render: missing windlight preset A-12AM (region Ahern, agent 3 fps)"
        assertEquals(text, ReportRedactor.redact(text))
    }

    @Test
    fun captureQueuesAReportCarryingBufferAndContext() {
        val buffer = LogBuffer()
        buffer.add("W/net: circuit dropped")
        val r = reporter(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, buffer)
        r.setContext("grid", "Second Life")
        r.setContext("region", "Ahern")
        r.setContext("session_id", "should-never-ship")
        val id = r.capture(BugReportKind.CRASH, "boom", throwable = IllegalStateException("bad state password=pw1"))
        assertEquals(1, r.pendingCount)
        val report = BugReportJson.decode(r.pendingJson().single())
        assertEquals(id, report.id)
        assertEquals("windows", report.platform)
        assertEquals("6.0.3", report.appVersion)
        assertEquals(BugReportKind.CRASH, report.kind)
        assertEquals("Ahern", report.context["region"])
        assertEquals("REDACTED", report.context["session_id"])
        assertTrue(report.detail.contains("bad state"), report.detail)
        assertFalse(report.detail.contains("pw1"), report.detail)
        assertEquals(listOf("W/net: circuit dropped"), report.logTail)
    }

    @Test
    fun flushSendsOldestFirstAndDropsOnSuccess() = runBlocking {
        val http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }
        val r = reporter(http)
        val first = r.capture(BugReportKind.ERROR, "first")
        val second = r.capture(BugReportKind.ERROR, "second")
        assertEquals(2, r.flush())
        assertEquals(0, r.pendingCount)
        assertEquals(2, http.requests.size)
        assertEquals("http://collector.test/report", http.requests[0].first)
        assertEquals(first, BugReportJson.decode(http.requests[0].second).id)
        assertEquals(second, BugReportJson.decode(http.requests[1].second).id)
    }

    @Test
    fun flushKeepsReportsQueuedOnServerErrorAndOnThrow() = runBlocking {
        val failing = reporter(FakeHttp { _, _ -> HttpResponse(500, ByteArray(0)) })
        failing.capture(BugReportKind.CRASH, "boom")
        assertEquals(0, failing.flush())
        assertEquals(1, failing.pendingCount)

        val throwing = reporter(FakeHttp { _, _ -> throw RuntimeException("no route") })
        throwing.capture(BugReportKind.CRASH, "boom")
        assertEquals(0, throwing.flush())
        assertEquals(1, throwing.pendingCount)
    }

    @Test
    fun restorePendingRoundTripsAndDedupes() = runBlocking {
        val http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }
        val source = reporter(http)
        val id = source.capture(BugReportKind.MANUAL, "from a crashed run")
        val saved = source.pendingJson()

        val restored = reporter(http)
        restored.restorePending(saved)
        restored.restorePending(saved)
        assertEquals(1, restored.pendingCount)
        assertEquals(1, restored.flush())
        assertEquals(id, BugReportJson.decode(http.requests.single().second).id)
    }

    @Test
    fun flushSendsBearerKeyOnlyToDefaultEndpoint() = runBlocking {
        val http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }
        val r = DiagnosticsReporter(
            http = http,
            platform = "windows",
            appVersion = "6.0.3",
            appKey = "test-key-not-real",
        )
        assertEquals("https://bug-report-endpoint.kalaeon.workers.dev/report", r.endpoint)
        r.capture(BugReportKind.CRASH, "boom")
        assertEquals(1, r.flush())
        assertEquals("Bearer test-key-not-real", http.requestHeaders.single()["Authorization"])

        // A user-overridden endpoint never receives the key.
        val http2 = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }
        val r2 = DiagnosticsReporter(
            http = http2,
            endpoint = "http://collector.test/report",
            platform = "windows",
            appVersion = "6.0.3",
            appKey = "test-key-not-real",
        )
        r2.capture(BugReportKind.CRASH, "boom")
        assertEquals(1, r2.flush())
        assertFalse(http2.requestHeaders.single().containsKey("Authorization"))
    }

    @Test
    fun restorePendingSkipsGarbage() {
        val r = reporter(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })
        r.restorePending(listOf("not json", "{}"))
        assertEquals(0, r.pendingCount)
    }
}
