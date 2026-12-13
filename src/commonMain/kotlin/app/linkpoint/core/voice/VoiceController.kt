package app.linkpoint.core.voice
import kotlin.concurrent.Volatile

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.net.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
class VoiceController(
    http: Http,
    private val scope: CoroutineScope,
    private val capabilities: () -> Map<String, String>,
) {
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

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 16)
    /** Session events (self-moderator-mute, trickle/ICE failures); the session is the source, this mirrors it. */
    val events: SharedFlow<VoiceEvent> = _events

    private val _availability = MutableStateFlow<VoiceAvailability>(VoiceAvailability.Unknown)
    /** The region's voice gate state, from SimulatorFeatures. */
    val availability: StateFlow<VoiceAvailability> = _availability

    private val _state = MutableStateFlow(VoiceSessionState.IDLE)
    /** The active session's state (IDLE when there is none). */
    val state: StateFlow<VoiceSessionState> = _state

    private val _failure = MutableStateFlow<String?>(null)
    /** Why the last session failed, when it did. */
    val failure: StateFlow<String?> = _failure

    private val _failureCode = MutableStateFlow<VoiceFailureCode?>(null)
    /** Structured failure code for the last failure, when it occurred. */
    val failureCode: StateFlow<VoiceFailureCode?> = _failureCode

    private val _failureMessage = MutableStateFlow<LocalizedMessage?>(null)
    /** Structured localized message for the last failure, when it occurred. */
    val failureMessage: StateFlow<LocalizedMessage?> = _failureMessage

    private val _failureDiagnostic = MutableStateFlow<String?>(null)
    /** Technical diagnostic detail for logs only. */
    val failureDiagnostic: StateFlow<String?> = _failureDiagnostic

    private val _participants = MutableStateFlow<Map<Uuid, VoiceParticipant>>(emptyMap())
    /** Participants of the active channel, with live speaking levels. */
    val participants: StateFlow<Map<Uuid, VoiceParticipant>> = _participants

    private val _parcelVoice = MutableStateFlow<ParcelVoiceInfo?>(null)
    /** The current parcel's voice info, once asked (by a join or [refreshParcelVoice]). */
    val parcelVoice: StateFlow<ParcelVoiceInfo?> = _parcelVoice

    private val _isSpatialChannel = MutableStateFlow(false)
    /** Whether the active channel is the spatial (proximal) one — set at join (U-62: moderation is spatial-only). */
    val isSpatialChannel: StateFlow<Boolean> = _isSpatialChannel

    @Volatile
    private var session: VoiceChannelSession? = null
    private var mirrorJobs = mutableListOf<Job>()

    @Volatile
    var microphoneMuted: Boolean = false
        private set

    // ------------------------------------------------------------------
    // Region lifecycle (driven by ViewerSession)
    // ------------------------------------------------------------------

    /**
     * Apply the region's SimulatorFeatures voice gate. Called on every
     * region entry; entering a region first leaves the previous region's
     * session and resets the gate to Unknown until the new region answers.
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
        leave()
        _availability.value = VoiceAvailability.Unknown
        _parcelVoice.value = null
        val features = when {
            featuresKnown -> prefetchedFeatures
            seedUrl.isBlank() -> return
            else -> try {
                signaling.simulatorFeatures(seedUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        if (features != null) {
            _availability.value = VoiceAvailability.fromFeatures(features)
        }
    }

    /** The session is going away entirely (logout / disconnect). Fire-and-forget teardown. */
    fun onDisconnected() {
        scope.launch {
            try {
                leave()
            } catch (e: Exception) { /* already tearing down */ }
        }
        _availability.value = VoiceAvailability.Unknown
        _parcelVoice.value = null
    }

    // ------------------------------------------------------------------
    // App-facing API
    // ------------------------------------------------------------------

    /** Ask the current parcel about its voice channel without joining. Null when the cap is absent or does not answer. */
    suspend fun refreshParcelVoice(): ParcelVoiceInfo? {
        val cap = capabilities()["ParcelVoiceInfoRequest"] ?: return null
        val info = signaling.parcelVoiceInfo(cap)
        if (info != null) _parcelVoice.value = info
        return info
    }

    /** Join spatial (region/parcel) voice. [primary] marks this the rendered channel. */
    suspend fun joinLocal(parcelLocalId: Int? = null, primary: Boolean = true) =
        join(VoiceChannelSpec.Local(parcelLocalId), primary)

    /** Join a group / conference / P2P call whose channel + credentials came from ChatSessionRequest. */
    suspend fun joinMultiagent(channel: String, credentials: String) =
        join(VoiceChannelSpec.Multiagent(channel, credentials), primary = true)

    suspend fun join(spec: VoiceChannelSpec, primary: Boolean = true) {
        val eng = engine ?: run {
            val localized = LocalizedMessage(VoiceFailureCode.NO_ENGINE.stringKey)
            val msg = localized.resolve(language())
            _failure.value = msg
            _failureCode.value = VoiceFailureCode.NO_ENGINE
            _failureMessage.value = localized
            _failureDiagnostic.value = "No voice engine installed"
            throw VoiceException(msg, VoiceFailureCode.NO_ENGINE, localized, diagnostic = "No voice engine installed")
        }
        leave()
        _isSpatialChannel.value = spec is VoiceChannelSpec.Local
        val s = VoiceChannelSession(
            signaling = signaling,
            caps = capabilities,
            engine = eng,
            parentScope = scope,
            gridKey = { gridKey },
            localAgentId = localAgentId,
            voiceProcessingSettings = voiceProcessingSettings,
            language = language,
        )
        session = s
        mirrorJobs += scope.launch { s.state.collect { _state.value = it } }
        mirrorJobs += scope.launch { s.failure.collect { _failure.value = it } }
        mirrorJobs += scope.launch { s.failureCode.collect { _failureCode.value = it } }
        mirrorJobs += scope.launch { s.failureMessage.collect { _failureMessage.value = it } }
        mirrorJobs += scope.launch { s.failureDiagnostic.collect { _failureDiagnostic.value = it } }
        mirrorJobs += scope.launch { s.participants.collect { _participants.value = it } }
        mirrorJobs += scope.launch { s.parcelVoice.collect { if (it != null) _parcelVoice.value = it } }
        mirrorJobs += scope.launch { s.events.collect { _events.tryEmit(it) } }
        s.setMicrophoneEnabled(!microphoneMuted)
        try {
            s.join(spec, primary, _availability.value)
        } catch (e: Exception) {
            // The session object stays reachable through the flows so the
            // app can read the failure; a later join replaces it.
            throw e
        }
    }

    /** Leave the active channel, if any. Idempotent. */
    suspend fun leave() {
        val s = session ?: return
        session = null
        _isSpatialChannel.value = false
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs.clear()
        s.leave()
        _state.value = VoiceSessionState.IDLE
        _participants.value = emptyMap()
    }

    /** Swap which channel is primary (region crossings): a frame, not a renegotiation. */
    fun setPrimary(primary: Boolean) {
        session?.setPrimary(primary)
    }

    fun setMicrophoneMuted(muted: Boolean) {
        microphoneMuted = muted
        session?.setMicrophoneEnabled(!muted)
    }

    fun setPeerMuted(agentId: Uuid, muted: Boolean) {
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
    fun setPeerVolume(agentId: Uuid, volume: Float, initialJoin: Boolean = false) {
        session?.setPeerVolume(agentId, volume, initialJoin)
    }

    /** Offer the latest spatial state (speaker + listener, global centimetres / scaled quaternions). */
    fun updateSpatial(
        sp: SlData.GlobalPos, sh: SlData.Heading,
        lp: SlData.GlobalPos, lh: SlData.Heading,
    ) {
        session?.updateSpatial(sp, sh, lp, lh)
    }
}
