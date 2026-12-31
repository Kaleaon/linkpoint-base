package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.ParticleEmitter
import app.linkpoint.core.scene.ParticleParams
import app.linkpoint.core.scene.ParticleScene
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for O(N) particle expiry compaction, scalar float kinematics,
 * direct sprite collection, and single-snapshot ParticleScene stepping.
 */
class ParticleOptimizationTest {
    private fun psParams(
        dataFlags: Long = 0,
        burstRate: Float = 0.1f,
        burstPartCount: Int = 1,
        partMaxAge: Float = 2f,
        accel: Vec3 = Vec3.ZERO,
    ) = ParticleParams(
        partFlags = 0,
        pattern = ParticleParams.PATTERN_DROP,
        maxAge = 0f,
        startAge = 0f,
        innerAngle = 0f,
        outerAngle = 0f,
        burstRate = burstRate,
        burstRadius = 0f,
        burstSpeedMin = 0f,
        burstSpeedMax = 0f,
        burstPartCount = burstPartCount,
        angularVelocity = Vec3.ZERO,
        partAcceleration = accel,
        textureId = Uuid.ZERO,
        targetId = Uuid.ZERO,
        dataFlags = dataFlags,
        partMaxAge = partMaxAge,
        startColor = floatArrayOf(1f, 1f, 1f, 1f),
        endColor = floatArrayOf(1f, 1f, 1f, 1f),
        startScaleX = 1f,
        startScaleY = 1f,
        endScaleX = 1f,
        endScaleY = 1f,
    )

    @Test
    fun synchronizedBurstExpiryOf8192ParticlesCompletesAndEmptiesEmitter() {
        val n = 8192
        val e =
            ParticleEmitter(
                psParams(
                    dataFlags = 0x400L,
                    burstRate = 10f,
                    burstPartCount = n,
                    partMaxAge = 1f,
                ),
                seed = 53,
                maxLive = n,
            )
        e.step(0.5f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(n, e.count)
        e.stopEmitting()
        e.step(1.0f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(0, e.count)
        assertTrue(e.sprites().isEmpty())
    }

    @Test
    fun partialExpiryPreservesChronologicalOrderForRibbonEmitters() {
        // Emit 10 bursts with alternating short (0.5s) and long (5.0s) lifetimes at increasing X.
        // When short-lived particles expire, surviving ribbon particles must stay in birth order.
        val e =
            ParticleEmitter(
                psParams(
                    dataFlags = 0x400L,
                    burstRate = 0.05f,
                    burstPartCount = 1,
                    partMaxAge = 5f,
                ),
                seed = 59,
                maxLive = 32,
            )
        val expectedSurvivingX = mutableListOf<Float>()
        for (i in 0 until 10) {
            val shortLived = (i % 2 == 1)
            e.params =
                psParams(
                    dataFlags = 0x400L,
                    burstRate = 0.05f,
                    burstPartCount = 1,
                    partMaxAge = if (shortLived) 0.5f else 5f,
                )
            val x = (i + 1).toFloat()
            e.step(0.06f, Vec3(x, 0f, 0f), Quat.IDENTITY)
            if (!shortLived) expectedSurvivingX += x
        }
        assertEquals(10, e.count)
        e.stopEmitting()
        // Advance past 0.5s so all odd-indexed bursts expire while even-indexed bursts survive.
        e.step(1.0f, Vec3.ZERO, Quat.IDENTITY)
        val surviving = e.sprites()
        assertEquals(expectedSurvivingX.size, surviving.size)
        for (i in surviving.indices) {
            assertTrue(surviving[i].ribbon)
            assertEquals("ribbon particle $i order", expectedSurvivingX[i], surviving[i].x, 1e-5f)
        }
    }

    @Test
    fun combinedScalarKinematicsMatchExpectedMath() {
        // Combine follow-source (0x10), wind (0x08), target-pos (0x40), bounce (0x04), and accel.
        val e =
            ParticleEmitter(
                psParams(
                    dataFlags = 0x004L or 0x008L or 0x010L or 0x040L,
                    accel = Vec3(0f, 0f, -20f),
                    partMaxAge = 10f,
                    burstRate = 10f,
                ),
                seed = 61,
            )
        val dt = 0.5f
        val origin = Vec3(1f, 2f, 10f)
        val target = Vec3(11f, 2f, 10f)
        e.step(dt, origin, Quat.IDENTITY, target) { Vec3(0f, 10f, 0f) }
        val s = e.sprites().single()
        // Wind: k = 0.05 -> vy = 0.5. Target-pos: remaining=10, s=(0.5/10)*5=0.25,
        // dx=1.0 -> vx=0.25, vy=0.5*0.75=0.375.
        // Integration: px = 1 + 0.25*0.5 = 1.125, py = 2 + 0.375*0.5 = 2.1875,
        // pz = 10 + 0.5*(-20)*0.25 = 7.5, vz = -10.
        // Bounce across origin.z=10: dz = -2.5 -> pz = 7.5 - 2*(-2.5) = 12.5,
        // vz = -10 * -0.75 = 7.5.
        assertEquals(1.125f, s.x, 1e-5f)
        assertEquals(2.1875f, s.y, 1e-5f)
        assertEquals(12.5f, s.z, 1e-5f)
        assertEquals(0.25f, s.vx, 1e-5f)
        assertEquals(0.375f, s.vy, 1e-5f)
        assertEquals(7.5f, s.vz, 1e-5f)
    }

    @Test
    fun sceneMultiSourceCapAndOrphanReconciliationAcrossFrames() {
        val scene = SceneStore()
        val block = Wire.particleBlock(burstPartCount = 4, partMaxAge = 1f)
        scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(ObjectSpec(10, position = Vec3(1f, 0f, 0f), particles = block)),
            ),
        )
        scene.process(
            Received(
                Msg.ObjectUpdate,
                ObjectPackets.full(ObjectSpec(20, position = Vec3(2f, 0f, 0f), particles = block)),
            ),
        )
        val ps = ParticleScene(maxParticles = 6)
        val first = ps.step(0.1f, scene)
        assertEquals(6, first.size)
        assertEquals(2, ps.sourceCount)
        assertEquals(setOf(10L, 20L), first.map { it.sourceId }.toSet())

        // Kill source 10; it should drain while source 20 keeps emitting.
        scene.process(Received(Msg.KillObject, WireWriter().u8(1).u32(10).toByteArray()))
        val draining = ps.step(0.2f, scene)
        assertEquals(6, draining.size)
        assertEquals(2, ps.sourceCount)

        // Advance past source 10's particle maxAge in steps < partMaxAge so source 10
        // drains while source 20 stays live.
        ps.step(0.6f, scene)
        val afterDrain = ps.step(0.6f, scene)
        assertEquals(1, ps.sourceCount)
        assertTrue(afterDrain.isNotEmpty())
        assertTrue(afterDrain.all { it.sourceId == 20L })
    }
}
