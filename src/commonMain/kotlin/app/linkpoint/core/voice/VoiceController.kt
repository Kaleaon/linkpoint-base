package app.linkpoint.core.voice

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * The app-facing voice surface of a [app.linkpoint.core.ViewerSession]:
 * one active voice channel, the region's voice gate, and the controls an
 * app wires to its UI. Apps observe the StateFlows and call the join /
 * leave / control functions; they never touch caps or SDP.
 *
 * The platform media engine is installed by assigning [engine] (see
 * [VoiceEngine] for the contract). Until then, joins fail cleanly.
 *
 * One active session is a deliberate simplification of this chunk: the
 * official viewer keeps one session per neighbouring region and swaps
 * the primary flag on crossings. [VoiceChannelSession] is reusable per
 * region, so a multi-region client layer can be built on it later; here,
 * entering a new region leaves the previous region's session.
 */
@Suppress("TooManyFunctions")
class VoiceController private constructor(
    http: Http,
    private val scope: CoroutineScope,
    private val capabilities: () -> Map<String, String>,
    private val channelState: MutableVoiceChannelState,
) : VoiceChannelState by channelState {
    constructor(
        http: Http,
        scope: CoroutineScope,
        capabilities: () -> Map<String, String>,
    ) : this(http, scope, capabilities, MutableVoiceChannelState())

    private val signaling = VoiceSignaling(http)

    /** The platform WebRTC engine; null until the app installs one. */
    @Volatile
    var engine: VoiceEngine? = null

    /** The grid's x-grid-info name ("agni", "aditi", …) for STUN defaults; set by the app from its login request. */
    @Volatile
    var gridKey: String? = null

    /**
     * The local user's id (U-62): the session needs it to recognise a
     * moderator-mute aimed at us. Set by the session at login; null
     * until then (self-mute handling stays disabled).
     */
    @Volatile
    var localAgentId: Uuid? = null

    /**
     * The voice-processing settings supplier (U-62): the session hands
     * the current settings to the engine at join time. Defaults to the
     * viewer defaults; the session replaces it with its settings flow.
     */
    var voiceProcessingSettings: () -> VoiceProcessingSettings = { VoiceProcessingSettings.DEFAULT }

    /**
     * Active UI language supplier for resolving plain-language voice failure messages.
     * Defaults to `"en"`; the session wires it to [app.linkpoint.core.ViewerSession.resolvedLanguage].
     */
    var language: () -> String = { "en" }

    private val _availability = MutableStateFlow<VoiceAvailability>(VoiceAvailability.Unknown)

    /** The region's voice gate state, from SimulatorFeatures. */
    val availability: StateFlow<VoiceAvailability> = _availability

    private val _isSpatialChannel = MutableStateFlow(false)

    /** Whether the active channel is the spatial (proximal) one — set at join (U-62: moderation is spatial-only). */
    val isSpatialChannel: StateFlow<Boolean> = _isSpatialChannel

    private val _microphoneMuted = MutableStateFlow(false)

    /** Whether the local microphone is currently muted (reactive state for UI shells). */
    val microphoneMutedFlow: StateFlow<Boolean> = _microphoneMuted

    val microphoneMuted: Boolean
        get() = _microphoneMuted.value

    @Volatile
    private var session: VoiceChannelSession? = null
    private var mirrorJob: Job? = null

    @Volatile
    private var spatialVoiceIntent: Boolean = false

    @Volatile
    private var spatialPrimary: Boolean = true

    @Volatile
    private var lastSpec: VoiceChannelSpec? = null

    @Volatile
    private var lastPrimary: Boolean = true

    @Volatile
    private var cachedIceServers: List<IceServerConfig> = emptyList()

    @Volatile
    private var reconnectJob: Job? = null

    internal var reconnectBackoffMs: List<Long> = DEFAULT_RECONNECT_BACKOFF_MS
    internal var trickleFlushIntervalMs: Long = VoiceChannelSession.TRICKLE_FLUSH_INTERVAL_MS

    // ------------------------------------------------------------------
    // Region lifecycle (driven by ViewerSession)
    // ------------------------------------------------------------------

    /**
     * Apply the region's SimulatorFeatures voice gate. Called on every
     * region entry; entering a region first leaves the previous region's
     * session and resets the gate to Unknown until the new region answers.
     * If spatial voice was active prior to the region transition, rejoins
     * automatically once the new region resolves to [VoiceAvailability.WebRtc].
     *
     * When [featuresKnown] is true, [prefetchedFeatures] is used directly
     * (including null when the region omitted SimulatorFeatures or the
     * shared fetch failed) without issuing an extra seed POST. Direct
     * callers passing only [seedUrl] retain the legacy seed fetch.
     */
    suspend fun onRegionEntered(
        seedUrl: String,
        prefetchedFeatures: Map<String, Any?>? = null,
        featuresKnown: Boolean = prefetchedFeatures != null,
    ) {
        cancelReconnectAndJoin()
        val shouldRejoinSpatial = spatialVoiceIntent
        val rejoinPrimary = spatialPrimary
        leaveSession()
        _availability.value = VoiceAvailability.Unknown
        channelState.setParcelVoice(null)
        val features =
            when {
                featuresKnown -> prefetchedFeatures
                seedUrl.isBlank() -> return
                else ->
                    try {
                        signaling.simulatorFeatures(seedUrl)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
            }
        if (features != null) {
            _availability.value = VoiceAvailability.fromFeatures(features)
        }
        if (shouldRejoinSpatial && engine != null && _availability.value == VoiceAvailability.WebRtc) {
            try {
                joinInternal(VoiceChannelSpec.Local(), rejoinPrimary, cancelReconnect = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: VoiceException) {
                // Parcel refusals or region failures are already surfaced through failure flows.
            } catch (_: Exception) {
                // Unexpected failure is already mirrored to failure flows.
            }
        }
    }

    /** The session is going away entirely (logout / disconnect). Fire-and-forget teardown. */
    fun onDisconnected() {
        reconnectJob?.cancel()
        reconnectJob = null
        spatialVoiceIntent = false
        lastSpec = null
        cachedIceServers = emptyList()
        scope.launch {
            try {
                leaveSession()
            } catch (e: Exception) {
                // already tearing down
            }
        }
        _availability.value = VoiceAvailability.Unknown
        channelState.setParcelVoice(null)
    }

    // ------------------------------------------------------------------
    // App-facing API
    // ------------------------------------------------------------------

    /**
     * Ask the current parcel about its voice channel without joining.
     * Null when the cap is absent or does not answer.
     */
    suspend fun refreshParcelVoice(): ParcelVoiceInfo? {
        val cap = capabilities()["ParcelVoiceInfoRequest"] ?: return null
        val info = signaling.parcelVoiceInfo(cap)
        if (info != null) channelState.setParcelVoice(info)
        return info
    }

    /** Join spatial (region/parcel) voice. [primary] marks this the rendered channel. */
    suspend fun joinLocal(
        parcelLocalId: Int? = null,
        primary: Boolean = true,
    ) = join(VoiceChannelSpec.Local(parcelLocalId), primary)

    /** Join a group / conference / P2P call whose channel + credentials came from ChatSessionRequest. */
    suspend fun joinMultiagent(
        channel: String,
        credentials: String,
    ) = join(VoiceChannelSpec.Multiagent(channel, credentials), primary = true)

    suspend fun join(
        spec: VoiceChannelSpec,
        primary: Boolean = true,
    ) {
        joinInternal(spec, primary, cancelReconnect = true)
    }

    private suspend fun joinInternal(
        spec: VoiceChannelSpec,
        primary: Boolean,
        cancelReconnect: Boolean,
    ) {
        if (cancelReconnect) {
            cancelReconnectAndJoin()
        }
        val eng =
            engine ?: run {
                val ex =
                    channelState.buildFailure(
                        code = VoiceFailureCode.NO_ENGINE,
                        language = language(),
                        diagnostic = "No voice engine installed",
                    )
                channelState.recordFailure(ex, language(), markFailed = false)
                throw ex
            }
        leaveSession()
        if (spec !is VoiceChannelSpec.Local) {
            spatialVoiceIntent = false
        }
        lastSpec = spec
        lastPrimary = primary
        _isSpatialChannel.value = spec is VoiceChannelSpec.Local
        val s =
            VoiceChannelSession(
                signaling = signaling,
                caps = capabilities,
                engine = eng,
                parentScope = scope,
                gridKey = { gridKey },
                trickleFlushIntervalMs = trickleFlushIntervalMs,
                localAgentId = localAgentId,
                voiceProcessingSettings = voiceProcessingSettings,
                language = language,
                initialIceServers = cachedIceServers,
            )
        session = s
        mirrorJob = attachSessionMirrors(s)
        s.setMicrophoneEnabled(!_microphoneMuted.value)
        try {
            s.join(spec, primary, _availability.value)
            val provisioned = s.provisionedIceServers.value
            if (provisioned.isNotEmpty()) {
                cachedIceServers = provisioned
            }
            if (spec is VoiceChannelSpec.Local) {
                spatialVoiceIntent = true
                spatialPrimary = primary
            }
        } catch (e: Exception) {
            channelState.copyFailureStateFrom(s)
            // The session object stays reachable through the flows so the
            // app can read the failure; a later join replaces it.
            throw e
        }
    }

    private fun attachSessionMirrors(s: VoiceChannelSession): Job =
        channelState.mirrorFrom(
            source = s,
            scope = scope,
            onEvent = { event ->
                when (event) {
                    is VoiceEvent.SelfModeratorMuted -> {
                        if (event.muted) {
                            _microphoneMuted.value = true
                        }
                    }
                    is VoiceEvent.IceConnectionFailed,
                    is VoiceEvent.TrickleFailed,
                    -> {
                        scheduleReconnect(s)
                    }
                }
            },
            extraCollectors = {
                launch {
                    s.provisionedIceServers.collect { servers ->
                        if (servers.isNotEmpty()) {
                            cachedIceServers = servers
                        }
                    }
                }
            },
        )

    /** Leave the active channel, if any. Idempotent. */
    suspend fun leave() {
        cancelReconnectAndJoin()
        spatialVoiceIntent = false
        lastSpec = null
        leaveSession()
    }

    private suspend fun leaveSession() {
        val s = session ?: return
        session = null
        _isSpatialChannel.value = false
        mirrorJob?.cancel()
        mirrorJob = null
        s.leave()
        channelState.resetAfterLeave()
    }

    private suspend fun cancelReconnectAndJoin() {
        val job = reconnectJob
        reconnectJob = null
        job?.cancelAndJoin()
    }

    private fun scheduleReconnect(triggeringSession: VoiceChannelSession) {
        val spec = lastSpec ?: return
        val canSchedule = session === triggeringSession && reconnectJob?.isActive != true && engine != null
        if (!canSchedule) return
        val primary = lastPrimary
        var launchedJob: Job? = null
        launchedJob =
            scope.launch {
                try {
                    for (delayMs in reconnectBackoffMs) {
                        delay(delayMs)
                        if (engine == null) return@launch
                        try {
                            joinInternal(spec, primary, cancelReconnect = false)
                            return@launch
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: VoiceException) {
                            if (isNonRecoverableFailure(e.code)) {
                                return@launch
                            }
                        } catch (_: Exception) {
                            // Transient failure; proceed to next backoff attempt.
                        }
                    }
                } finally {
                    if (reconnectJob === launchedJob) {
                        reconnectJob = null
                    }
                }
            }
        reconnectJob = launchedJob
    }

    private fun isNonRecoverableFailure(code: VoiceFailureCode): Boolean =
        when (code) {
            VoiceFailureCode.PARCEL_DISABLED,
            VoiceFailureCode.PARCEL_UNSUPPORTED,
            VoiceFailureCode.UNAVAILABLE,
            VoiceFailureCode.NO_ENGINE,
            VoiceFailureCode.NOT_AVAILABLE_IN_REGION,
            -> true
            else -> false
        }

    /** Swap which channel is primary (region crossings): a frame, not a renegotiation. */
    fun setPrimary(primary: Boolean) {
        session?.setPrimary(primary)
    }

    fun setMicrophoneMuted(muted: Boolean) {
        _microphoneMuted.value = muted
        session?.setMicrophoneEnabled(!muted)
    }

    fun setPeerMuted(
        agentId: Uuid,
        muted: Boolean,
    ) {
        session?.setPeerMuted(agentId, muted)
    }

    // ------------------------------------------------------------------
    // Moderation (U-62) — the outbound cap half. The app checks
    // eligibility first (ViewerSession.moderationContext +
    // VoiceModeration.isNearbyChatModerator); these only POST, and return
    // false with no session or no cap.
    // ------------------------------------------------------------------

    /** Mute one participant's voice (moderator action). */
    suspend fun moderateMute(agentId: Uuid): Boolean = session?.moderateMute(agentId) ?: false

    /** Unmute one participant's voice (moderator action). */
    suspend fun moderateUnmute(agentId: Uuid): Boolean = session?.moderateUnmute(agentId) ?: false

    /** Mute everyone's voice (sticky on the server). */
    suspend fun moderateMuteAll(): Boolean = session?.moderateMuteAll() ?: false

    /** Unmute everyone's voice. */
    suspend fun moderateUnmuteAll(): Boolean = session?.moderateUnmuteAll() ?: false

    /** Hand new voice-processing settings to the engine mid-session (U-62); no-op with no session. */
    fun applyVoiceProcessing(settings: VoiceProcessingSettings) {
        session?.applyVoiceProcessing(settings)
    }

    /** [initialJoin] selects the viewer's x200 join scale vs the x220 slider scale. */
    fun setPeerVolume(
        agentId: Uuid,
        volume: Float,
        initialJoin: Boolean = false,
    ) {
        session?.setPeerVolume(agentId, volume, initialJoin)
    }

    /** Offer the latest spatial state (speaker + listener, global centimetres / scaled quaternions). */
    fun updateSpatial(
        sp: SlData.GlobalPos,
        sh: SlData.Heading,
        lp: SlData.GlobalPos,
        lh: SlData.Heading,
    ) {
        session?.updateSpatial(sp, sh, lp, lh)
    }

    companion object {
        /** Exponential backoff delays (1s, 2s, 4s) for bounded ICE/trickle reconnect attempts. */
        val DEFAULT_RECONNECT_BACKOFF_MS: List<Long> = listOf(1_000L, 2_000L, 4_000L)
    }
}
