package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The AvatarRenderInfo capability client (design §14 U-57, F298.4) —
 * the wire loop that lets a region tell this viewer how complex the
 * avatars around it report, and lets this viewer report its own
 * avatars' complexity back.
 *
 * Official sources, `secondlife/viewer` @
 * `cf5868712b8a6cad93f7bdca550206a318f6c7fa` (release 26.5.1):
 * `llavatarrenderinfoaccountant.cpp` (GET every 15 s,
 * `SECS_BETWEEN_REGION_REQUEST`, retries 0, timeout 15 s; POST every
 * 60 s + 2 s per avatar, `SECS_BETWEEN_REGION_REPORTS`, retries 1,
 * timeout 30 s) and `llviewerregion.cpp:3254` (the cap name).
 *
 * GET response: `{agents: {<uuid>: {weight: <S32>}}, reportinglimit:
 * <U32>, overlimit: <U32>}`. Each listed avatar gets its reported
 * complexity set; `reportinglimit`/`overlimit` feed the region
 * notification ([shouldNotifyRegion]). POST body: `{agents: {<uuid>:
 * {weight: <S32, clamped to S32_MAX>, tooComplex: <bool>}}}` for every
 * avatar that is not dead, not a control avatar, rezzed status ≥ 2,
 * hosted by this region, and whose complexity is > 0 — nothing is
 * posted when no avatar qualifies.
 *
 * OpenSim 0.9.3.0 has no `AvatarRenderInfo` string in its binaries
 * (survey F298.4), so the wire loop cannot be proven on the local
 * grid; live proof needs a real SL region. The client-side computation
 * and the POST body shape are proven by the tests here and by the
 * session test against a stub cap.
 */

/** The region's reporting-limit / over-limit counts from one GET (the region notification's state). */
data class RenderInfoRegionReport(val reportingLimit: Int, val overlimit: Int)

/** One avatar's entry in the POST body. */
data class RenderInfoEntry(val agentId: Uuid, val weight: Long, val tooComplex: Boolean)

/** A parsed GET response. */
data class RenderInfoGetResult(
    /** Reported complexity per avatar id (entries with a malformed weight are dropped, never fatal). */
    val reported: Map<Uuid, Int>,
    /** The region's reporting limit, or null when the response omits it (the region notification is then skipped). */
    val reportingLimit: Int?,
    /** The region's over-limit count, or null when the response omits it. */
    val overlimit: Int?,
)

/** The outcome of one POST attempt. */
enum class RenderInfoPostResult {
    /** The body was posted and the region answered 2xx. */
    SENT,

    /** No avatar qualified, so nothing was posted (the viewer's early return). */
    NOTHING_TO_REPORT,

    /** The region did not answer 2xx (or the request threw). */
    FAILED,
}

/** The AvatarRenderInfo capability transport: one GET and one POST, both strict LLSD. */
class AvatarRenderInfoClient(private val http: Http, private val capUrl: String) {

    companion object {
        const val SECS_BETWEEN_REGION_REQUEST: Long = 15
        const val SECS_BETWEEN_REGION_REPORTS: Long = 60
        const val GET_TIMEOUT_MS: Int = 15_000
        const val POST_TIMEOUT_MS: Int = 30_000
    }

    /**
     * GET the region's reported weights. Returns null when the region
     * does not answer 2xx or the body is not an LLSD map; a response
     * whose `agents` is not a map yields an empty reported map (the
     * viewer's "malformed get response" warning path); an entry whose
     * value is not a map, or whose `weight` is not an integer, is
     * dropped; a bad UUID key is dropped. The region notification
     * fields are only populated when both are present and integers.
     */
    suspend fun fetchReport(): RenderInfoGetResult? {
        val response = try {
            http.get(capUrl, mapOf("Accept" to "application/llsd+xml"), GET_TIMEOUT_MS)
        } catch (e: Exception) {
            return null
        }
        if (!response.ok) return null
        val root = try {
            Llsd.parseXml(response.body).asLlsdMap()
        } catch (e: Exception) {
            return null
        } ?: return null
        val reported = LinkedHashMap<Uuid, Int>()
        val agents = root["agents"].asLlsdMap()
        if (agents != null) {
            for ((key, value) in agents) {
                val id = runCatching { Uuid.fromString(key.toString()) }.getOrNull() ?: continue
                val info = value.asLlsdMap() ?: continue
                val weight = (info["weight"] as? Number)?.toInt() ?: continue
                reported[id] = weight
            }
        }
        val reporting = (root["reportinglimit"] as? Number)?.toInt()
        val over = (root["overlimit"] as? Number)?.toInt()
        return RenderInfoGetResult(reported, reporting, over)
    }

    /**
     * POST this viewer's avatar weights. Returns [RenderInfoPostResult.NOTHING_TO_REPORT]
     * without touching the wire when [entries] is empty; the caller is
     * responsible for the eligibility filter (not dead, not a control
     * avatar, rezzed ≥ 2, same region, weight > 0). Weights clamp to
     * S32_MAX — LLSD only stores signed integers.
     */
    suspend fun postReport(entries: List<RenderInfoEntry>): RenderInfoPostResult {
        if (entries.isEmpty()) return RenderInfoPostResult.NOTHING_TO_REPORT
        val agents = LinkedHashMap<String, Any?>()
        for (entry in entries) {
            val weight = if (entry.weight > Int.MAX_VALUE) Int.MAX_VALUE else entry.weight.toInt()
            agents[entry.agentId.toString()] = mapOf<String, Any?>(
                "weight" to weight,
                "tooComplex" to entry.tooComplex,
            )
        }
        val body = mapOf<String, Any?>("agents" to agents)
        val response = try {
            http.post(
                capUrl,
                Llsd.toXml(body).encodeToByteArray(),
                "application/llsd+xml",
                mapOf("Accept" to "application/llsd+xml"),
                POST_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return RenderInfoPostResult.FAILED
        }
        return if (response.ok) RenderInfoPostResult.SENT else RenderInfoPostResult.FAILED
    }
}

/**
 * The periodic driver: a GET every 15 s and a POST every 60 s + 2 s
 * per posted avatar, on the viewer's two timers. [entriesSupplier]
 * supplies the POST-eligible avatars for the current region (the
 * session builds it from the complexity store); [onReport] receives
 * each parsed GET result. The loop is a small `Caps`-consumer on the
 * `EventQueue` model (periodic HTTP, no UDP). Stop it when the region
 * changes or the session disconnects — the session launches it as a
 * child of its caps job, so a region change cancels it.
 */
class AvatarRenderInfoLoop(
    private val client: AvatarRenderInfoClient,
    private val entriesSupplier: () -> List<RenderInfoEntry>,
    private val onReport: (RenderInfoGetResult) -> Unit,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        stop()
        job = scope.launch {
            val getJob = launch {
                while (isActive) {
                    try {
                        client.fetchReport()?.let { onReport(it) }
                    } catch (e: Exception) {
                        // A failed GET is a missed sample, not a fatal
                        // error — the next tick retries.
                    }
                    delay(AvatarRenderInfoClient.SECS_BETWEEN_REGION_REQUEST * 1000)
                }
            }
            val postJob = launch {
                while (isActive) {
                    val entries = try {
                        entriesSupplier()
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val posted = try {
                        client.postReport(entries)
                    } catch (e: Exception) {
                        RenderInfoPostResult.FAILED
                    }
                    val count = if (posted == RenderInfoPostResult.SENT) entries.size else 0
                    delay((AvatarRenderInfoClient.SECS_BETWEEN_REGION_REPORTS + 2L * count) * 1000)
                }
            }
            getJob.join()
            postJob.join()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
