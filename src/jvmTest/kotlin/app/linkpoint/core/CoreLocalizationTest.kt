package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLineResult
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.i18n.StringsTable
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.Grid
import app.linkpoint.core.login.LoginClient
import app.linkpoint.core.login.LoginFailure
import app.linkpoint.core.login.LoginRequest
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.Caps
import app.linkpoint.core.net.EventQueue
import app.linkpoint.core.net.EventQueueError
import app.linkpoint.core.net.EventQueueErrorCode
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.voice.IceServerConfig
import app.linkpoint.core.voice.VoiceAvailability
import app.linkpoint.core.voice.VoiceCandidate
import app.linkpoint.core.voice.VoiceChannelSession
import app.linkpoint.core.voice.VoiceChannelSpec
import app.linkpoint.core.voice.VoiceController
import app.linkpoint.core.voice.VoiceDataChannel
import app.linkpoint.core.voice.VoiceDataChannelListener
import app.linkpoint.core.voice.VoiceEngine
import app.linkpoint.core.voice.VoiceEvent
import app.linkpoint.core.voice.VoiceException
import app.linkpoint.core.voice.VoiceFailureCode
import app.linkpoint.core.voice.VoicePeerConnection
import app.linkpoint.core.voice.VoicePeerListener
import app.linkpoint.core.voice.VoiceSignaling
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies structured core message codes and session localization in fr and ja
 * across LoginClient, Caps, EventQueue, VoiceController, VoiceChannelSession,
 * and ViewerSession without exposing raw capability names, ICE terms, or "core" jargon.
 */
class CoreLocalizationTest {
    private val agent = Uuid(101L, 1L)
    private val sessionId = Uuid(202L, 2L)
    private val root = Uuid(303L, 3L)

    // ---- LoginClient ----

    @Test fun loginClientLocalizesFailuresAndValidationsInFrAndJa() =
        runBlocking {
            val req = LoginRequest(Grid.AGNI, "Test Resident", "secret", deviceId = "dev-1")
            val badCredsXml = """<?xml version="1.0"?><methodResponse><params><param><value><struct>
            <member><name>login</name><value><string>false</string></value></member>
            <member><name>reason</name><value><string>key</string></value></member>
            <member><name>message</name><value><string>Raw grid msg</string></value></member>
        </struct></value></param></params></methodResponse>"""

            for (lang in listOf("fr", "ja")) {
                val failure =
                    runCatching {
                        LoginClient.login(
                            FakeHttp { _, _ -> HttpResponse(200, badCredsXml.toByteArray()) },
                            req,
                            language = lang,
                        )
                    }.exceptionOrNull() as LoginFailure
                assertEquals("bad_credentials", failure.code)
                assertEquals(StringKeys.LOGIN_ERROR_BAD_CREDENTIALS, failure.localized.key)
                assertEquals(StringsTable.text(StringKeys.LOGIN_ERROR_BAD_CREDENTIALS, lang), failure.message)
                assertEquals("Raw grid msg", failure.gridMessage)
                assertEquals("Raw grid msg", failure.diagnostic)

                val httpErr =
                    runCatching {
                        LoginClient.login(FakeHttp { _, _ -> HttpResponse(503, ByteArray(0)) }, req, language = lang)
                    }.exceptionOrNull() as HttpException
                assertEquals(503, httpErr.status)
                assertEquals(StringKeys.LOGIN_ERROR_SERVER_HTTP, httpErr.localized?.key)
                assertEquals(
                    StringsTable.text(StringKeys.LOGIN_ERROR_SERVER_HTTP, lang, mapOf("status" to "503")),
                    httpErr.message,
                )

                val nameErr = runCatching { LoginClient.parseName("   ", language = lang) }.exceptionOrNull()
                assertEquals(
                    StringsTable.text(StringKeys.LOGIN_VALIDATION_AVATAR_NAME_REQUIRED, lang),
                    nameErr?.message,
                )

                val pwErr =
                    runCatching { LoginClient.buildParams(req.copy(password = ""), language = lang) }.exceptionOrNull()
                assertEquals(StringsTable.text(StringKeys.LOGIN_VALIDATION_PASSWORD_REQUIRED, lang), pwErr?.message)

                val startErr =
                    runCatching { LoginClient.normalizeStart("uri:Bad&1&2", language = lang) }.exceptionOrNull()
                assertEquals(
                    StringsTable.text(StringKeys.LOGIN_VALIDATION_START_LOCATION_INVALID, lang),
                    startErr?.message,
                )
            }
        }

    // ---- Caps & EventQueue ----

    @Test fun capsAndEventQueueReportStructuredErrorsWithDiagnostics() =
        runBlocking {
            val capsErr =
                runCatching {
                    Caps.fetch(FakeHttp { _, _ -> HttpResponse(502, ByteArray(0)) }, "https://sim/seed")
                }.exceptionOrNull() as HttpException
            assertEquals(502, capsErr.status)
            assertEquals(StringKeys.SESSION_CAPS_SERVER_ERROR, capsErr.localized?.key)
            assertTrue(capsErr.message!!.contains("502"))
            for (lang in listOf("fr", "ja")) {
                val userText = capsErr.localized!!.resolve(lang)
                assertFalse(userText.contains("Seed capability"))
                assertFalse(userText.contains("502"))
            }

            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                var reported: EventQueueError? = null
                EventQueue(FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }, "https://sim/eq")
                    .runWithError(scope, {}, { reported = it })
                val err = requireNotNull(reported)
                assertEquals(EventQueueErrorCode.GONE, err.code)
                assertEquals(404, err.status)
                assertTrue(err.diagnostic!!.contains("404"))
                for (lang in listOf("fr", "ja")) {
                    val text = err.localized.resolve(lang)
                    assertEquals(StringsTable.text(StringKeys.SESSION_EVENT_QUEUE_GONE, lang), text)
                    assertFalse(text.contains("EventQueueGet"))
                    assertFalse(text.contains("404"))
                }
            } finally {
                scope.cancel()
            }
        }

    // ---- VoiceController & VoiceChannelSession ----

    private class MinimalDataChannel : VoiceDataChannel {
        override var listener: VoiceDataChannelListener? = null
        override var isOpen: Boolean = false

        override fun send(text: String): Boolean = isOpen

        override fun close() {
            isOpen = false
        }
    }

    private class MinimalPeer : VoicePeerConnection {
        override var listener: VoicePeerListener? = null
        val channel = MinimalDataChannel()
        var duringOffer: (() -> Unit)? = null

        override fun createDataChannel(label: String): VoiceDataChannel = channel

        override fun addMicrophoneTrack() = Unit

        override suspend fun createOffer(): String {
            duringOffer?.invoke()
            return "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/1\r\n"
        }

        override suspend fun setLocalDescription(sdp: String) = Unit

        override suspend fun setRemoteDescription(sdp: String) = Unit

        override fun setMicrophoneEnabled(enabled: Boolean) = Unit

        override fun close() = Unit

        fun emitCandidate() = listener?.onIceCandidate(VoiceCandidate("candidate:1", "0", 0))

        fun failIce() = listener?.onIceConnectionFailed()
    }

    private class MinimalEngine(
        val configure: (MinimalPeer) -> Unit = {},
    ) : VoiceEngine {
        val peers = CopyOnWriteArrayList<MinimalPeer>()

        override fun createPeerConnection(iceServers: List<IceServerConfig>): VoicePeerConnection =
            MinimalPeer().also {
                configure(it)
                peers += it
            }
    }

    @Test fun voiceControllerAndSessionEmitLocalizedPlainLanguageErrors() =
        runBlocking {
            val answerXml =
                Llsd
                    .toXml(
                        mapOf(
                            "viewer_session" to "vs-1",
                            "jsep" to mapOf("type" to "answer", "sdp" to "v=0\r\n"),
                        ),
                    ).encodeToByteArray()

            for (lang in listOf("fr", "ja")) {
                val sc = CoroutineScope(Dispatchers.Default + SupervisorJob())
                try {
                    // 1. Missing engine on VoiceController
                    val ctrl =
                        VoiceController(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, sc) { emptyMap() }
                    ctrl.language = { lang }
                    val noEngine = runCatching { ctrl.joinLocal() }.exceptionOrNull() as VoiceException
                    assertEquals(VoiceFailureCode.NO_ENGINE, noEngine.code)
                    assertEquals(StringsTable.text(StringKeys.VOICE_ERROR_NO_ENGINE, lang), noEngine.message)
                    assertEquals(VoiceFailureCode.NO_ENGINE, ctrl.failureCode.value)
                    assertEquals(noEngine.message, ctrl.failure.value)

                    // 2. Missing ProvisionVoiceAccountRequest cap
                    val sNoCap =
                        VoiceChannelSession(
                            signaling = VoiceSignaling(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }),
                            caps = { emptyMap() },
                            engine = MinimalEngine(),
                            parentScope = sc,
                            gridKey = { "agni" },
                            language = { lang },
                        )
                    val noCapErr =
                        runCatching {
                            sNoCap.join(
                                VoiceChannelSpec.Local(),
                                primary = true,
                                availability = VoiceAvailability.WebRtc,
                            )
                        }.exceptionOrNull() as VoiceException
                    assertEquals(VoiceFailureCode.NOT_AVAILABLE_IN_REGION, noCapErr.code)
                    assertEquals(
                        StringsTable.text(StringKeys.VOICE_ERROR_NOT_AVAILABLE_IN_REGION, lang),
                        noCapErr.message,
                    )
                    assertFalse(noCapErr.message!!.contains("ProvisionVoiceAccountRequest"))
                    assertTrue(noCapErr.diagnostic!!.contains("ProvisionVoiceAccountRequest"))

                    // 3. Trickle POST failure + ICE connection failure
                    val engine = MinimalEngine { peer -> peer.duringOffer = { peer.emitCandidate() } }
                    val http =
                        FakeHttp { url, _ ->
                            when (url) {
                                "https://sim/provision" -> HttpResponse(200, answerXml)
                                "https://sim/signaling" -> HttpResponse(500, ByteArray(0))
                                else -> HttpResponse(404, ByteArray(0))
                            }
                        }
                    val s =
                        VoiceChannelSession(
                            signaling = VoiceSignaling(http),
                            caps = {
                                mapOf(
                                    "ProvisionVoiceAccountRequest" to "https://sim/provision",
                                    "VoiceSignalingRequest" to "https://sim/signaling",
                                )
                            },
                            engine = engine,
                            parentScope = sc,
                            gridKey = { "agni" },
                            trickleFlushIntervalMs = 20,
                            language = { lang },
                        )
                    val events = CopyOnWriteArrayList<VoiceEvent>()
                    val job = sc.launch(start = CoroutineStart.UNDISPATCHED) { s.events.collect { events += it } }
                    s.join(
                        VoiceChannelSpec.Multiagent("ch", "cred"),
                        primary = true,
                        availability = VoiceAvailability.WebRtc,
                    )

                    val deadline = System.currentTimeMillis() + 5000
                    while (
                        events.none { it is VoiceEvent.TrickleFailed } &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(20)
                    }
                    val trickle = events.filterIsInstance<VoiceEvent.TrickleFailed>().first()
                    assertEquals(VoiceFailureCode.SIGNALING_INTERRUPTED, trickle.code)
                    assertEquals(
                        StringsTable.text(StringKeys.VOICE_ERROR_SIGNALING_INTERRUPTED, lang),
                        trickle.message,
                    )
                    assertFalse(trickle.message.contains("ICE"))
                    assertEquals("ICE trickle POST failed", trickle.diagnostic)

                    engine.peers.single().failIce()
                    val deadline2 = System.currentTimeMillis() + 5000
                    while (s.failureCode.value == null && System.currentTimeMillis() < deadline2) delay(20)
                    assertEquals(VoiceFailureCode.CONNECTION_LOST, s.failureCode.value)
                    assertEquals(StringsTable.text(StringKeys.VOICE_ERROR_CONNECTION_LOST, lang), s.failure.value)
                    assertFalse(s.failure.value!!.contains("ICE"))
                    assertEquals("ICE connection failed", s.failureDiagnostic.value)
                    job.cancel()
                } finally {
                    sc.cancel()
                }
            }
        }

    // ---- ViewerSession offers, notices, caps/EQ errors, and CmdLine ----

    @Test fun viewerSessionLocalizesOffersNoticesAndCmdLineInFrAndJa() =
        runBlocking {
            for (lang in listOf("fr", "ja")) {
                val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
                val socket = ScriptedSocket(localPort = 54322)
                val eqPolls =
                    java.util.concurrent.atomic
                        .AtomicInteger(0)
                val http =
                    FakeHttp { url, _ ->
                        when (url) {
                            "http://test/seed" ->
                                HttpResponse(
                                    200,
                                    Llsd.toXml(mapOf("EventQueueGet" to "http://test/eq")).encodeToByteArray(),
                                )
                            "http://test/eq" ->
                                if (eqPolls.incrementAndGet() == 1) {
                                    HttpResponse(404, ByteArray(0))
                                } else {
                                    Thread.sleep(25)
                                    HttpResponse(499, ByteArray(0))
                                }
                            else -> HttpResponse(200, ByteArray(0))
                        }
                    }
                val session = newSession(scope, socket, http)
                val notices = CopyOnWriteArrayList<ViewerNotice>()
                val collector =
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        session.notices.collect { notices += it }
                    }
                try {
                    session.updateLanguagePreference(LanguagePreference(language = lang))

                    // Offline CmdLine check + AO sit wording check (no "core" jargon)
                    val offline = session.runChatCommand("tph") as CmdLineResult.Consumed
                    assertEquals(StringsTable.text(StringKeys.CMD_NOT_CONNECTED, lang), offline.report)

                    val aoSit = session.runChatCommand("cao sit") as CmdLineResult.Consumed
                    assertEquals(StringsTable.text(StringKeys.CMD_AO_SIT_UNAVAILABLE, lang), aoSit.report)
                    assertFalse(Regex("\\bcore\\b", RegexOption.IGNORE_CASE).containsMatchIn(aoSit.report))

                    // Connect
                    connect(
                        session,
                        socket,
                        agent,
                        sessionId,
                        ConnectOptions(
                            seedCapability = "http://test/seed",
                            inventoryRootId = root,
                            inventorySkeleton = listOf(InventoryFolder(root, null, "My Inventory", 8, 1)),
                        ),
                    )
                    await("region settled") { session.region.value?.position != null }

                    // EventQueue 404 produces localized plain-language error without HTTP 404 or EventQueueGet
                    await("localized event queue error") {
                        notices.any {
                            it is ViewerNotice.Error &&
                                it.text == StringsTable.text(StringKeys.SESSION_EVENT_QUEUE_GONE, lang)
                        }
                    }

                    // Inventory offer uses StringKeys.INVENTORY_OFFER_RECEIVED
                    val itemBucket = ByteArray(17).apply { this[0] = 6 } // object asset type + 16-byte uuid
                    socket.enqueue(
                        PacketCodec.encode(
                            2,
                            PacketFlags.RELIABLE,
                            Msg.ImprovedInstantMessage,
                            WireWriter()
                                .uuid(Uuid(7L, 7L))
                                .uuid(Uuid.ZERO)
                                .bool(false)
                                .uuid(agent)
                                .u32(0)
                                .uuid(Uuid.ZERO)
                                .vec3(0f, 0f, 0f)
                                .u8(0)
                                .u8(4)
                                .uuid(Uuid.random())
                                .u32(0)
                                .str1("Alice Resident")
                                .str2("Cool Hat")
                                .bin2(itemBucket)
                                .u32(0)
                                .toByteArray(),
                        ),
                    )
                    val expectedInvPrefix =
                        StringsTable.text(StringKeys.INVENTORY_OFFER_RECEIVED, lang, mapOf("name" to "Alice Resident"))
                    await("localized inventory offer notice") {
                        session.chat.value.any {
                            it.kind == ChatKind.SYSTEM && it.text == "$expectedInvPrefix: Cool Hat"
                        }
                    }

                    // Teleport offer uses StringKeys.TELEPORT_OFFER_RECEIVED
                    socket.enqueue(
                        PacketCodec.encode(
                            3,
                            PacketFlags.RELIABLE,
                            Msg.ImprovedInstantMessage,
                            WireWriter()
                                .uuid(Uuid(8L, 8L))
                                .uuid(Uuid.ZERO)
                                .bool(false)
                                .uuid(agent)
                                .u32(0)
                                .uuid(Uuid.ZERO)
                                .vec3(0f, 0f, 0f)
                                .u8(0)
                                .u8(22)
                                .uuid(Uuid.random())
                                .u32(0)
                                .str1("Bob Resident")
                                .str2("Come see this")
                                .bin2(ByteArray(0))
                                .u32(0)
                                .toByteArray(),
                        ),
                    )
                    val expectedTpPrefix =
                        StringsTable.text(StringKeys.TELEPORT_OFFER_RECEIVED, lang, mapOf("name" to "Bob Resident"))
                    await("localized teleport offer notice") {
                        session.chat.value.any {
                            it.kind == ChatKind.SYSTEM && it.text == "$expectedTpPrefix: Come see this"
                        }
                    }
                } finally {
                    collector.cancel()
                    scope.cancel()
                }
            }
        }
}
