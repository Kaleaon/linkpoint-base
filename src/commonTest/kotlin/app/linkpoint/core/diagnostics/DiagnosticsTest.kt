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
    fun redactorStripsCapabilityUrlsPreservingHostAndPrefix() {
        val lower = "W/net: POST https://sim.example.test:12043/cap/01234567-89ab-cdef-0123-456789abcdef failed"
        val upper = "W/net: GET https://sim2.example.test/cap/FEDCBA98-7654-3210-FEDC-BA9876543210?v=1 ok"
        val nonCap = "I/net: GET https://sim.example.test:12043/region/Ahern ok"

        assertEquals(
            "W/net: POST https://sim.example.test:12043/cap/REDACTED failed",
            ReportRedactor.redact(lower),
        )
        assertEquals(
            "W/net: GET https://sim2.example.test/cap/REDACTED?v=1 ok",
            ReportRedactor.redact(upper),
        )
        assertEquals(nonCap, ReportRedactor.redact(nonCap))
    }

    @Test
    fun redactorStripsMfaHashCookiesAndMd5Hashes() {
        val mfa = "D/login: mfa_hash=INERT-MFA-1 mfa-hash: INERT-MFA-2 mfa hash = \"INERT-MFA-3\" ok=yes"
        val cleanMfa = ReportRedactor.redact(mfa)
        assertFalse(cleanMfa.contains("INERT-MFA-1"), cleanMfa)
        assertFalse(cleanMfa.contains("INERT-MFA-2"), cleanMfa)
        assertFalse(cleanMfa.contains("INERT-MFA-3"), cleanMfa)
        assertTrue(cleanMfa.contains("ok=yes"), cleanMfa)

        val headers = "HTTP/1.1 200 OK\r\n" +
            "Set-Cookie: sid=INERT-SET-COOKIE-1; auth=INERT-SET-COOKIE-2; Path=/; HttpOnly\r\n" +
            "Cookie: sid=INERT-COOKIE-1; csrf=INERT-COOKIE-2\r\n" +
            "Content-Type: text/xml"
        val cleanHeaders = ReportRedactor.redact(headers)
        assertFalse(cleanHeaders.contains("INERT-SET-COOKIE-1"), cleanHeaders)
        assertFalse(cleanHeaders.contains("INERT-SET-COOKIE-2"), cleanHeaders)
        assertFalse(cleanHeaders.contains("INERT-COOKIE-1"), cleanHeaders)
        assertFalse(cleanHeaders.contains("INERT-COOKIE-2"), cleanHeaders)
        assertTrue(cleanHeaders.contains("Set-Cookie: REDACTED"), cleanHeaders)
        assertTrue(cleanHeaders.contains("Cookie: REDACTED"), cleanHeaders)
        assertTrue(cleanHeaders.contains("Content-Type: text/xml"), cleanHeaders)

        val md5 = "hash is \$1\$0123456789abcdef0123456789ABCDEF done"
        val cleanMd5 = ReportRedactor.redact(md5)
        assertEquals("hash is REDACTED done", cleanMd5)
    }

    @Test
    fun redactorStripsXmlRpcAndLlsdSecretsMultiline() {
        val xmlRpc = """
            <struct>
              <member><name>first</name><value><string>Alice</string></value></member>
              <member>
                <name>passwd</name>
                <value>
                  <string>${'$'}1${'$'}0123456789abcdef0123456789abcdef</string>
                </value>
              </member>
              <member><name>mfa_hash</name><value><string>INERT-XML-MFA</string></value></member>
              <member><name>session_id</name><value><string>INERT-XML-SESSION</string></value></member>
            </struct>
        """.trimIndent()
        val cleanXmlRpc = ReportRedactor.redact(xmlRpc)
        assertTrue(cleanXmlRpc.contains("<name>first</name><value><string>Alice</string></value>"), cleanXmlRpc)
        assertFalse(cleanXmlRpc.contains("0123456789abcdef0123456789abcdef"), cleanXmlRpc)
        assertFalse(cleanXmlRpc.contains("INERT-XML-MFA"), cleanXmlRpc)
        assertFalse(cleanXmlRpc.contains("INERT-XML-SESSION"), cleanXmlRpc)
        assertTrue(cleanXmlRpc.contains("<string>REDACTED</string>"), cleanXmlRpc)

        val llsd = """
            <map>
              <key>region_name</key><string>Ahern</string>
              <key>seed_capability</key>
              <string>https://sim.example.test:12043/cap/01234567-89ab-cdef-0123-456789abcdef</string>
              <key>secure_session_id</key><string>INERT-LLSD-SECURE</string>
              <key>mfa_token</key><string>INERT-LLSD-MFA-TOKEN</string>
              <key>secret</key><string>INERT-LLSD-SECRET</string>
            </map>
        """.trimIndent()
        val cleanLlsd = ReportRedactor.redact(llsd)
        assertTrue(cleanLlsd.contains("<key>region_name</key><string>Ahern</string>"), cleanLlsd)
        assertFalse(cleanLlsd.contains("01234567-89ab-cdef-0123-456789abcdef"), cleanLlsd)
        assertFalse(cleanLlsd.contains("INERT-LLSD-SECURE"), cleanLlsd)
        assertFalse(cleanLlsd.contains("INERT-LLSD-MFA-TOKEN"), cleanLlsd)
        assertFalse(cleanLlsd.contains("INERT-LLSD-SECRET"), cleanLlsd)
        assertTrue(cleanLlsd.contains("<key>seed_capability</key>\n  <string>REDACTED</string>"), cleanLlsd)
    }

    @Test
    fun redactorMapMasksSensitiveKeysAndPreservesOrdinaryKeys() {
        val redacted = ReportRedactor.redactMap(
            mapOf(
                "passwd" to "v1",
                "user_pwd" to "v2",
                "MFA_Hash" to "v3",
                "Set-Cookie" to "v4",
                "Authorization" to "v5",
                "seed_capability" to "v6",
                "CAP_URL" to "v7",
                "region" to "Ahern",
                "avatar" to "Test Resident",
            ),
        )
        assertEquals("REDACTED", redacted["passwd"])
        assertEquals("REDACTED", redacted["user_pwd"])
        assertEquals("REDACTED", redacted["MFA_Hash"])
        assertEquals("REDACTED", redacted["Set-Cookie"])
        assertEquals("REDACTED", redacted["Authorization"])
        assertEquals("REDACTED", redacted["seed_capability"])
        assertEquals("REDACTED", redacted["CAP_URL"])
        assertEquals("Ahern", redacted["region"])
        assertEquals("Test Resident", redacted["avatar"])
    }

    @Test
    fun captureRedactsCapabilitiesCookiesXmlRpcAndSensitiveContext() {
        val buffer = LogBuffer()
        buffer.add("W/net: POST https://sim.example.test:12043/cap/01234567-89ab-cdef-0123-456789abcdef failed")
        buffer.add("D/login: mfa_hash=INERT-MFA-HASH-MARKER Cookie: sid=INERT-COOKIE-MARKER")
        buffer.add("D/xmlrpc: <member><name>passwd</name><value><string>\$1\$0123456789abcdef0123456789abcdef</string></value></member>")
        val r = reporter(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, buffer)
        r.setContext("region", "Ahern")
        r.setContext("mfa_hash", "INERT-CTX-MFA-MARKER")
        r.setContext("seed_capability", "https://sim.example.test:12043/cap/fedcba98-7654-3210-fedc-ba9876543210")
        r.setContext("authorization", "Bearer INERT-CTX-AUTH-MARKER")
        r.setContext("passwd", "INERT-CTX-PASSWD-MARKER")
        r.capture(
            BugReportKind.ERROR,
            "Capability error https://sim.example.test:12043/cap/01234567-89ab-cdef-0123-456789abcdef",
            "XML-RPC body: <name>passwd</name><value><string>\$1\$0123456789abcdef0123456789abcdef</string></value>",
            null,
        )

        val json = r.pendingJson().single()
        val forbidden = listOf(
            "01234567-89ab-cdef-0123-456789abcdef",
            "fedcba98-7654-3210-fedc-ba9876543210",
            "INERT-MFA-HASH-MARKER",
            "INERT-COOKIE-MARKER",
            "0123456789abcdef0123456789abcdef",
            "INERT-CTX-MFA-MARKER",
            "INERT-CTX-AUTH-MARKER",
            "INERT-CTX-PASSWD-MARKER",
        )
        for (marker in forbidden) {
            assertFalse(json.contains(marker), "Leaked marker $marker in $json")
        }
        val report = BugReportJson.decode(json)
        assertEquals("Capability error https://sim.example.test:12043/cap/REDACTED", report.title)
        assertEquals("Ahern", report.context["region"])
        assertEquals("REDACTED", report.context["mfa_hash"])
        assertEquals("REDACTED", report.context["seed_capability"])
        assertEquals("REDACTED", report.context["authorization"])
        assertEquals("REDACTED", report.context["passwd"])
        assertTrue(report.logTail[0].contains("https://sim.example.test:12043/cap/REDACTED"), report.logTail[0])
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
    fun restorePendingSkipsGarbage() {
        val r = reporter(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })
        r.restorePending(listOf("not json", "{}"))
        assertEquals(0, r.pendingCount)
    }
}
