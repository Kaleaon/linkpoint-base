package app.linkpoint.core

import app.linkpoint.core.tools.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class ToolsTest {
    @Test fun icsHasRequiredFieldsAndCrlf() {
        val s = Ics.build(IcsEvent("id-1", "Party, music; fun", Instant.parse("2026-01-02T03:04:05Z"), Instant.parse("2026-01-02T04:04:05Z"), "line1\nline2", reminders = listOf(10), stamp = Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(s.contains("DTSTART:20260102T030405Z\r\n"))
        assertTrue(s.contains("SUMMARY:Party\\, music\\; fun\r\n"))
        assertTrue(s.contains("DESCRIPTION:line1\\nline2"))
        assertTrue(s.contains("TRIGGER:-PT10M"))
        assertTrue(s.endsWith("END:VCALENDAR\r\n"))
    }

    @Test fun icsRejectsBadTimesAndFoldsLongLines() {
        assertThrows(IllegalArgumentException::class.java) { Ics.build(IcsEvent("x", "s", Instant.EPOCH, Instant.EPOCH)) }
        val folded = Ics.fold("DESCRIPTION:" + "é".repeat(100))
        assertTrue(folded.split("\r\n").all { it.toByteArray().size <= 75 })
        assertEquals("Hello-World.ics", Ics.fileName("Hello World!"))
    }

    @Test fun mapTilesAreCentredAndClipped() {
        val t = MapTiles.around(1, 1, 1)
        assertEquals(9, t.size); assertTrue(t.single { it.center }.let { it.x == 1 && it.y == 1 })
        assertEquals(4, MapTiles.around(0, 0, 1).size)
        assertEquals("Moderate", MapTiles.ratingName(21)); assertEquals("Unknown", MapTiles.ratingName(null))
    }

    @Test fun linksAreValidated() {
        assertEquals("https://t.me/some_user", (Contacts.normalizeLink(LinkService.TELEGRAM, "@some_user") as LinkResult.Ok).link.url)
        assertTrue(Contacts.normalizeLink(LinkService.TELEGRAM, "ab") is LinkResult.Error)
        assertNull((Contacts.normalizeLink(LinkService.DISCORD, "some.name") as LinkResult.Ok).link.url)
        assertTrue(Contacts.normalizeLink(LinkService.WEB, "javascript:alert(1)") is LinkResult.Error)
        assertTrue(Contacts.normalizeLink(LinkService.WEB, "https://user:pw@example.com") is LinkResult.Error)
        assertEquals("example.com/a", (Contacts.normalizeLink(LinkService.WEB, "example.com/a") as LinkResult.Ok).link.label)
    }

    private fun web(input: String): LinkResult = Contacts.normalizeLink(LinkService.WEB, input)
    private fun webOk(input: String): ContactLink = (web(input) as LinkResult.Ok).link
    private fun webError(input: String): String = (web(input) as LinkResult.Error).message

    /**
     * Seam #9 §6 V4: the WEB branch on the hand-rolled WebAddress must
     * answer exactly what the java.net.URI version answered — every
     * expectation below was probed against the JDK at the seam's
     * landing, including the stored url being the input verbatim.
     */
    @Test fun webLinksFollowTheUriRules() {
        // Design V4 cases.
        assertEquals("example.com", webOk("example.com").label)
        assertEquals("https://example.com", webOk("example.com").url)
        assertEquals("example.com/a", webOk("https://example.com/a?b=c").label)
        assertEquals("https://example.com/a?b=c", webOk("https://example.com/a?b=c").url)
        assertEquals("example.com", webOk("http://example.com/").label)
        assertEquals("Only http and https links are allowed.", webError("ftp://example.com"))
        assertEquals("Links with a username or password are not allowed.", webError("https://user@example.com"))
        assertEquals("That is not a valid web address.", webError("https://localhost"))
        assertEquals("That is not a valid web address.", webError("https://"))
        assertEquals("That is not a valid web address.", webError("garbage"))
        // Probed JDK behaviour beyond the design's list.
        assertEquals("Only http and https links are allowed.", webError("HTTPS://Example.COM/Path")) // scheme is case-sensitive
        assertEquals("That is not a valid web address.", webError("https://exam_ple.com")) // registry authority: no host
        assertEquals("That is not a valid web address.", webError("https://example.com:abc/")) // non-numeric port voids the authority
        assertEquals("That is not a valid web address.", webError("https://user@")) // …and the userInfo with it
        assertEquals("That is not a valid web address.", webError("https://foo.123")) // numeric last label demands a dotted quad
        assertEquals("That is not a valid web address.", webError("https://example.com/%zz")) // malformed escape: constructor throws
        assertEquals("example.com/a", webOk("https://example.com:8080/a").label) // a good port is not part of the label
        assertEquals("127.0.0.1/x", webOk("https://127.0.0.1:9000/x").label)
        assertEquals("https://127.0.0.1:9000/x", webOk("https://127.0.0.1:9000/x").url)
        assertEquals("EXAMPLE.com", webOk("https://EXAMPLE.com").label) // host case is preserved
        assertEquals("example.com/a%20b", webOk("https://example.com/a%20b").label)
    }

    @Test fun storedContactsAreSanitised() {
        val c = Contact("id1", " Ann ", "n", listOf(ContactLink(LinkService.WEB, "x", "javascript:1"), ContactLink(LinkService.WEB, "ok", "https://a.b")), 1, 2)
        val out = Contacts.decode(Contacts.encode(listOf(c, c.copy(id = " "), c.copy(id = "id1"))))
        assertEquals(1, out.size); assertEquals("Ann", out[0].name); assertEquals(1, out[0].links.size)
        assertTrue(Contacts.decode("not json").isEmpty())
    }
}
