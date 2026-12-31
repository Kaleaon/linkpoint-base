@file:Suppress("ktlint:standard:max-line-length")

package app.linkpoint.core.voice

import app.linkpoint.base.Uuid
import app.linkpoint.core.FakeHttp
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The voice session state machine against a fake engine and fake caps — no network, no sockets. */
@Suppress("LargeClass")
class VoiceSessionTest {
    private class FakeDataChannel : VoiceDataChannel {
        override var listener: VoiceDataChannelListener? = null
        override var isOpen: Boolean = false
        val sent = CopyOnWriteArrayList<String>()
        var closed = false

        override fun send(text: String): Boolean {
            if (!isOpen) return false
            sent += text
            return true
        }

        override fun close() {
            closed = true
            isOpen = false
        }

        fun open() {
            isOpen = true
            listener?.onOpen()
        }

        fun incoming(text: String) = listener?.onMessage(text)
    }

    private class FakePeer : VoicePeerConnection {
        override var listener: VoicePeerListener? = null
        val calls = CopyOnWriteArrayList<String>()
        val channel = FakeDataChannel()
        var localSdp: String? = null
        var remoteSdp: String? = null
        var micEnabled: Boolean? = null
        var closed = false

        /** Hook fired inside createOffer, to gather ICE before the answer exists. */
        var duringOffer: (() -> Unit)? = null

        override fun createDataChannel(label: String): VoiceDataChannel {
            calls += "createDataChannel:$label"
            return channel
        }

        override fun addMicrophoneTrack() {
            calls += "addMicrophoneTrack"
        }

        override suspend fun createOffer(): String {
            calls += "createOffer"
            duringOffer?.invoke()
            return OFFER_SDP
        }

        override suspend fun setLocalDescription(sdp: String) {
            calls += "setLocalDescription"
            localSdp = sdp
        }

        override suspend fun setRemoteDescription(sdp: String) {
            calls += "setRemoteDescription"
            remoteSdp = sdp
        }

        override fun setMicrophoneEnabled(enabled: Boolean) {
            micEnabled = enabled
        }

        override fun close() {
            closed = true
        }

        fun iceCandidate(candidate: String) = listener?.onIceCandidate(VoiceCandidate(candidate, "0", 0))

        fun iceComplete() = listener?.onIceGatheringComplete()

        fun iceFailed() = listener?.onIceConnectionFailed()
    }

    private class FakeEngine : VoiceEngine {
        val peers = CopyOnWriteArrayList<FakePeer>()
        var lastIceServers: List<IceServerConfig>? = null
        var configure: (FakePeer) -> Unit = {}
        val appliedProcessing = CopyOnWriteArrayList<VoiceProcessingSettings>()

        override fun applyVoiceProcessing(settings: VoiceProcessingSettings) {
            appliedProcessing += settings
        }

        override fun createPeerConnection(iceServers: List<IceServerConfig>): VoicePeerConnection {
            lastIceServers = iceServers
            val peer = FakePeer()
            configure(peer)
            peers += peer
            return peer
        }
    }

    private val caps =
        mapOf(
            "ProvisionVoiceAccountRequest" to "https://sim/provision",
            "ParcelVoiceInfoRequest" to "https://sim/parcelvoice",
            "VoiceSignalingRequest" to "https://sim/signaling",
        )

    private val parcelReply =
        mapOf(
            "parcel_local_id" to 42,
            "region_name" to "Test Region",
            "voice_credentials" to
                mapOf(
                    "channel_uri" to "sip:channel",
                    "channel_credentials" to "cred",
                    "voice_server_type" to "webrtc",
                ),
        )

    private val answerReply =
        mapOf(
            "viewer_session" to "vs-123",
            "jsep" to mapOf("type" to "answer", "sdp" to ANSWER_SDP),
            "ice_servers" to listOf(mapOf("urls" to listOf("stun:server.example:3478"))),
        )

    private fun ok(map: Map<String, Any?>) = HttpResponse(200, Llsd.toXml(map).toByteArray())

    private fun http(
        parcel: Map<String, Any?> = parcelReply,
        provisionStatus: Int = 200,
    ) = FakeHttp { url, body ->
        when {
            url == "https://sim/parcelvoice" -> ok(parcel)
            url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
            url == "https://sim/provision" ->
                if (provisionStatus == 200) {
                    ok(answerReply)
                } else {
                    HttpResponse(provisionStatus, ByteArray(0))
                }
            url == "https://sim/signaling" -> ok(emptyMap())
            else -> HttpResponse(404, ByteArray(0))
        }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun session(
        http: FakeHttp,
        engine: FakeEngine,
        sc: CoroutineScope,
    ) = VoiceChannelSession(
        signaling = VoiceSignaling(http),
        caps = { caps },
        engine = engine,
        parentScope = sc,
        gridKey = { "agni" },
        trickleFlushIntervalMs = 20,
        spatialIntervalMs = 20,
    )

    private suspend fun <T> eventually(
        timeoutMs: Long = 5000,
        f: () -> T?,
    ): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            f()?.let { return it }
            delay(25)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    private fun bodies(
        http: FakeHttp,
        url: String,
    ): List<Map<String, Any?>> = http.requests.filter { it.first == url }.map { Llsd.parseXml(it.second).asLlsdMap()!! }

    @Test fun joinLocalConnectsInTheMandatoryOrder() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)

            assertEquals(VoiceSessionState.CONNECTED, s.state.value)
            val peer = engine.peers.single()
            // SLData exists before the offer; the mic track too.
            assertEquals(
                listOf(
                    "createDataChannel:SLData",
                    "addMicrophoneTrack",
                    "createOffer",
                    "setLocalDescription",
                    "setRemoteDescription",
                ),
                peer.calls,
            )
            // The offer was munged before it was applied locally and before it was provisioned.
            assertTrue(peer.localSdp!!.contains("a=rtpmap:111 opus/48000/2"))
            assertTrue(peer.localSdp!!.contains("stereo=1"))
            // (Line endings normalised: LLSD XML transport does that, as for the real viewer.)
            assertEquals(ANSWER_SDP.replace("\r\n", "\n"), peer.remoteSdp!!.replace("\r\n", "\n"))
            val provision = bodies(http, "https://sim/provision").single()
            assertEquals("local", provision["channel_type"])
            assertEquals(42, provision["parcel_local_id"])
            assertEquals("webrtc", provision["voice_server_type"])
            // The provisioned SDP is the munged offer (compared line-ending-insensitively:
            // LLSD XML transport normalises CRLF, as it does for the real viewer too).
            assertEquals(
                peer.localSdp!!.replace("\r\n", "\n"),
                (provision["jsep"].asLlsdMap()!!["sdp"] as String).replace("\r\n", "\n"),
            )
            // The parcel was asked before provisioning.
            assertEquals("https://sim/parcelvoice", http.requests.first().first)
            assertEquals(42, s.parcelVoice.value!!.parcelLocalId)
            assertEquals(
                listOf("stun:server.example:3478"),
                s.provisionedIceServers.value
                    .single()
                    .urls,
            )
            // Grid STUN defaults configured the peer connection.
            assertEquals(3, engine.lastIceServers!!.size)
            s.leave()
            sc.cancel()
        }

    @Test fun candidatesGatheredBeforeTheAnswerTrickleOnlyAfterProvisioning() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            engine.configure = { peer -> peer.duringOffer = { peer.iceCandidate("candidate:early") } }
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)

            val trickle = eventually { bodies(http, "https://sim/signaling").firstOrNull() }
            assertEquals("vs-123", trickle["viewer_session"])
            val candidates = trickle["candidates"] as List<*>
            assertEquals("candidate:early", candidates[0].asLlsdMap()!!["candidate"])
            // Provisioning strictly precedes the first trickle.
            val urls = http.requests.map { it.first }
            assertTrue(urls.indexOf("https://sim/provision") < urls.indexOf("https://sim/signaling"))
            s.leave()
            sc.cancel()
        }

    @Test fun gatheringCompletionSendsTheSentinelAlone() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            engine.peers.single().iceComplete()
            val sentinel =
                eventually {
                    bodies(http, "https://sim/signaling").firstOrNull {
                        it["candidate"].asLlsdMap()?.get("completed") == true
                    }
                }
            assertFalse(sentinel.containsKey("candidates"))
            s.leave()
            sc.cancel()
        }

    @Test fun joinFrameFollowsChannelOpenAndPrimarySwapResends() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            eventually { channel.sent.firstOrNull { it == "{\"j\":{\"p\":true}}" } }
            s.setPrimary(false)
            eventually { channel.sent.firstOrNull { it == "{\"j\":{\"p\":false}}" } }
            s.leave()
            sc.cancel()
        }

    @Test fun inboundFramesDriveTheParticipantList() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            val peerId = Uuid(7, 8)
            channel.incoming("{\"$peerId\":{\"j\":{\"p\":true}}}")
            eventually { s.participants.value[peerId] }
            channel.incoming("{\"$peerId\":{\"p\":40.0,\"V\":true}}")
            val p = eventually { s.participants.value[peerId]?.takeIf { it.speaking } }
            assertEquals(0.38f, p.level, 0.001f)
            channel.incoming("{\"m\":{\"$peerId\":true}}")
            eventually { s.participants.value[peerId]?.takeIf { it.muted } }
            channel.incoming("{\"$peerId\":{\"l\":true}}")
            eventually { if (s.participants.value.isEmpty()) Unit else null }
            s.leave()
            sc.cancel()
        }

    @Test fun spatialUpdatesFlowOnTheTicker() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            val pos = SlData.GlobalPos(100, 200, 300)
            val heading = SlData.Heading(0, 0, 0, 100)
            s.updateSpatial(pos, heading, pos, heading)
            eventually { channel.sent.firstOrNull { it.startsWith("{\"sp\":") } }
            s.leave()
            sc.cancel()
        }

    @Test fun leaveSendsLogoutAndIsIdempotent() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val peer = engine.peers.single()
            peer.channel.open()
            eventually { peer.channel.sent.firstOrNull { it.contains("\"p\":true") } }
            s.leave()
            assertEquals(VoiceSessionState.CLOSED, s.state.value)
            assertTrue(peer.closed)
            assertTrue(peer.channel.sent.contains("{\"l\":true}"))
            val logouts = bodies(http, "https://sim/provision").filter { it["logout"] == true }
            assertEquals(1, logouts.size)
            assertEquals("vs-123", logouts.single()["viewer_session"])
            val before = http.requests.size
            s.leave()
            assertEquals(before, http.requests.size)
            sc.cancel()
        }

    @Test fun provisionFailureFailsTheSessionAndClosesThePeer() =
        runBlocking {
            val http = http(provisionStatus = 500)
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            try {
                s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
                fail("join should have thrown")
            } catch (e: VoiceException) {
                // expected
            }
            assertEquals(VoiceSessionState.FAILED, s.state.value)
            assertNotNull(s.failure.value)
            assertTrue(engine.peers.single().closed)
            sc.cancel()
        }

    @Test fun parcelVoiceDisabledFailsBeforeAnyEngineWork() =
        runBlocking {
            val disabled = parcelReply.toMutableMap()
            disabled["voice_credentials"] =
                mapOf(
                    "channel_uri" to "",
                    "channel_credentials" to "",
                    "voice_server_type" to "webrtc",
                )
            val http = http(parcel = disabled)
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            try {
                s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
                fail("join should have thrown")
            } catch (e: VoiceException) {
                assertTrue(e.message!!.contains("disabled"))
            }
            assertTrue(engine.peers.isEmpty())
            sc.cancel()
        }

    @Test fun aVivoxParcelRefusesTheJoin() =
        runBlocking {
            val vivox = parcelReply.toMutableMap()
            vivox["voice_credentials"] =
                mapOf(
                    "channel_uri" to "sip:channel",
                    "channel_credentials" to "cred",
                    "voice_server_type" to "vivox",
                )
            val http = http(parcel = vivox)
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            try {
                s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
                fail("join should have thrown")
            } catch (e: VoiceException) {
                // expected
            }
            assertTrue(engine.peers.isEmpty())
            sc.cancel()
        }

    @Test fun theGateRefusesBeforeAnythingIsTouched() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            try {
                s.join(
                    VoiceChannelSpec.Local(),
                    primary = true,
                    availability = VoiceAvailability.Unavailable("vivox region"),
                )
                fail("join should have thrown")
            } catch (e: VoiceException) {
                assertEquals("vivox region", e.message)
            }
            assertEquals(VoiceSessionState.FAILED, s.state.value)
            assertTrue(engine.peers.isEmpty())
            assertTrue(http.requests.isEmpty())
            sc.cancel()
        }

    @Test fun iceFailureTearsTheSessionDownWithALogout() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            engine.peers.single().iceFailed()
            eventually { if (s.state.value == VoiceSessionState.FAILED) Unit else null }
            eventually { bodies(http, "https://sim/provision").firstOrNull { it["logout"] == true } }
            assertTrue(engine.peers.single().closed)
            sc.cancel()
        }

    @Test fun multiagentProvisioningSkipsTheParcel() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.join(
                VoiceChannelSpec.Multiagent("chan-1", "cred-1"),
                primary = true,
                availability = VoiceAvailability.WebRtc,
            )
            assertEquals(VoiceSessionState.CONNECTED, s.state.value)
            assertTrue(http.requests.none { it.first == "https://sim/parcelvoice" })
            val provision = bodies(http, "https://sim/provision").single { it["logout"] != true }
            assertEquals("multiagent", provision["channel_type"])
            assertEquals("chan-1", provision["channel"])
            assertEquals("cred-1", provision["credentials"])
            s.leave()
            sc.cancel()
        }

    @Test fun microphoneStateSetBeforeJoinIsAppliedToThePeer() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc)
            s.setMicrophoneEnabled(false)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            assertEquals(false, engine.peers.single().micEnabled)
            s.leave()
            sc.cancel()
        }

    @Test fun controllerRefusesWithoutAnEngineAndAppliesTheGate() =
        runBlocking {
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/seed" -> ok(webrtcFeatures)
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val sc = scope()
            val controller = VoiceController(http, sc) { caps }
            try {
                controller.joinLocal()
                fail("join should have thrown")
            } catch (e: VoiceException) {
                assertTrue(e.message!!.contains("No voice engine"))
            }
            controller.onRegionEntered("https://sim/seed")
            assertEquals(VoiceAvailability.WebRtc, controller.availability.value)

            val engine = FakeEngine()
            controller.engine = engine
            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            controller.leave()
            assertEquals(VoiceSessionState.IDLE, controller.state.value)
            sc.cancel()
        }

    @Test fun controllerNoEngineFailurePopulatesFailureFlowsAndKeepsStateIdle() =
        runBlocking {
            val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
            val sc = scope()
            val controller = VoiceController(http, sc) { caps }

            try {
                controller.joinLocal()
                fail("join should have thrown without engine")
            } catch (e: VoiceException) {
                assertEquals(VoiceFailureCode.NO_ENGINE, e.code)
            }
            assertEquals(VoiceSessionState.IDLE, controller.state.value)
            assertEquals(VoiceFailureCode.NO_ENGINE, controller.failureCode.value)
            assertEquals(VoiceFailureCode.NO_ENGINE.stringKey, controller.failureMessage.value?.key)
            assertEquals("No voice engine installed", controller.failureDiagnostic.value)
            assertNotNull(controller.failure.value)
            sc.cancel()
        }

    @Test fun controllerMirrorsFailuresAndPreservesParcelVoiceOnNullSessionEmission() =
        runBlocking {
            val disabledParcel =
                parcelReply.toMutableMap().apply {
                    this["voice_credentials"] =
                        mapOf(
                            "channel_uri" to "",
                            "channel_credentials" to "",
                            "voice_server_type" to "webrtc",
                        )
                }
            var currentParcel = parcelReply
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/parcelvoice" -> ok(currentParcel)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val sc = scope()
            val controller = VoiceController(http, sc) { caps }

            assertNotNull(controller.refreshParcelVoice())
            assertEquals(42, controller.parcelVoice.value?.parcelLocalId)

            controller.engine = FakeEngine()
            controller.joinMultiagent("chan-1", "cred-1")
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            assertEquals(42, controller.parcelVoice.value?.parcelLocalId)

            currentParcel = disabledParcel
            try {
                controller.joinLocal()
                fail("join should have thrown for disabled parcel")
            } catch (e: VoiceException) {
                assertEquals(VoiceFailureCode.PARCEL_DISABLED, e.code)
            }
            eventually { if (controller.state.value == VoiceSessionState.FAILED) Unit else null }
            eventually { if (controller.failureCode.value == VoiceFailureCode.PARCEL_DISABLED) Unit else null }
            assertEquals(VoiceFailureCode.PARCEL_DISABLED.stringKey, controller.failureMessage.value?.key)
            assertEquals("Voice is disabled on this parcel", controller.failureDiagnostic.value)
            assertNotNull(controller.failure.value)
            assertEquals("", controller.parcelVoice.value?.channelUri)

            controller.leave()
            assertEquals(VoiceSessionState.IDLE, controller.state.value)
            assertTrue(controller.participants.value.isEmpty())
            sc.cancel()
        }

    // ---- U-62 moderation verbs, self-mute, and processing settings ----

    private val modCaps = caps + ("SpatialVoiceModerationRequest" to "https://sim/moderate")

    private fun modHttp() =
        FakeHttp { url, body ->
            when {
                url == "https://sim/parcelvoice" -> ok(parcelReply)
                url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                url == "https://sim/provision" -> ok(answerReply)
                url == "https://sim/signaling" -> ok(emptyMap())
                url == "https://sim/moderate" -> ok(emptyMap())
                else -> HttpResponse(404, ByteArray(0))
            }
        }

    private fun modSession(
        http: FakeHttp,
        engine: FakeEngine,
        sc: CoroutineScope,
        local: Uuid? = null,
    ) = VoiceChannelSession(
        signaling = VoiceSignaling(http),
        caps = { modCaps },
        engine = engine,
        parentScope = sc,
        gridKey = { "agni" },
        trickleFlushIntervalMs = 20,
        spatialIntervalMs = 20,
        localAgentId = local,
    )

    @Test fun moderateVerbsPostTheFourOperands() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val s = modSession(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val target = Uuid(21, 22)
            assertTrue(s.moderateMute(target))
            assertTrue(s.moderateUnmute(target))
            assertTrue(s.moderateMuteAll())
            assertTrue(s.moderateUnmuteAll())
            val posts = bodies(http, "https://sim/moderate")
            assertEquals(listOf("mute", "unmute", "mute_all", "unmute_all"), posts.map { it["operand"] })
            assertEquals(target, posts[0]["agent_id"])
            assertEquals(target, posts[1]["agent_id"])
            assertFalse(posts[2].containsKey("agent_id"))
            assertFalse(posts[3].containsKey("agent_id"))
            s.leave()
            sc.cancel()
        }

    @Test fun moderateVerbsFalseWithoutTheCap() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val s = session(http, engine, sc) // class caps: no moderation cap
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            assertFalse(s.moderateMute(Uuid(1, 2)))
            assertFalse(s.moderateMuteAll())
            assertTrue(http.requests.none { it.first == "https://sim/moderate" })
            s.leave()
            sc.cancel()
        }

    @Test fun selfModeratorMuteCutsMicAndEmitsEvent() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val self = Uuid(31, 32)
            val s = modSession(http, engine, sc, local = self)
            val seen = CopyOnWriteArrayList<VoiceEvent>()
            // Test scope, NOT sc: with sc the subscription races the emission and loses under suite load.
            val collector = launch { s.events.collect { seen += it } }
            yield() // let the collector subscribe before any frame arrives: the events flow has replay=0
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            channel.incoming("{\"$self\":{\"j\":{\"p\":true}}}")
            eventually { s.participants.value[self] }
            channel.incoming("{\"m\":{\"$self\":true}}")
            // The collector runs on the test scope (see above), so this wait
            // is no longer hostage to the shared Default dispatcher — but it
            // keeps the suite's 30 s tolerance for VM load all the same.
            eventually(timeoutMs = 30_000) { seen.firstOrNull { it == VoiceEvent.SelfModeratorMuted(true) } }
            assertEquals(false, engine.peers.single().micEnabled)
            assertTrue(s.participants.value[self]!!.muted)
            channel.incoming("{\"m\":{\"$self\":false}}")
            eventually(timeoutMs = 30_000) { seen.firstOrNull { it == VoiceEvent.SelfModeratorMuted(false) } }
            // Unmute never re-enables the microphone: the user presses push-to-talk again.
            assertEquals(false, engine.peers.single().micEnabled)
            // A repeat of the same value emits no second event.
            channel.incoming("{\"m\":{\"$self\":false}}")
            delay(100)
            assertEquals(1, seen.count { it == VoiceEvent.SelfModeratorMuted(false) })
            collector.cancel()
            s.leave()
            sc.cancel()
        }

    @Test fun moderatorMuteBeforeJoinIsAppliedOnJoin() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val peer = Uuid(41, 42)
            val s = modSession(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            channel.incoming("{\"m\":{\"$peer\":true}}")
            delay(100)
            assertNull(s.participants.value[peer]) // no phantom participant
            channel.incoming("{\"$peer\":{\"j\":{\"p\":true}}}")
            val p = eventually { s.participants.value[peer]?.takeIf { it.muted } }
            assertTrue(p.muted)
            s.leave()
            sc.cancel()
        }

    @Test fun selfMuteBeforeJoinFiresOnJoin() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val self = Uuid(51, 52)
            val s = modSession(http, engine, sc, local = self)
            val seen = CopyOnWriteArrayList<VoiceEvent>()
            // Test scope, NOT sc: with sc the subscription races the emission and loses under suite load.
            val collector = launch { s.events.collect { seen += it } }
            yield() // let the collector subscribe before any frame arrives: the events flow has replay=0
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            val channel = engine.peers.single().channel
            channel.open()
            // The moderator muted us before our participant frame arrived.
            channel.incoming("{\"m\":{\"$self\":true}}")
            delay(100)
            assertTrue(seen.none { it is VoiceEvent.SelfModeratorMuted })
            channel.incoming("{\"$self\":{\"j\":{\"p\":true}}}")
            // Same test-scope collector as the self-mute test above: 30 s tolerance.
            eventually(timeoutMs = 30_000) { seen.firstOrNull { it == VoiceEvent.SelfModeratorMuted(true) } }
            assertEquals(false, engine.peers.single().micEnabled)
            collector.cancel()
            s.leave()
            sc.cancel()
        }

    @Test fun moderatorMuteOnMultiagentDoesNotCutMic() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val self = Uuid(61, 62)
            val s = modSession(http, engine, sc, local = self)
            val seen = CopyOnWriteArrayList<VoiceEvent>()
            // Test scope, NOT sc: with sc the subscription races the emission and loses under suite load.
            val collector = launch { s.events.collect { seen += it } }
            yield() // let the collector subscribe before any frame arrives: the events flow has replay=0
            s.join(
                VoiceChannelSpec.Multiagent("chan-1", "cred-1"),
                primary = true,
                availability = VoiceAvailability.WebRtc,
            )
            val channel = engine.peers.single().channel
            channel.open()
            channel.incoming("{\"$self\":{\"j\":{\"p\":true}}}")
            eventually { s.participants.value[self] }
            channel.incoming("{\"m\":{\"$self\":true}}")
            eventually { s.participants.value[self]?.takeIf { it.muted } }
            // The proximal-channel rule only: group calls never cut the mic or notify.
            assertEquals(true, engine.peers.single().micEnabled)
            assertTrue(seen.none { it is VoiceEvent.SelfModeratorMuted })
            collector.cancel()
            s.leave()
            sc.cancel()
        }

    @Test fun voiceProcessingSettingsReachTheEngine() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val s = modSession(http, engine, sc)
            s.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            assertEquals(listOf(VoiceProcessingSettings.DEFAULT), engine.appliedProcessing)
            val custom = VoiceProcessingSettings(echoCancellation = false, noiseSuppressionLevel = 1)
            s.applyVoiceProcessing(custom)
            assertEquals(listOf(VoiceProcessingSettings.DEFAULT, custom), engine.appliedProcessing)
            s.leave()
            sc.cancel()
        }

    // ---- Spatial rejoin, reactive mute sync, ICE caching, and bounded retry ----

    private val webrtcFeatures = mapOf("SimulatorFeatures" to mapOf("VoiceServerType" to "webrtc"))

    @Test fun onRegionEnteredAutoRejoinsSpatialVoiceWhenPreviouslyActive() =
        runBlocking {
            val http =
                FakeHttp { url, body ->
                    when {
                        url.startsWith("https://sim/seed") -> ok(webrtcFeatures)
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                }

            controller.onRegionEntered("https://sim/seed1")
            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            assertEquals(1, engine.peers.size)
            val firstPeer = engine.peers[0]

            controller.onRegionEntered("https://sim/seed2")
            eventually {
                if (engine.peers.size == 2 && controller.state.value == VoiceSessionState.CONNECTED) Unit else null
            }
            assertTrue(firstPeer.closed)
            assertTrue(controller.isSpatialChannel.value)
            assertEquals(listOf("stun:server.example:3478"), engine.lastIceServers!!.single().urls)

            controller.leave()
            sc.cancel()
        }

    @Test fun onRegionEnteredSurfacesParcelRefusalWithoutInfiniteRetry() =
        runBlocking {
            var parcelEnabled = true
            val parcelRequests = AtomicInteger(0)
            val disabledParcel =
                parcelReply.toMutableMap().apply {
                    this["voice_credentials"] =
                        mapOf(
                            "channel_uri" to "",
                            "channel_credentials" to "",
                            "voice_server_type" to "webrtc",
                        )
                }
            val http =
                FakeHttp { url, body ->
                    when {
                        url.startsWith("https://sim/seed") -> ok(webrtcFeatures)
                        url == "https://sim/parcelvoice" -> {
                            parcelRequests.incrementAndGet()
                            ok(if (parcelEnabled) parcelReply else disabledParcel)
                        }
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                    reconnectBackoffMs = listOf(20L, 40L, 80L)
                }

            controller.onRegionEntered("https://sim/seed1")
            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            val requestsAfterInitial = parcelRequests.get()

            parcelEnabled = false
            controller.onRegionEntered("https://sim/seed2")

            assertEquals(VoiceSessionState.FAILED, controller.state.value)
            assertEquals(VoiceFailureCode.PARCEL_DISABLED, controller.failureCode.value)
            assertNotNull(controller.failure.value)
            delay(200)
            assertEquals(requestsAfterInitial + 1, parcelRequests.get())
            assertEquals(1, engine.peers.size)

            controller.leave()
            sc.cancel()
        }

    @Test fun leaveBeforeOnRegionEnteredPreventsAutomaticRejoin() =
        runBlocking {
            val http =
                FakeHttp { url, body ->
                    when {
                        url.startsWith("https://sim/seed") -> ok(webrtcFeatures)
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                }

            controller.onRegionEntered("https://sim/seed1")
            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }

            controller.leave()
            assertEquals(VoiceSessionState.IDLE, controller.state.value)

            controller.onRegionEntered("https://sim/seed2")
            assertEquals(VoiceAvailability.WebRtc, controller.availability.value)
            assertEquals(VoiceSessionState.IDLE, controller.state.value)
            assertEquals(1, engine.peers.size)

            sc.cancel()
        }

    @Test fun onDisconnectedPreventsAutoRejoinAndClearsCachedIceServers() =
        runBlocking {
            val http =
                FakeHttp { url, body ->
                    when {
                        url.startsWith("https://sim/seed") -> ok(webrtcFeatures)
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                }

            controller.onRegionEntered("https://sim/seed1")
            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }

            controller.onDisconnected()
            eventually { if (controller.state.value == VoiceSessionState.IDLE) Unit else null }

            controller.onRegionEntered("https://sim/seed2")
            assertEquals(VoiceAvailability.WebRtc, controller.availability.value)
            assertEquals(VoiceSessionState.IDLE, controller.state.value)
            assertEquals(1, engine.peers.size)

            // Manual join after disconnect should fall back to default STUN servers, not stale cache.
            controller.joinLocal()
            assertEquals(IceServerConfig.defaultStunServers("agni"), engine.lastIceServers)

            controller.leave()
            sc.cancel()
        }

    @Test fun selfModeratorMuteSyncsMicrophoneMutedFlowWithoutAutoUnmute() =
        runBlocking {
            val http = modHttp()
            val engine = FakeEngine()
            val sc = scope()
            val self = Uuid(71, 72)
            val controller =
                VoiceController(http, sc) { modCaps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                    localAgentId = self
                }
            val seen = CopyOnWriteArrayList<VoiceEvent>()
            val collector = launch { controller.events.collect { seen += it } }
            yield()

            controller.joinLocal()
            assertFalse(controller.microphoneMuted)
            assertFalse(controller.microphoneMutedFlow.value)

            val peer = engine.peers.single()
            peer.channel.open()
            peer.channel.incoming("{\"$self\":{\"j\":{\"p\":true}}}")
            eventually { controller.participants.value[self] }

            peer.channel.incoming("{\"m\":{\"$self\":true}}")
            eventually(timeoutMs = 30_000) { seen.firstOrNull { it == VoiceEvent.SelfModeratorMuted(true) } }
            assertTrue(controller.microphoneMutedFlow.value)
            assertTrue(controller.microphoneMuted)
            assertEquals(false, peer.micEnabled)

            peer.channel.incoming("{\"m\":{\"$self\":false}}")
            eventually(timeoutMs = 30_000) { seen.firstOrNull { it == VoiceEvent.SelfModeratorMuted(false) } }
            assertTrue(controller.microphoneMutedFlow.value)
            assertTrue(controller.microphoneMuted)
            assertEquals(false, peer.micEnabled)

            controller.setMicrophoneMuted(false)
            assertFalse(controller.microphoneMutedFlow.value)
            assertFalse(controller.microphoneMuted)
            assertEquals(true, peer.micEnabled)

            collector.cancel()
            controller.leave()
            sc.cancel()
        }

    @Test fun sessionUsesInitialIceServersAndFallsBackToDefaultStunWhenEmpty() =
        runBlocking {
            val http = http()
            val engine = FakeEngine()
            val sc = scope()
            val cached = listOf(IceServerConfig(listOf("turn:cached.example:3478"), "user", "pass"))

            val withCached =
                VoiceChannelSession(
                    signaling = VoiceSignaling(http),
                    caps = { caps },
                    engine = engine,
                    parentScope = sc,
                    gridKey = { "agni" },
                    trickleFlushIntervalMs = 20,
                    spatialIntervalMs = 20,
                    initialIceServers = cached,
                )
            withCached.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            assertEquals(cached, engine.lastIceServers)
            withCached.leave()

            val withEmpty =
                VoiceChannelSession(
                    signaling = VoiceSignaling(http),
                    caps = { caps },
                    engine = engine,
                    parentScope = sc,
                    gridKey = { "agni" },
                    trickleFlushIntervalMs = 20,
                    spatialIntervalMs = 20,
                    initialIceServers = emptyList(),
                )
            withEmpty.join(VoiceChannelSpec.Local(), primary = true, availability = VoiceAvailability.WebRtc)
            assertEquals(IceServerConfig.defaultStunServers("agni"), engine.lastIceServers)
            withEmpty.leave()
            sc.cancel()
        }

    @Test fun iceConnectionFailedRetriesWithCachedIceServersAndRecovers() =
        runBlocking {
            val provisionCalls = AtomicInteger(0)
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> {
                            val call = provisionCalls.incrementAndGet()
                            if (call == 2) HttpResponse(500, ByteArray(0)) else ok(answerReply)
                        }
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                }
            assertEquals(listOf(1_000L, 2_000L, 4_000L), controller.reconnectBackoffMs)
            controller.reconnectBackoffMs = listOf(20L, 40L, 80L)

            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            assertEquals(1, engine.peers.size)

            engine.peers.first().iceFailed()
            // Attempt 1 fails with 500 (peer 2), attempt 2 succeeds (peer 3).
            eventually {
                if (engine.peers.size == 3 && controller.state.value == VoiceSessionState.CONNECTED) {
                    Unit
                } else {
                    null
                }
            }
            assertEquals(listOf("stun:server.example:3478"), engine.lastIceServers!!.single().urls)

            controller.leave()
            sc.cancel()
        }

    @Test fun iceConnectionFailedStopsAfterThreeAttempts() =
        runBlocking {
            val provisionCalls = AtomicInteger(0)
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> {
                            if (provisionCalls.incrementAndGet() == 1) {
                                ok(answerReply)
                            } else {
                                HttpResponse(500, ByteArray(0))
                            }
                        }
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                    reconnectBackoffMs = listOf(15L, 30L, 60L)
                }

            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }

            engine.peers.first().iceFailed()
            // 1 initial + 3 bounded retries = 4 peers total.
            eventually { if (engine.peers.size == 4) Unit else null }
            delay(200)
            assertEquals(4, engine.peers.size)
            assertEquals(VoiceSessionState.FAILED, controller.state.value)

            controller.leave()
            sc.cancel()
        }

    @Test fun trickleFailedTriggersReconnectAndLeaveCancelsPendingRetry() =
        runBlocking {
            val signalingCalls = AtomicInteger(0)
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/parcelvoice" -> ok(parcelReply)
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> {
                            if (signalingCalls.incrementAndGet() == 1) {
                                HttpResponse(500, ByteArray(0))
                            } else {
                                ok(emptyMap())
                            }
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                    trickleFlushIntervalMs = 20L
                    reconnectBackoffMs = listOf(20L, 40L, 80L)
                }

            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            engine.peers.first().iceCandidate("candidate:trickle-fail")

            // TrickleFailed triggers reconnect using cached provisioned ICE servers.
            eventually {
                if (engine.peers.size == 2 && controller.state.value == VoiceSessionState.CONNECTED) Unit else null
            }
            assertEquals(listOf("stun:server.example:3478"), engine.lastIceServers!!.single().urls)

            // Now verify leave() immediately cancels a pending retry before it fires.
            controller.reconnectBackoffMs = listOf(300L, 600L, 1_200L)
            engine.peers[1].iceFailed()
            eventually { if (controller.state.value == VoiceSessionState.FAILED) Unit else null }
            controller.leave()
            delay(450)
            assertEquals(2, engine.peers.size)
            assertEquals(VoiceSessionState.IDLE, controller.state.value)

            sc.cancel()
        }

    @Test fun reconnectStopsImmediatelyOnNonRecoverableParcelRefusal() =
        runBlocking {
            var parcelEnabled = true
            val parcelCalls = AtomicInteger(0)
            val disabledParcel =
                parcelReply.toMutableMap().apply {
                    this["voice_credentials"] =
                        mapOf(
                            "channel_uri" to "",
                            "channel_credentials" to "",
                            "voice_server_type" to "webrtc",
                        )
                }
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "https://sim/parcelvoice" -> {
                            parcelCalls.incrementAndGet()
                            ok(if (parcelEnabled) parcelReply else disabledParcel)
                        }
                        url == "https://sim/provision" && body.contains("logout") -> ok(emptyMap())
                        url == "https://sim/provision" -> ok(answerReply)
                        url == "https://sim/signaling" -> ok(emptyMap())
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val engine = FakeEngine()
            val sc = scope()
            val controller =
                VoiceController(http, sc) { caps }.apply {
                    this.engine = engine
                    gridKey = "agni"
                    reconnectBackoffMs = listOf(20L, 40L, 80L)
                }

            controller.joinLocal()
            eventually { if (controller.state.value == VoiceSessionState.CONNECTED) Unit else null }
            val callsAfterInitial = parcelCalls.get()

            parcelEnabled = false
            engine.peers.first().iceFailed()

            eventually { if (controller.failureCode.value == VoiceFailureCode.PARCEL_DISABLED) Unit else null }
            delay(200)
            assertEquals(callsAfterInitial + 1, parcelCalls.get())
            assertEquals(1, engine.peers.size)

            controller.leave()
            sc.cancel()
        }

    companion object {
        private const val ANSWER_SDP =
            "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
        private const val OFFER_SDP =
            "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
                "a=rtpmap:111 opus/48000/1\r\n" +
                "a=fmtp:111 minptime=10;useinbandfec=1\r\n" +
                "m=application 9 DTLS/SCTP 5000\r\na=sctp-port:5000\r\n"
    }
}
