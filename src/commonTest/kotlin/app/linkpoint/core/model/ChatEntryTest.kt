package app.linkpoint.core.model

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * ChatEntry ownerId provenance (Apple goal s1796): the wire
 * ChatFromSimulator OwnerID reaches shells for object-owner mute
 * purge / llSay-object anchoring; absent provenance stays null and
 * is never the speaker id substituted. No network, no sockets.
 */
class ChatEntryTest {
    private val speaker = Uuid(11L, 22L)
    private val owner = Uuid(33L, 44L)

    private fun row(kind: ChatKind, ownerId: Uuid? = null) = ChatEntry(
        1L, kind, speaker, "Object", "hi", 1, null, false, 10L,
        ownerId = ownerId,
    )

    @Test
    fun objectRowKeepsWireOwner() {
        val entry = row(ChatKind.OBJECT_IM, owner)
        assertEquals(owner, entry.ownerId)
        assertNotEquals(speaker, entry.ownerId)
    }

    @Test
    fun absentOwnerStaysNullNotSpeaker() {
        assertNull(row(ChatKind.OBJECT_IM).ownerId)
        assertNull(row(ChatKind.LOCAL).ownerId)
        assertNull(row(ChatKind.IM).ownerId)
    }

    @Test
    fun copyPreservesOwner() {
        // Omnifilter replacement copies the entry; provenance rides.
        val replaced = row(ChatKind.OBJECT_IM, owner)
            .copy(text = "Omnifilter Replacement: [x]")
        assertEquals(owner, replaced.ownerId)
    }

    @Test
    fun positionalCallersUnchanged() {
        val legacy = ChatEntry(
            2L, ChatKind.LOCAL, speaker, "Avatar", "hi", 1, null,
            false, 10L,
        )
        assertNull(legacy.ownerId)
    }
}
