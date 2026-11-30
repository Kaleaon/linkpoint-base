package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Animesh model + store (U-58, design §14): the linkset root's 0x70
 * extended-mesh flag is the detector (official viewer llprimitive.cpp
 * @ cf586871: `LLExtendedMeshParams` is a single little-endian U32 of
 * flags; `ANIMATED_MESH_ENABLED_FLAG = 0x1 << 0`); the store flips its
 * record on the flag and only on the flag. Child resolution through a
 * populated scene and the wire decode live in the JVM AnimeshTest
 * (ObjectPackets builds the bodies there).
 */
class AnimeshTest {

    private val rootId = Uuid(5L, 77L)

    private fun root(flags: Long) = SimObject(
        localId = 77, fullId = rootId, pcode = PCode.PRIM, extendedMeshFlags = flags,
    )

    @Test
    fun extendedMeshParamsConstants() {
        assertEquals(0x70, ExtendedMeshParams.PARAM_TYPE)
        assertEquals(0x1L, ExtendedMeshParams.ANIMATED_MESH_ENABLED_FLAG)
    }

    @Test
    fun settingsDefaultsAreTheViewerDefaults() {
        // AnimatedObjectsAllowLeftClick 0, AnimatedObjectsMaxLegalOffset
        // 3.0, AnimatedObjectsMaxLegalSize 64.0, DebugAnimatedObjects false.
        val settings = AnimeshSettings.DEFAULT
        assertFalse(settings.allowLeftClick)
        assertEquals(3.0f, settings.maxLegalOffset)
        assertEquals(64.0f, settings.maxLegalSize)
        assertFalse(settings.debug)
    }

    @Test
    fun flaggedRootCreatesRecordAndUnflaggedRootRemovesIt() {
        val scene = SceneStore()
        val store = AnimeshStore()
        assertTrue(store.noteObject(root(1L), scene))
        assertTrue(store.isAnimesh(rootId))
        assertEquals(77L, store.objectFor(rootId)!!.rootLocalId)
        // A re-update with the same flag is not a flip.
        assertFalse(store.noteObject(root(1L), scene))
        // The flag clearing removes the record.
        assertTrue(store.noteObject(root(0L), scene))
        assertFalse(store.isAnimesh(rootId))
        assertNull(store.objectFor(rootId))
        // An unflagged root never creates a record.
        assertFalse(store.noteObject(root(0L), scene))
    }

    @Test
    fun otherFlagBitsDoNotMakeAnAnimesh() {
        val scene = SceneStore()
        val store = AnimeshStore()
        assertFalse(store.noteObject(root(0x2L), scene))
        assertFalse(store.isAnimesh(rootId))
    }

    @Test
    fun rigSettlesOnceAndOnlyOnce() {
        val scene = SceneStore()
        val store = AnimeshStore()
        store.noteObject(root(1L), scene)
        val record = store.objectFor(rootId)!!
        assertFalse(record.rigResolved)
        assertNull(record.rig)
        // A skinless mesh or a failed fetch settles without a binding.
        assertTrue(store.markRigResolved(rootId))
        assertTrue(store.objectFor(rootId)!!.rigResolved)
        // Settling twice is a no-op.
        assertFalse(store.markRigResolved(rootId))
        // A rig cannot land after settling.
        assertFalse(store.setRig(rootId, RigBinding(emptyList(), IntArray(0), emptyList(), null, FloatArray(0), null)))
    }

    @Test
    fun setRigOnUnknownObjectIsANoOp() {
        val store = AnimeshStore()
        val rig = RigBinding(emptyList(), IntArray(0), emptyList(), null, FloatArray(0), null)
        assertFalse(store.setRig(rootId, rig))
        assertFalse(store.markRigResolved(rootId))
    }

    @Test
    fun clearDropsEveryRecord() {
        val scene = SceneStore()
        val store = AnimeshStore()
        store.noteObject(root(1L), scene)
        assertEquals(1, store.snapshot().size)
        store.clear()
        assertTrue(store.snapshot().isEmpty())
        assertFalse(store.isAnimesh(rootId))
    }

    @Test
    fun rootIsItsOwnPart() {
        val scene = SceneStore()
        val store = AnimeshStore()
        store.noteObject(root(1L), scene)
        assertTrue(store.isAnimeshPart(root(1L), scene))
        assertFalse(store.isAnimeshPart(root(0L), scene))
    }
}
