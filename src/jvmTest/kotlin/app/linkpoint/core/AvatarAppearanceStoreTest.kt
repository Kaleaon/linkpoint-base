package app.linkpoint.core

import app.linkpoint.core.net.AnimationRef
import app.linkpoint.core.net.AppearanceDataBlock
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.scene.AvatarAppearanceStore
import app.linkpoint.core.scene.VisualParams
import app.linkpoint.base.Uuid
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-3: per-agent appearance state and the viewer's appearance version gate
 * (resolve_appearance_version / processAvatarAppearance, llvoavatar.cpp).
 */
class AvatarAppearanceStoreTest {

    private val agent = Uuid(101L, 202L)
    private val self = Uuid(303L, 404L)
    private val attachment = Uuid(505L, 606L)

    /** A full 253-byte param list: Pop_Eye (wire 114) at 200, AppearanceMessage_Version (wire 251) at [versionByte]. */
    private fun fullParams(versionByte: Int = 1): List<Int> {
        val p = MutableList(253) { 0 }
        p[114] = 200
        p[251] = versionByte
        return p
    }

    private fun appearance(
        who: Uuid = agent,
        params: List<Int> = fullParams(),
        block: AppearanceDataBlock? = AppearanceDataBlock(1, 100, 0),
        attachments: List<Pair<Uuid, Int>> = listOf(attachment to 38),
        hover: List<FloatArray> = listOf(floatArrayOf(0f, 0f, 0.05f)),
    ) = Incoming.AvatarAppearance(who, false, byteArrayOf(9, 8, 7), params, listOfNotNull(block), hover, attachments)

    private fun store() = AvatarAppearanceStore { self }

    @Test fun anAcceptedMessagePopulatesTheState() {
        val store = store()
        assertTrue(store.apply(appearance()))
        val state = store.appearance(agent)!!
        // Weights are decoded positionally through the AV-2 table.
        assertEquals(VisualParams.byteToWeight(VisualParams.byId(664)!!, 200), state.weights[664]!!, 0.0f)
        assertEquals(253, state.weights.size)
        assertEquals(listOf(attachment to 38), state.attachments)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.05f), state.hoverOffset!!, 0.0001f)
        assertEquals(1, state.appearanceVersion)
        assertEquals(100, state.cofVersion)
        // The TextureEntry block is carried raw; decoding baked IDs from it is AV-4.
        assertArrayEquals(byteArrayOf(9, 8, 7), state.textureEntry)
        assertEquals(state, store.appearances.value[agent])
    }

    @Test fun tooFewParamsAreDiscarded() {
        val store = store()
        assertFalse(store.apply(appearance(params = listOf(7))))
        assertFalse(store.apply(appearance(params = emptyList())))
        assertNull(store.appearance(agent))
    }

    @Test fun aMessageWithNoVersionAnywhereIsDiscarded() {
        val store = store()
        // 100 params: no AppearanceData block, and the version param's slot (251) never arrives.
        assertFalse(store.apply(appearance(params = List(100) { 0 }, block = null)))
        assertNull(store.appearance(agent))
    }

    @Test fun theParamVersionAloneCanCarryTheMessage() {
        val store = store()
        assertTrue(store.apply(appearance(block = null)))
        assertEquals(1, store.appearance(agent)!!.appearanceVersion)
        assertNull(store.appearance(agent)!!.cofVersion)
    }

    @Test fun blockAndParamVersionsMustAgree() {
        val store = store()
        assertFalse(store.apply(appearance(params = fullParams(versionByte = 2), block = AppearanceDataBlock(1, 100, 0))))
        assertNull(store.appearance(agent))
    }

    @Test fun unsupportedVersionsAreDiscarded() {
        val store = store()
        assertFalse(store.apply(appearance(params = List(100) { 0 }, block = AppearanceDataBlock(2, 100, 0))))
        assertFalse(store.apply(appearance(params = List(100) { 0 }, block = AppearanceDataBlock(0, 100, 0))))
        assertNull(store.appearance(agent))
    }

    @Test fun flagsAreReadAndIgnored() {
        val store = store()
        assertTrue(store.apply(appearance(block = AppearanceDataBlock(1, 100, 0xFFFFFFFFL))))
        assertEquals(100, store.appearance(agent)!!.cofVersion)
    }

    @Test fun staleCofIsDroppedForOurOwnAvatarOnly() {
        val store = store()
        assertTrue(store.apply(appearance(who = self, block = AppearanceDataBlock(1, 100, 0))))
        // An older COF version for ourselves is stale: dropped, state untouched.
        assertFalse(store.apply(appearance(who = self, block = AppearanceDataBlock(1, 99, 0))))
        assertEquals(100, store.appearance(self)!!.cofVersion)
        // The same version again is not stale; a newer one advances.
        assertTrue(store.apply(appearance(who = self, block = AppearanceDataBlock(1, 100, 0))))
        assertTrue(store.apply(appearance(who = self, block = AppearanceDataBlock(1, 101, 0))))
        // Other avatars' COF values are recorded, never stale-checked.
        assertTrue(store.apply(appearance(who = agent, block = AppearanceDataBlock(1, 1, 0))))
        assertEquals(1, store.appearance(agent)!!.cofVersion)
    }

    @Test fun animationMessagesReplaceTheSignaledSet() {
        val store = store()
        val a = Uuid(1L, 1L); val b = Uuid(2L, 2L); val c = Uuid(3L, 3L); val src = Uuid(4L, 4L)
        store.apply(Incoming.AvatarAnimation(agent, listOf(AnimationRef(a, 1), AnimationRef(b, 2)), listOf(src), emptyList()))
        var state = store.animation(agent)!!
        assertEquals(mapOf(a to 1, b to 2), state.signaled)
        assertEquals(listOf(src), state.sourceObjects)
        store.apply(Incoming.AvatarAnimation(agent, listOf(AnimationRef(c, 3)), emptyList(), emptyList()))
        state = store.animation(agent)!!
        assertEquals(mapOf(c to 3), state.signaled)
        assertTrue(state.sourceObjects.isEmpty())
    }

    @Test fun clearForgetsAgentsAndTheCofWatermark() {
        val store = store()
        store.apply(appearance(who = self, block = AppearanceDataBlock(1, 100, 0)))
        store.apply(Incoming.AvatarAnimation(agent, listOf(AnimationRef(Uuid(1L, 1L), 1)), emptyList(), emptyList()))
        store.clear()
        assertTrue(store.appearances.value.isEmpty())
        assertTrue(store.animations.value.isEmpty())
        // After a clear, the previously-stale COF is fresh again.
        assertTrue(store.apply(appearance(who = self, block = AppearanceDataBlock(1, 50, 0))))
    }
}
