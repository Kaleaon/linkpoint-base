package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteFlags
import app.linkpoint.core.mute.MuteStore
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.mute.parseMuteListEntry
import app.linkpoint.core.mute.parseMuteListFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-15 mute-list file parsing + store semantics. The parse vectors mirror
 * LibreMetaverse's MuteListParsingTests (same lines, same expectations);
 * the flag-matching vectors pin the core's one semantics rule — an entry
 * whose flags are 0 is the legacy full mute (the file's flags column is
 * optional and parses to 0, and LibreMetaverse's plain mute call sends
 * 0, so 0 cannot mean "mutes nothing").
 */
class MuteStoreTest {

    private val id = Uuid.fromString("6a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")
    private val other = Uuid(707L, 808L)

    // ---- the file parser (LibreMetaverse's vectors) ----

    @Test fun entryWithFlagsReadsFlags() {
        val e = parseMuteListEntry("1 $id Some Avatar|3")!!
        assertEquals(MuteType.RESIDENT, e.type)
        assertEquals(id, e.id)
        assertEquals("Some Avatar", e.name)
        assertEquals(MuteFlags.TEXT_CHAT or MuteFlags.VOICE_CHAT, e.flags)
    }

    @Test fun entryFlagValues() {
        assertEquals(0, parseMuteListEntry("0 $id Name|0")!!.flags)
        assertEquals(MuteFlags.TEXT_CHAT, parseMuteListEntry("0 $id Name|1")!!.flags)
        assertEquals(MuteFlags.PARTICLES, parseMuteListEntry("0 $id Name|4")!!.flags)
        assertEquals(MuteFlags.ALL, parseMuteListEntry("0 $id Name|15")!!.flags)
    }

    @Test fun entryWithoutFlagsDefaultsToZero() {
        val e = parseMuteListEntry("2 $id Annoying Object")!!
        assertEquals(MuteType.OBJECT, e.type)
        assertEquals("Annoying Object", e.name)
        assertEquals(0, e.flags)
    }

    @Test fun entryNameIsNotSwallowedByFlags() {
        val e = parseMuteListEntry("1 $id Name With  Spaces|8")!!
        assertEquals("Name With  Spaces", e.name)
        assertEquals(MuteFlags.OBJECT_SOUNDS, e.flags)
    }

    @Test fun invalidLinesAreSkipped() {
        assertNull(parseMuteListEntry(""))
        assertNull(parseMuteListEntry("not a mute entry"))
        assertNull(parseMuteListEntry("1"))
        assertNull(parseMuteListEntry("|3"))
    }

    @Test fun leadingWhitespaceIsAccepted() {
        assertEquals("Some Avatar", parseMuteListEntry("  1 $id Some Avatar|3")!!.name)
    }

    @Test fun unknownTypeCodeAndBadUuidAreSkipped() {
        assertNull(parseMuteListEntry("9 $id Future Type|1"))
        assertNull(parseMuteListEntry("1 not-a-uuid Some Name|1"))
    }

    @Test fun wholeFileSkipsBlanksAndJunk() {
        val file = "1 $id Some Avatar|3\n\nnot a mute entry\n2 $other Noisy Object\n"
        val entries = parseMuteListFile(file.encodeToByteArray())
        assertEquals(2, entries.size)
        assertEquals(MuteType.RESIDENT, entries[0].type)
        assertEquals(MuteType.OBJECT, entries[1].type)
        assertEquals(other, entries[1].id)
    }

    // ---- the store ----

    @Test fun loadedDistinguishesEmptyFromUnasked() {
        val store = MuteStore()
        assertFalse(store.loaded.value)
        assertTrue(store.entries.value.isEmpty())
        store.replaceAll(emptyList())
        assertTrue(store.loaded.value)
        assertTrue(store.entries.value.isEmpty())
        store.clear()
        assertFalse(store.loaded.value)
    }

    @Test fun markLoadedKeepsEntries() {
        val store = MuteStore()
        store.addOrUpdate(MuteEntry(MuteType.RESIDENT, id, "Some Avatar", MuteFlags.ALL))
        store.markLoaded()
        assertTrue(store.loaded.value)
        assertEquals(1, store.entries.value.size)
    }

    @Test fun zeroFlagsMuteEveryChannel() {
        val store = MuteStore()
        store.replaceAll(listOf(MuteEntry(MuteType.RESIDENT, id, "Some Avatar", 0)))
        assertTrue(store.isMuted(id, null, MuteFlags.TEXT_CHAT))
        assertTrue(store.isMuted(id, null, MuteFlags.VOICE_CHAT))
        assertTrue(store.isMuted(id, null, MuteFlags.PARTICLES))
        assertTrue(store.isMuted(id, null, MuteFlags.OBJECT_SOUNDS))
    }

    @Test fun explicitFlagsMuteOnlyTheirChannels() {
        val store = MuteStore()
        store.replaceAll(listOf(MuteEntry(MuteType.RESIDENT, id, "Some Avatar", MuteFlags.OBJECT_SOUNDS)))
        assertFalse(store.isMuted(id, null, MuteFlags.TEXT_CHAT))
        assertTrue(store.isMuted(id, null, MuteFlags.OBJECT_SOUNDS))
        assertTrue(store.isMutedAny(id, null))
    }

    @Test fun matchingIsByIdForIdentityTypesAndByNameForByName() {
        val store = MuteStore()
        store.replaceAll(
            listOf(
                MuteEntry(MuteType.OBJECT, id, "Noisy Object", MuteFlags.ALL),
                MuteEntry(MuteType.BY_NAME, Uuid.ZERO, "Spam Name", MuteFlags.ALL),
            ),
        )
        assertTrue(store.isMuted(id, "A Different Name", MuteFlags.TEXT_CHAT))
        assertFalse(store.isMuted(other, "Noisy Object", MuteFlags.TEXT_CHAT))
        assertTrue(store.isMuted(null, "spam name", MuteFlags.TEXT_CHAT)) // case-insensitive
        assertFalse(store.isMuted(null, "Other Name", MuteFlags.TEXT_CHAT))
        assertFalse(store.isMuted(null, null, MuteFlags.TEXT_CHAT))
    }

    @Test fun groupEntriesMatchByGroupId() {
        val store = MuteStore()
        store.replaceAll(listOf(MuteEntry(MuteType.GROUP, id, "Loud Group", MuteFlags.TEXT_CHAT)))
        assertTrue(store.isMuted(id, null, MuteFlags.TEXT_CHAT))
        assertFalse(store.isMuted(id, null, MuteFlags.VOICE_CHAT))
    }

    @Test fun addOrUpdateReplacesSameKeyAndRemoveDeletes() {
        val store = MuteStore()
        store.addOrUpdate(MuteEntry(MuteType.RESIDENT, id, "Some Avatar", MuteFlags.TEXT_CHAT))
        store.addOrUpdate(MuteEntry(MuteType.RESIDENT, id, "Some Avatar", MuteFlags.ALL))
        assertEquals(1, store.entries.value.size)
        assertEquals(MuteFlags.ALL, store.entry(id, "Some Avatar")!!.flags)
        // Same id under another name is a different key (LibreMetaverse's id|name key).
        store.addOrUpdate(MuteEntry(MuteType.RESIDENT, id, "Renamed Avatar", MuteFlags.ALL))
        assertEquals(2, store.entries.value.size)
        store.remove(id, "Some Avatar")
        assertNull(store.entry(id, "Some Avatar"))
        assertEquals(1, store.entries.value.size)
    }
}
