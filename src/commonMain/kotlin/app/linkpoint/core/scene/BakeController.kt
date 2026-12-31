package app.linkpoint.core.scene
import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Http
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.Volatile

/**
 * The app-facing central-bake surface of a [app.linkpoint.core.ViewerSession]:
 * request a server bake of our own avatar, observe the last outcome, and
 * build appearance-service download URLs for baked textures. Apps call
 * [requestBake] when the outfit changes; they never touch the cap or the
 * COF bookkeeping.
 *
 * The COF guards are the viewer's (avatar-kit B6), run before every send:
 *  - unknown COF version (< 0) → refuse ([BakeOutcome.UnknownCofVersion]);
 *  - last received >= requested → skip, success ([BakeOutcome.AlreadyCurrent]);
 *  - last requested >= requested → skip, failure ([BakeOutcome.AlreadyRequested]).
 * "Received" is the newest COF version accepted from our own
 * AvatarAppearance (AV-3's store, via [receivedCofVersion]) or from a
 * completed bake reply, whichever is higher — the update is monotonic, so
 * a UDP appearance that lands mid-request is never overwritten by the
 * older reply. A not-baked-yet reply does NOT advance "received": its
 * retry must still be allowed to send.
 *
 * The already-requested watermark is owned by the flow, per B6's last
 * rule (the in-flight guard must clear on every non-success exit, or a
 * stale guard permanently blocks future bakes): a single-shot
 * [requestBakeOnce] leaves the watermark standing — escalate to
 * [requestBake] to take the flow over — and [requestBake] releases the
 * watermark it set when it exits without a bake, so a later request can
 * try again. While a [requestBake] flow is actually running, a second
 * one is refused as [BakeOutcome.AlreadyRequested].
 *
 * [centralBakeVersion] is the region's bake gate (RegionHandshake
 * RegionProtocols bit 0). It defaults to 1, the official viewer's own
 * constructor default; the core does not parse RegionProtocols yet, so
 * until it does, a session that learns the bit (e.g. an OpenSim region,
 * where it is always 0) sets it here.
 */
class BakeController(
    http: Http,
    private val capabilities: () -> Map<String, String>,
    private val receivedCofVersion: () -> Int?,
    private val onExpectedMismatch: () -> Unit = {},
) {
    private val bake = CentralBake(http)

    /**
     * The appearance-service base URL (the viewer's mAppearanceServiceURL).
     * Its setter's call site was never located in the viewer captures, so
     * the login/app layer supplies it; [bakedTextureUrl] answers null
     * while it is unset, exactly the viewer's "requests will fail" case.
     */
    @Volatile
    var appearanceServiceUrl: String? = null

    /** The region's central-bake version; 0 disables the flow. Defaults to 1 (viewer default). */
    @Volatile
    var centralBakeVersion: Int = 1

    @Volatile
    private var lastRequestedCof: Int = -1

    @Volatile
    private var lastBakeReplyCof: Int = -1

    @Volatile
    private var requestInFlight: Boolean = false

    private val _lastOutcome = MutableStateFlow<BakeOutcome?>(null)

    /** The most recent bake outcome, for UI observation. */
    val lastOutcome: StateFlow<BakeOutcome?> = _lastOutcome

    private fun lastReceivedCof(): Int = maxOf(receivedCofVersion() ?: -1, lastBakeReplyCof)

    /**
     * One bake attempt: guards, one POST, outcome classification. The
     * retry loop ([requestBake]) is built on the same attempt; apps that
     * manage their own retry timing call this. When [force] is true, the
     * [BakeOutcome.AlreadyCurrent] and [BakeOutcome.AlreadyRequested] COF
     * watermark guards are bypassed while `UnknownCofVersion`,
     * `NotSupported`, and `NoCapability` remain enforced.
     */
    suspend fun requestBakeOnce(
        cofVersion: Int,
        force: Boolean = false,
    ): BakeOutcome {
        val outcome = attempt(cofVersion, checkAlreadyRequested = !force, force = force)
        _lastOutcome.value = outcome
        return outcome
    }

    /**
     * The full flow: attempts with the B5 retry loop — reply-driven
     * failures (not baked yet, expected mismatch) retry up to
     * [BakeRetryPolicy.MAX_BAKE_RETRIES] times with the
     * pow(2, n) − 1 second backoff, transport failures up to
     * [BakeRetryPolicy.MAX_TRANSPORT_FAILURES] attempts. The COF guards
     * re-run on every iteration (the version is re-read each time, as in
     * the viewer — an appearance landing mid-loop ends it as
     * [BakeOutcome.AlreadyCurrent], unless [force] is true). Exits
     * without a bake release the requested watermark (see the class doc).
     *
     * When [force] is true, the COF watermark checks are bypassed so a
     * resident can trigger a fresh server bake for the current COF
     * version, while [requestInFlight] serialization remains active.
     */
    suspend fun requestBake(
        cofVersion: Int,
        force: Boolean = false,
    ): BakeOutcome {
        if (requestInFlight) {
            val outcome = BakeOutcome.AlreadyRequested
            _lastOutcome.value = outcome
            return outcome
        }
        requestInFlight = true
        return try {
            runBakeLoop(cofVersion, force)
        } finally {
            requestInFlight = false
        }
    }

    private suspend fun runBakeLoop(
        cofVersion: Int,
        force: Boolean,
    ): BakeOutcome {
        var bakeRetries = 0
        var transportFailures = 0
        var finalOutcome: BakeOutcome? = null
        while (finalOutcome == null) {
            val outcome = attempt(cofVersion, checkAlreadyRequested = false, force = force)
            _lastOutcome.value = outcome
            when (outcome) {
                is BakeOutcome.NotBakedYet, is BakeOutcome.ExpectedMismatch -> {
                    if (bakeRetries >= BakeRetryPolicy.MAX_BAKE_RETRIES) {
                        releaseWatermark(cofVersion)
                        finalOutcome = outcome
                    } else {
                        bakeRetries++
                        delay(BakeRetryPolicy.delayMillis(bakeRetries))
                    }
                }
                is BakeOutcome.Failed -> {
                    if (!outcome.transport || transportFailures + 1 >= BakeRetryPolicy.MAX_TRANSPORT_FAILURES) {
                        releaseWatermark(cofVersion)
                        finalOutcome = outcome
                    } else {
                        transportFailures++
                        delay(BakeRetryPolicy.delayMillis(transportFailures))
                    }
                }
                else -> finalOutcome = outcome
            }
        }
        return finalOutcome
    }

    private fun releaseWatermark(cofVersion: Int) {
        if (lastRequestedCof == cofVersion) lastRequestedCof = -1
    }

    private suspend fun attempt(
        cofVersion: Int,
        checkAlreadyRequested: Boolean,
        force: Boolean = false,
    ): BakeOutcome {
        val guardOutcome =
            when {
                cofVersion < 0 -> BakeOutcome.UnknownCofVersion
                centralBakeVersion == 0 -> BakeOutcome.NotSupported
                !force && lastReceivedCof() >= cofVersion -> BakeOutcome.AlreadyCurrent
                !force && checkAlreadyRequested && lastRequestedCof >= cofVersion -> BakeOutcome.AlreadyRequested
                else -> null
            }
        val cap = capabilities()["UpdateAvatarAppearance"]?.takeIf { it.isNotBlank() }
        return when {
            guardOutcome != null -> guardOutcome
            cap == null -> BakeOutcome.NoCapability
            else -> executeBakePost(cap, cofVersion)
        }
    }

    private suspend fun executeBakePost(
        cap: String,
        cofVersion: Int,
    ): BakeOutcome {
        lastRequestedCof = maxOf(lastRequestedCof, cofVersion)
        return when (val reply = bake.requestBake(cap, cofVersion)) {
            is BakeReply.Success ->
                if (reply.hasServerBakes()) {
                    lastBakeReplyCof = maxOf(lastBakeReplyCof, reply.cofVersion)
                    BakeOutcome.Baked(
                        reply.visualParams,
                        AppearanceTextures.fromFaceList(reply.textures),
                        reply.cofVersion,
                    )
                } else {
                    BakeOutcome.NotBakedYet(reply.cofVersion)
                }
            is BakeReply.ExpectedMismatch -> {
                // The viewer's next move is the "avatartexturesrequest"
                // GenericMessage, forcing the sim to re-push the canonical
                // appearance (AV-6 wires it via the session); the retry
                // loop then proceeds with the same backoff.
                onExpectedMismatch()
                BakeOutcome.ExpectedMismatch(reply.expected)
            }
            is BakeReply.Refused -> BakeOutcome.Failed(reply.error, transport = false)
            is BakeReply.Transport -> BakeOutcome.Failed(reply.reason, transport = true)
        }
    }

    /**
     * The download URL of one baked texture from the appearance service:
     * `{service}texture/{agent-id}/{default-image-name}/{uuid}` — the
     * viewer's `LLVOAvatar::getImageURL`, fetched as a server-bake
     * texture. Null while [appearanceServiceUrl] is unset.
     */
    fun bakedTextureUrl(
        agentId: Uuid,
        defaultImageName: String,
        textureId: Uuid,
    ): String? {
        val base = appearanceServiceUrl?.takeIf { it.isNotBlank() } ?: return null
        val root = if (base.endsWith("/")) base else "$base/"
        return "${root}texture/$agentId/$defaultImageName/$textureId"
    }

    /** The session is going away (logout / disconnect): the COF watermarks reset with it. */
    fun onDisconnected() {
        lastRequestedCof = -1
        lastBakeReplyCof = -1
        _lastOutcome.value = null
    }
}
