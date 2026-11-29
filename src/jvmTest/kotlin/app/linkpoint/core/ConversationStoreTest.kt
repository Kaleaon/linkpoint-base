package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.ConversationStore
import app.linkpoint.core.im.TYPING_EXPIRY_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-18 conversation state: unread counting rules (inactive counts,
 * active does not, read resets, our own sends never count) and the
 * typing lifecycle (start/stop, a message clears the typer, expiry
 * after [TYPING_EXPIRY_MS]).
 */
class ConversationStoreTest {

    private val conv = Uuid(1L, 2L)
    private val other = Uuid(3L, 4L)
    private val alice = Uuid(5L, 6L)
    private val bob = Uuid(7L, 8L)

    @Test fun inboundCountsWhenConversationIsNotActive() {
        val store = ConversationStore()
        store.noteInbound(conv, alice, active = false, nowMs = 100)
        store.noteInbound(conv, alice, active = false, nowMs = 200)
        store.noteInbound(other, bob, active = false, nowMs = 300)
        assertEquals(2, store.unreadIn(conv))
        assertEquals(1, store.unreadIn(other))
        assertEquals(3, store.totalUnread)
        assertEquals(200L, store.conversations.value[conv]!!.lastActivityMs)
    }

    @Test fun inboundDoesNotCountWhileConversationIsActive() {
        val store = ConversationStore()
        store.noteInbound(conv, alice, active = true, nowMs = 100)
        assertEquals(0, store.unreadIn(conv))
        assertEquals(0, store.totalUnread)
        // Activity is still recorded — the conversation is live, just read.
        assertEquals(100L, store.conversations.value[conv]!!.lastActivityMs)
    }

    @Test fun markReadResetsOnlyThatConversation() {
        val store = ConversationStore()
        store.noteInbound(conv, alice, active = false, nowMs = 1)
        store.noteInbound(other, bob, active = false, nowMs = 2)
        store.markRead(conv)
        assertEquals(0, store.unreadIn(conv))
        assertEquals(1, store.unreadIn(other))
        // Marking an unknown conversation read is a no-op, not a crash or a phantom entry.
        store.markRead(Uuid(9L, 9L))
        assertEquals(null, store.conversations.value[Uuid(9L, 9L)])
    }

    @Test fun outboundNeverCountsButRecordsActivity() {
        val store = ConversationStore()
        store.noteOutbound(conv, nowMs = 500)
        assertEquals(0, store.unreadIn(conv))
        assertEquals(500L, store.conversations.value[conv]!!.lastActivityMs)
    }

    @Test fun typingStartsStopsAndIsPerConversation() {
        val store = ConversationStore()
        store.noteTyping(conv, alice, typing = true, nowMs = 1_000)
        store.noteTyping(conv, bob, typing = true, nowMs = 1_000)
        assertEquals(setOf(alice, bob), store.typingIn(conv, nowMs = 1_500))
        assertEquals(emptySet<Uuid>(), store.typingIn(other, nowMs = 1_500))
        store.noteTyping(conv, alice, typing = false, nowMs = 1_600)
        assertEquals(setOf(bob), store.typingIn(conv, nowMs = 1_700))
        // The published state agrees with the filtered read.
        assertEquals(setOf(bob), store.conversations.value[conv]!!.typing)
    }

    @Test fun aMessageFromTheTyperClearsTheirIndication() {
        val store = ConversationStore()
        store.noteTyping(conv, alice, typing = true, nowMs = 1_000)
        store.noteInbound(conv, alice, active = false, nowMs = 1_200)
        assertEquals(emptySet<Uuid>(), store.typingIn(conv, nowMs = 1_300))
        assertEquals(emptySet<Uuid>(), store.conversations.value[conv]!!.typing)
    }

    @Test fun typingExpiresAfterTheDeadline() {
        val store = ConversationStore()
        store.noteTyping(conv, alice, typing = true, nowMs = 1_000)
        val deadline = 1_000 + TYPING_EXPIRY_MS
        // Still typing just before the deadline; filtered out at it,
        // even before any sweep runs.
        assertEquals(setOf(alice), store.typingIn(conv, nowMs = deadline - 1))
        assertEquals(emptySet<Uuid>(), store.typingIn(conv, nowMs = deadline))
        // The sweep publishes the expiry.
        assertFalse(store.sweepTyping(nowMs = deadline - 1))
        assertTrue(store.sweepTyping(nowMs = deadline))
        assertEquals(emptySet<Uuid>(), store.conversations.value[conv]!!.typing)
        // A refreshed start moves the deadline.
        store.noteTyping(conv, alice, typing = true, nowMs = deadline)
        assertFalse(store.sweepTyping(nowMs = deadline + TYPING_EXPIRY_MS - 1))
        assertEquals(setOf(alice), store.typingIn(conv, nowMs = deadline + TYPING_EXPIRY_MS - 1))
    }

    @Test fun clearTypingAndForgetAndClear() {
        val store = ConversationStore()
        store.noteTyping(conv, alice, typing = true, nowMs = 0)
        store.noteInbound(other, bob, active = false, nowMs = 0)
        store.clearTyping(conv)
        assertEquals(emptySet<Uuid>(), store.typingIn(conv, nowMs = 1))
        assertEquals(1, store.unreadIn(other)) // other conversations untouched
        store.forget(other)
        assertEquals(0, store.totalUnread)
        store.noteInbound(conv, alice, active = false, nowMs = 5)
        store.clear()
        assertTrue(store.conversations.value.isEmpty())
        assertEquals(0, store.totalUnread)
    }
}
