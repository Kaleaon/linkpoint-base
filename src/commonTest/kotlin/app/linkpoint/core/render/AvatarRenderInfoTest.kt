package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import app.linkpoint.core.FakeHttp
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-57: the AvatarRenderInfo capability client (F298.4) — the GET
 * response parsing (strict, fail-open per entry) and the POST body
 * shape, against the shared [FakeHttp]. The live loop timing (15 s /
 * 60 s + 2 s per avatar) is covered by the loop test in jvmTest
 * (virtual time); OpenSim has no such cap, so no live wire proof is
 * possible on the local grid.
 */
class AvatarRenderInfoTest {

    private val capUrl = "https://example.invalid/cap/avatar-render-info"
    private val agentA = Uuid(11L, 22L)
    private val agentB = Uuid(33L, 44L)

    private fun getBody(
        agents: Map<String, Any?>,
        reporting: Int? = 10,
        over: Int? = 2,
    ): String {
        val map = LinkedHashMap<String, Any?>()
        map["agents"] = agents
        if (reporting != null) map["reportinglimit"] = reporting
        if (over != null) map["overlimit"] = over
        return Llsd.toXml(map)
    }

    private fun ok(body: String) = HttpResponse(200, body.encodeToByteArray())

    @Test
    fun getParsesReportedWeightsAndLimits() = runBlocking {
        val http = FakeHttp { _, _ ->
            ok(getBody(mapOf(agentA.toString() to mapOf("weight" to 1234), agentB.toString() to mapOf("weight" to 56))))
        }
        val result = AvatarRenderInfoClient(http, capUrl).fetchReport()!!
        assertEquals(mapOf(agentA to 1234, agentB to 56), result.reported)
        assertEquals(10, result.reportingLimit)
        assertEquals(2, result.overlimit)
    }

    @Test
    fun getDropsMalformedEntriesButKeepsGoodOnes() = runBlocking {
        val http = FakeHttp { _, _ ->
            ok(
                getBody(
                    mapOf(
                        agentA.toString() to mapOf("weight" to 1234),
                        agentB.toString() to mapOf("weight" to "not-a-number"),
                        "not-a-uuid" to mapOf("weight" to 5),
                        Uuid(55L, 66L).toString() to "not-a-map",
                    ),
                ),
            )
        }
        val result = AvatarRenderInfoClient(http, capUrl).fetchReport()!!
        assertEquals(mapOf(agentA to 1234), result.reported)
    }

    @Test
    fun getWithoutAgentsMapYieldsEmptyReported() = runBlocking {
        val http = FakeHttp { _, _ -> ok(Llsd.toXml(mapOf<String, Any?>("agents" to "nope", "reportinglimit" to 1, "overlimit" to 0))) }
        val result = AvatarRenderInfoClient(http, capUrl).fetchReport()!!
        assertTrue(result.reported.isEmpty())
        assertEquals(1, result.reportingLimit)
    }

    @Test
    fun getWithoutLimitsYieldsNullLimits() = runBlocking {
        val http = FakeHttp { _, _ -> ok(getBody(mapOf(agentA.toString() to mapOf("weight" to 1)), reporting = null, over = null)) }
        val result = AvatarRenderInfoClient(http, capUrl).fetchReport()!!
        assertEquals(mapOf(agentA to 1), result.reported)
        assertNull(result.reportingLimit)
        assertNull(result.overlimit)
    }

    @Test
    fun getReturnsNullOnBadHttpOrBadBody() = runBlocking {
        val client404 = AvatarRenderInfoClient(FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }, capUrl)
        assertNull(client404.fetchReport())
        val clientGarbage = AvatarRenderInfoClient(FakeHttp { _, _ -> ok("this is not llsd") }, capUrl)
        assertNull(clientGarbage.fetchReport())
        val clientList = AvatarRenderInfoClient(FakeHttp { _, _ -> ok(Llsd.toXml(listOf(1, 2, 3))) }, capUrl)
        assertNull(clientList.fetchReport())
    }

    @Test
    fun postBuildsViewerShapeAndClampsWeight() = runBlocking {
        val http = FakeHttp { _, _ -> ok("") }
        val client = AvatarRenderInfoClient(http, capUrl)
        val result = client.postReport(
            listOf(
                RenderInfoEntry(agentA, 1234, true),
                RenderInfoEntry(agentB, Long.MAX_VALUE, false),
            ),
        )
        assertEquals(RenderInfoPostResult.SENT, result)
        assertEquals(1, http.requests.size)
        val body = Llsd.parseXml(http.requests.single().second).asLlsdMap()!!
        val agents = body["agents"].asLlsdMap()!!
        val entryA = agents[agentA.toString()].asLlsdMap()!!
        assertEquals(1234, (entryA["weight"] as? Number)?.toInt())
        assertEquals(true, entryA["tooComplex"])
        val entryB = agents[agentB.toString()].asLlsdMap()!!
        assertEquals(Int.MAX_VALUE, (entryB["weight"] as? Number)?.toInt())
        assertEquals(false, entryB["tooComplex"])
    }

    @Test
    fun postWithNoEntriesTouchesNoWire() = runBlocking {
        val http = FakeHttp { _, _ -> ok("") }
        val client = AvatarRenderInfoClient(http, capUrl)
        assertEquals(RenderInfoPostResult.NOTHING_TO_REPORT, client.postReport(emptyList()))
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun postFailureSurfaces() = runBlocking {
        val http = FakeHttp { _, _ -> HttpResponse(500, ByteArray(0)) }
        val client = AvatarRenderInfoClient(http, capUrl)
        assertEquals(RenderInfoPostResult.FAILED, client.postReport(listOf(RenderInfoEntry(agentA, 1, false))))
    }
}
