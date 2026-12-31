package app.linkpoint.core.voice

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.i18n.StringKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * WebRTC voice for Second Life grids: HTTPS LLSD capability signaling in
 * this core, the media engine on the platform side. The full design —
 * flow, gate, app-facing API and the engine boundary — is
 * docs/VOICE-SIGNALING.md. Protocol behaviour follows the official viewer
 * (`llvoicewebrtc.cpp`); nothing here speaks Vivox (removed at Joe's
 * direction, Nov 25, 2026).
 */

/** The only voice server type this core will ever initialise. */
const val WEBRTC_VOICE_SERVER_TYPE: String = "webrtc"

/** One ICE server, as parsed from a provision answer's `ice_servers`. */
data class IceServerConfig(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
) {
    companion object {
        /**
         * Grid-default STUN servers when provisioning returns no
         * `ice_servers`: Agni has three hosts, every other Second Life
         * grid two. [gridKey] is the grid's x-grid-info name ("agni",
         * "aditi", …); null or blank yields no defaults (the platform
         * engine's own defaults, if any, then apply).
         */
        fun defaultStunServers(gridKey: String?): List<IceServerConfig> {
            val grid = gridKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyList()
            val hosts = if (grid == "agni") 3 else 2
            return (1..hosts).map { IceServerConfig(listOf("stun:stun$it.$grid.secondlife.io:3478")) }
        }
    }
}

/** Result of ParcelVoiceInfoRequest: what voice the current parcel offers. */
data class ParcelVoiceInfo(
    val parcelLocalId: Int,
    val regionName: String,
    /** Empty when parcel voice is disabled — spatial local voice must not join. */
    val channelUri: String,
    val channelCredentials: String,
    /** The parcel's own report of its voice server type; may be empty. */
    val voiceServerType: String,
)

/** Result of a successful ProvisionVoiceAccountRequest offer POST. */
data class ProvisionAnswer(
    val viewerSession: String,
    val answerSdp: String,
    /** Server-provided ICE servers; empty -> grid STUN defaults. Arrives with the answer, so it configures reconnects, not the peer connection that made the offer. */
    val iceServers: List<IceServerConfig>,
)

/** One local ICE candidate, in VoiceSignalingRequest wire shape. */
data class VoiceCandidate(
    val candidate: String,
    val sdpMid: String?,
    val sdpMLineIndex: Int,
)

/** What kind of voice channel a session joins. */
sealed interface VoiceChannelSpec {
    /** Spatial region/parcel voice. Null parcel id = region-wide channel (the parcel is still asked first; it can veto). */
    data class Local(
        val parcelLocalId: Int? = null,
    ) : VoiceChannelSpec

    /** Group / conference / P2P call; channel + credentials come from ChatSessionRequest, which is app/session work above this layer. */
    data class Multiagent(
        val channel: String,
        val credentials: String,
    ) : VoiceChannelSpec
}

/** Lifecycle of one voice channel session. */
enum class VoiceSessionState { IDLE, CONNECTING, CONNECTED, CLOSING, CLOSED, FAILED }

/**
 * Whether voice may be initialised in the current region, from the
 * SimulatorFeatures `VoiceServerType` gate. Following the official
 * viewer at release 26.5.1 — where Vivox is fully removed and WebRTC is
 * the only voice module — every region selects [WebRtc]: an explicit
 * "webrtc", an empty/absent value (`getVoiceModule` and
 * `handleSimulatorFeaturesReceived` both default empty to WebRTC), and
 * any other value, which has no second stack left to select (the P2P
 * voice-server mismatch likewise defaults to WebRTC). The strict
 * per-parcel check still applies at join time: a parcel whose own
 * ParcelVoiceInfo reports a non-WebRTC server type, or no channel,
 * refuses the join there. [Unavailable] remains for callers that need
 * to force voice off; the features gate no longer produces it.
 */
sealed interface VoiceAvailability {
    /** SimulatorFeatures have not been fetched for this region yet. */
    object Unknown : VoiceAvailability

    /** VoiceServerType == "webrtc": the WebRTC stack may initialise. */
    object WebRtc : VoiceAvailability

    /** Voice is forced off (kept for callers/parcel-level refusals; the features gate no longer produces it). */
    data class Unavailable(
        val reason: String,
    ) : VoiceAvailability

    companion object {
        /**
         * The gate: the official viewer (26.5.1) has exactly one voice
         * module, so any fetched features map selects WebRTC —
         * "webrtc", empty and absent alike, and any legacy value
         * ("vivox") has no stack left to select and defaults to WebRTC
         * the same way the viewer's mismatch path does. Only a region
         * that never answered at all (null) stays [Unknown].
         */
        fun fromFeatures(features: Map<String, Any?>?): VoiceAvailability {
            if (features == null) return Unknown
            return WebRtc
        }
    }
}

/** One participant of the current voice channel, from SLData mixer frames. */
data class VoiceParticipant(
    val agentId: Uuid,
    /** UI level in [0,1] on the official viewer's meter curve. */
    val level: Float = 0f,
    val speaking: Boolean = false,
    /** A moderator (or the local user, via the same frame) muted this participant. */
    val muted: Boolean = false,
    /** Last per-participant gain the server reported for this participant, if any. */
    val gain: Int? = null,
)

/** Structured failure codes for voice sessions, mapped to plain-language [StringKeys] entries. */
enum class VoiceFailureCode(
    val stringKey: String,
) {
    NO_ENGINE(StringKeys.VOICE_ERROR_NO_ENGINE),
    SESSION_BUSY(StringKeys.VOICE_ERROR_SESSION_BUSY),
    UNAVAILABLE(StringKeys.VOICE_ERROR_UNAVAILABLE),
    NOT_AVAILABLE_IN_REGION(StringKeys.VOICE_ERROR_NOT_AVAILABLE_IN_REGION),
    PARCEL_UNSUPPORTED(StringKeys.VOICE_ERROR_PARCEL_UNSUPPORTED),
    PARCEL_DISABLED(StringKeys.VOICE_ERROR_PARCEL_DISABLED),
    CONNECT_FAILED(StringKeys.VOICE_ERROR_CONNECT_FAILED),
    SIGNALING_INTERRUPTED(StringKeys.VOICE_ERROR_SIGNALING_INTERRUPTED),
    CONNECTION_LOST(StringKeys.VOICE_ERROR_CONNECTION_LOST),
    FAILED(StringKeys.VOICE_ERROR_FAILED),
}

/** Notable voice happenings an app may want to surface; state flows carry the rest. */
sealed interface VoiceEvent {
    /** ICE trickle POST failed; the session stays up (the viewer retries the whole session from its own policy layer). */
    data class TrickleFailed(
        val message: String,
        val code: VoiceFailureCode = VoiceFailureCode.SIGNALING_INTERRUPTED,
        val localized: LocalizedMessage = LocalizedMessage(code.stringKey),
        val diagnostic: String? = null,
    ) : VoiceEvent

    /** The engine reported an ICE connection failure; the session has been torn down. */
    object IceConnectionFailed : VoiceEvent {
        val code: VoiceFailureCode = VoiceFailureCode.CONNECTION_LOST
        val localized: LocalizedMessage = LocalizedMessage(code.stringKey)
    }

    /**
     * A moderator muted / unmuted the LOCAL user on the spatial channel
     * (U-62). The shell maps this onto the viewer's two notifications —
     * `NearbyVoiceMutedByModerator` / `NearbyVoiceUnmutedByModerator` —
     * which the viewer only shows in the proximal channel. The
     * session already cut the microphone on mute; it never re-enables
     * it on unmute — the user presses push-to-talk again, as in the
     * viewer (`setMutedInfo` + `setUserPTTState(false)`).
     */
    data class SelfModeratorMuted(
        val muted: Boolean,
    ) : VoiceEvent
}

class VoiceException(
    message: String,
    val code: VoiceFailureCode = VoiceFailureCode.FAILED,
    val localized: LocalizedMessage = LocalizedMessage(code.stringKey),
    val diagnostic: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Read-only observable state shared by [VoiceChannelSession] and [VoiceController]. */
interface VoiceChannelState {
    /** The active session's state (IDLE when there is none). */
    val state: StateFlow<VoiceSessionState>

    /** Why the last session failed, when it did. */
    val failure: StateFlow<String?>

    /** Structured failure code for the last failure, when it occurred. */
    val failureCode: StateFlow<VoiceFailureCode?>

    /** Structured localized message for the last failure, when it occurred. */
    val failureMessage: StateFlow<LocalizedMessage?>

    /** Raw technical diagnostic detail for logs only. */
    val failureDiagnostic: StateFlow<String?>

    /** Participants of the active channel, with live speaking levels. */
    val participants: StateFlow<Map<Uuid, VoiceParticipant>>

    /** The current parcel's voice info, once asked. */
    val parcelVoice: StateFlow<ParcelVoiceInfo?>

    /** Notable session events (self-moderator-mute, trickle/ICE failures). */
    val events: SharedFlow<VoiceEvent>
}

internal class MutableVoiceChannelState : VoiceChannelState {
    private val _state = MutableStateFlow(VoiceSessionState.IDLE)
    override val state: StateFlow<VoiceSessionState> = _state

    private val _failure = MutableStateFlow<String?>(null)
    override val failure: StateFlow<String?> = _failure

    private val _failureCode = MutableStateFlow<VoiceFailureCode?>(null)
    override val failureCode: StateFlow<VoiceFailureCode?> = _failureCode

    private val _failureMessage = MutableStateFlow<LocalizedMessage?>(null)
    override val failureMessage: StateFlow<LocalizedMessage?> = _failureMessage

    private val _failureDiagnostic = MutableStateFlow<String?>(null)
    override val failureDiagnostic: StateFlow<String?> = _failureDiagnostic

    private val _participants = MutableStateFlow<Map<Uuid, VoiceParticipant>>(emptyMap())
    override val participants: StateFlow<Map<Uuid, VoiceParticipant>> = _participants

    private val _parcelVoice = MutableStateFlow<ParcelVoiceInfo?>(null)
    override val parcelVoice: StateFlow<ParcelVoiceInfo?> = _parcelVoice

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<VoiceEvent> = _events

    fun setState(value: VoiceSessionState) {
        _state.value = value
    }

    fun setParcelVoice(value: ParcelVoiceInfo?) {
        _parcelVoice.value = value
    }

    fun updateParticipants(transform: (Map<Uuid, VoiceParticipant>) -> Map<Uuid, VoiceParticipant>) {
        _participants.update(transform)
    }

    fun emitEvent(event: VoiceEvent): Boolean = _events.tryEmit(event)

    fun buildFailure(
        code: VoiceFailureCode,
        language: String,
        diagnostic: String? = null,
        cause: Throwable? = null,
    ): VoiceException {
        val localized = LocalizedMessage(code.stringKey)
        return VoiceException(localized.resolve(language), code, localized, diagnostic, cause)
    }

    fun recordFailure(
        reason: String,
        code: VoiceFailureCode = VoiceFailureCode.FAILED,
        localized: LocalizedMessage = LocalizedMessage(code.stringKey),
        diagnostic: String? = null,
        markFailed: Boolean,
    ) {
        _failure.value = reason
        _failureCode.value = code
        _failureMessage.value = localized
        _failureDiagnostic.value = diagnostic
        if (markFailed) {
            _state.value = VoiceSessionState.FAILED
        }
    }

    fun recordFailure(
        exception: VoiceException,
        language: String,
        markFailed: Boolean,
    ) {
        recordFailure(
            reason = exception.message ?: exception.localized.resolve(language),
            code = exception.code,
            localized = exception.localized,
            diagnostic = exception.diagnostic,
            markFailed = markFailed,
        )
    }

    fun copyFailureStateFrom(source: VoiceChannelState) {
        _state.value = source.state.value
        _failure.value = source.failure.value
        _failureCode.value = source.failureCode.value
        _failureMessage.value = source.failureMessage.value
        _failureDiagnostic.value = source.failureDiagnostic.value
    }

    fun mirrorFrom(
        source: VoiceChannelState,
        scope: CoroutineScope,
        onEvent: (VoiceEvent) -> Unit = {},
        extraCollectors: CoroutineScope.() -> Unit = {},
    ): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch { source.state.collect { _state.value = it } }
            launch { source.failure.collect { _failure.value = it } }
            launch { source.failureCode.collect { _failureCode.value = it } }
            launch { source.failureMessage.collect { _failureMessage.value = it } }
            launch { source.failureDiagnostic.collect { _failureDiagnostic.value = it } }
            launch { source.participants.collect { _participants.value = it } }
            launch { source.parcelVoice.collect { if (it != null) _parcelVoice.value = it } }
            launch(start = CoroutineStart.UNDISPATCHED) {
                source.events.collect { event ->
                    onEvent(event)
                    _events.tryEmit(event)
                }
            }
            extraCollectors()
        }

    fun resetAfterLeave() {
        _state.value = VoiceSessionState.IDLE
        _participants.value = emptyMap()
    }
}
