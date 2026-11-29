package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.net.*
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
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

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

    private val agent = UUID(1000, 1)
    private val session = UUID(1000, 2)
    private val other = UUID(1000, 3)

    private fun ownAppearance(sent: MutableList<Outgoing>, bakes: MutableList<Int> = mutableListOf()) =
        OwnAppearance(
            send = { sent.add(it) },
            agentId = { agent },
            sessionId = { session },
            requestBake = { bakes.add(it) },
        )

    // ------------------------------------------------------------------
    // TextureEntry writer (AV-4 reader counterpart)
    // ------------------------------------------------------------------

    @Test fun textureEntryPackRoundTripsThroughTheReader() {
        val default = Uuid(7, 7)
        val faces = linkedMapOf(
            TextureIndex.TEX_HEAD_BAKED to Uuid(2000, 8),
            TextureIndex.TEX_UPPER_BAKED to Uuid(2000, 9),
            TextureIndex.TEX_LOWER_BAKED to Uuid(2000, 9), // same texture as upper: one exception group
            TextureIndex.TEX_AUX3_BAKED to Uuid(2000, 44),  // highest slot: widest bitfield
            TextureIndex.TEX_SKIRT to Uuid(0, 0),           // explicit zero overrides the default
        )
        val packed = AppearanceTextureEntry.pack(AppearanceTextures(default, faces))
        val parsed = AppearanceTextureEntry.parse(packed)
        assertEquals(default, parsed.defaultTextureId)
        for (index in TextureIndex.entries) {
            assertEquals("slot $index", AppearanceTextures(default, faces).texture(index), parsed.texture(index))
        }
        assertEquals(faces.filterValues { it != Uuid(0, 0) }, parsed.explicitTextures)
    }

    @Test fun textureEntryPackOfAFaceListHasNoDefault() {
        val ids = MutableList(45) { Uuid(0, 0) }
        ids[8] = Uuid(3000, 8); ids[20] = Uuid(3000, 20)
        val packed = AppearanceTextureEntry.pack(AppearanceTextures.fromFaceList(ids))
        val parsed = AppearanceTextureEntry.parse(packed)
        assertNull(parsed.texture(TextureIndex.TEX_HEAD_BODYPAINT))
        assertEquals(Uuid(3000, 8), parsed.texture(TextureIndex.TEX_HEAD_BAKED))
        assertEquals(Uuid(3000, 20), parsed.texture(TextureIndex.TEX_HAIR_BAKED))
    }

    // ------------------------------------------------------------------
    // AvatarAppearance builder
    // ------------------------------------------------------------------

    @Test fun avatarAppearanceBuilderRoundTripsThroughTheParseArm() {
        val te = AppearanceTextureEntry.pack(
            AppearanceTextures(IMG_DEFAULT_AVATAR, mapOf(TextureIndex.TEX_HEAD_BAKED to Uuid(2000, 8))),
        )
        val params = VisualParams.encodeWeights(mapOf(33 to 0.5f, 664 to -0.65f))
        val attachment = UUID(4000, 1) to 38
        val out = Messages.avatarAppearance(
            agentId = agent, isTrial = true, textureEntry = te, visualParams = params,
            appearanceVersion = 1, cofVersion = 1234,
            hover = floatArrayOf(0f, 0f, 0.3f), attachments = listOf(attachment),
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
        assertEquals(Uuid(2000, 8), decoded.baked(BakedTexture.BAKED_HEAD))
    }

    @Test fun avatarAppearanceWithoutHoverWritesAnEmptyHoverBlock() {
        val out = Messages.avatarAppearance(
            agentId = agent, isTrial = false, textureEntry = ByteArray(0),
            visualParams = List(253) { 0 }, appearanceVersion = 1, cofVersion = -1,
            hover = null, attachments = emptyList(),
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
        assertEquals(Uuid(5000, 8), outbound.texture(TextureIndex.TEX_HEAD_BAKED))
        assertEquals(Uuid(5000, 44), outbound.texture(TextureIndex.TEX_AUX3_BAKED))
        // And nothing but IMG_DEFAULT_AVATAR + baked exceptions is packed.
        val reparsed = AppearanceTextureEntry.parse(AppearanceTextureEntry.pack(outbound))
        assertEquals(IMG_DEFAULT_AVATAR, reparsed.texture(TextureIndex.TEX_LOWER_PANTS))
        assertEquals(Uuid(5000, 10), reparsed.texture(TextureIndex.TEX_LOWER_BAKED))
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

    private fun wearablesBody(serial: Int, entries: List<Triple<UUID, UUID, Int>>): ByteArray {
        val w = WireWriter().uuid(agent.toBase()).uuid(session.toBase()).u32(serial.toLong()).u8(entries.size)
        entries.forEach { (item, asset, type) -> w.uuid(item.toBase()).uuid(asset.toBase()).u8(type) }
        return w.toByteArray()
    }

    @Test fun agentWearablesUpdateParsesAndTheSerialGuardDropsStaleCopies() {
        val item = UUID(6000, 1); val asset = UUID(6000, 2)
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
        val older = Messages.parse(Msg.AgentWearablesUpdate, wearablesBody(4, emptyList())) as Incoming.AgentWearablesUpdate
        assertFalse(own.applyWearablesUpdate(older))
        val newer = Messages.parse(
            Msg.AgentWearablesUpdate,
            wearablesBody(6, listOf(Triple(item, asset, WearableType.PANTS.id))),
        ) as Incoming.AgentWearablesUpdate
        assertTrue(own.applyWearablesUpdate(newer))
        assertEquals(WearableType.PANTS.id, own.wearables.value.single().wearableType)
        val foreign = Incoming.AgentWearablesUpdate(other, 99, emptyList())
        assertFalse("another agent's update is not ours to apply", own.applyWearablesUpdate(foreign))
    }

    @Test fun agentIsNowWearingCarriesTheFullWornSet() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        val shirt = WearableEntry(UUID(6000, 1), UUID(6000, 2), WearableType.SHIRT.id)
        val pants = WearableEntry(UUID(6000, 3), UUID(6000, 4), WearableType.PANTS.id)
        own.setWearables(listOf(shirt, pants))
        val out = sent.single()
        assertEquals(Msg.AgentIsNowWearing, out.id)
        assertTrue(out.reliable)
        // AgentIsNowWearing has no parse arm (it is outbound-only): read the fields back directly.
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid().toJava())
        assertEquals(session, r.uuid().toJava())
        assertEquals(2, r.u8())
        assertEquals(shirt.itemId, r.uuid().toJava()); assertEquals(shirt.wearableType, r.u8())
        assertEquals(pants.itemId, r.uuid().toJava()); assertEquals(pants.wearableType, r.u8())
        assertEquals(0, r.remaining)
    }

    // ------------------------------------------------------------------
    // The COF handshake + the resync sender
    // ------------------------------------------------------------------

    @Test fun updateFromCOFSendsWearablesThenAppearanceAndRequestsTheBake() {
        val sent = mutableListOf<Outgoing>()
        val bakes = mutableListOf<Int>()
        val own = ownAppearance(sent, bakes)
        val shirt = WearableEntry(UUID(6000, 1), UUID(6000, 2), WearableType.SHIRT.id)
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
        assertEquals(agent, r.uuid().toJava())
        assertEquals(session, r.uuid().toJava())
        assertEquals(UUID(0, 0), r.uuid().toJava()) // TransactionID
        assertEquals("avatartexturesrequest", String(r.bin1(), Charsets.UTF_8))
        assertEquals(UUID(0, 0), r.uuid().toJava()) // Invoice
        assertEquals(1, r.u8())
        assertEquals(agent.toString(), String(r.bin1(), Charsets.UTF_8))
        assertEquals(0, r.remaining)
    }

    @Test fun aBakeExpectedMismatchFiresTheResyncHook() = runBlocking {
        val reply = HttpResponse(
            200,
            Llsd.toXml(mapOf("success" to false, "expected" to 99)).toByteArray(),
        )
        val http = FakeHttp { _, _ -> reply }
        var resyncs = 0
        val controller = BakeController(
            http, { mapOf("UpdateAvatarAppearance" to "https://sim.example/cap") }, { null },
            { resyncs++ },
        )
        val outcome = controller.requestBakeOnce(42)
        assertEquals(BakeOutcome.ExpectedMismatch(99), outcome)
        assertEquals(1, resyncs)
    }

    @Test fun disconnectResetsOutfitAndAppearanceState() {
        val sent = mutableListOf<Outgoing>()
        val own = ownAppearance(sent)
        own.updateAppearanceFromCOF(listOf(WearableEntry(UUID(6000, 1), UUID(6000, 2), 4)), 42)
        own.hoverHeight = 0.5f
        own.onDisconnected()
        assertEquals(-1, own.cofVersion)
        assertTrue(own.wearables.value.isEmpty())
        assertNull(own.wearablesSerial)
        assertEquals(0f, own.hoverHeight)
    }
}
