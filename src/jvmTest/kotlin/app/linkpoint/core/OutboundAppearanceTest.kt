package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WearableEntry
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.AppearanceTextureEntry
import app.linkpoint.core.scene.AppearanceTextures
import app.linkpoint.core.scene.BakeController
import app.linkpoint.core.scene.BakeOutcome
import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.IMG_DEFAULT_AVATAR
import app.linkpoint.core.scene.OwnAppearance
import app.linkpoint.core.scene.TextureIndex
import app.linkpoint.core.scene.VisualParams
import app.linkpoint.core.scene.WearableType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * AV-6: outbound appearance — the AvatarAppearance builder against the
 * AV-1 parse arm, the appearance TextureEntry writer against the AV-4
 * reader, the wearable messages (inbound AgentWearablesUpdate with its
 * serial guard; outbound AgentIsNowWearing, the viewer-to-sim twin),
 * the updateAppearanceFromCOF handshake, and the
 * "avatartexturesrequest" resync wired into the bake flow. Sources:
 * avatar-kit IMPLEMENTATION.md AV-6, the verbatim message template
 * (Low 158 / 261 / 382 / 383), and LibreMetaverse's step-for-step
 * mirrors of the viewer's senders.
 */
class OutboundAppearanceTest {
    private val agent = Uuid(1000L, 1L)
    private val session = Uuid(1000L, 2L)
    private val other = Uuid(1000L, 3L)

    private fun ownAppearance(
        sent: MutableList<Outgoing>,
        bakes: MutableList<Int> = mutableListOf(),
    ) = OwnAppearance(
        send = { sent.add(it) },
        agentId = { agent },
        sessionId = { session },
        requestBake = { bakes.add(it) },
    )

    // ------------------------------------------------------------------
    // TextureEntry writer (AV-4 reader counterpart)
    // ------------------------------------------------------------------

    @Test fun textureEntryPackRoundTripsThroughTheReader() {
        val default = Uuid(7L, 7L)
        val faces =
            linkedMapOf(
                TextureIndex.TEX_HEAD_BAKED to Uuid(2000L, 8L),
                TextureIndex.TEX_UPPER_BAKED to Uuid(2000L, 9L),
                TextureIndex.TEX_LOWER_BAKED to Uuid(2000L, 9L), // same texture as upper: one exception group
                TextureIndex.TEX_AUX3_BAKED to Uuid(2000L, 44L), // highest slot: widest bitfield
                TextureIndex.TEX_SKIRT to Uuid.ZERO, // explicit zero overrides the default
            )
        val packed = AppearanceTextureEntry.pack(AppearanceTextures(default, faces))
        val parsed = AppearanceTextureEntry.parse(packed)
        assertEquals(default, parsed.defaultTextureId)
        for (index in TextureIndex.entries) {
            assertEquals("slot $index", AppearanceTextures(default, faces).texture(index), parsed.texture(index))
        }
        assertEquals(faces.filterValues { it != Uuid.ZERO }, parsed.explicitTextures)
    }

    @Test fun textureEntryPackOfAFaceListHasNoDefault() {
        val ids = MutableList(45) { Uuid.ZERO }
        ids[8] = Uuid(3000L, 8L)
        ids[20] = Uuid(3000L, 20L)
        val packed = AppearanceTextureEntry.pack(AppearanceTextures.fromFaceList(ids))
        val parsed = AppearanceTextureEntry.parse(packed)
        assertNull(parsed.texture(TextureIndex.TEX_HEAD_BODYPAINT))
        assertEquals(Uuid(3000L, 8L), parsed.texture(TextureIndex.TEX_HEAD_BAKED))
        assertEquals(Uuid(3000L, 20L), parsed.texture(TextureIndex.TEX_HAIR_BAKED))
    }

    // ------------------------------------------------------------------
    // AvatarAppearance builder
    // ------------------------------------------------------------------

    @Test fun avatarAppearanceBuilderRoundTripsThroughTheParseArm() {
        val te =
            AppearanceTextureEntry.pack(
                AppearanceTextures(IMG_DEFAULT_AVATAR, mapOf(TextureIndex.TEX_HEAD_BAKED to Uuid(2000L, 8L))),
            )
        val params = VisualParams.encodeWeights(mapOf(33 to 0.5f, 664 to -0.65f))
        val attachment = Uuid(4000L, 1L) to 38
        val out =
            Messages.avatarAppearance(
                agentId = agent,
                isTrial = true,
                textureEntry = te,
                visualParams = params,
                appearanceVersion = 1,
                cofVersion = 1234,
                hover = floatArrayOf(0f, 0f, 0.3f),
                attachments = listOf(attachment),
            )
        assertEquals(Msg.AvatarAppearance, out.id)
        assertTrue(out.reliable)
        val parsed = Messages.parse(out.id, out.body) as Incoming.AvatarAppearance
        assertEquals(agent, parsed.agentId)
        assertTrue(parsed.isTrial)
        assertArrayEquals(te, parsed.textureEntry)
        assertEquals(params, parsed.visualParams)
        assertEquals(1, parsed.appearanceData.size)
        assertEquals(1, parsed.appearanceData[0].version)
        assertEquals(1234, parsed.appearanceData[0].cofVersion)
        assertEquals(0L, parsed.appearanceData[0].flags)
        assertEquals(1, parsed.hoverHeights.size)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.3f), parsed.hoverHeights[0], 0f)
        assertEquals(listOf(attachment), parsed.attachments)
        // The composed message is acceptable to the AV-3 gate (version 1, params present).
        val decoded = AppearanceTextureEntry.parse(parsed.textureEntry)
        assertEquals(Uuid(2000L, 8L), decoded.baked(BakedTexture.BAKED_HEAD))
    }

    @Test fun avatarAppearanceWithoutHoverWritesAnEmptyHoverBlock() {
        val out =
            Messages.avatarAppearance(
                agentId = agent,
                isTrial = false,
                textureEntry = ByteArray(0),
                visualParams = List(253) { 0 },
                appearanceVersion = 1,
                cofVersion = -1,
                hover = null,
                attachments = emptyList(),
            )
        val parsed = Messages.parse(out.id, out.body) as Incoming.AvatarAppearance
        assertTrue(parsed.hoverHeights.isEmpty())
        assertTrue(parsed.attachments.isEmpty())
        assertEquals(-1, parsed.appearanceData[0].cofVersion)
    }

    // ------------------------------------------------------------------
    // OwnAppearance composition
    // ------------------------------------------------------------------

    @Test fun outboundTexturesNullLocalSlotsAndKeepBakes() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        val ids = MutableList(45) { i -> Uuid(5000, i.toLong()) }
        own.textures = AppearanceTextures.fromFaceList(ids)
        val outbound = own.outboundTextures()
        // Local slots are nulled to the no-bake-yet value...
        assertEquals(IMG_DEFAULT_AVATAR, outbound.texture(TextureIndex.TEX_HEAD_BODYPAINT))
        assertEquals(IMG_DEFAULT_AVATAR, outbound.texture(TextureIndex.TEX_UPPER_SHIRT))
        // ...baked slots keep their baked ids.
        assertEquals(Uuid(5000L, 8L), outbound.texture(TextureIndex.TEX_HEAD_BAKED))
        assertEquals(Uuid(5000L, 44L), outbound.texture(TextureIndex.TEX_AUX3_BAKED))
        // And nothing but IMG_DEFAULT_AVATAR + baked exceptions is packed.
        val reparsed = AppearanceTextureEntry.parse(AppearanceTextureEntry.pack(outbound))
        assertEquals(IMG_DEFAULT_AVATAR, reparsed.texture(TextureIndex.TEX_LOWER_PANTS))
        assertEquals(Uuid(5000L, 10L), reparsed.texture(TextureIndex.TEX_LOWER_BAKED))
    }

    @Test fun appearanceSendInjectsVersionAndHoverParams() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        own.hoverHeight = 0.25f
        own.visualParamWeights = mapOf(33 to 0.0f)
        assertTrue(own.sendAppearance())
        val parsed = Messages.parse(sent.single().id, sent.single().body) as Incoming.AvatarAppearance
        // Wire index 251 is AppearanceMessage_Version, 252 is Hover.
        assertEquals(OwnAppearance.APPEARANCE_VERSION, parsed.visualParams[251])
        val hoverParam = VisualParams.byId(OwnAppearance.HOVER_PARAM_ID)!!
        assertEquals(VisualParams.weightToByte(hoverParam, 0.25f), parsed.visualParams[252])
        // The same hover travels as the AppearanceHover block's Z, X/Y zero.
        assertArrayEquals(floatArrayOf(0f, 0f, 0.25f), parsed.hoverHeights.single(), 0f)
        // No outfit yet: the COF version is the unknown marker.
        assertEquals(-1, parsed.appearanceData.single().cofVersion)
    }

    // ------------------------------------------------------------------
    // Wearables: inbound guard + outbound sender
    // ------------------------------------------------------------------

    private fun wearablesBody(
        serial: Int,
        entries: List<Triple<Uuid, Uuid, Int>>,
    ): ByteArray {
        val w =
            WireWriter()
                .uuid(agent)
                .uuid(session)
                .u32(serial.toLong())
                .u8(entries.size)
        entries.forEach { (item, asset, type) -> w.uuid(item).uuid(asset).u8(type) }
        return w.toByteArray()
    }

    @Test fun agentWearablesUpdateParsesAndTheSerialGuardDropsStaleCopies() {
        val item = Uuid(6000L, 1L)
        val asset = Uuid(6000L, 2L)
        val body = wearablesBody(5, listOf(Triple(item, asset, WearableType.SHIRT.id)))
        val parsed = Messages.parse(Msg.AgentWearablesUpdate, body) as Incoming.AgentWearablesUpdate
        assertEquals(agent, parsed.agentId)
        assertEquals(5L, parsed.serialNum)
        assertEquals(listOf(WearableEntry(item, asset, WearableType.SHIRT.id)), parsed.wearables)

        val own = ownAppearance(mutableListOf())
        assertTrue(own.applyWearablesUpdate(parsed))
        assertEquals(parsed.wearables, own.wearables.value)
        assertEquals(5L, own.wearablesSerial)
        assertFalse("same serial is an out-of-order copy", own.applyWearablesUpdate(parsed))
        val older =
            Messages.parse(
                Msg.AgentWearablesUpdate,
                wearablesBody(4, emptyList()),
            ) as Incoming.AgentWearablesUpdate
        assertFalse(own.applyWearablesUpdate(older))
        val newer =
            Messages.parse(
                Msg.AgentWearablesUpdate,
                wearablesBody(6, listOf(Triple(item, asset, WearableType.PANTS.id))),
            ) as Incoming.AgentWearablesUpdate
        assertTrue(own.applyWearablesUpdate(newer))
        assertEquals(
            WearableType.PANTS.id,
            own.wearables.value
                .single()
                .wearableType,
        )
        val foreign = Incoming.AgentWearablesUpdate(other, 99, emptyList())
        assertFalse("another agent's update is not ours to apply", own.applyWearablesUpdate(foreign))
    }

    @Test fun agentIsNowWearingCarriesTheFullWornSet() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        val shirt = WearableEntry(Uuid(6000L, 1L), Uuid(6000L, 2L), WearableType.SHIRT.id)
        val pants = WearableEntry(Uuid(6000L, 3L), Uuid(6000L, 4L), WearableType.PANTS.id)
        own.setWearables(listOf(shirt, pants))
        val out = sent.single()
        assertEquals(Msg.AgentIsNowWearing, out.id)
        assertTrue(out.reliable)
        // AgentIsNowWearing has no parse arm (it is outbound-only): read the fields back directly.
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(2, r.u8())
        assertEquals(shirt.itemId, r.uuid())
        assertEquals(shirt.wearableType, r.u8())
        assertEquals(pants.itemId, r.uuid())
        assertEquals(pants.wearableType, r.u8())
        assertEquals(0, r.remaining)
    }

    // ------------------------------------------------------------------
    // The COF handshake + the resync sender
    // ------------------------------------------------------------------

    @Test fun updateFromCOFSendsWearablesThenAppearanceAndRequestsTheBake() {
        val sent = mutableListOf<Outgoing>()
        val bakes = mutableListOf<Int>()
        val own = ownAppearance(sent, bakes)
        val shirt = WearableEntry(Uuid(6000L, 1L), Uuid(6000L, 2L), WearableType.SHIRT.id)
        own.updateAppearanceFromCOF(listOf(shirt), 42)
        assertEquals(42, own.cofVersion)
        assertEquals(listOf(shirt), own.wearables.value)
        assertEquals(listOf(42), bakes)
        assertEquals(listOf(Msg.AgentIsNowWearing, Msg.AvatarAppearance), sent.map { it.id })
        val appearance = Messages.parse(sent[1].id, sent[1].body) as Incoming.AvatarAppearance
        assertEquals(42, appearance.appearanceData.single().cofVersion)
        assertEquals(OwnAppearance.APPEARANCE_VERSION, appearance.appearanceData.single().version)
    }

    @Test fun avatarTexturesRequestMatchesTheViewerShape() {
        val out = Messages.avatarTexturesRequest(agent, session)
        assertEquals(Msg.GenericMessage, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(Uuid.ZERO, r.uuid()) // TransactionID
        assertEquals("avatartexturesrequest", String(r.bin1(), Charsets.UTF_8))
        assertEquals(Uuid.ZERO, r.uuid()) // Invoice
        assertEquals(1, r.u8())
        assertEquals(agent.toString(), String(r.bin1(), Charsets.UTF_8))
        assertEquals(0, r.remaining)
    }

    @Test fun aBakeExpectedMismatchFiresTheResyncHook() =
        runBlocking {
            val reply =
                HttpResponse(
                    200,
                    Llsd.toXml(mapOf("success" to false, "expected" to 99)).toByteArray(),
                )
            val http = FakeHttp { _, _ -> reply }
            var resyncs = 0
            val controller =
                BakeController(
                    http,
                    { mapOf("UpdateAvatarAppearance" to "https://sim.example/cap") },
                    { null },
                    { resyncs++ },
                )
            val outcome = controller.requestBakeOnce(42)
            assertEquals(BakeOutcome.ExpectedMismatch(99), outcome)
            assertEquals(1, resyncs)
        }

    @Test fun disconnectResetsOutfitAndAppearanceState() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        own.updateAppearanceFromCOF(listOf(WearableEntry(Uuid(6000L, 1L), Uuid(6000L, 2L), 4)), 42)
        own.hoverHeight = 0.5f
        own.onDisconnected()
        assertEquals(-1, own.cofVersion)
        assertTrue(own.wearables.value.isEmpty())
        assertNull(own.wearablesSerial)
        assertEquals(0f, own.hoverHeight)
    }

    @Test fun forceRebakeSendsAvatarTexturesRequestAndTriggersForcedBake() {
        val sent = mutableListOf<Outgoing>()
        val normalBakes = mutableListOf<Int>()
        val forcedBakes = mutableListOf<Int>()
        val own =
            OwnAppearance(
                send = { sent.add(it) },
                agentId = { agent },
                sessionId = { session },
                requestBake = { normalBakes.add(it) },
                requestForcedBake = { forcedBakes.add(it) },
            )
        // Before any COF version is known, textures request still sends without firing a bake.
        assertTrue(own.forceRebake())
        assertEquals(listOf(Msg.GenericMessage), sent.map { it.id })
        assertTrue(forcedBakes.isEmpty())

        sent.clear()
        own.updateAppearanceFromCOF(listOf(WearableEntry(Uuid(6000L, 1L), Uuid(6000L, 2L), 4)), 42)
        sent.clear()
        normalBakes.clear()

        assertTrue(own.forceRebake())
        assertEquals(listOf(Msg.GenericMessage), sent.map { it.id })
        assertTrue(normalBakes.isEmpty())
        assertEquals(listOf(42), forcedBakes)
    }

    private fun rebakeTestHttp(): FakeHttp {
        val bakedTextures = MutableList(45) { Uuid(0, 0) }
        for (i in listOf(8, 9, 10, 11)) bakedTextures[i] = Uuid(2000, i.toLong())
        val caps = mapOf<String, Any?>("UpdateAvatarAppearance" to "http://test/bake")
        val bakeReply =
            Llsd
                .toXml(
                    mapOf(
                        "success" to true,
                        "visual_params" to byteArrayOf(1, 2, 3),
                        "textures" to bakedTextures,
                        "cof_version" to 42,
                    ),
                ).encodeToByteArray()
        return FakeHttp { url, _ ->
            when (url) {
                "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                "http://test/bake" -> HttpResponse(200, bakeReply)
                else -> HttpResponse(200, ByteArray(0))
            }
        }
    }

    private suspend fun connectRebakeTestSession(
        scope: CoroutineScope,
        sentPackets: MutableList<ByteArray>,
    ): Pair<ViewerSession, FakeHttp> {
        val root = Uuid(9000L, 1L)
        val inbound = ConcurrentLinkedQueue<ByteArray>()
        val socket =
            object : UdpSocket {
                override val localPort = 54321
                override val remoteHost = "127.0.0.1"
                override val remotePort = 9000

                @Volatile private var closed = false

                override fun connect(
                    host: String,
                    port: Int,
                ) = Unit

                override fun send(bytes: ByteArray): Boolean {
                    if (closed) return false
                    synchronized(sentPackets) { sentPackets.add(bytes.copyOf()) }
                    return true
                }

                override fun receive(buffer: ByteArray): ReceivedDatagram? {
                    if (closed) return null
                    val next = inbound.poll()
                    return if (next == null) {
                        Thread.sleep(2)
                        null
                    } else {
                        val count = minOf(next.size, buffer.size)
                        next.copyInto(buffer, endIndex = count)
                        ReceivedDatagram(count, remoteHost, remotePort)
                    }
                }

                override fun close() {
                    closed = true
                }
            }
        val http = rebakeTestHttp()
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val viewerSession = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        val movementBody =
            WireWriter()
                .uuid(agent)
                .uuid(session)
                .vec3(128f, 128f, 30f)
                .vec3(0f, 1f, 0f)
                .u64(0L)
                .toByteArray()
        inbound.add(PacketCodec.encode(1, PacketFlags.RELIABLE, Msg.AgentMovementComplete, movementBody))
        viewerSession.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = session.toString(),
                secureSessionId = session.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = "http://test/seed",
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = root.toString(),
                mfaHash = null,
                raw = emptyMap(),
                inventorySkeleton = listOf(InventoryFolder(root, null, "My Inventory", 8, 1)),
            ),
        )
        repeat(50) {
            if (viewerSession.capabilities.value.containsKey("UpdateAvatarAppearance")) return@repeat
            delay(20)
        }
        return viewerSession to http
    }

    @Test fun viewerSessionRebakeAvatarTexturesBypassesAlreadyCurrentAndRequestsTextures(): Unit =
        runBlocking {
            val sentPackets = mutableListOf<ByteArray>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (viewerSession, http) = connectRebakeTestSession(scope, sentPackets)
                assertTrue(viewerSession.capabilities.value.containsKey("UpdateAvatarAppearance"))

                viewerSession.ownAppearance.updateAppearanceFromCOF(emptyList(), 42)
                repeat(50) {
                    if (viewerSession.centralBake.lastOutcome.value is BakeOutcome.Baked) return@repeat
                    delay(20)
                }
                assertTrue(viewerSession.centralBake.lastOutcome.value is BakeOutcome.Baked)
                assertEquals(BakeOutcome.AlreadyCurrent, viewerSession.centralBake.requestBake(42, force = false))

                val bakePostsBefore = http.requests.count { it.first == "http://test/bake" }
                synchronized(sentPackets) { sentPackets.clear() }

                val outcome = viewerSession.rebakeAvatarTextures()
                assertTrue(outcome is BakeOutcome.Baked)
                assertEquals(bakePostsBefore + 1, http.requests.count { it.first == "http://test/bake" })
                val lastBakeBody =
                    Llsd
                        .parseXml(
                            http.requests
                                .last { it.first == "http://test/bake" }
                                .second
                                .encodeToByteArray(),
                        ).asLlsdMap()!!
                assertEquals(42, lastBakeBody["cof_version"])

                val sentGeneric =
                    synchronized(sentPackets) { sentPackets.toList() }
                        .mapNotNull { runCatching { PacketCodec.decode(it) }.getOrNull() }
                        .filter { it.messageId == Msg.GenericMessage }
                assertTrue(
                    "Expected avatartexturesrequest GenericMessage to be sent",
                    sentGeneric.any { pkt ->
                        val r = WireReader(pkt.body)
                        r.uuid()
                        r.uuid()
                        r.uuid()
                        String(r.bin1(), Charsets.UTF_8) == "avatartexturesrequest"
                    },
                )
            } finally {
                scope.cancel()
            }
        }
}
