package app.linkpoint.core.net

import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Capabilities: HTTP endpoints a simulator hands out through its seed capability. */
object Caps {
    // UpdateAvatarAppearance is the central-bake cap (AV-4). UploadBakedTexture is
    // requested-but-unused, exactly as in the official viewer (its legacy upload
    // survives only in Firestorm); the name is requested for parity, never called.
    // GetDisplayNames is the bulk id→name cap (U-17): requested so the
    // name resolver can prefer it over the UDP name request where the
    // region offers it; a region that does not offer it simply never
    // answers with the key, and the UDP fallback carries the load.
    // AgentProfile is the profile capability (U-26): requested so the
    // profile verbs can prefer it over the UDP profile family where
    // the region offers it, exactly as the official viewer does.
    // AvatarRenderInfo is the render-complexity capability (U-57):
    // requested so the region can report avatar weights (GET) and this
    // viewer can report its own (POST); a region that does not offer it
    // simply never answers with the key, and the loop never starts.
    // SpatialVoiceModerationRequest is the voice-moderation capability
    // (U-62): requested so the moderation verbs can POST the four
    // operands; a region that does not offer it simply never answers
    // with the key, and the verbs report false.
    // UpdateAgentLanguage is the agent-language capability (U-63):
    // requested so the session can POST {language, language_is_public}
    // after login / region change / preference change (official viewer's
    // LLAgentLanguage::update); a region that does not offer it simply
    // never answers with the key, and the POST is skipped.
    val WANTED =
        listOf(
            "EventQueueGet",
            "GetTexture",
            "ViewerAsset",
            "GetMesh",
            "GetMesh2",
            "FetchInventoryDescendents2",
            "InventoryAPIv3",
            "UpdateNotecardAgentInventory",
            "UpdateGestureAgentInventory",
            "ExtEnvironment",
            "ParcelVoiceInfoRequest",
            "ProvisionVoiceAccountRequest",
            "VoiceSignalingRequest",
            "SpatialVoiceModerationRequest",
            "SimulatorFeatures",
            "ChatSessionRequest",
            "RenderMaterials",
            "ModifyMaterialParams",
            "UpdateAvatarAppearance",
            "UploadBakedTexture",
            "GroupMemberData",
            "GetDisplayNames",
            "ReadOfflineMsgs",
            "AcceptFriendship",
            "DeclineFriendship",
            "AcceptGroupInvite",
            "DeclineGroupInvite",
            "AgentProfile",
            "PersistentChatConversationsRequest",
            "PersistentChatHistoryRequest",
            "AvatarRenderInfo",
            "UpdateAgentLanguage",
        )

    /** Result of a seed capability POST: string capability URLs plus any inline SimulatorFeatures map. */
    data class SeedResult(
        val caps: Map<String, String>,
        val simulatorFeatures: Map<String, Any?>? = null,
    )

    suspend fun fetch(
        http: Http,
        seedUrl: String,
        names: List<String> = WANTED,
    ): Map<String, String> = fetchWithFeatures(http, seedUrl, names).caps

    suspend fun fetchWithFeatures(
        http: Http,
        seedUrl: String,
        names: List<String> = WANTED,
    ): SeedResult {
        val r =
            http.post(
                seedUrl,
                Llsd.toXml(names).encodeToByteArray(),
                "application/llsd+xml",
                mapOf(
                    "Accept" to "application/llsd+xml",
                ),
                30_000,
            )
        if (!r.ok) {
            throw HttpException(
                message = "Seed capability answered HTTP ${r.status}",
                status = r.status,
                localized = LocalizedMessage(StringKeys.SESSION_CAPS_SERVER_ERROR),
            )
        }
        val map = Llsd.parseXml(r.body).asLlsdMap() ?: return SeedResult(emptyMap(), null)
        val caps = map.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        val inlineFeatures = map["SimulatorFeatures"].asLlsdMap()
        return SeedResult(caps, inlineFeatures)
    }

    /**
     * Resolve the region's SimulatorFeatures map once from a [SeedResult]: returns
     * the inline seed map if the simulator answered with one, otherwise issues a
     * single GET to `caps["SimulatorFeatures"]`. Returns null when the capability
     * is absent or the GET fails; propagates [kotlinx.coroutines.CancellationException].
     */
    @Suppress("ReturnCount")
    suspend fun fetchSimulatorFeatures(
        http: Http,
        seedResult: SeedResult,
    ): Map<String, Any?>? {
        seedResult.simulatorFeatures?.let { return it }
        val url = seedResult.caps["SimulatorFeatures"] ?: return null
        return fetchSimulatorFeatures(http, url)
    }

    /**
     * GET a `SimulatorFeatures` capability URL and parse the returned LLSD feature map.
     * Returns null on blank URL, HTTP error, parse failure, or non-cancellation exception;
     * propagates [kotlinx.coroutines.CancellationException].
     */
    @Suppress("ReturnCount")
    suspend fun fetchSimulatorFeatures(
        http: Http,
        featuresUrl: String,
    ): Map<String, Any?>? {
        if (featuresUrl.isBlank()) return null
        return try {
            val r = http.get(featuresUrl, mapOf("Accept" to "application/llsd+xml"), 30_000)
            if (!r.ok) return null
            val root =
                try {
                    Llsd.parseXml(r.body).asLlsdMap()
                } catch (_: Exception) {
                    null
                } ?: return null
            root["SimulatorFeatures"].asLlsdMap() ?: root
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

class SimEvent(
    val message: String,
    val body: Map<String, Any?>,
)

/** Structured failure codes for [EventQueue]. */
enum class EventQueueErrorCode(
    val stringKey: String,
) {
    GONE(StringKeys.SESSION_EVENT_QUEUE_GONE),
    FAILING(StringKeys.SESSION_EVENT_QUEUE_FAILING),
}

/** Structured error reported by [EventQueue.runWithError], keeping diagnostics separate from user-facing copy. */
data class EventQueueError(
    val code: EventQueueErrorCode,
    val localized: LocalizedMessage = LocalizedMessage(code.stringKey),
    val status: Int? = null,
    val diagnostic: String? = null,
)

/** Classification of why [EventQueue.run] stopped polling. */
sealed class EventQueueExit {
    /** The simulator returned HTTP 404 — the event queue endpoint expired or was recycled. */
    data class Expired(
        val message: String = "The event queue is gone (HTTP 404)",
        val error: EventQueueError =
            EventQueueError(
                code = EventQueueErrorCode.GONE,
                status = 404,
                diagnostic = message,
            ),
    ) : EventQueueExit()

    /** Repeated transport or server errors exceeded the consecutive failure budget. */
    data class TransientFailure(
        val message: String,
        val cause: Throwable? = null,
        val error: EventQueueError =
            EventQueueError(
                code = EventQueueErrorCode.FAILING,
                status = (cause as? HttpException)?.status,
                diagnostic = cause?.message ?: message,
            ),
    ) : EventQueueExit()

    /** Polling stopped because the coroutine scope was cancelled. */
    data object Cancelled : EventQueueExit()
}

/**
 * Long-polls the EventQueueGet capability. Teleports, region crossings and many other messages
 * reach a viewer only this way.
 */
class EventQueue(
    private val http: Http,
    private val url: String,
    private val maxConsecutiveFailures: Int = 5,
    private val retryBaseDelayMs: Long = 1_000L,
) {
    suspend fun run(
        scope: CoroutineScope,
        onEvent: suspend (SimEvent) -> Unit,
        onError: (String) -> Unit = {},
        onHealthy: () -> Unit = {},
    ): EventQueueExit =
        runWithError(
            scope = scope,
            onEvent = onEvent,
            onError = { err -> onError(err.localized.resolve("en")) },
            onHealthy = onHealthy,
        )

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    suspend fun runWithError(
        scope: CoroutineScope,
        onEvent: suspend (SimEvent) -> Unit,
        onError: (EventQueueError) -> Unit = {},
        onHealthy: () -> Unit = {},
    ): EventQueueExit {
        var ack: Int? = null
        var failures = 0
        while (scope.isActive) {
            try {
                val req = Llsd.toXml(mapOf("ack" to ack, "done" to false))
                val r =
                    http.post(
                        url,
                        req.encodeToByteArray(),
                        "application/llsd+xml",
                        mapOf(
                            "Accept" to "application/llsd+xml",
                        ),
                        100_000,
                    )
                when {
                    r.status == 404 -> {
                        val err =
                            EventQueueError(
                                code = EventQueueErrorCode.GONE,
                                status = 404,
                                diagnostic = "The event queue is gone (HTTP 404)",
                            )
                        val exit = EventQueueExit.Expired(error = err)
                        onError(err)
                        return exit
                    }
                    r.status == 499 || r.status == 502 || r.status == 504 -> {
                        failures = 0
                        onHealthy()
                        continue
                    } // poll timed out with no events
                    !r.ok -> throw HttpException(
                        message = "Event queue answered HTTP ${r.status}",
                        status = r.status,
                        localized = LocalizedMessage(StringKeys.SESSION_EVENT_QUEUE_SERVER_ERROR),
                    )
                }
                failures = 0
                onHealthy()
                val root = Llsd.parseXml(r.body).asLlsdMap() ?: continue
                (root["id"] as? Int)?.let { ack = it }
                for (e in root["events"].asLlsdList().orEmpty()) {
                    val m = e.asLlsdMap() ?: continue
                    val name = m["message"] as? String ?: continue
                    onEvent(SimEvent(name, m["body"].asLlsdMap() ?: emptyMap()))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (failures >= maxConsecutiveFailures) {
                    val msg = "The event queue keeps failing: ${e.message ?: e::class.simpleName}"
                    val err =
                        EventQueueError(
                            code = EventQueueErrorCode.FAILING,
                            status = (e as? HttpException)?.status,
                            diagnostic = e.message,
                        )
                    val exit = EventQueueExit.TransientFailure(msg, e, err)
                    onError(err)
                    return exit
                }
                delay(retryBaseDelayMs * failures)
            }
        }
        return EventQueueExit.Cancelled
    }
}
