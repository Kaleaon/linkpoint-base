package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.GrassBladeTables
import app.linkpoint.core.scene.GrassGeometry
import app.linkpoint.core.scene.GrassScene
import app.linkpoint.core.scene.GrassSpeciesTable
import app.linkpoint.core.scene.ObjectChange
import app.linkpoint.core.scene.ObjectDecoder
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/**
 * Grass at LLVOGrass parity: the species table from the viewer's
 * grass.xml, the shared blade tables (the viewer's initClass
 * formulas), the geometry of LLVOGrass::getGeometry (including its
 * xf-for-y minus-corner quirk), the LOD count and its power-of-two
 * hysteresis from updateLOD, and the State byte that carries the
 * species through both object-update forms.
 */
class GrassTest {

    // ---- species table ----

    @Test fun speciesTableMatchesViewerGrassXml() {
        val expected = listOf(
            Triple(0, "Grass 0", "6c4727b8-ac79-ba44-3b81-f9aa887b47eb") to (1.35f to 1.35f),
            Triple(1, "Grass 1", "79504bf5-c3ec-0763-6563-d843de66d0a1") to (1.0f to 0.66f),
            Triple(2, "Grass 2", "6c4727b8-ac79-ba44-3b81-f9aa887b47eb") to (1.8f to 1.8f),
            Triple(3, "Grass 3", "99bd60a2-3250-efc9-2e39-2fbcadefbecc") to (1.0f to 1.0f),
            Triple(4, "Grass 4", "7a2b3a4a-53c2-53ac-5716-aac7d743c020") to (2.25f to 2.25f),
            Triple(5, "undergrowth_1", "8f458549-173b-23ff-d4ff-bfaa5ea2371b") to (2.0f to 2.0f),
        )
        assertEquals(expected.size, GrassSpeciesTable.all.size)
        for ((meta, sizes) in expected) {
            val s = GrassSpeciesTable.resolve(meta.first)
            assertEquals(meta.second, s.name)
            assertEquals(Uuid.parse(meta.third), s.textureId)
            assertEquals(sizes.first, s.bladeSizeX, 1e-6f)
            assertEquals(sizes.second, s.bladeSizeY, 1e-6f)
        }
        assertEquals(6, GrassSpeciesTable.maxSpecies)
    }

    @Test fun unknownSpeciesSubstitutesFirst() {
        assertTrue(GrassSpeciesTable.isDefined(5))
        assertFalse(GrassSpeciesTable.isDefined(6))
        assertEquals(0, GrassSpeciesTable.resolve(6).id)
        assertEquals(0, GrassSpeciesTable.resolve(99).id)
        assertEquals(0, GrassSpeciesTable.resolve(-1).id)
    }

    // ---- blade tables ----

    @Test fun bladeTablesAreFiniteAndInRange() {
        assertEquals(32, GrassBladeTables.MAX_BLADES)
        for (i in 0 until GrassBladeTables.MAX_BLADES) {
            assertTrue(GrassBladeTables.expX[i].isFinite() && GrassBladeTables.expY[i].isFinite())
            // Gaussian with SD 0.15: essentially everything within 5 SD.
            assertTrue(abs(GrassBladeTables.expX[i]) < 0.75f && abs(GrassBladeTables.expY[i]) < 0.75f)
            assertEquals(1f, GrassBladeTables.rotX[i] * GrassBladeTables.rotX[i] + GrassBladeTables.rotY[i] * GrassBladeTables.rotY[i], 1e-5f)
            assertTrue(GrassBladeTables.dzX[i] in 0f..0.0625f && GrassBladeTables.dzY[i] in 0f..0.0625f)
            assertTrue(GrassBladeTables.wMod[i] in 0.5f..1.5f)
        }
    }

    @Test fun bladeTablesGolden() {
        // Pinned from the fixed-seed roll (TABLE_SEED): guards the
        // viewer's draw order and formulas against silent drift.
        val goldExpX = floatArrayOf(-0.0024222955f, 0.008435959f, 0.06622014f, 0.08578892f)
        val goldExpY = floatArrayOf(-0.19234422f, -0.07592535f, 0.27406386f, -0.1636166f)
        val goldRotX = floatArrayOf(0.38526344f, 0.08372871f, 0.030248625f, 0.018090604f)
        val goldRotY = floatArrayOf(0.9228066f, 0.9964886f, 0.9995424f, -0.9998363f)
        val goldDzX = floatArrayOf(0.0034859367f, 0.011618916f, 0.0046355426f, 0.031697348f)
        val goldDzY = floatArrayOf(0.03569778f, 0.053563256f, 0.025529936f, 0.06069505f)
        val goldWMod = floatArrayOf(0.7062928f, 0.657037f, 0.70788974f, 0.787822f)
        for (i in 0 until 4) {
            assertEquals(goldExpX[i], GrassBladeTables.expX[i], 1e-6f)
            assertEquals(goldExpY[i], GrassBladeTables.expY[i], 1e-6f)
            assertEquals(goldRotX[i], GrassBladeTables.rotX[i], 1e-6f)
            assertEquals(goldRotY[i], GrassBladeTables.rotY[i], 1e-6f)
            assertEquals(goldDzX[i], GrassBladeTables.dzX[i], 1e-6f)
            assertEquals(goldDzY[i], GrassBladeTables.dzY[i], 1e-6f)
            assertEquals(goldWMod[i], GrassBladeTables.wMod[i], 1e-6f)
        }
    }

    // ---- LOD ----

    @Test fun bladeCountTargetFollowsViewerLod() {
        assertEquals(5, GrassGeometry.bladeCountTarget(5f, 5f, 25f))     // (25/25)*5
        assertEquals(5, GrassGeometry.bladeCountTarget(2f, 3f, 6f))      // (6/6)*5
        assertEquals(32, GrassGeometry.bladeCountTarget(10f, 10f, 10f))  // raw 50, capped
        assertEquals(32, GrassGeometry.bladeCountTarget(5f, 5f, 0f))     // at the camera
        assertEquals(1, GrassGeometry.bladeCountTarget(1f, 1f, 1000f))   // raw 0, floored
        assertEquals(1, GrassGeometry.bladeCountTarget(0f, 5f, 10f))     // zero footprint
    }

    @Test fun bladeCountSteppingHasViewerHysteresis() {
        assertEquals(4, GrassGeometry.stepBladeCount(32, 5))   // halves past the target: 32->16->8->4
        assertEquals(32, GrassGeometry.stepBladeCount(4, 20))  // doubles past the target: 4->8->16->32
        assertEquals(32, GrassGeometry.stepBladeCount(32, 17)) // inside the dead band: unchanged
        assertEquals(16, GrassGeometry.stepBladeCount(32, 16)) // exactly half: shrinks
        assertEquals(8, GrassGeometry.stepBladeCount(8, 5))    // dead band: unchanged
        assertEquals(2, GrassGeometry.stepBladeCount(2, 3))    // dead band: unchanged
        assertEquals(1, GrassGeometry.stepBladeCount(1, 1))
        assertEquals(32, GrassGeometry.stepBladeCount(32, 32))
    }

    // ---- geometry ----

    @Test fun generationFollowsViewerGeometry() {
        val species = GrassSpeciesTable.resolve(1) // blade 1.0 x 0.66
        val origin = Vec3(100f, 100f, 20f)
        val blades = GrassGeometry.generate(origin, Vec3(10f, 10f, 1f), species, { _, _ -> 20f }, 32)
        assertEquals(32, blades.size)
        val b = blades[0]
        val xf = GrassBladeTables.rotX[0] * 0.25f * 1.0f * GrassBladeTables.wMod[0]
        val yf = GrassBladeTables.rotY[0] * 0.25f * 1.0f * GrassBladeTables.wMod[0]
        assertEquals(100f + GrassBladeTables.expX[0] * 10f + xf, b.bottomPlus.x, 1e-4f)
        assertEquals(100f + GrassBladeTables.expY[0] * 10f + yf, b.bottomPlus.y, 1e-4f)
        assertEquals(20f, b.bottomPlus.z, 1e-6f)
        // Top = base + (dz, dz, 0.5 * bladeSizeY * wMod).
        assertEquals(b.bottomPlus.x + GrassBladeTables.dzX[0], b.topPlus.x, 1e-5f)
        assertEquals(b.bottomPlus.y + GrassBladeTables.dzY[0], b.topPlus.y, 1e-5f)
        assertEquals(20f + 0.5f * 0.66f * GrassBladeTables.wMod[0], b.topPlus.z, 1e-5f)
        // The minus corner: x subtracts xf — and so does y (the viewer's quirk).
        assertEquals(100f + GrassBladeTables.expX[0] * 10f - xf, b.bottomMinus.x, 1e-4f)
        assertEquals(100f + GrassBladeTables.expY[0] * 10f - xf, b.bottomMinus.y, 1e-4f)
        assertEquals(b.bottomMinus.x + GrassBladeTables.dzX[0], b.topMinus.x, 1e-5f)
        assertEquals(b.topPlus.z, b.topMinus.z, 1e-6f)
    }

    @Test fun generationRespectsCountAndTerrain() {
        val species = GrassSpeciesTable.resolve(0)
        val sloped = GrassGeometry.generate(Vec3.ZERO, Vec3(4f, 4f, 1f), species, { x, _ -> x }, 3)
        assertEquals(3, sloped.size)
        for (blade in sloped) {
            assertEquals(blade.bottomPlus.x, blade.bottomPlus.z, 1e-5f) // base z follows the slope heightAt(x)=x
            assertTrue(blade.topPlus.z > blade.bottomPlus.z)
        }
        assertTrue(GrassGeometry.generate(Vec3.ZERO, Vec3(4f, 4f, 1f), species, { _, _ -> 0f }, 0).isEmpty())
        assertEquals(32, GrassGeometry.generate(Vec3.ZERO, Vec3(4f, 4f, 1f), species, { _, _ -> 0f }, 100).size)
    }

    @Test fun normalsAreViewerShaped() {
        val species = GrassSpeciesTable.resolve(2)
        val blades = GrassGeometry.generate(Vec3(50f, 50f, 10f), Vec3(6f, 6f, 1f), species, { _, _ -> 10f }, 32)
        for (blade in blades) {
            assertEquals(1f, blade.normal.length(), 1e-5f)
            assertEquals(-blade.normal.x, blade.normalBack.x, 1e-6f)
            assertEquals(-blade.normal.y, blade.normalBack.y, 1e-6f)
            assertEquals(blade.normal.z, blade.normalBack.z, 1e-6f) // back normal keeps z (viewer re-negates it)
        }
    }

    // ---- wire: the State byte carries the species ----

    @Test fun fullUpdateCarriesGrassSpecies() {
        val spec = ObjectSpec(77, pcode = PCode.GRASS, state = 3, position = Vec3(10f, 20f, 30f), scale = Vec3(5f, 5f, 1f))
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(spec)).single() as ObjectChange.Full).obj
        assertTrue(o.isGrass)
        assertEquals(3, o.state)
    }

    @Test fun compressedUpdateCarriesGrassSpecies() {
        val spec = ObjectSpec(78, pcode = PCode.GRASS, state = 4, position = Vec3(10f, 20f, 30f), scale = Vec3(5f, 5f, 1f))
        val o = (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, ObjectPackets.compressed(spec)).single() as ObjectChange.Full).obj
        assertTrue(o.isGrass)
        assertEquals(4, o.state)
    }

    @Test fun stateDefaultsToZeroForOrdinaryObjects() {
        val spec = ObjectSpec(79, position = Vec3(1f, 2f, 3f))
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(spec)).single() as ObjectChange.Full).obj
        assertFalse(o.isGrass)
        assertEquals(0, o.state)
    }

    // ---- scene surface ----

    private fun grassScene(state: Int, localId: Long = 42): Pair<SceneStore, GrassScene> {
        val scene = SceneStore()
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId, pcode = PCode.GRASS, state = state, position = Vec3(30f, 30f, 20f), scale = Vec3(5f, 5f, 1f)))))
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(7, position = Vec3(1f, 1f, 1f))))) // an ordinary prim: not grass
        return scene to GrassScene()
    }

    @Test fun sceneBuildResolvesSpeciesAndBlades() {
        val (scene, grass) = grassScene(state = 3)
        assertEquals(1, scene.withGrass().size)
        val patches = grass.build(scene, { _, _ -> 20f }, Vec3(30f, 30f, 20f))
        assertEquals(1, patches.size)
        val patch = patches.single()
        assertEquals(42L, patch.localId)
        assertEquals(3, patch.species.id)
        assertEquals(Uuid.parse("99bd60a2-3250-efc9-2e39-2fbcadefbecc"), patch.textureId)
        assertEquals(32, patch.blades.size) // camera at the clump: full count
        assertEquals(1, grass.trackedCount)
    }

    @Test fun sceneBuildSubstitutesUnknownSpecies() {
        val (scene, grass) = grassScene(state = 99)
        val patch = grass.build(scene, { _, _ -> 20f }, Vec3(30f, 30f, 20f)).single()
        assertEquals(0, patch.species.id)
    }

    @Test fun sceneBuildLodDropsWithDistanceAndPrunes() {
        val (scene, grass) = grassScene(state = 1)
        val near = grass.build(scene, { _, _ -> 20f }, Vec3(30f, 30f, 20f)).single()
        assertEquals(32, near.blades.size)
        val far = grass.build(scene, { _, _ -> 20f }, Vec3(530f, 30f, 20f)).single()
        assertEquals(1, far.blades.size) // target 0 floored to 1; hysteresis halves 32 -> 1
        scene.process(Received(Msg.KillObject, WireWriter().u8(1).u32(42).toByteArray()))
        assertTrue(grass.build(scene, { _, _ -> 20f }, Vec3(30f, 30f, 20f)).isEmpty())
        assertEquals(0, grass.trackedCount)
    }
}
