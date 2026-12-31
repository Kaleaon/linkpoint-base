package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationStoreSnoozeTest {
    private val groupId = Uuid.parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")!!
    private val otherGroupId = Uuid.parse("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")!!
    private val senderId = Uuid.parse("cccccccc-cccc-cccc-cccc-cccccccccccc")!!

    @Test
    fun timedSnoozeSuppressesUnreadAndRestoresAfterExpiry() {
        val store = ConversationStore()
        val startMs = 100_000L

        store.snooze(groupId, durationMs = DEFAULT_GROUP_SNOOZE_DURATION_MS, nowMs = startMs)
        assertTrue(store.isSnoozed(groupId, nowMs = startMs))
        assertTrue(store.isSnoozed(groupId, nowMs = startMs + DEFAULT_GROUP_SNOOZE_DURATION_MS - 1L))
        assertEquals(
            startMs + DEFAULT_GROUP_SNOOZE_DURATION_MS,
            store.conversations.value[groupId]?.snoozedUntilMs,
        )

        // Inbound message while snoozed does not increment unread, but still updates lastActivityMs
        store.noteInbound(groupId, senderId, active = false, nowMs = startMs + 5_000L)
        assertEquals(0, store.unreadIn(groupId))
        assertEquals(0, store.totalUnread)
        assertEquals(startMs + 5_000L, store.conversations.value[groupId]?.lastActivityMs)

        // At expiry, isSnoozed is false and sweepSnoozes clears snoozedUntilMs
        val expiryMs = startMs + DEFAULT_GROUP_SNOOZE_DURATION_MS
        assertFalse(store.isSnoozed(groupId, nowMs = expiryMs))
        assertTrue(store.sweepSnoozes(nowMs = expiryMs))
        assertFalse(store.sweepSnoozes(nowMs = expiryMs))
        assertNull(store.conversations.value[groupId]?.snoozedUntilMs)

        // Inbound message after expiry increments unread again
        store.noteInbound(groupId, senderId, active = false, nowMs = expiryMs + 1_000L)
        assertEquals(1, store.unreadIn(groupId))
        assertEquals(1, store.totalUnread)
    }

    @Test
    fun clearSnoozeAndIndefiniteSnoozeBehaveCorrectly() {
        val store = ConversationStore()
        store.snooze(groupId, durationMs = SNOOZE_INDEFINITE, nowMs = 1_000L)
        store.snooze(otherGroupId, durationMs = 60_000L, nowMs = 1_000L)

        assertTrue(store.isSnoozed(groupId, nowMs = Long.MAX_VALUE - 1L))
        assertTrue(store.sweepSnoozes(nowMs = 61_000L))
        // Indefinite snooze is kept; timed snooze is cleared
        assertTrue(store.isSnoozed(groupId, nowMs = 61_000L))
        assertFalse(store.isSnoozed(otherGroupId, nowMs = 61_000L))

        store.clearSnooze(groupId)
        assertFalse(store.isSnoozed(groupId, nowMs = 61_000L))
        assertNull(store.conversations.value[groupId]?.snoozedUntilMs)

        store.noteInbound(groupId, senderId, active = false, nowMs = 62_000L)
        assertEquals(1, store.unreadIn(groupId))
    }

    @Test
    fun noteInboundAfterExpiryRestoresUnreadEvenWithoutSweep() {
        val store = ConversationStore()
        store.snooze(groupId, durationMs = 10_000L, nowMs = 5_000L)
        store.noteInbound(groupId, senderId, active = false, nowMs = 14_999L)
        assertEquals(0, store.unreadIn(groupId))

        // Message arriving after deadline restores unread and clears stale deadline inline
        store.noteInbound(groupId, senderId, active = false, nowMs = 15_000L)
        assertEquals(1, store.unreadIn(groupId))
        assertNull(store.conversations.value[groupId]?.snoozedUntilMs)
    }
}
