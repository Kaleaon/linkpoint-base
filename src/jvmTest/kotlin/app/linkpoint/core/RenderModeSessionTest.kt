package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.mock.FaceSpec
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.net.AppearanceDataBlock
import app.linkpoint.core.net.Caps
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.render.AvatarRenderInfoClient
import app.linkpoint.core.render.AvatarRenderInfoLoop
import app.linkpoint.core.render.RenderDecision
import app.linkpoint.core.render.RenderExceptions
import app.linkpoint.core.render.RenderInfoEntry
import app.linkpoint.core.render.RenderInfoGetResult
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.render.VisualMuteSettings
import app.linkpoint.core.scene.AppearanceTextureEntry
import app.linkpoint.core.scene.AppearanceTextures
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-57 at the session level (no login harness — the stores are driven
 * directly, which is all the render surface needs): the complexity
 * gatherer over real ObjectUpdates + a real appearance record, the
 * render-mode verbs, the ART feed, the exceptions file, and the
 * AvatarRenderInfo loop's timers (virtual time).
 */
class RenderModeSessionTest {
    private val agent = Uuid(11L, 22L)
    private val attachId = Uuid(33L, 44L)
    private val hudId = Uuid(55L, 66L)
    private val tex = Uuid(77L, 88L)
    private val capUrl = "https://example.invalid/cap/avatar-render-info"

    private fun session(): ViewerSession {
        val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
        return ViewerSession(http, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
    }

    /** An appearance record with all 11 baked slots defined and a skirt local texture. */
    private fun appearanceTe(): ByteArray {
        val ids = MutableList(45) { Uuid.ZERO }
        for (index in listOf(8, 9, 10, 11, 19, 20, 40, 41, 42, 43, 44)) ids[index] = Uuid(index.toLong(), 1L)
        ids[18] = Uuid(18L, 1L) // TEX_SKIRT: a skirt wearable is worn.
        return AppearanceTextureEntry.pack(AppearanceTextures.fromFaceList(ids))
    }

    private fun seedScene(s: ViewerSession) {
        s.scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(100, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 25f)),
                ),
            ),
        )
        val te = Wire.textureEntry(FaceSpec(textureId = tex))
        s.scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(
                        101,
                        fullId = attachId,
                        parent = 100,
                        state = 6,
                        position = Vec3(0f, 0f, 0f),
                        textureEntry = te,
                    ),
                ),
            ),
        )
        s.scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(ObjectSpec(102, parent = 101, position = Vec3(0f, 0f, 0f), textureEntry = te)),
            ),
        )
        s.scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(
                        103,
                        fullId = hudId,
                        parent = 100,
                        state = 31,
                        position = Vec3(0f, 0f, 0f),
                        textureEntry = te,
                    ),
                ),
            ),
        )
        s.appearances.apply(
            Incoming.AvatarAppearance(
                agent,
                false,
                appearanceTe(),
                listOf(0, 0),
                listOf(AppearanceDataBlock(1, 0, 0L)),
                emptyList(),
                listOf(attachId to 6, hudId to 31),
            ),
        )
    }

    @Test
    fun recomputeGathersBodyPartsAttachmentsAndHud() {
        val s = session()
        seedScene(s)
        s.recomputeAvatarComplexity()
        // Body parts 11 x 200 = 2200; world attachment 20 + 256 (one
        // 256x256 texture, priced once for root + child) + 20 = 296;
        // HUD excluded from the total. Total 2496.
        assertEquals(2496L, s.complexityFor(agent))
        assertEquals(2496L, s.avatarComplexity.value[agent])
    }

    @Test
    fun decisionVerbsFollowSettingsAndFeed() {
        val s = session()
        seedScene(s)
        s.recomputeAvatarComplexity()
        assertEquals(RenderDecision.FULL, s.renderDecisionFor(agent, 1))
        s.setRenderSettings(RenderSettings.DEFAULT.copy(maxComplexity = 100))
        assertEquals(RenderDecision.SILHOUETTE, s.renderDecisionFor(agent, 1))
        s.setRenderSettings(RenderSettings.DEFAULT)
        assertEquals(RenderDecision.FULL, s.renderDecisionFor(agent, 1))
        s.setAvatarRenderTime(agent, 5.0f)
        assertEquals(RenderDecision.SILHOUETTE, s.renderDecisionFor(agent, 1))
        s.setAvatarRenderTime(agent, null)
        assertEquals(RenderDecision.FULL, s.renderDecisionFor(agent, 1))
        s.setAvatarRenderSetting(agent, VisualMuteSettings.DO_NOT_RENDER)
        assertEquals(RenderDecision.SILHOUETTE, s.renderDecisionFor(agent, 1))
        s.clearAvatarRenderSetting(agent)
        assertEquals(RenderDecision.FULL, s.renderDecisionFor(agent, 1))
    }

    @Test
    fun exceptionsFileRoundTripsThroughSession() {
        val s = session()
        s.setAvatarRenderSetting(agent, VisualMuteSettings.ALWAYS_RENDER)
        val text = s.renderExceptionsText()
        assertTrue(text.startsWith("# linkpoint-render-exceptions v1"))
        s.clearAvatarRenderSetting(agent)
        assertEquals(RenderExceptions.EMPTY, s.renderExceptions.value)
        s.loadRenderExceptions(text)
        assertEquals(VisualMuteSettings.ALWAYS_RENDER, s.renderExceptions.value.settingFor(agent))
        assertEquals(RenderDecision.FULL, s.renderDecisionFor(agent, 1))
    }

    @Test
    fun renderInfoEntriesShape() {
        val s = session()
        seedScene(s)
        s.recomputeAvatarComplexity()
        val entries = s.renderInfoEntries()
        assertEquals(1, entries.size)
        assertEquals(agent, entries.single().agentId)
        assertEquals(2496L, entries.single().weight)
        assertEquals(false, entries.single().tooComplex)
        s.setRenderSettings(RenderSettings.DEFAULT.copy(maxComplexity = 100))
        assertEquals(true, s.renderInfoEntries().single().tooComplex)
    }

    @Test
    fun renderInfoLoopDrivesGetAndPostOnTimers() =
        runTest {
            val http =
                FakeHttp { _, body ->
                    if (body.isEmpty()) {
                        HttpResponse(
                            200,
                            Llsd
                                .toXml(
                                    mapOf<String, Any?>(
                                        "agents" to mapOf(agent.toString() to mapOf("weight" to 100)),
                                        "reportinglimit" to 5,
                                        "overlimit" to 1,
                                    ),
                                ).encodeToByteArray(),
                        )
                    } else {
                        HttpResponse(200, ByteArray(0))
                    }
                }
            val client = AvatarRenderInfoClient(http, capUrl)
            val reports = ArrayList<RenderInfoGetResult>()
            val loop = AvatarRenderInfoLoop(client, { listOf(RenderInfoEntry(agent, 100, false)) }, reports::add)
            loop.start(backgroundScope)
            // 63 s, not exactly 62: the second POST's deadline is exactly
            // t=62_000 (60 + 2 x 1 avatar) and a task scheduled exactly on
            // the advance boundary does not run; one second past it the
            // POST has fired and the next GET (t=75) has not.
            testScheduler.advanceTimeBy(63_000)
            val gets = http.requests.count { it.second.isEmpty() }
            val posts = http.requests.count { it.second.isNotEmpty() }
            // GETs at t=0,15,30,45,60 (5); POSTs at t=0 and t=62 (60 + 2*1) (2).
            assertEquals(5, gets)
            assertEquals(2, posts)
            assertEquals(5, reports.size)
            assertEquals(100, reports.first().reported[agent])
            assertEquals(5, reports.first().reportingLimit)
            loop.stop()
        }

    @Test
    fun capsWantedListsAvatarRenderInfo() {
        assertTrue(Caps.WANTED.contains("AvatarRenderInfo"))
        assertTrue(Caps.WANTED.contains("DeclineFriendship"))
        assertTrue(Caps.WANTED.contains("UpdateGestureAgentInventory"))
        // U-62 added SpatialVoiceModerationRequest to the wanted caps.
        // U-63 adds UpdateAgentLanguage to the wanted caps.
        // s1352 added UpdateNotecardAgentInventory to the wanted caps.
        // Offline friendship capability support adds DeclineFriendship.
        // Gesture upload support adds UpdateGestureAgentInventory.
        assertEquals(32, Caps.WANTED.size)
    }
}
