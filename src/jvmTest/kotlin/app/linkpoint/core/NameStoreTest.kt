package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.names.AgentName
import app.linkpoint.core.names.NameStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * U-17 name cache behaviour: exact-match lookup rules and the merge
 * rule that a display-name-less answer (the UDP reply) never erases
 * display data an earlier GetDisplayNames answer supplied.
 */
class NameStoreTest {

    private val a = Uuid(1L, 2L)
    private val b = Uuid(3L, 4L)

    @Test fun putAndLookupById() {
        val store = NameStore()
        assertNull(store.nameOf(a))
        store.put(AgentName(a, "Linkpoint", "Friend"))
        assertEquals("Linkpoint Friend", store.nameOf(a))
        assertEquals("Linkpoint Friend", store.names.value[a]?.fullName)
    }

    @Test fun fromFullNameSplitsOnTheLastSpace() {
        assertEquals(AgentName(a, "Linkpoint", "Friend"), AgentName.fromFullName(a, "Linkpoint Friend"))
        assertEquals(AgentName(a, "Mary Jane", "Watson"), AgentName.fromFullName(a, "Mary Jane Watson"))
        assertEquals(AgentName(a, "Madonna", ""), AgentName.fromFullName(a, "Madonna"))
    }

    @Test fun findByNameIsExactAndCaseInsensitive() {
        val store = NameStore()
        store.put(AgentName(a, "Linkpoint", "Friend", username = "linkpoint.friend"))
        store.put(AgentName(b, "Link", "Point"))
        assertEquals(a, store.findByName("linkpoint friend")?.id)
        assertEquals(a, store.findByName("LINKPOINT FRIEND")?.id)
        assertEquals(a, store.findByName("linkpoint.friend")?.id) // username form
        assertNull(store.findByName("Linkpoint")) // partial: not an identity
        assertNull(store.findByName("Linkpoint Frien"))
        assertNull(store.findByName(""))
    }

    @Test fun udpShapedAnswerDoesNotEraseDisplayData() {
        val store = NameStore()
        store.put(AgentName(a, "Some", "One", displayName = "Somebody Nice", username = "some.one"))
        // A UUIDNameReply-shaped entry: legacy parts only.
        store.put(AgentName(a, "Some", "One"))
        val merged = store.agentName(a)!!
        assertEquals("Somebody Nice", merged.displayName)
        assertEquals("some.one", merged.username)
        // A newer cap answer replaces the display data wholesale.
        store.put(AgentName(a, "Some", "One", displayName = "New Name", username = "some.one"))
        assertEquals("New Name", store.agentName(a)?.displayName)
    }

    @Test fun clearEmptiesTheCache() {
        val store = NameStore()
        store.put(AgentName(a, "Linkpoint", "Friend"))
        store.clear()
        assertNull(store.nameOf(a))
        assertNull(store.findByName("Linkpoint Friend"))
    }
}
