package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.*
import kotlin.math.PI
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/**
 * U-27: the particle wire forms against the official viewer's
 * llpartdata layout, and the emitter/scene simulation against
 * LLViewerPartSourceScript + LLViewerPartGroup::updateParticles.
 */
class ParticleTest {

    // ---- fixtures -------------------------------------------------------------------------------

    private fun psParams(
        pattern: Int = ParticleParams.PATTERN_DROP,
        partFlags: Long = 0, dataFlags: Long = 0,
        burstRate: Float = 0.1f, burstPartCount: Int = 1, burstRadius: Float = 0f,
        speedMin: Float = 0f, speedMax: Float = 0f,
        inner: Float = 0f, outer: Float = 0f,
        accel: Vec3 = Vec3.ZERO, angVel: Vec3 = Vec3.ZERO,
        maxAge: Float = 0f, startAge: Float = 0f, partMaxAge: Float = 10f,
        startColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f), endColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
        startGlow: Float = 0f, endGlow: Float = 0f,
        texture: Uuid = Uuid.ZERO, target: Uuid = Uuid.ZERO,
        blendSrc: Int = ParticleParams.BLEND_SOURCE_ALPHA, blendDst: Int = ParticleParams.BLEND_ONE_MINUS_SOURCE_ALPHA,
    ) = ParticleParams(
        partFlags, pattern, maxAge, startAge, inner, outer, burstRate, burstRadius, speedMin, speedMax,
        burstPartCount, angVel, accel, texture, target, dataFlags, partMaxAge, startColor, endColor,
        0.1f, 0.1f, 0.1f, 0.1f, startGlow, endGlow, 1, blendSrc, blendDst,
    )

    /** An extended-form block (syssize + system + partsize + data + [trailing]) built byte by byte. */
    private fun extendedBlock(
        sysSize: Int = 68, partSize: Int = 22, dataFlags: Long = 0x30003L,
        trailing: ByteArray = byteArrayOf(128.toByte(), 255.toByte(), 3, 5),
    ): ByteArray {
        val w = WireWriter()
        w.s32(sysSize).u32(7).u32(2).u8(ParticleParams.PATTERN_ANGLE_CONE)
        w.u16(0).u16(0).u8(0).u8(0)
        w.u16(26).u16(0).u16(256).u16(512).u8(3)
        repeat(3) { w.u16(256 * 128) }
        repeat(3) { w.u16(256 * 128) }
        w.uuid(Uuid(3, 4)).uuid(Uuid.ZERO)
        w.s32(partSize).u32(dataFlags).u16(512)
        w.bytes(byteArrayOf(-1, 0, 0, -1)).bytes(byteArrayOf(0, 0, -1, 0))
        w.u8(32).u8(32).u8(64).u8(64)
        w.bytes(trailing)
        return w.toByteArray()
    }

    /** A one-object ObjectUpdateCompressed body carrying the given particle forms. */
    private fun compressedBody(legacyPs: ByteArray?, psNew: ByteArray?): ByteArray {
        var flags = 0L
        if (legacyPs != null) flags = flags or 0x08
        if (psNew != null) flags = flags or 0x400
        val d = WireWriter()
        d.uuid(Uuid(5, 77)).u32(77).u8(9).u8(0).u32(0).u8(0).u8(0)
        d.vec3(1f, 1f, 1f).vec3(10f, 20f, 30f).vec3(0f, 0f, 0f)
        d.u32(flags).uuid(Uuid.ZERO)
        if (legacyPs != null) d.bytes(legacyPs)
        d.u8(0) // extra params: none
        d.u8(0x10).u16(0).u16(0).u8(0).u8(0)
        repeat(7) { d.u8(0) }
        d.u8(0).u8(0).u8(1).u16(0).u16(0).u16(0)
        d.u32(0) // empty texture entry
        if (psNew != null) d.bytes(psNew)
        return WireWriter().u64(0).u16(0).u8(1).u32(flags).bin2(d.toByteArray()).toByteArray()
    }

    // ---- wire: extended form ----------------------------------------------------------------------

    @Test fun extendedBlockDecodesGlowAndBlend() {
        val p = ParticleParams.parse(extendedBlock())!!
        assertEquals(98, extendedBlock().size)
        assertEquals(7L, p.crc); assertFalse(p.isNull)
        assertTrue(p.useNewAngle); assertFalse(p.objectRelative)
        assertEquals(ParticleParams.PATTERN_ANGLE_CONE, p.pattern)
        assertEquals(3, p.burstPartCount); assertEquals(2f, p.partMaxAge, 1e-4f)
        assertEquals(Uuid(3, 4), p.textureId)
        assertTrue(p.interpColor && p.interpScale && p.hasGlowData && p.hasBlendData)
        assertEquals(128f / 255f, p.startGlow, 1e-4f); assertEquals(1f, p.endGlow, 1e-4f)
        assertEquals(3, p.blendFuncSource); assertEquals(5, p.blendFuncDest)
    }

    @Test fun extendedGlowOnlyLeavesBlendAtDefaults() {
        val p = ParticleParams.parse(extendedBlock(partSize = 20, dataFlags = 0x10003L, trailing = byteArrayOf(64, 192.toByte())))!!
        assertEquals(64f / 255f, p.startGlow, 1e-4f); assertEquals(192f / 255f, p.endGlow, 1e-4f)
        assertEquals(ParticleParams.BLEND_SOURCE_ALPHA, p.blendFuncSource)
        assertEquals(ParticleParams.BLEND_ONE_MINUS_SOURCE_ALPHA, p.blendFuncDest)
    }

    @Test fun extendedRejectsLeftoverPartBytes() {
        // partSize promises 20 but neither glow nor blend flags account for the extra 2.
        assertNull(ParticleParams.parse(extendedBlock(partSize = 20, dataFlags = 0x3L, trailing = byteArrayOf(9, 9))))
    }

    @Test fun extendedRejectsBadSystemSize() {
        assertNull(ParticleParams.parse(extendedBlock(sysSize = 64)))
    }

    @Test fun extendedRejectsGlowFlagWithoutRoom() {
        // DATA_GLOW set but partSize covers only the 18 legacy bytes.
        assertNull(ParticleParams.parse(extendedBlock(partSize = 18, dataFlags = 0x10003L, trailing = byteArrayOf())))
    }

    // ---- wire: null system + pack -----------------------------------------------------------------

    @Test fun crcZeroParsesButIsNullAndDecodersDropIt() {
        val block = Wire.particleBlock()
        val zeroed = block.copyOf().also { for (i in 0 until 4) it[i] = 0 }
        val p = ParticleParams.parse(zeroed)!!
        assertTrue(p.isNull)
        val spec = ObjectSpec(77, position = Vec3(10f, 20f, 30f), particles = zeroed)
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(spec)).single() as ObjectChange.Full).obj
        assertNull(o.particles)
        val live = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(77, position = Vec3(10f, 20f, 30f), particles = block))).single() as ObjectChange.Full).obj
        assertNotNull(live.particles)
    }

    @Test fun packRepacksTheLegacyBlockByteForByte() {
        val block = Wire.particleBlock()
        assertEquals(86, block.size)
        val p = ParticleParams.parse(block)!!
        assertTrue(p.pack().contentEquals(block))
        assertEquals(p, ParticleParams.parse(p.pack()))
    }

    @Test fun packRepacksTheExtendedBlockByteForByte() {
        val block = extendedBlock()
        val p = ParticleParams.parse(block)!!
        assertTrue(p.pack().contentEquals(block))
        assertEquals(p, ParticleParams.parse(p.pack()))
    }

    // ---- wire: compressed updates -------------------------------------------------------------------

    @Test fun compressedNewFormDecodes() {
        val o = (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, compressedBody(null, extendedBlock())).single() as ObjectChange.Full).obj
        val p = o.particles!!
        assertEquals(128f / 255f, p.startGlow, 1e-4f)
        assertEquals(3, p.blendFuncSource); assertEquals(5, p.blendFuncDest)
        assertEquals(Uuid(3, 4), p.textureId)
    }

    @Test fun compressedNewFormWithBadSystemSizeKeepsLegacy() {
        // F261.3 (audit secondary): the viewer rejects any sysSize != 68,
        // so a malformed new form must never overwrite the legacy system.
        val body = compressedBody(Wire.particleBlock(), extendedBlock(sysSize = 64))
        val p = (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, body).single() as ObjectChange.Full).obj.particles!!
        assertFalse(p.hasGlowData)
        assertEquals(ParticleParams.BLEND_SOURCE_ALPHA, p.blendFuncSource)
    }

    @Test fun compressedNewFormReplacesLegacy() {
        val body = compressedBody(Wire.particleBlock(), extendedBlock())
        val p = (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, body).single() as ObjectChange.Full).obj.particles!!
        assertEquals(Uuid(3, 4), p.textureId) // the extended block's texture, not the legacy block's
        assertTrue(p.hasGlowData)
    }

    // ---- emitter ------------------------------------------------------------------------------------

    @Test fun dropEmitsAtTheSourceWithNoVelocityOnTheFirstStep() {
        val e = ParticleEmitter(psParams(burstPartCount = 4, burstRate = 0.5f), seed = 7)
        e.step(0.1f, Vec3(1f, 2f, 3f), Quat.IDENTITY)
        assertEquals(4, e.count)
        for (s in e.sprites()) {
            assertEquals(1f, s.x, 1e-6f); assertEquals(2f, s.y, 1e-6f); assertEquals(3f, s.z, 1e-6f)
            assertEquals(0f, s.vx, 1e-6f); assertEquals(0f, s.vy, 1e-6f); assertEquals(0f, s.vz, 1e-6f)
        }
    }

    @Test fun explodeSpeedsAndOffsetsStayInRange() {
        val e = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_EXPLODE, burstPartCount = 40, burstRadius = 2f, speedMin = 1f, speedMax = 2f), seed = 3)
        e.step(0.01f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(40, e.count)
        for (s in e.sprites()) {
            val speed = kotlin.math.sqrt(s.vx * s.vx + s.vy * s.vy + s.vz * s.vz)
            assertTrue("speed $speed", speed in 0.99f..2.01f)
            val off = kotlin.math.sqrt(s.x * s.x + s.y * s.y + s.z * s.z)
            assertTrue("offset $off", off <= 2.03f)
        }
    }

    @Test fun sourceExhaustsButParticlesLiveOutTheirOwnAges() {
        val e = ParticleEmitter(psParams(burstPartCount = 1, burstRate = 0.1f, maxAge = 1f, startAge = 0.5f, partMaxAge = 2f), seed = 5)
        e.step(0.3f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(3, e.count); assertFalse(e.exhausted) // F32 burst arithmetic: 0.3 s at a 0.1 rate bursts three times
        e.step(0.3f, Vec3.ZERO, Quat.IDENTITY)
        assertTrue(e.exhausted); assertEquals(3, e.count) // no new bursts; the particles are 0.6 old of 2
        e.step(2f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(0, e.count)
    }

    @Test fun deprecatedAngleAddsTheOuterTiltNewAngleOmits() {
        val halfPi = (PI / 2).toFloat()
        val fresh = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_ANGLE, partFlags = 0x02, inner = halfPi, outer = halfPi, speedMin = 1f, speedMax = 1f), seed = 11)
        fresh.step(0.05f, Vec3.ZERO, Quat.IDENTITY)
        val a = fresh.sprites().single()
        assertTrue("new angle: |vz|=${a.vz}", abs(a.vz) < 1e-5f); assertEquals(1f, abs(a.vy), 1e-5f)
        val old = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_ANGLE, partFlags = 0, inner = halfPi, outer = halfPi, speedMin = 1f, speedMax = 1f), seed = 11)
        old.step(0.05f, Vec3.ZERO, Quat.IDENTITY)
        val b = old.sprites().single()
        assertTrue("deprecated: |vz|=${b.vz}", abs(b.vz) > 0.99f)
    }

    @Test fun angularVelocitySpinsTheEmissionFrame() {
        val halfPi = (PI / 2).toFloat()
        val still = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_ANGLE, partFlags = 0x02, inner = halfPi, outer = halfPi, speedMin = 1f, speedMax = 1f, burstPartCount = 4), seed = 13)
        still.step(0.25f, Vec3.ZERO, Quat.IDENTITY)
        assertTrue(still.sprites().all { it.vx == 0f })
        val spun = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_ANGLE, partFlags = 0x02, inner = halfPi, outer = halfPi, speedMin = 1f, speedMax = 1f, burstPartCount = 4, angVel = Vec3(0f, 0f, PI.toFloat())), seed = 13)
        spun.step(0.25f, Vec3.ZERO, Quat.IDENTITY)
        assertTrue(spun.sprites().any { abs(it.vx) > 0.1f })
    }

    @Test fun bounceMirrorsAcrossTheSourcePlaneAtThreeQuarterStrength() {
        val e = ParticleEmitter(psParams(dataFlags = 0x004, accel = Vec3(0f, 0f, -100f), partMaxAge = 100f, burstRate = 1f), seed = 17)
        e.step(0.5f, Vec3(0f, 0f, 10f), Quat.IDENTITY)
        val s = e.sprites().single()
        assertEquals(22.5f, s.z, 1e-4f)
        assertEquals(37.5f, s.vz, 1e-4f)
    }

    @Test fun windBlendsVelocityTowardTheSampledWind() {
        val e = ParticleEmitter(psParams(dataFlags = 0x008, burstRate = 1f), seed = 19)
        e.step(0.5f, Vec3.ZERO, Quat.IDENTITY) { Vec3(5f, 0f, 0f) }
        assertEquals(0.25f, e.sprites().single().vx, 1e-5f)
    }

    @Test fun followSrcParticlesKeepTheirOffsetFromTheSource() {
        val e = ParticleEmitter(psParams(pattern = ParticleParams.PATTERN_EXPLODE, dataFlags = 0x010, burstPartCount = 3, speedMin = 0f, speedMax = 0f), seed = 23)
        e.step(0.1f, Vec3(0f, 0f, 0f), Quat.IDENTITY)
        val before = e.sprites().map { Triple(it.x, it.y, it.z) }
        e.step(0.1f, Vec3(10f, 0f, 0f), Quat.IDENTITY)
        val after = e.sprites()
        assertEquals(before.size, after.size)
        for (i in before.indices) assertEquals(before[i].first + 10f, after[i].x, 1e-5f)
    }

    @Test fun targetLinearInterpolatesSourceToTargetByAge() {
        val e = ParticleEmitter(psParams(dataFlags = 0x080, partMaxAge = 2f, burstRate = 2f), seed = 29)
        e.step(1f, Vec3(0f, 0f, 0f), Quat.IDENTITY, Vec3(10f, 0f, 0f))
        val s = e.sprites().single()
        assertEquals(5f, s.x, 1e-4f); assertEquals(10f, s.vx, 1e-4f)
    }

    @Test fun targetPosSteersVelocityTowardTheTarget() {
        val e = ParticleEmitter(psParams(dataFlags = 0x040, partMaxAge = 10f, burstRate = 1f), seed = 31)
        e.step(0.5f, Vec3.ZERO, Quat.IDENTITY, Vec3(10f, 0f, 0f))
        assertEquals(0.25f, e.sprites().single().vx, 1e-5f)
    }

    @Test fun interpolationFollowsTheFlagsAndGlowAlwaysLerps() {
        val flags = ParticleEmitter(psParams(
            dataFlags = 0x001, partMaxAge = 2f,
            startColor = floatArrayOf(1f, 0f, 0f, 1f), endColor = floatArrayOf(0f, 0f, 1f, 0f),
            startGlow = 0f, endGlow = 1f,
        ), seed = 37)
        flags.step(1f, Vec3.ZERO, Quat.IDENTITY)
        val s = flags.sprites().first()
        assertEquals(0.5f, s.r, 1e-5f); assertEquals(0.5f, s.b, 1e-5f); assertEquals(0.5f, s.a, 1e-5f)
        assertEquals(0.5f, s.glow, 1e-5f)
        val plain = ParticleEmitter(psParams(
            partMaxAge = 2f,
            startColor = floatArrayOf(1f, 0f, 0f, 1f), endColor = floatArrayOf(0f, 0f, 1f, 0f),
        ), seed = 37)
        plain.step(1f, Vec3.ZERO, Quat.IDENTITY)
        val t = plain.sprites().first()
        assertEquals(1f, t.r, 1e-5f); assertEquals(0f, t.b, 1e-5f); assertEquals(1f, t.a, 1e-5f)
    }

    @Test fun spritesCarryTextureBlendAndRibbonFromTheirBirthSystem() {
        val e = ParticleEmitter(psParams(dataFlags = 0x400, texture = Uuid(9, 9), blendSrc = 3, blendDst = 5), seed = 41)
        e.step(0.1f, Vec3.ZERO, Quat.IDENTITY)
        val s = e.sprites().single()
        assertEquals(Uuid(9, 9), s.textureId)
        assertEquals(3, s.blendFuncSource); assertEquals(5, s.blendFuncDest)
        assertTrue(s.ribbon); assertFalse(s.emissive)
    }

    @Test fun coneEmptyAndUnknownPatternsEmitStationaryAtTheSource() {
        for (pattern in intArrayOf(ParticleParams.PATTERN_ANGLE_CONE_EMPTY, 0x20)) {
            val e = ParticleEmitter(psParams(pattern = pattern, speedMin = 1f, speedMax = 1f), seed = 43)
            e.step(0.1f, Vec3(4f, 5f, 6f), Quat.IDENTITY)
            val s = e.sprites().single()
            assertEquals(4f, s.x, 1e-6f); assertEquals(0f, s.vx, 1e-6f)
        }
    }

    @Test fun emitterHonoursItsLiveCap() {
        val e = ParticleEmitter(psParams(burstPartCount = 50), seed = 47, maxLive = 10)
        e.step(0.1f, Vec3.ZERO, Quat.IDENTITY)
        assertEquals(10, e.count)
    }

    // ---- scene ----------------------------------------------------------------------------------------

    @Test fun sceneStepsEmittersAndAKilledSourceDrains() {
        val scene = SceneStore()
        val block = Wire.particleBlock(burstPartCount = 4, partMaxAge = 3f)
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(9, position = Vec3(10f, 10f, 10f), particles = block))))
        val ps = ParticleScene()
        val first = ps.step(0.2f, scene)
        assertEquals(4, first.size)
        assertTrue(first.all { it.sourceId == 9L })
        assertEquals(1, ps.sourceCount)
        scene.process(Received(Msg.KillObject, WireWriter().u8(1).u32(9).toByteArray()))
        val draining = ps.step(0.2f, scene)
        assertEquals(4, draining.size) // the source is gone; its particles live out their ages
        val done = ps.step(3.5f, scene)
        assertEquals(0, done.size); assertEquals(0, ps.sourceCount)
    }

    @Test fun sceneParamsChangeKeepsBirthDataForParticlesInFlight() {
        val scene = SceneStore()
        val a = Wire.particleBlock(burstPartCount = 2, textureId = Uuid(1, 1))
        val b = Wire.particleBlock(burstPartCount = 2, textureId = Uuid(2, 2))
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(9, position = Vec3.ZERO, particles = a))))
        val ps = ParticleScene()
        ps.step(0.1f, scene)
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(9, position = Vec3.ZERO, particles = b))))
        val sprites = ps.step(0.21f, scene)
        assertEquals(setOf(Uuid(1, 1), Uuid(2, 2)), sprites.map { it.textureId }.toSet())
    }

    @Test fun sceneGlobalCapTruncatesTheFrame() {
        val scene = SceneStore()
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(9, position = Vec3.ZERO, particles = Wire.particleBlock(burstPartCount = 10)))))
        val ps = ParticleScene(maxParticles = 3)
        assertEquals(3, ps.step(0.1f, scene).size)
    }

    @Test fun synchronizedBurstExpiryOf8192ParticlesCompletesAndEmptiesEmitter() {
        val n = 8192
        val e = ParticleEmitter(
            psParams(pattern = ParticleParams.PATTERN_DROP, dataFlags = 0x400L, burstRate = 10f, burstPartCount = n, partMaxAge = 1f),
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

    @Test fun partialExpiryPreservesChronologicalOrderForRibbonEmitters() {
        // Emit 5 bursts with alternating short (0.5s) and long (5.0s) lifetimes at increasing X positions.
        // When the short-lived particles expire, surviving ribbon particles must stay in strict birth order.
        val e = ParticleEmitter(
            psParams(pattern = ParticleParams.PATTERN_DROP, dataFlags = 0x400L, burstRate = 0.05f, burstPartCount = 1, partMaxAge = 5f),
            seed = 59,
            maxLive = 32,
        )
        val expectedSurvivingX = mutableListOf<Float>()
        for (i in 0 until 10) {
            val shortLived = (i % 2 == 1)
            e.params = psParams(
                pattern = ParticleParams.PATTERN_DROP,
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

    @Test fun combinedScalarKinematicsMatchExpectedMath() {
        // Combine follow-source (0x10), wind (0x08), target-pos (0x40), bounce (0x04), and acceleration.
        val e = ParticleEmitter(
            psParams(
                pattern = ParticleParams.PATTERN_DROP,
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
        // Wind: k = 0.05 -> vy = 0.5. Target-pos: remaining=10, s=(0.5/10)*5=0.25, dx=1.0 -> vx=0.25, vy=0.5*0.75=0.375.
        // Integration: px = 1 + 0.25*0.5 = 1.125, py = 2 + 0.375*0.5 = 2.1875, pz = 10 + 0.5*(-20)*0.25 = 7.5.
        // vz = -10. Bounce across origin.z=10: dz = -2.5 -> pz = 7.5 - 2*(-2.5) = 12.5, vz = -10 * -0.75 = 7.5.
        assertEquals(1.125f, s.x, 1e-5f)
        assertEquals(2.1875f, s.y, 1e-5f)
        assertEquals(12.5f, s.z, 1e-5f)
        assertEquals(0.25f, s.vx, 1e-5f)
        assertEquals(0.375f, s.vy, 1e-5f)
        assertEquals(7.5f, s.vz, 1e-5f)
    }

    @Test fun sceneMultiSourceCapAndOrphanReconciliationAcrossFrames() {
        val scene = SceneStore()
        val block = Wire.particleBlock(burstPartCount = 4, partMaxAge = 1f)
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(10, position = Vec3(1f, 0f, 0f), particles = block))))
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(20, position = Vec3(2f, 0f, 0f), particles = block))))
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

        // Advance past source 10's particle maxAge in steps < partMaxAge so source 10 drains while source 20 stays live.
        ps.step(0.6f, scene)
        val afterDrain = ps.step(0.6f, scene)
        assertEquals(1, ps.sourceCount)
        assertTrue(afterDrain.isNotEmpty())
        assertTrue(afterDrain.all { it.sourceId == 20L })
    }
}
