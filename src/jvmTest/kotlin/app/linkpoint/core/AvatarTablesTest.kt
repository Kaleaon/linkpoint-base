package app.linkpoint.core

import app.linkpoint.core.scene.AvatarSkeleton
import app.linkpoint.core.scene.VisualParams
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-2: the full Bento skeleton table and the transmitted visual-param table,
 * checked against the avatar-kit's verified captures (official viewer @
 * cc3888cf; count/order per the kit's Session-45 verification).
 */
class AvatarTablesTest {

    @Test fun skeletonHasAll133BonesAnd26CollisionVolumes() {
        assertEquals(133, AvatarSkeleton.BONE_TABLE.size)
        assertEquals(133, AvatarSkeleton.BONE_NAMES.size)
        assertEquals(26, AvatarSkeleton.COLLISION_VOLUME_TABLE.size)
        assertEquals(26, AvatarSkeleton.COLLISION_VOLUME_NAMES.size)
    }

    @Test fun backCollisionVolumeIsGone() {
        // The trunk's hand list carried BACK; the official skeleton does not (verify-or-drop).
        assertFalse(AvatarSkeleton.isKnown("BACK"))
        assertNull(AvatarSkeleton.collisionVolume("BACK"))
        // The names the old list got right stay known.
        assertTrue(AvatarSkeleton.isKnown("mHead"))
        assertTrue(AvatarSkeleton.isKnown("BELLY"))
        assertFalse(AvatarSkeleton.isKnown("nonsense"))
    }

    @Test fun hierarchyIsCompleteAndRootedAtThePelvis() {
        val pelvis = AvatarSkeleton.bone("mPelvis")!!
        assertNull(pelvis.parent)
        for (bone in AvatarSkeleton.BONE_TABLE) {
            if (bone.name == "mPelvis") continue
            assertNotNull("parent of ${bone.name} must exist", bone.parent?.let { AvatarSkeleton.bone(it) })
        }
        assertEquals("mPelvis", AvatarSkeleton.bone("mSpine1")!!.parent)
        assertEquals("mPelvis", AvatarSkeleton.bone("mHipRight")!!.parent)
        val children = AvatarSkeleton.childrenOf("mPelvis").map { it.name }
        assertTrue(children.containsAll(listOf("mSpine1", "mHipLeft", "mHipRight")))
        // Bento extras the old 37-name list lacked.
        assertNotNull(AvatarSkeleton.bone("mFaceEyeAltLeft"))
        assertNotNull(AvatarSkeleton.bone("mFaceCheekLowerRight"))
    }

    @Test fun aliasesResolveToCanonicalBones() {
        assertEquals("mPelvis", AvatarSkeleton.boneResolvingAlias("hip")!!.name)
        assertEquals("mPelvis", AvatarSkeleton.boneResolvingAlias("avatar_mPelvis")!!.name)
        assertEquals("mTorso", AvatarSkeleton.boneResolvingAlias("abdomen")!!.name)
        assertEquals("mHipRight", AvatarSkeleton.boneResolvingAlias("rThigh")!!.name)
        assertEquals("mHead", AvatarSkeleton.boneResolvingAlias("mHead")!!.name)
        assertNull(AvatarSkeleton.boneResolvingAlias("no-such-joint"))
    }

    @Test fun restPoseComesFromTheFile() {
        val pelvis = AvatarSkeleton.bone("mPelvis")!!
        assertEquals(1.067f, pelvis.pos.z, 0.0001f)
        assertEquals("base", pelvis.support)
        val belly = AvatarSkeleton.collisionVolume("BELLY")!!
        assertEquals("mTorso", belly.parentBone)
    }

    @Test fun transmittedParamsAre253InAscendingIdOrder() {
        val table = VisualParams.TRANSMITTED
        assertEquals(253, table.size)
        assertEquals(VisualParams.TRANSMITTED_COUNT, table.size)
        for ((i, p) in table.withIndex()) {
            assertEquals(i, p.wireIndex)
            if (i > 0) assertTrue("ids must ascend: ${table[i - 1].id} < ${p.id}", table[i - 1].id < p.id)
        }
        // The documented wire landmarks (Session-45 verification).
        assertEquals(1, table[0].id)                       // Big_Brow
        assertEquals("Big_Brow", table[0].name)
        assertEquals(80, table[31].id)                     // male (dummy)
        assertEquals(11000, table[251].id)                 // AppearanceMessage_Version
        assertEquals(11001, table[252].id)                 // Hover, the last byte
        assertEquals("Hover", table[252].name)
    }

    @Test fun group3ParamsAreTransmittedToo() {
        for ((id, wire) in listOf(163 to 62, 868 to 210, 869 to 211, 877 to 212)) {
            val p = VisualParams.byId(id)!!
            assertEquals(3, p.group)
            assertEquals(wire, p.wireIndex)
        }
    }

    @Test fun popEyeOccupiesExactlyOneWireSlot() {
        val matches = VisualParams.TRANSMITTED.filter { it.id == 664 }
        assertEquals(1, matches.size)
        val pop = matches.single()
        assertEquals(114, pop.wireIndex)
        // The primary (non-shared) copy governs: -1.3..1.3, not the shared twin's -2..2.
        assertEquals(-1.3f, pop.minWeight, 0.0001f)
        assertEquals(1.3f, pop.maxWeight, 0.0001f)
    }

    @Test fun defaultsFollowTheViewerRule() {
        // value_default when the LAD carries one (Arced_Eyebrows: 0.5)...
        assertEquals(0.5f, VisualParams.byId(31)!!.defaultWeight, 0.0001f)
        // ...else 0.0 — never value_min (Height's value_min is -2.3, its viewer default is 0.0).
        assertEquals(0.0f, VisualParams.byId(33)!!.defaultWeight, 0.0001f)
    }

    @Test fun quantizationMatchesTheVerifiedVectors() {
        val height = VisualParams.byId(33)!!      // -2.3..2.0
        val thickness = VisualParams.byId(34)!!   // -0.7..1.5
        val popEye = VisualParams.byId(664)!!     // -1.3..1.3
        // F32_to_U8 truncates (floor), it does not round.
        assertEquals(136, VisualParams.weightToByte(height, 0.0f))
        assertEquals(81, VisualParams.weightToByte(thickness, 0.0f))
        assertEquals(127, VisualParams.weightToByte(popEye, 0.0f))
        assertEquals(0, VisualParams.weightToByte(height, -2.3f))
        assertEquals(255, VisualParams.weightToByte(height, 2.0f))
        // U8_to_F32 zero-snaps: those bytes decode back to exactly 0.0.
        assertEquals(0.0f, VisualParams.byteToWeight(height, 136), 0.0f)
        assertEquals(0.0f, VisualParams.byteToWeight(thickness, 81), 0.0f)
        assertEquals(0.0f, VisualParams.byteToWeight(popEye, 127), 0.0f)
        // Away from zero the mapping is linear.
        assertEquals(2.0f, VisualParams.byteToWeight(height, 255), 0.0001f)
        assertEquals(-2.3f, VisualParams.byteToWeight(height, 0), 0.0001f)
    }

    @Test fun decodeWeightsDropsExtraBytesLikeTheViewer() {
        val bytes = MutableList(254) { 0 }
        bytes[114] = 200
        val weights = VisualParams.decodeWeights(bytes)
        assertEquals(253, weights.size) // the 254th byte (the phantom shared 664) is dropped
        assertEquals(VisualParams.byteToWeight(VisualParams.byId(664)!!, 200), weights[664]!!, 0.0f)
        // A short list decodes what it has.
        assertEquals(3, VisualParams.decodeWeights(listOf(1, 2, 3)).size)
    }

    @Test fun encodeWeightsUsesDefaultsForMissingParams() {
        val encoded = VisualParams.encodeWeights(emptyMap())
        assertEquals(253, encoded.size)
        assertEquals(136, encoded[25]) // Height at its default weight 0.0
        assertEquals(127, encoded[114]) // Pop_Eye at its default weight 0.0
    }
}
