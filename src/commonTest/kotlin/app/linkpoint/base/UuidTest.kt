package app.linkpoint.base

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The base type's own suite (WORK-QUEUE item 1, session 175). Covers
 * the canonical round-trip, the strictness gap against
 * `java.util.UUID.fromString` (docs/UUID-DECISION.md), and the v4
 * random generator that replaces the core's `UUID.randomUUID()` sites.
 */
class UuidTest {

    @Test
    fun parseAndToStringRoundTrip() {
        val text = "5748decc-f629-461c-9a36-a35a221fe21f"
        val uuid = Uuid.parse(text)
        assertTrue(uuid != null)
        assertEquals(text, uuid.toString())
        assertEquals(0x5748deccf629461cL, uuid.mostSignificantBits)
        assertEquals(-0x65c95ca5dde01de1L, uuid.leastSignificantBits)
    }

    @Test
    fun parseAcceptsUppercaseAndEmitsLowercase() {
        val uuid = Uuid.parse("5748DECC-F629-461C-9A36-A35A221FE21F")
        assertTrue(uuid != null)
        assertEquals("5748decc-f629-461c-9a36-a35a221fe21f", uuid.toString())
    }

    @Test
    fun parseRejectsNonCanonicalForms() {
        // The lenient forms java.util.UUID.fromString accepts — none of
        // them is a wire form (docs/UUID-DECISION.md); all rejected here.
        assertNull(Uuid.parse("1-2-3-4-5")) // short fields
        assertNull(Uuid.parse("{5748decc-f629-461c-9a36-a35a221fe21f}")) // braces
        assertNull(Uuid.parse("5748deccf629461c9a36a35a221fe21f")) // no hyphens
        assertNull(Uuid.parse("5748decc-f629-461c-9a36-a35a221fe21")) // 35 chars
        assertNull(Uuid.parse("5748decc-f629-461c-9a36-a35a221fe21ff")) // 37 chars
        assertNull(Uuid.parse("5748decc-f629-461c-9a36-a35a221fe21g")) // bad hex
        assertNull(Uuid.parse("5748decc-f629-461c-9a36-a35a221fe21")) // short tail
        assertNull(Uuid.parse(""))
        assertNull(Uuid.parse("5748decc-f629-461c-9a36-a35a221fe21f ")) // trailing space
    }

    @Test
    fun fromStringThrowsOnMalformedInput() {
        assertFailsWith<IllegalArgumentException> { Uuid.fromString("1-2-3-4-5") }
        assertFailsWith<IllegalArgumentException> { Uuid.fromString("") }
        assertEquals(
            "5748decc-f629-461c-9a36-a35a221fe21f",
            Uuid.fromString("5748decc-f629-461c-9a36-a35a221fe21f").toString(),
        )
    }

    @Test
    fun zeroIsAllZeroBits() {
        assertEquals(Uuid(0L, 0L), Uuid.ZERO)
        assertEquals("00000000-0000-0000-0000-000000000000", Uuid.ZERO.toString())
    }

    @Test
    fun equalsAndHashCodeFollowTheBits() {
        val a = Uuid(1L, 2L)
        val b = Uuid(1L, 2L)
        val c = Uuid(1L, 3L)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertTrue(!a.equals("not a uuid"))
    }

    @Test
    fun randomIsVersion4WithRfcVariantAndUnique() {
        val seen = HashSet<String>()
        repeat(200) {
            val uuid = Uuid.random()
            val text = uuid.toString()
            // Version nibble (position 14) is '4'; variant nibble
            // (position 19) is one of 8/9/a/b.
            assertEquals('4', text[14])
            assertTrue(text[19] in "89ab")
            assertEquals(36, text.length)
            assertTrue(seen.add(text), "duplicate random UUID: $text")
            // Round-trips through parse.
            assertEquals(uuid, Uuid.parse(text))
        }
    }
}
