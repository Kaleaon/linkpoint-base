package app.linkpoint.core

import app.linkpoint.core.tools.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.Instant

/**
 * The Ics + Contacts halves of the old jvmTest ToolsTest, moved to
 * commonTest by seam #7 (docs/DATETIME-SEAM-DESIGN.md §5 step 1) when
 * their files moved to commonMain. The assertions are the JVM
 * originals verbatim (JUnit → kotlin.test forms); the MapTiles test
 * stays in jvmTest with its file. New here: the design's §6 ICS date
 * vectors and the §4 rule-6 fold corpus (astral pairs, lone
 * surrogates) the rewrite is pinned by.
 */
class ToolsCommonTest {
    @Test fun icsHasRequiredFieldsAndCrlf() {
        val s = Ics.build(IcsEvent("id-1", "Party, music; fun", Instant.parse("2026-01-02T03:04:05Z"), Instant.parse("2026-01-02T04:04:05Z"), "line1\nline2", reminders = listOf(10), stamp = Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(s.contains("DTSTART:20260102T030405Z\r\n"))
        assertTrue(s.contains("SUMMARY:Party\\, music\\; fun\r\n"))
        assertTrue(s.contains("DESCRIPTION:line1\\nline2"))
        assertTrue(s.contains("TRIGGER:-PT10M"))
        assertTrue(s.endsWith("END:VCALENDAR\r\n"))
    }

    @Test fun icsRejectsBadTimesAndFoldsLongLines() {
        assertFailsWith<IllegalArgumentException> { Ics.build(IcsEvent("x", "s", Instant.fromEpochSeconds(0), Instant.fromEpochSeconds(0))) }
        val folded = Ics.fold("DESCRIPTION:" + "é".repeat(100))
        assertTrue(folded.split("\r\n").all { it.encodeToByteArray().size <= 75 })
        assertEquals("Hello-World.ics", Ics.fileName("Hello World!"))
    }

    /** Seam #7 design §6: published vectors (system-tool produced, not invented). */
    @Test fun icsDateVectors() {
        val rows = listOf(
            Triple("2026-01-02T03:04:05Z", 1767323045000L, "20260102T030405Z"),
            Triple("2026-01-02T04:04:05Z", 1767326645000L, "20260102T040405Z"),
            Triple("2026-01-01T00:00:00Z", 1767225600000L, "20260101T000000Z"),
            Triple("1970-01-01T00:00:00Z", 0L, "19700101T000000Z"),
        )
        for ((iso, millis, ics) in rows) {
            val t = Instant.parse(iso)
            assertEquals(millis, t.toEpochMilliseconds(), iso)
            assertEquals(ics, Ics.date(t), iso)
        }
        // Sub-second data is dropped, as the old pattern dropped it.
        assertEquals("20260102T030405Z", Ics.date(Instant.parse("2026-01-02T03:04:05.999999999Z")))
    }

    /**
     * Seam #7 design §4 rule 6: a surrogate pair is one 4-byte unit
     * (never split across a fold), and an unpaired surrogate counts
     * 1 byte — the JDK UTF-8 replacement the JVM original measured.
     */
    @Test fun icsFoldHandlesAstralAndLoneSurrogates() {
        // Pair straddling the boundary wraps whole.
        assertEquals("A".repeat(73) + "\r\n 🙂", Ics.fold("A".repeat(73) + "🙂"))
        // Pair landing exactly on 75 bytes does not fold.
        assertEquals("A".repeat(71) + "🙂", Ics.fold("A".repeat(71) + "🙂"))
        // Lone surrogate: 74 + 1 byte fits exactly; the next char wraps.
        val lone = "B".repeat(74) + "\uD83D" + "C".repeat(10)
        assertEquals("B".repeat(74) + "\uD83D" + "\r\n " + "C".repeat(10), Ics.fold(lone))
        // Folding is lossless: removing the CRLF+space joins restores the line.
        val mixed = "SUMMARY:" + "é漢🙂".repeat(30)
        assertEquals(mixed, Ics.fold(mixed).replace("\r\n ", ""))
        assertTrue(Ics.fold(mixed).split("\r\n").all { it.encodeToByteArray().size <= 75 })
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
        assertEquals(ContactLink(LinkService.WEB, "a.b", "https://a.b"), out[0].links[0])
        assertTrue(Contacts.decode("not json").isEmpty())

        // Invalid stored URLs must be dropped even when they start with http(s)://
        val invalidLinks = listOf(
            ContactLink(LinkService.TELEGRAM, "spoof", "https://t.me@example.invalid/\"<>\r\n"),
            ContactLink(LinkService.DISCORD, "wrong-domain", "https://example.invalid/not-discord"),
            ContactLink(LinkService.WEB, "userinfo", "https://user:pass@example.invalid/"),
            ContactLink(LinkService.WEB, "hostless", "https://"),
            ContactLink(LinkService.WEB, "markup", "https://example.invalid/\"<>\r\n"),
            ContactLink(LinkService.WEB, "upper-scheme", "HTTPS://example.invalid/path"),
            ContactLink(LinkService.TELEGRAM, "@alice_ok", null),
            ContactLink(LinkService.WEB, "example.com", null),
            ContactLink(LinkService.DISCORD, "bad name!<>", null),
            ContactLink(LinkService.DISCORD, "123456789012345678", null),
            ContactLink(LinkService.DISCORD, "username-as-url", "some.name"),
        )
        for (bad in invalidLinks) {
            val payload = Contacts.encode(listOf(Contact("id-bad", "Bob", "", listOf(bad), 1, 2)))
            val decoded = Contacts.decode(payload, 1000L)
            assertEquals(1, decoded.size, "contact preserved for $bad")
            assertTrue(decoded[0].links.isEmpty(), "expected invalid link to be dropped: $bad")
        }

        // Valid stored links (including username-only Discord) still decode cleanly.
        val validContact = Contact(
            "id-good",
            "Alice",
            "",
            listOf(
                ContactLink(LinkService.TELEGRAM, "@alice_ok", "https://t.me/alice_ok"),
                ContactLink(LinkService.DISCORD, "some.name", null),
                ContactLink(LinkService.WEB, "example.com/a", "https://example.com/a"),
            ),
            1,
            2,
        )
        val decodedValid = Contacts.decode(Contacts.encode(listOf(validContact)), 1000L)
        assertEquals(1, decodedValid.size)
        assertEquals(
            listOf(
                ContactLink(LinkService.TELEGRAM, "@alice_ok", "https://t.me/alice_ok"),
                ContactLink(LinkService.DISCORD, "some.name", null),
                ContactLink(LinkService.WEB, "example.com/a", "https://example.com/a"),
            ),
            decodedValid[0].links,
        )

        // Valid Discord numeric profile URL is also preserved.
        val discordProfile = Contact(
            "id-discord",
            "Carol",
            "",
            listOf(ContactLink(LinkService.DISCORD, "123456789012345678", "https://discord.com/users/123456789012345678")),
            1,
            2,
        )
        val decodedDiscord = Contacts.decode(Contacts.encode(listOf(discordProfile)), 1000L)
        assertEquals(
            listOf(ContactLink(LinkService.DISCORD, "123456789012345678", "https://discord.com/users/123456789012345678")),
            decodedDiscord[0].links,
        )
    }
}
