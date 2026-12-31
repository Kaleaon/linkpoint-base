@file:Suppress("ktlint:standard:filename")

package app.linkpoint.core.voice
import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.LocalizedMessage
import kotlinx.atomicfu.AtomicRef
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * One WebRTC voice channel session: one engine peer connection, one
 * "SLData" channel, one region (or one multiagent channel).
 *
 * Negotiation order is the mandatory sequence (official viewer
 * `llvoicewebrtc.cpp`): parcel info first for local channels, peer
 * connection created, "SLData" created BEFORE createOffer(), Opus-munged
 * offer, provision POST, answer applied, only then ICE trickle —
 * candidates gathered earlier are queued, never sent early (premature
 * trickle without a viewer_session is a known HTTP 400/500 cause).
 *
 * Threading: engine callbacks arrive on engine threads and only append
 * to the ICE deque (a small synchronized block — candidates are few and
 * small) or funnel onto the session scope. Nothing here runs on, or
 * allocates in, an audio callback; capture/render live inside the
 * engine. The fastest path is the 100 ms spatial ticker, which reads a
 * single-slot atomicfu AtomicRef (latest position wins — backpressure by
 * construction).
 */
@Suppress("LongParameterList")
class VoiceChannelSession(
    private val signaling: VoiceSignaling,
    private val caps: () -> Map<String, String>,
    private val engine: VoiceEngine,
    parentScope: CoroutineScope,
    private val gridKey: () -> String?,
    private val trickleFlushIntervalMs: Long = TRICKLE_FLUSH_INTERVAL_MS,
    private val spatialIntervalMs: Long = SlData.POSITION_UPDATE_INTERVAL_MS,
    /**
     * The local user's id (U-62): needed to recognise a moderator-mute
     * aimed at us (self-muted event + mic cut). Null when the caller
     * does not know it — self-mute handling is then disabled and
     * `"m"` frames only fold into the participants map.
     */
    private val localAgentId: Uuid? = null,
    /** The voice-processing settings to hand the engine at join time (U-62). */
    private val voiceProcessingSettings: () -> VoiceProcessingSettings = { VoiceProcessingSettings.DEFAULT },
    /** Active UI language supplier for resolving plain-language voice failure messages. */
    private val language: () -> String = { "en" },
    /** Provisioned ICE servers cached from a previous session; empty falls back to grid STUN defaults. */
    private val initialIceServers: List<IceServerConfig> = emptyList(),
) {
    private val scope: CoroutineScope =
        CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private val _state = MutableStateFlow(VoiceSessionState.IDLE)
    val state: StateFlow<VoiceSessionState> = _state

    private val _failure = MutableStateFlow<String?>(null)

    /** Why the session reached FAILED, when it did. */
    val failure: StateFlow<String?> = _failure

    private val _failureCode = MutableStateFlow<VoiceFailureCode?>(null)

    /** Structured failure code for the last failure, when it occurred. */
    val failureCode: StateFlow<VoiceFailureCode?> = _failureCode

    private val _failureMessage = MutableStateFlow<LocalizedMessage?>(null)

    /** Structured localized message for the last failure, when it occurred. */
    val failureMessage: StateFlow<LocalizedMessage?> = _failureMessage

    private val _failureDiagnostic = MutableStateFlow<String?>(null)

    /** Raw technical diagnostic detail for logs only. */
    val failureDiagnostic: StateFlow<String?> = _failureDiagnostic

    private val _participants = MutableStateFlow<Map<Uuid, VoiceParticipant>>(emptyMap())
    val participants: StateFlow<Map<Uuid, VoiceParticipant>> = _participants

    private val _parcelVoice = MutableStateFlow<ParcelVoiceInfo?>(null)

    /** The parcel voice info this session's join negotiated from, when it asked. */
    val parcelVoice: StateFlow<ParcelVoiceInfo?> = _parcelVoice

    private val _provisionedIceServers = MutableStateFlow<List<IceServerConfig>>(emptyList())

    /** ICE servers from the provision answer; they configure reconnects (they arrive too late for the peer connection that made the offer). */
    val provisionedIceServers: StateFlow<List<IceServerConfig>> = _provisionedIceServers

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<VoiceEvent> = _events

    @Volatile
    var isPrimary: Boolean = true
        private set

    @Volatile
    private var microphoneEnabled: Boolean = true

    private var peer: VoicePeerConnection? = null
    private var dataChannel: VoiceDataChannel? = null
    private var viewerSession: String? = null

    @Volatile private var remoteDescriptionSet = false

    @Volatile private var iceGatheringComplete = false

    @Volatile private var joinSent = false

    /** Candidates gathered before the answer lands; drained by the flush loop. */
    private val pendingIce = ArrayDeque<VoiceCandidate>()
    private val pendingIceLock = SynchronizedObject()

    /** Whether this session joined the spatial (proximal) channel — moderation is spatial-only by construction. */
    @Volatile
    private var isSpatial: Boolean = false

    /** Whether a moderator currently has the local user muted (U-62); the event fires only on change. */
    @Volatile
    private var moderatorMutedSelf: Boolean = false

    /**
     * Moderator-mute flags that arrived before their participant's join
     * frame (U-62 — the viewer's 1.5 s retry, `llvoicewebrtc.cpp:3549-3572`:
     * an `"m"` frame can arrive before the join frame). Keyed by agent
     * id, applied when the participant joins; a later frame for the
     * same id overwrites. The gain frame has the same race in theory;
     * the viewer retries only `"m"`, so this map is mute-only.
     */
    private val pendingModeratorMute = mutableMapOf<Uuid, Boolean>()
    private val pendingModeratorMuteLock = SynchronizedObject()

    private data class SpatialUpdate(
        val sp: SlData.GlobalPos,
        val sh: SlData.Heading,
        val lp: SlData.GlobalPos,
        val lh: SlData.Heading,
    )

    /** Latest spatial update awaiting the ticker; single slot, latest wins. */
    private val pendingSpatial: AtomicRef<SpatialUpdate?> = atomic(null)
    private var lastSentSpatial: SpatialUpdate? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /**
     * Join [spec]. [availability] is the controller's current gate state:
     * an explicit non-WebRTC answer is a hard refusal; Unknown proceeds
     * and lets the parcel check (and ultimately the provision POST)
     * decide, for grids that never answer SimulatorFeatures.
     */
    suspend fun join(
        spec: VoiceChannelSpec,
        primary: Boolean = true,
        availability: VoiceAvailability,
    ) {
        check(_state.value == VoiceSessionState.IDLE) {
            LocalizedMessage(VoiceFailureCode.SESSION_BUSY.stringKey).resolve(language())
        }
        requireAvailable(availability)
        isPrimary = primary
        _state.value = VoiceSessionState.CONNECTING
        try {
            val provisionUrl = requireProvisionUrl()
            isSpatial = spec is VoiceChannelSpec.Local
            val channelFields = resolveChannelFields(spec)
            negotiatePeerConnection(provisionUrl, channelFields)
            _state.value = VoiceSessionState.CONNECTED
            maybeSendJoin()
            startTrickleFlush()
            startSpatialTicker()
        } catch (e: VoiceException) {
            val localized = e.localized
            fail(e.message ?: localized.resolve(language()), e.code, localized, diagnostic = e.diagnostic)
            closePeer()
            throw e
        } catch (e: Exception) {
            val ex = voiceFailure(VoiceFailureCode.FAILED, diagnostic = e.message, cause = e)
            fail(ex.message ?: ex.localized.resolve(language()), ex.code, ex.localized, diagnostic = ex.diagnostic)
            closePeer()
            throw ex
        }
    }

    private fun requireAvailable(availability: VoiceAvailability) {
        if (availability is VoiceAvailability.Unavailable) {
            val localized = LocalizedMessage(VoiceFailureCode.UNAVAILABLE.stringKey)
            val msg = availability.reason.ifBlank { localized.resolve(language()) }
            fail(msg, VoiceFailureCode.UNAVAILABLE, localized, diagnostic = availability.reason)
            throw VoiceException(msg, VoiceFailureCode.UNAVAILABLE, localized, diagnostic = availability.reason)
        }
    }

    private fun requireProvisionUrl(): String =
        caps()["ProvisionVoiceAccountRequest"]
            ?: throw voiceFailure(
                VoiceFailureCode.NOT_AVAILABLE_IN_REGION,
                diagnostic = "ProvisionVoiceAccountRequest cap not granted",
            )

    private suspend fun negotiatePeerConnection(
        provisionUrl: String,
        channelFields: Map<String, Any?>,
    ) {
        val iceServers = initialIceServers.ifEmpty { IceServerConfig.defaultStunServers(gridKey()) }
        val pc = engine.createPeerConnection(iceServers)
        peer = pc
        pc.listener = peerListener
        // Hand the engine the voice-processing settings (U-62): the
        // engine applies them where its platform allows (WebRTC APM
        // / OS effect); the default engine implementation is a no-op.
        try {
            engine.applyVoiceProcessing(voiceProcessingSettings())
        } catch (e: Exception) {
            // processing is best-effort; the join continues
        }

        // SLData BEFORE createOffer, or the offer has no SCTP m-line
        // and the voice server rejects spatial control.
        val dc = pc.createDataChannel("SLData")
        dataChannel = dc
        dc.listener = channelListener

        pc.addMicrophoneTrack()
        pc.setMicrophoneEnabled(microphoneEnabled)

        val offer = pc.createOffer()
        val munged = SdpMunger.mungeSecondLifeOpusSdp(offer)
        pc.setLocalDescription(munged)

        val answer =
            signaling.provision(provisionUrl, channelFields, munged)
                ?: throw voiceFailure(
                    VoiceFailureCode.CONNECT_FAILED,
                    diagnostic = "ProvisionVoiceAccountRequest failed",
                )
        viewerSession = answer.viewerSession
        // The answer's ice_servers arrived too late to configure this
        // peer connection (it had to exist before the offer); they
        // are recorded for any future session or reconnect.
        _provisionedIceServers.value = answer.iceServers
        pc.setRemoteDescription(answer.answerSdp)
        remoteDescriptionSet = true
    }

    private suspend fun resolveChannelFields(spec: VoiceChannelSpec): LinkedHashMap<String, Any?> {
        val channelFields = LinkedHashMap<String, Any?>()
        when (spec) {
            is VoiceChannelSpec.Local -> {
                channelFields["channel_type"] = "local"
                val parcelId = resolveLocalParcelId(spec.parcelLocalId)
                if (parcelId != null) {
                    channelFields["parcel_local_id"] = parcelId
                }
            }
            is VoiceChannelSpec.Multiagent -> {
                channelFields["channel_type"] = "multiagent"
                channelFields["channel"] = spec.channel
                channelFields["credentials"] = spec.credentials
            }
        }
        return channelFields
    }

    private suspend fun resolveLocalParcelId(requestedParcelId: Int?): Int? {
        // Ask the parcel first — it can veto voice (empty channel_uri) and supplies the parcel id.
        val info =
            caps()["ParcelVoiceInfoRequest"]?.let { signaling.parcelVoiceInfo(it) }
                ?: return requestedParcelId
        _parcelVoice.value = info
        if (info.voiceServerType.isNotEmpty() && info.voiceServerType != WEBRTC_VOICE_SERVER_TYPE) {
            throw voiceFailure(
                VoiceFailureCode.PARCEL_UNSUPPORTED,
                diagnostic = "Parcel voice server is ${info.voiceServerType}, not WebRTC",
            )
        }
        if (info.channelUri.isEmpty()) {
            throw voiceFailure(
                VoiceFailureCode.PARCEL_DISABLED,
                diagnostic = "Voice is disabled on this parcel",
            )
        }
        return requestedParcelId ?: info.parcelLocalId.takeIf { it != 0 }
    }

    /** Idempotent. Sends the SLData leave frame and the logout POST (404 benign), then frees the peer. */
    suspend fun leave() {
        when (_state.value) {
            VoiceSessionState.CLOSED, VoiceSessionState.CLOSING -> return
            else -> Unit
        }
        _state.value = VoiceSessionState.CLOSING
        // NonCancellable: a caller being cancelled mid-leave (a region
        // switch cancelling the caps job is the realistic case) must not
        // strand the engine peer half-closed.
        withContext(NonCancellable) {
            try {
                if (dataChannel?.isOpen == true) sendData(SlData.leaveFrame())
            } catch (e: Exception) {
                // channel already gone
            }
            val session = viewerSession
            val provisionUrl = caps()["ProvisionVoiceAccountRequest"]
            if (session != null && provisionUrl != null) {
                try {
                    signaling.logout(provisionUrl, session)
                } catch (e: Exception) {
                    // teardown continues regardless
                }
            }
            closePeer()
            _state.value = VoiceSessionState.CLOSED
            scope.cancel()
        }
    }

    private fun voiceFailure(
        code: VoiceFailureCode,
        diagnostic: String? = null,
        cause: Throwable? = null,
    ): VoiceException {
        val localized = LocalizedMessage(code.stringKey)
        return VoiceException(localized.resolve(language()), code, localized, diagnostic, cause)
    }

    private fun fail(
        reason: String,
        code: VoiceFailureCode = VoiceFailureCode.FAILED,
        localized: LocalizedMessage = LocalizedMessage(code.stringKey),
        diagnostic: String? = null,
    ) {
        _failure.value = reason
        _failureCode.value = code
        _failureMessage.value = localized
        _failureDiagnostic.value = diagnostic
        _state.value = VoiceSessionState.FAILED
    }

    private fun closePeer() {
        try {
            dataChannel?.close()
        } catch (e: Exception) {
            // already gone
        }
        try {
            peer?.close()
        } catch (e: Exception) {
            // already gone
        }
        dataChannel = null
        peer = null
    }

    // ------------------------------------------------------------------
    // Controls (callable from any thread)
    // ------------------------------------------------------------------

    fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        peer?.setMicrophoneEnabled(enabled)
    }

    /** Region-crossing primary swap: a frame, not a renegotiation. */
    fun setPrimary(primary: Boolean) {
        if (isPrimary == primary) return
        isPrimary = primary
        joinSent = false
        maybeSendJoin()
    }

    fun setPeerMuted(
        agentId: Uuid,
        muted: Boolean,
    ) {
        sendData(SlData.muteFrame(agentId, muted))
    }

    /** [initialJoin] selects the viewer's x200 join scale vs the x220 slider scale. */
    fun setPeerVolume(
        agentId: Uuid,
        volume: Float,
        initialJoin: Boolean,
    ) {
        sendData(SlData.gainFrame(agentId, volume, initialJoin))
    }

    // ------------------------------------------------------------------
    // Moderation (U-62) — the outbound cap half. The caller must have
    // checked eligibility (VoiceModeration.isNearbyChatModerator) first;
    // these verbs only POST. Each returns false when the region never
    // granted SpatialVoiceModerationRequest or the POST itself failed —
    // the viewer likewise only logs the outcome; the result arrives
    // over SLData as "m" frames.
    // ------------------------------------------------------------------

    /** Mute one participant's voice (moderator action). */
    suspend fun moderateMute(agentId: Uuid): Boolean = moderate(VoiceModeration.Operand.MUTE, agentId)

    /** Unmute one participant's voice (moderator action). */
    suspend fun moderateUnmute(agentId: Uuid): Boolean = moderate(VoiceModeration.Operand.UNMUTE, agentId)

    /** Mute everyone's voice (sticky on the server — late joiners arrive muted). */
    suspend fun moderateMuteAll(): Boolean = moderate(VoiceModeration.Operand.MUTE_ALL, null)

    /** Unmute everyone's voice. */
    suspend fun moderateUnmuteAll(): Boolean = moderate(VoiceModeration.Operand.UNMUTE_ALL, null)

    private suspend fun moderate(
        operand: VoiceModeration.Operand,
        agentId: Uuid?,
    ): Boolean {
        val cap = caps()["SpatialVoiceModerationRequest"] ?: return false
        return try {
            signaling.moderate(cap, operand, agentId).successful
        } catch (e: Exception) {
            false
        }
    }

    /** Hand new voice-processing settings to the engine mid-session (U-62); best-effort, like the join-time call. */
    fun applyVoiceProcessing(settings: VoiceProcessingSettings) {
        try {
            engine.applyVoiceProcessing(settings)
        } catch (e: Exception) {
            // best-effort
        }
    }

    /**
     * Offer the latest spatial state. Cheap to call at render cadence:
     * one atomicfu AtomicRef swap; the 100 ms ticker does the sending and
     * drops intermediate values by design (the viewer does the same).
     */
    fun updateSpatial(
        sp: SlData.GlobalPos,
        sh: SlData.Heading,
        lp: SlData.GlobalPos,
        lh: SlData.Heading,
    ) {
        pendingSpatial.value = SpatialUpdate(sp, sh, lp, lh)
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private fun sendData(frame: String): Boolean {
        val dc = dataChannel ?: return false
        if (!dc.isOpen) return false
        return dc.send(frame)
    }

    private fun maybeSendJoin() {
        if (joinSent || _state.value != VoiceSessionState.CONNECTED) return
        if (sendData(SlData.joinFrame(isPrimary))) {
            joinSent = true
        }
    }

    private fun startSpatialTicker() {
        scope.launch {
            while (isActive) {
                delay(spatialIntervalMs)
                val update = pendingSpatial.value ?: continue
                if (update == lastSentSpatial) continue
                if (sendData(SlData.spatialFrame(update.sp, update.sh, update.lp, update.lh))) {
                    lastSentSpatial = update
                }
            }
        }
    }

    private fun startTrickleFlush() {
        scope.launch {
            val signalingUrl = caps()["VoiceSignalingRequest"]
            if (signalingUrl == null) {
                // Cap absent -> trickle is silently dropped, exactly the
                // viewer's behaviour. Media still flows for candidates
                // the server gathers itself; nothing to do.
                synchronized(pendingIceLock) { pendingIce.clear() }
                return@launch
            }
            while (isActive) {
                delay(trickleFlushIntervalMs)
                flushIce(signalingUrl)
                if (iceGatheringComplete) {
                    flushIce(signalingUrl)
                    val session = viewerSession ?: return@launch
                    signaling.trickle(signalingUrl, session, candidates = null, completed = true)
                    return@launch
                }
            }
        }
    }

    private suspend fun flushIce(signalingUrl: String) {
        val session = viewerSession ?: return
        // The batch is the block's return value, not an outer val
        // assigned inside it: atomicfu's synchronized carries no
        // callsInPlace contract, so definite assignment through the
        // lambda is not provable (the seam-#8 landing's one shape
        // change — semantics identical).
        val batch: List<VoiceCandidate> =
            synchronized(pendingIceLock) {
                if (pendingIce.isEmpty()) {
                    emptyList()
                } else {
                    val b = ArrayList(pendingIce)
                    pendingIce.clear()
                    b
                }
            }
        if (batch.isEmpty()) return
        if (!signaling.trickle(signalingUrl, session, batch, completed = false)) {
            // The viewer restarts the connection on trickle HTTP failure
            // (VOICE_STATE_SESSION_RETRY). Session-level retry policy
            // belongs to the app/client layer; here we only report it.
            val localized = LocalizedMessage(VoiceFailureCode.SIGNALING_INTERRUPTED.stringKey)
            _events.tryEmit(
                VoiceEvent.TrickleFailed(
                    message = localized.resolve(language()),
                    code = VoiceFailureCode.SIGNALING_INTERRUPTED,
                    localized = localized,
                    diagnostic = "ICE trickle POST failed",
                ),
            )
        }
    }

    private fun onInbound(events: List<SlData.Inbound>) {
        for (e in events) {
            when (e) {
                is SlData.Inbound.PeerJoined -> {
                    val pending = synchronized(pendingModeratorMuteLock) { pendingModeratorMute.remove(e.agentId) }
                    _participants.update { it + (e.agentId to (it[e.agentId] ?: VoiceParticipant(e.agentId))) }
                    // A mute that arrived before the join frame (U-62):
                    // apply it now that the participant exists.
                    if (pending != null) applyModeratorMute(e.agentId, pending)
                }
                is SlData.Inbound.PeerLeft -> {
                    _participants.update { it - e.agentId }
                    synchronized(pendingModeratorMuteLock) { pendingModeratorMute.remove(e.agentId) }
                }
                is SlData.Inbound.PeerLevel ->
                    _participants.update {
                        val p = it[e.agentId] ?: VoiceParticipant(e.agentId)
                        it + (e.agentId to p.copy(level = e.level, speaking = e.speaking))
                    }
                is SlData.Inbound.ModeratorMute -> {
                    if (_participants.value.containsKey(e.agentId)) {
                        applyModeratorMute(e.agentId, e.muted)
                    } else {
                        // No participant yet — hold it for the join frame.
                        synchronized(pendingModeratorMuteLock) { pendingModeratorMute[e.agentId] = e.muted }
                    }
                }
                is SlData.Inbound.ModeratorGain ->
                    _participants.update {
                        val p = it[e.agentId] ?: VoiceParticipant(e.agentId)
                        it + (e.agentId to p.copy(gain = e.gain))
                    }
            }
        }
    }

    /**
     * Fold one moderator-mute flag into the participants map, and — when
     * it targets the local user on the spatial channel (U-62) — cut the
     * microphone and emit the self-muted event, on change only. The
     * unmute half never re-enables the microphone: the user presses
     * push-to-talk again, exactly as the viewer behaves
     * (`setMutedInfo` + `setUserPTTState(false)`).
     */
    private fun applyModeratorMute(
        agentId: Uuid,
        muted: Boolean,
    ) {
        _participants.update {
            val p = it[agentId] ?: VoiceParticipant(agentId)
            it + (agentId to p.copy(muted = muted))
        }
        if (!isSpatial || agentId != localAgentId) return
        if (moderatorMutedSelf == muted) return
        moderatorMutedSelf = muted
        if (muted) setMicrophoneEnabled(false)
        _events.tryEmit(VoiceEvent.SelfModeratorMuted(muted))
    }

    // ------------------------------------------------------------------
    // Engine callbacks (engine threads — enqueue only, never block)
    // ------------------------------------------------------------------

    private val peerListener =
        object : VoicePeerListener {
            override fun onIceCandidate(candidate: VoiceCandidate) {
                synchronized(pendingIceLock) { pendingIce.addLast(candidate) }
            }

            override fun onIceGatheringComplete() {
                iceGatheringComplete = true
            }

            override fun onIceConnectionFailed() {
                scope.launch {
                    if (_state.value == VoiceSessionState.CONNECTED) {
                        _events.tryEmit(VoiceEvent.IceConnectionFailed)
                        val localized = LocalizedMessage(VoiceFailureCode.CONNECTION_LOST.stringKey)
                        fail(
                            reason = localized.resolve(language()),
                            code = VoiceFailureCode.CONNECTION_LOST,
                            localized = localized,
                            diagnostic = "ICE connection failed",
                        )
                        // The viewer logs the voice session out on ICE failure.
                        val session = viewerSession
                        val provisionUrl = caps()["ProvisionVoiceAccountRequest"]
                        if (session != null && provisionUrl != null) {
                            try {
                                signaling.logout(provisionUrl, session)
                            } catch (e: Exception) {
                                // teardown continues
                            }
                        }
                        closePeer()
                        scope.cancel()
                    }
                }
            }
        }

    private val channelListener =
        object : VoiceDataChannelListener {
            override fun onOpen() {
                scope.launch { maybeSendJoin() }
            }

            override fun onMessage(text: String) {
                val events = SlData.parseInbound(text)
                if (events.isNotEmpty()) onInbound(events)
            }
        }

    companion object {
        /** ICE batching window: candidates trickle in small batches. */
        const val TRICKLE_FLUSH_INTERVAL_MS: Long = 150L
    }
}
