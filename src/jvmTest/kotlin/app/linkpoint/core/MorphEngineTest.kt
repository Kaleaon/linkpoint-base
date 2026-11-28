package app.linkpoint.core

import app.linkpoint.core.scene.AvatarBaseMesh
import app.linkpoint.core.scene.AvatarSex
import app.linkpoint.core.scene.MorphEngine
import app.linkpoint.core.scene.MorphMath
import app.linkpoint.core.scene.MorphTables
import app.linkpoint.core.scene.MorphTargetData
import app.linkpoint.core.scene.Vec2
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AV-7: table integrity against the official LAD (avatar-kit pin cc3888cf),
 * driver trapezoid vectors, and the viewer's differential morph apply math
 * (llpolymorph.cpp / llpolyskeletaldistortion.cpp) on synthetic meshes.
 */
class MorphEngineTest {

    private fun assertVec(expected: Vec3, actual: Vec3?, eps: Float = 1e-5f) {
        assertNotNull(actual)
        assertEquals(expected.x, actual!!.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }

    // ---------- generated-table integrity (counts verified from the LAD) ----------

    @Test fun ladTableCounts() {
        assertEquals(83, MorphTables.SKELETON_PARAMS.size)
        assertEquals(255, MorphTables.MORPHS_BY_MESH.values.sumOf { it.size })
        assertEquals(47, MorphTables.MORPHS_BY_MESH.getValue("hairMesh").size)
        assertEquals(95, MorphTables.MORPHS_BY_MESH.getValue("headMesh").size)
        assertEquals(33, MorphTables.MORPHS_BY_MESH.getValue("eyelashMesh").size)
        assertEquals(33, MorphTables.MORPHS_BY_MESH.getValue("upperBodyMesh").size)
        assertEquals(26, MorphTables.MORPHS_BY_MESH.getValue("lowerBodyMesh").size)
        assertEquals(4, MorphTables.MORPHS_BY_MESH.getValue("eyeBallLeftMesh").size)
        assertEquals(4, MorphTables.MORPHS_BY_MESH.getValue("eyeBallRightMesh").size)
        assertEquals(13, MorphTables.MORPHS_BY_MESH.getValue("skirtMesh").size)
        assertEquals(164, MorphTables.DRIVERS.size)
        assertEquals(359, MorphTables.DRIVERS.sumOf { it.driven.size })
    }

    @Test fun noDrivenParamIsADriver() {
        val driverIds = MorphTables.DRIVERS.map { it.id }.toSet()
        for (driver in MorphTables.DRIVERS) {
            for (entry in driver.driven) {
                assertTrue("driven ${entry.drivenId} is itself a driver", entry.drivenId !in driverIds)
            }
        }
    }

    @Test fun popEyeChainRanges() {
        // The one range disagreement in the whole LAD: the head-of-chain copy
        // governs the wire (-1.3..1.3); the eyelash copy clamps wider locally.
        assertEquals(-1.3f to 1.3f, MorphTables.canonicalRange(664))
        val head = MorphTables.MORPHS_BY_MESH.getValue("headMesh").single { it.id == 664 }
        assertEquals(-1.3f, head.minWeight, 0f)
        assertEquals(1.3f, head.maxWeight, 0f)
        val lash = MorphTables.MORPHS_BY_MESH.getValue("eyelashMesh").single { it.id == 664 }
        assertEquals(-2.0f, lash.minWeight, 0f)
        assertEquals(2.0f, lash.maxWeight, 0f)
    }

    // ---------- driver cascade ----------

    @Test fun driverDefaultRangeIsLinearIdentity() {
        // Nose_Big_Out (2) drives 20002/30002 with parse-default trapezoids and
        // the driven canonical range equals the driver's: the map is identity.
        val resolved = MorphMath.resolveWeights(mapOf(2 to 0.85f))
        assertEquals(0.85f, resolved.getValue(20002), 1e-6f)
        assertEquals(0.85f, resolved.getValue(30002), 1e-6f)
        assertEquals(-0.8f, MorphMath.resolveWeights(mapOf(2 to -0.8f)).getValue(20002), 1e-6f)
        assertEquals(2.5f, MorphMath.resolveWeights(mapOf(2 to 2.5f)).getValue(20002), 1e-6f)
        // Driver weights clamp to the driver range first.
        assertEquals(2.5f, MorphMath.resolveWeights(mapOf(2 to 99f)).getValue(20002), 1e-6f)
    }

    @Test fun driverExplicitTrapezoid() {
        // "Hair Volume" (763, range 0..1) drives 761 over (0,0,0,0.5) and 180
        // over (0.5,1,1,1); both driven canonical ranges are 0..1.3.
        assertEquals(1.3f, MorphMath.resolveWeights(mapOf(763 to 0f)).getValue(761), 1e-6f)
        assertEquals(0.0f, MorphMath.resolveWeights(mapOf(763 to 0f)).getValue(180), 1e-6f)
        assertEquals(0.65f, MorphMath.resolveWeights(mapOf(763 to 0.25f)).getValue(761), 1e-6f)
        assertEquals(0.0f, MorphMath.resolveWeights(mapOf(763 to 0.25f)).getValue(180), 1e-6f)
        assertEquals(0.0f, MorphMath.resolveWeights(mapOf(763 to 0.75f)).getValue(761), 1e-6f)
        assertEquals(0.65f, MorphMath.resolveWeights(mapOf(763 to 0.75f)).getValue(180), 1e-6f)
        assertEquals(1.3f, MorphMath.resolveWeights(mapOf(763 to 1f)).getValue(180), 1e-6f)
    }

    @Test fun transmittedWeightsClampToWireRange() {
        // Param 80 ("male") is transmitted with range 0..1 in the AV-2 table.
        val resolved = MorphMath.resolveWeights(mapOf(80 to 7f))
        assertEquals(1.0f, resolved.getValue(80), 1e-6f)
        // Absent transmitted params resolve to their defaults.
        assertEquals(0.0f, resolved.getValue(2), 1e-6f)
    }

    // ---------- synthetic morph apply ----------

    /** Two-vertex hairMesh carrying only a synthetic "Hair_Big_Back" target (id 183, clothing morph, range -1..1, not driven). */
    private fun hairMeshFixture(): AvatarBaseMesh {
        val morph = MorphTargetData(
            name = "Hair_Big_Back",
            vertexIndices = intArrayOf(0),
            coords = arrayOf(Vec3(0.1f, 0f, 0f)),
            normals = arrayOf(Vec3(1f, 0f, 0f)),
            binormals = arrayOf(Vec3(0f, 1f, 0f)),
            texCoords = arrayOf(Vec2(0.01f, 0f)),
        )
        return AvatarBaseMesh(
            coords = arrayOf(Vec3(0f, 0f, 0f), Vec3(1f, 0f, 0f)),
            normals = arrayOf(Vec3(0f, 0f, 1f), Vec3(0f, 0f, 1f)),
            binormals = arrayOf(Vec3(1f, 0f, 0f), Vec3(1f, 0f, 0f)),
            texCoords = arrayOf(Vec2(0f, 0f), Vec2(1f, 1f)),
            detailTexCoords = null,
            weights = null,
            faces = intArrayOf(0, 1, 0),
            jointNames = emptyList(),
            morphs = mapOf("Hair_Big_Back" to morph),
            sharedVerts = emptyMap(),
            position = Vec3.ZERO,
            rotationAngles = Vec3.ZERO,
            rotationOrder = 0,
            scale = Vec3(1f, 1f, 1f),
        )
    }

    @Test fun morphApplyIsDifferential() {
        val engine = MorphEngine()
        engine.attachMesh("hairMesh", hairMeshFixture())
        engine.apply(mapOf(183 to 1.0f))
        assertVec(Vec3(0.1f, 0f, 0f), engine.coords("hairMesh")!![0])
        // Untouched vertex stays at base.
        assertVec(Vec3(1f, 0f, 0f), engine.coords("hairMesh")!![1])
        // Clothing morph: the same offset accumulates in the clothing weights.
        assertVec(Vec3(0.1f, 0f, 0f), engine.clothingWeights("hairMesh")!![0])
        // Tex coords accumulate raw.
        val uv = engine.texCoords("hairMesh")!![0]
        assertEquals(0.01f, uv.x, 1e-6f)
        // Lowering the weight moves the geometry back by the delta only.
        engine.apply(mapOf(183 to 0.3f))
        assertVec(Vec3(0.03f, 0f, 0f), engine.coords("hairMesh")!![0], 1e-6f)
        engine.apply(mapOf(183 to 0.0f))
        assertVec(Vec3(0f, 0f, 0f), engine.coords("hairMesh")!![0], 1e-6f)
    }

    @Test fun morphNormalUsesSoftenFactor() {
        val engine = MorphEngine()
        engine.attachMesh("hairMesh", hairMeshFixture())
        engine.apply(mapOf(183 to 1.0f))
        // scaledNormal = (0,0,1) + 0.65 * (1,0,0); the applied normal is its normalisation.
        val n = engine.normals("hairMesh")!![0]
        val len = kotlin.math.sqrt(0.65f * 0.65f + 1f)
        assertEquals(0.65f / len, n.x, 1e-5f)
        assertEquals(0f, n.y, 1e-6f)
        assertEquals(1f / len, n.z, 1e-5f)
        // The binormal stays unit length and perpendicular to the normal.
        val b = engine.binormals("hairMesh")!![0]
        assertEquals(1f, b.length(), 1e-5f)
        assertEquals(0f, b.dot(n), 1e-5f)
    }

    @Test fun morphWeightClampsToPerMeshRange() {
        val engine = MorphEngine()
        engine.attachMesh("hairMesh", hairMeshFixture())
        engine.apply(mapOf(183 to 99f))
        // Clamped to the hairMesh copy's max of 1.0, not beyond.
        assertVec(Vec3(0.1f, 0f, 0f), engine.coords("hairMesh")!![0], 1e-6f)
    }

    // ---------- volume morphs + sex rule ----------

    @Test fun volumeMorphMovesCollisionVolume() {
        val engine = MorphEngine()
        engine.apply(emptyMap()) // settle all defaults first
        val base = engine.volumeScale("HEAD")!!
        // Param 187 "Squash_Stretch_Head" carries a HEAD volume morph with
        // scale delta (-0.008,-0.006,0.015); it is driven by driver 647.
        engine.apply(mapOf(647 to 1.0f))
        assertVec(Vec3(base.x - 0.008f, base.y - 0.006f, base.z + 0.015f), engine.volumeScale("HEAD"), 1e-6f)
        engine.apply(mapOf(647 to 0.0f))
        assertVec(base, engine.volumeScale("HEAD"), 1e-6f)
    }

    @Test fun sexMismatchFallsBackToDefault() {
        // Param 626 "Big_Chest" is FEMALE with LEFT_PEC volume morphs (scale
        // +0.0273^3, pos +(0.038, 0.024, -0.016) at weight 1); it is driven by
        // driver 105 "Breast Size". A MALE avatar substitutes the param's
        // default (0), so the two engines differ by exactly the morph delta.
        val female = MorphEngine()
        female.apply(mapOf(105 to 1.0f), AvatarSex.FEMALE)
        val male = MorphEngine()
        male.apply(mapOf(105 to 1.0f), AvatarSex.MALE)
        val fs = female.volumeScale("LEFT_PEC")!!
        val ms = male.volumeScale("LEFT_PEC")!!
        assertVec(Vec3(ms.x + 0.0273f, ms.y + 0.0273f, ms.z + 0.0273f), fs, 1e-6f)
        val fp = female.volumePosition("LEFT_PEC")!!
        val mp = male.volumePosition("LEFT_PEC")!!
        assertVec(Vec3(mp.x + 0.038f, mp.y + 0.024f, mp.z - 0.016f), fp, 1e-6f)
    }

    // ---------- skeletal distortion ----------

    @Test fun skeletalDistortionViaDriver() {
        val engine = MorphEngine()
        engine.apply(emptyMap()) // settle defaults (several params deform mChest)
        val baseChest = engine.jointScale("mChest")!!
        val basePec = engine.volumeScale("LEFT_PEC")!!
        // Driver 80 "male" drives skeleton param 32 "Male_Skeleton" linearly;
        // its mChest scale deformation is (0.05,0.05,0.05).
        engine.apply(mapOf(80 to 1.0f))
        assertVec(Vec3(baseChest.x + 0.05f, baseChest.y + 0.05f, baseChest.z + 0.05f), engine.jointScale("mChest"), 1e-6f)
        // LEFT_PEC is parented to mChest and inherits scale: its registered
        // deformation is restScale (0.05,0.05,0.05) * (0.05,0.05,0.05).
        assertVec(Vec3(basePec.x + 0.0025f, basePec.y + 0.0025f, basePec.z + 0.0025f), engine.volumeScale("LEFT_PEC"), 1e-6f)
        // Returning the driver to 0 restores the settled pose.
        engine.apply(mapOf(80 to 0.0f))
        assertVec(baseChest, engine.jointScale("mChest"), 1e-6f)
        assertVec(basePec, engine.volumeScale("LEFT_PEC"), 1e-6f)
    }

    @Test fun skeletalOffsetsAndDefaults() {
        val engine = MorphEngine()
        engine.apply(emptyMap())
        val baseTail = engine.jointPosition("mTail1")!!
        // "Height" (33) carries an mTail1 position deformation of (-0.02,0,0).
        engine.apply(mapOf(33 to 1.0f))
        assertVec(Vec3(baseTail.x - 0.02f, baseTail.y, baseTail.z), engine.jointPosition("mTail1"), 1e-6f)

        // A fresh engine applies defaults on the first pass: "Shoulders" (36)
        // defaults to -0.5, moving mCollarLeft by -0.5 * (0, 0.02, 0) from
        // its rest position (-0.021, 0.085, 0.165).
        val fresh = MorphEngine()
        fresh.apply(emptyMap())
        assertVec(Vec3(-0.021f, 0.075f, 0.165f), fresh.jointPosition("mCollarLeft"), 1e-6f)
    }

    // ---------- masks ----------

    @Test fun generatedMaskSamplesLastComponent() {
        val mesh = hairMeshFixture()
        val data = mesh.morphData("Hair_Big_Back")!!
        // 2x2 RGBA texture; vertex 0 has UV (0,0) -> texel (0,0), alpha 128.
        val tex = byteArrayOf(
            10, 20, 30, 128.toByte(), 0, 0, 0, 255.toByte(),
            0, 0, 0, 255.toByte(), 0, 0, 0, 255.toByte(),
        )
        val mask = MorphEngine.generateMask(mesh, data, tex, 2, 2, 4, invert = false)
        assertEquals(128f / 255f, mask[0], 1e-6f)
        val inverted = MorphEngine.generateMask(mesh, data, tex, 2, 2, 4, invert = true)
        assertEquals(1f - 128f / 255f, inverted[0], 1e-6f)
        // No texture data: the viewer produces all-zero weights.
        val none = MorphEngine.generateMask(mesh, data, null, 2, 2, 4, invert = false)
        assertEquals(0f, none[0], 0f)
    }

    @Test fun maskScalesMorphContribution() {
        val engine = MorphEngine()
        val mesh = hairMeshFixture()
        engine.attachMesh("hairMesh", mesh)
        engine.setMorphMask("hairMesh", 183, floatArrayOf(0.5f), mapOf(183 to 1.0f))
        assertVec(Vec3(0.05f, 0f, 0f), engine.coords("hairMesh")!![0], 1e-6f)
        // Clearing the mask removes the masked contribution and re-applies unmasked.
        engine.setMorphMask("hairMesh", 183, null, mapOf(183 to 1.0f))
        assertVec(Vec3(0.1f, 0f, 0f), engine.coords("hairMesh")!![0], 1e-6f)
    }
}
