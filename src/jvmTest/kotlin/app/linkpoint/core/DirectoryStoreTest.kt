package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.DirectoryPage
import app.linkpoint.core.directory.DirectoryStore
import app.linkpoint.core.directory.EventHit
import app.linkpoint.core.directory.PlaceHit
import app.linkpoint.core.names.PeopleHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-25 DirectoryStore: one latest page per kind, replaced whole by
 * the next search of that kind, and the page rule — a reply carrying
 * one hit past a full page is the dataserver's more-pages signal.
 */
class DirectoryStoreTest {

    private val query = Uuid(1L, 2L)

    private fun placeHits(n: Int) = List(n) { PlaceHit(Uuid(0L, it.toLong()), "P$it", false, false, 0f) }

    @Test fun pagesPublishPerKindAndReplaceWhole() {
        val store = DirectoryStore()
        assertNull(store.peoplePage.value)
        assertNull(store.placesPage.value)
        assertNull(store.eventsPage.value)

        val people = DirectoryPage(query, 0, listOf(PeopleHit(Uuid(3L, 4L), "A", "B", "", false, 0)), 0)
        store.recordPeople(people)
        assertEquals(people, store.peoplePage.value)
        assertNull(store.placesPage.value)

        val places1 = DirectoryPage(query, 0, placeHits(2), 0)
        store.recordPlaces(places1)
        assertEquals(places1, store.placesPage.value)

        // A second places search replaces the page whole — no merging.
        val places2 = DirectoryPage(query, 100, placeHits(1), 4)
        store.recordPlaces(places2)
        assertEquals(places2, store.placesPage.value)
        assertEquals(100, store.placesPage.value!!.queryStart)

        val events = DirectoryPage(query, 0, listOf(EventHit(Uuid(5L, 6L), "E", 7L, "today", 8L, 0)), 0)
        store.recordEvents(events)
        assertEquals(events, store.eventsPage.value)

        store.clear()
        assertNull(store.peoplePage.value)
        assertNull(store.placesPage.value)
        assertNull(store.eventsPage.value)
    }

    @Test fun hasMoreIsTheExtraHitPastAFullPage() {
        assertFalse(DirectoryPage(query, 0, placeHits(0), 0).hasMore)
        assertFalse(DirectoryPage(query, 0, placeHits(DirectoryStore.PAGE_SIZE), 0).hasMore)
        assertTrue(DirectoryPage(query, 0, placeHits(DirectoryStore.PAGE_SIZE + 1), 0).hasMore)
    }
}
