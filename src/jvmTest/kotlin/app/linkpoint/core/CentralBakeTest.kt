package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.scene.BakeController
import app.linkpoint.core.scene.BakeOutcome
import app.linkpoint.core.scene.BakeReply
import app.linkpoint.core.scene.BakeRetryPolicy
import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.CentralBake
import app.linkpoint.core.scene.IMG_DEFAULT_AVATAR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * AV-4: the central-bake flow — the UpdateAvatarAppearance wire shape, the
 * COF guards, the not-baked-yet check and the retry policy — against a fake
 * HTTP layer, per the avatar-kit B5/B6 captures (official viewer
 * serverAppearanceUpdateCoro @ 26.5.1; LibreMetaverse mirrors it).
 */
class CentralBakeTest {
    private val capUrl = "https://sim.example/caps/UpdateAvatarAppearance"
    private val headBaked = Uuid(2000, 8)

    /** 45 positional textures; the four core baked slots real, everything else zero. */
    private fun bakedTextures(): List<Uuid> {
        val list = MutableList(45) { Uuid(0, 0) }
        for (i in listOf(8, 9, 10, 11)) list[i] = Uuid(2000, i.toLong())
        return list
    }

    private fun successReply(
        textures: List<Uuid>,
        cof: Int = 100,
        params: ByteArray = byteArrayOf(5, 6, 7),
    ): HttpResponse {
        // The LLSD writer carries the common Uuid, and since the seam #9 move so do the fixtures.
        val body =
            Llsd
                .toXml(
                    mapOf(
                        "success" to true,
                        "visual_params" to params,
                        "textures" to textures,
                        "cof_version" to cof,
                    ),
                ).toByteArray()
        return HttpResponse(200, body)
    }

    private fun http(vararg replies: HttpResponse): FakeHttp {
        val queue = ArrayDeque(replies.toList())
        return FakeHttp { _, _ -> if (queue.isEmpty()) HttpResponse(500, ByteArray(0)) else queue.removeFirst() }
    }

    private fun controller(
        http: FakeHttp,
        received: () -> Int? = { null },
        caps: Map<String, String> = mapOf("UpdateAvatarAppearance" to capUrl),
    ) = BakeController(http, { caps }, received)

    // ------------------------------------------------------------------
    // Wire
    // ------------------------------------------------------------------

    @Test fun theRequestIsExactlyTheCofVersion() =
        runBlocking {
            val http = http(successReply(bakedTextures()))
            val reply = CentralBake(http).requestBake(capUrl, 77)
            assertTrue(reply is BakeReply.Success)
            val body = Llsd.parseXml(http.requests.single().second).asLlsdMap()!!
            assertEquals(setOf("cof_version"), body.keys)
            assertEquals(77, body["cof_version"])
            assertEquals(capUrl, http.requests.single().first)
        }

    @Test fun aSuccessReplyParsesParamsTexturesAndCof() =
        runBlocking {
            val http = http(successReply(bakedTextures(), cof = 100, params = byteArrayOf(9, 8)))
            val reply = CentralBake(http).requestBake(capUrl, 100) as BakeReply.Success
            assertArrayEquals(byteArrayOf(9, 8), reply.visualParams)
            assertEquals(45, reply.textures.size)
            assertEquals(Uuid(2000, 8), reply.textures[8])
            assertEquals(100, reply.cofVersion)
            assertTrue(reply.hasServerBakes())
        }

    @Test fun aSuccessReplyWithDefaultBakedSlotsIsNotBakedYet() =
        runBlocking {
            val textures = bakedTextures().toMutableList()
            textures[9] = IMG_DEFAULT_AVATAR
            val reply =
                CentralBake(http(successReply(textures))).requestBake(capUrl, 100) as BakeReply.Success
            assertFalse(reply.hasServerBakes())
            // A short texture list (slots missing entirely) is also not baked.
            val short =
                CentralBake(http(successReply(listOf(Uuid(1, 1))))).requestBake(capUrl, 100) as BakeReply.Success
            assertFalse(short.hasServerBakes())
        }

    @Test fun failureRepliesClassify() =
        runBlocking {
            val mismatchBody = Llsd.toXml(mapOf("success" to false, "expected" to 105)).toByteArray()
            val mismatch = CentralBake(http(HttpResponse(200, mismatchBody))).requestBake(capUrl, 100)
            assertEquals(BakeReply.ExpectedMismatch(105), mismatch)
            val refusedBody = Llsd.toXml(mapOf("success" to false, "error" to "no outfit")).toByteArray()
            val refused = CentralBake(http(HttpResponse(200, refusedBody))).requestBake(capUrl, 100)
            assertEquals(BakeReply.Refused("no outfit"), refused)
            val httpError = CentralBake(http(HttpResponse(503, ByteArray(0)))).requestBake(capUrl, 100)
            assertTrue(httpError is BakeReply.Transport)
            val garbage = CentralBake(http(HttpResponse(200, "not llsd at all".toByteArray()))).requestBake(capUrl, 100)
            assertTrue(garbage is BakeReply.Transport)
        }

    // ------------------------------------------------------------------
    // Guards (B6)
    // ------------------------------------------------------------------

    @Test fun anUnknownCofVersionIsRefusedWithoutSending() =
        runBlocking {
            val http = http()
            assertEquals(BakeOutcome.UnknownCofVersion, controller(http).requestBakeOnce(-1))
            assertTrue(http.requests.isEmpty())
        }

    @Test fun aNonBakingRegionIsNotSupported() =
        runBlocking {
            val http = http()
            val c = controller(http)
            c.centralBakeVersion = 0
            assertEquals(BakeOutcome.NotSupported, c.requestBakeOnce(100))
            assertTrue(http.requests.isEmpty())
        }

    @Test fun aMissingCapabilitySendsNothing() =
        runBlocking {
            val http = http()
            assertEquals(BakeOutcome.NoCapability, controller(http, caps = emptyMap()).requestBakeOnce(100))
            assertTrue(http.requests.isEmpty())
        }

    @Test fun anAlreadyReceivedVersionIsSkippedAsCurrent() =
        runBlocking {
            val http = http()
            val c = controller(http, received = { 100 })
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBakeOnce(100))
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBakeOnce(99))
            assertTrue(http.requests.isEmpty())
        }

    @Test fun aCompletedBakeAdvancesTheReceivedWatermark() =
        runBlocking {
            val http = http(successReply(bakedTextures(), cof = 100))
            val c = controller(http)
            val outcome = c.requestBakeOnce(100)
            assertTrue(outcome is BakeOutcome.Baked)
            val baked = outcome as BakeOutcome.Baked
            assertEquals(100, baked.cofVersion)
            assertEquals(Uuid(2000, 8), baked.textures.baked(BakedTexture.BAKED_HEAD))
            assertEquals(outcome, c.lastOutcome.value)
            // The reply's version is now "received": the same version never re-sends.
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBakeOnce(100))
            assertEquals(1, http.requests.size)
        }

    @Test fun aFailedAttemptLeavesTheRequestedWatermark() =
        runBlocking {
            val refused = HttpResponse(200, Llsd.toXml(mapOf("success" to false, "error" to "no")).toByteArray())
            val http = http(refused, successReply(bakedTextures(), cof = 100))
            val c = controller(http)
            assertEquals(BakeOutcome.Failed("no", false), c.requestBakeOnce(100))
            // The viewer's dedup: the same version is not re-requested by another
            // single-shot call (the prior request is unconfirmed)…
            assertEquals(BakeOutcome.AlreadyRequested, c.requestBakeOnce(100))
            assertEquals(1, http.requests.size)
            // …and the watermark clears on disconnect, so the next session can bake.
            c.onDisconnected()
            assertTrue(c.requestBakeOnce(100) is BakeOutcome.Baked)
            assertEquals(2, http.requests.size)
        }

    @Test fun aNotBakedYetReplyDoesNotAdvanceTheReceivedWatermark() =
        runBlocking {
            val textures = bakedTextures().toMutableList()
            textures[8] = Uuid(0, 0)
            val http = http(successReply(textures, cof = 100), successReply(bakedTextures(), cof = 100))
            val c = controller(http)
            assertEquals(BakeOutcome.NotBakedYet(100), c.requestBakeOnce(100))
            // The retry loop re-sends (dedup does not apply inside requestBake)
            // and lands once the slots are real. First retry waits pow(2,1)-1 = 1 s.
            val outcome = c.requestBake(100)
            assertTrue(outcome is BakeOutcome.Baked)
            assertEquals(2, http.requests.size)
        }

    @Test fun anExpectedMismatchSurfacesTheExpectedVersionAndResync() =
        runBlocking {
            val mismatch = HttpResponse(200, Llsd.toXml(mapOf("success" to false, "expected" to 105)).toByteArray())
            val outcome = controller(http(mismatch)).requestBakeOnce(100)
            assertEquals(BakeOutcome.ExpectedMismatch(105, resyncRequired = true), outcome)
        }

    @Test fun forcedBakeBypassesAlreadyCurrentAndAlreadyRequestedGuards() =
        runBlocking {
            val refused = HttpResponse(200, Llsd.toXml(mapOf("success" to false, "error" to "temporary")).toByteArray())
            val http =
                http(
                    successReply(bakedTextures(), cof = 100),
                    refused,
                    successReply(bakedTextures(), cof = 100),
                )
            val c = controller(http, received = { 100 })
            // Normal non-forced bake still respects B6 AlreadyCurrent guard.
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBake(100, force = false))
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBakeOnce(100, force = false))
            assertTrue(http.requests.isEmpty())

            // Forced bake bypasses AlreadyCurrent and sends UpdateAvatarAppearance POST.
            val forced = c.requestBake(100, force = true)
            assertTrue(forced is BakeOutcome.Baked)
            assertEquals(1, http.requests.size)

            // After a failed single-shot attempt leaves lastRequestedCof, forced once bypasses AlreadyRequested.
            assertEquals(BakeOutcome.Failed("temporary", false), c.requestBakeOnce(100, force = true))
            assertEquals(BakeOutcome.AlreadyCurrent, c.requestBakeOnce(100, force = false))
            assertTrue(c.requestBakeOnce(100, force = true) is BakeOutcome.Baked)
            assertEquals(3, http.requests.size)
        }

    @Test fun forcedBakeStillEnforcesNonWatermarkGuards() =
        runBlocking {
            val http = http()
            assertEquals(BakeOutcome.UnknownCofVersion, controller(http).requestBake(-1, force = true))
            val nonBaking = controller(http)
            nonBaking.centralBakeVersion = 0
            assertEquals(BakeOutcome.NotSupported, nonBaking.requestBake(100, force = true))
            assertEquals(BakeOutcome.NoCapability, controller(http, caps = emptyMap()).requestBake(100, force = true))
            assertTrue(http.requests.isEmpty())
        }

    @Test fun forcedBakeStillSerializesInFlightRequests() =
        runBlocking {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val http =
                FakeHttp { _, _ ->
                    started.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    successReply(bakedTextures(), cof = 100)
                }
            val c = controller(http, received = { 100 })
            val first = async(Dispatchers.IO) { c.requestBake(100, force = true) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // Concurrent forced rebake must be refused as AlreadyRequested rather than overlapping POSTs.
            val second = c.requestBake(100, force = true)
            assertEquals(BakeOutcome.AlreadyRequested, second)
            release.countDown()
            assertTrue(first.await() is BakeOutcome.Baked)
            assertEquals(1, http.requests.size)
        }

    // ------------------------------------------------------------------
    // Appearance-service URLs + retry policy
    // ------------------------------------------------------------------

    @Test fun bakedTextureUrlsFollowTheViewerShape() {
        val c = controller(http())
        val agent = Uuid(3000, 1)
        assertNull(c.bakedTextureUrl(agent, "baked_head", headBaked))
        c.appearanceServiceUrl = "https://appearance.example/"
        assertEquals(
            "https://appearance.example/texture/$agent/baked_head/$headBaked",
            c.bakedTextureUrl(agent, "baked_head", headBaked),
        )
        c.appearanceServiceUrl = "https://appearance.example"
        assertEquals(
            "https://appearance.example/texture/$agent/baked_head/$headBaked",
            c.bakedTextureUrl(agent, "baked_head", headBaked),
        )
    }

    @Test fun theRetryPolicyIsTheViewerBackoff() {
        assertEquals(5, BakeRetryPolicy.MAX_BAKE_RETRIES)
        assertEquals(3, BakeRetryPolicy.MAX_TRANSPORT_FAILURES)
        assertEquals(1.0, BakeRetryPolicy.delaySeconds(1), 0.0)
        assertEquals(3.0, BakeRetryPolicy.delaySeconds(2), 0.0)
        assertEquals(7.0, BakeRetryPolicy.delaySeconds(3), 0.0)
        assertEquals(31.0, BakeRetryPolicy.delaySeconds(5), 0.0)
    }
}
