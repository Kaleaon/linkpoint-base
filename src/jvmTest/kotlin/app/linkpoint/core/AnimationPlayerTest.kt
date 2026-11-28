package app.linkpoint.core

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.scene.AnimationFetcher
import app.linkpoint.core.scene.AnimationPlayer
import app.linkpoint.core.scene.JointMotion
import app.linkpoint.core.scene.KeyframeAnimation
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.RotKey
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-5: the per-subject animation state machine (avatar kit vectors
 * B10 — the AvatarAnimation wire semantics) and the ViewerAsset
 * animation fetcher. The clock is fake and seconds-based, like the
 * player's; coroutine time is the runTest virtual clock.
 */
class AnimationPlayerTest {

    private val subject = UUID.randomUUID()
    private val animId = UUID.randomUUID()

    private fun anim(
        duration: Float = 4f,
        loop: Boolean = true,
        easeIn: Float = 0f,
        easeOut: Float = 0.5f,
        joints: List<JointMotion> = listOf(
            JointMotion("mPelvis", 0, listOf(RotKey(0f, Quat.IDENTITY)), emptyList()),
        ),
    ) = KeyframeAnimation(
        basePriority = 0, duration = duration, emoteName = "",
        loopIn = 0f, loopOut = duration, loop = loop,
        easeIn = easeIn, easeOut = easeOut, handPose = 0,
        joints = joints, constraints = emptyList(),
    )

    @Test fun signaledAnimationPlaysAfterLoad() = runTest {
        var now = 100.0
        val player = AnimationPlayer(loader = { anim() }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 1)))
        runCurrent()
        assertEquals(setOf(animId), player.playing(subject))
        assertTrue(player.pose(subject).containsKey("mPelvis"))
        assertTrue(player.isAnimating(subject))
    }

    @Test fun sameSequenceDoesNotRestart() = runTest {
        var now = 100.0
        // Two keys: identity at 0, 180-about-Z at 4; non-looping.
        val twoKeys = anim(
            loop = false,
            joints = listOf(
                JointMotion(
                    "mPelvis", 0,
                    listOf(RotKey(0f, Quat.IDENTITY), RotKey(4f, Quat(0f, 0f, 1f, 0f))),
                    emptyList(),
                ),
            ),
        )
        val player = AnimationPlayer(loader = { twoKeys }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 7)))
        runCurrent()
        now = 102.0
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 7))) // same seq: no restart
        runCurrent()
        now = 103.0
        // Elapsed 3 of 4: nlerp u = 0.75 -> z ~ 0.949. A restart at 102
        // would put elapsed at 1 (u = 0.25, z ~ 0.316).
        val z = player.pose(subject).getValue("mPelvis").rotation.z
        assertEquals(0.949f, z, 0.01f)
    }

    @Test fun changedSequenceRestarts() = runTest {
        var now = 100.0
        val twoKeys = anim(
            loop = false,
            joints = listOf(
                JointMotion(
                    "mPelvis", 0,
                    listOf(RotKey(0f, Quat.IDENTITY), RotKey(4f, Quat(0f, 0f, 1f, 0f))),
                    emptyList(),
                ),
            ),
        )
        val player = AnimationPlayer(loader = { twoKeys }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 7)))
        runCurrent()
        now = 102.0
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 8))) // seq change: restart
        runCurrent()
        now = 103.0
        val z = player.pose(subject).getValue("mPelvis").rotation.z
        assertEquals(0.316f, z, 0.01f)
    }

    @Test fun removedAnimationEasesOutThenDrops() = runTest {
        var now = 200.0
        val player = AnimationPlayer(loader = { anim(easeOut = 0.5f) }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 1)))
        runCurrent()
        assertEquals(setOf(animId), player.playing(subject))
        player.setAnimations(subject, emptyList()) // disappears: ease out, do not cut
        now = 200.2
        assertEquals(setOf(animId), player.playing(subject))
        assertTrue(player.pose(subject).containsKey("mPelvis"))
        now = 200.6 // past easeOut
        assertTrue(player.pose(subject).isEmpty())
        assertTrue(player.playing(subject).isEmpty())
    }

    @Test fun zeroUuidIsSkipped() = runTest {
        var now = 0.0
        var loaderCalls = 0
        val player = AnimationPlayer(loader = { loaderCalls++; anim() }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(UUID(0, 0), 1)))
        runCurrent()
        assertEquals(0, loaderCalls)
        assertTrue(player.playing(subject).isEmpty())
    }

    @Test fun failedLoadRetriesAfterThirtySecondsWhileWanted() = runTest {
        var now = 0.0
        var attempts = 0
        val player = AnimationPlayer(
            loader = { attempts++; if (attempts < 2) null else anim() },
            scope = this,
            clock = { now },
        )
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 3)))
        runCurrent()
        assertTrue(player.playing(subject).isEmpty())
        assertEquals(1, attempts)
        now = 31.0
        advanceTimeBy(30_200) // the retry timer fires
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(setOf(animId), player.playing(subject))
    }

    @Test fun removeAndClearDropSubjects() = runTest {
        var now = 0.0
        val player = AnimationPlayer(loader = { anim() }, scope = this, clock = { now })
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 1)))
        runCurrent()
        assertEquals(setOf(subject), player.subjects())
        player.remove(subject)
        assertTrue(player.subjects().isEmpty())
        player.setAnimations(subject, listOf(AnimationPlayer.Request(animId, 1)))
        runCurrent()
        player.clear()
        assertTrue(player.subjects().isEmpty())
        assertTrue(player.pose(subject).isEmpty())
    }

    // ------------------------------------------------------------------
    // AnimationFetcher over the ViewerAsset cap
    // ------------------------------------------------------------------

    private class FakeHttp(val handler: (String) -> HttpResponse) : Http {
        val urls = ArrayList<String>()
        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
            urls.add(url)
            return handler(url)
        }
        override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse =
            HttpResponse(405, ByteArray(0))
    }

    /** A minimal valid .anim: one joint, no keys, no constraints. */
    private fun minimalAnimBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun s32(v: Int) { for (s in 0..24 step 8) out.write((v ushr s) and 0xFF) }
        fun f32(v: Float) = s32(java.lang.Float.floatToIntBits(v))
        u16(1); u16(0)
        s32(0); f32(1f); out.write(0) // emote ""
        f32(0f); f32(1f); s32(1)
        f32(0f); f32(0f); s32(0)
        s32(1)
        out.write("mPelvis".toByteArray()); out.write(0)
        s32(0); s32(0); s32(0)
        s32(0)
        return out.toByteArray()
    }

    @Test fun fetcherDownloadsAndDecodesViaViewerAsset() = runTest {
        val http = FakeHttp { HttpResponse(200, minimalAnimBytes()) }
        val fetcher = AnimationFetcher(http, this, { "https://region.example/caps/viewer-asset" })
        val result = fetcher.request(animId)!!.await()
        assertTrue(result.isSuccess)
        assertEquals("mPelvis", result.getOrNull()!!.joints[0].name)
        assertEquals(1, http.urls.size)
        assertTrue(http.urls[0].contains("animatn_id=$animId"))
        // Cached: a second request joins the same download.
        fetcher.request(animId)!!.await()
        assertEquals(1, http.urls.size)
        assertNotNull(fetcher.peek(animId))
    }

    @Test fun fetcherReportsHttpFailure() = runTest {
        val http = FakeHttp { HttpResponse(404, ByteArray(0)) }
        val fetcher = AnimationFetcher(http, this, { "https://region.example/caps/viewer-asset" })
        val result = fetcher.request(animId)!!.await()
        assertTrue(result.isFailure)
        assertNotNull(fetcher.failure(animId))
    }
}
