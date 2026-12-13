package app.linkpoint.core.filter

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Omnifilter (U-65): the rule model + matcher test vectors — the 13
 * source types × 3 match kinds × case × empty-content × owner/region
 * matrix, the Firestorm regex asymmetry (sender = full match, content
 * = search), first-match-wins, the settings file round-trip, and the
 * Firestorm notecard import/export shape. All pinned from
 * `OmnifilterEngine::match` / `matchStrings` / `searchStrings` /
 * `newNeedle` (phoenix-firestorm, read 2026-12-01).
 */
class OmnifilterTest {
    private val alice = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val bob = Uuid.fromString("22222222-3333-4444-5555-666666666666")

    private fun chatHaystack(
        sender: String = "Alice",
        content: String = "hello world",
        region: String? = "Home",
        owner: Uuid? = alice,
        type: MessageSourceType = MessageSourceType.LOCAL_CHAT,
    ) = MessageHaystack(sender, content, region, owner, type)

    private fun rule(
        name: String = "r",
        enabled: Boolean = true,
        order: Int = 0,
        sender: String = "",
        senderMatch: FieldMatchKind = FieldMatchKind.SUBSTRING,
        senderCaseInsensitive: Boolean = true,
        content: String = "",
        contentMatch: FieldMatchKind = FieldMatchKind.SUBSTRING,
        contentCaseInsensitive: Boolean = true,
        region: String = "",
        ownerId: Uuid? = null,
        types: Set<MessageSourceType> = emptySet(),
        chatReplace: String = "",
        buttonReply: String = "",
        textBoxReply: String = "",
        replyDelayMs: Int = 0,
    ) = MessageRule(
        name, enabled, order, sender, senderMatch, senderCaseInsensitive,
        content, contentMatch, contentCaseInsensitive, region, ownerId,
        types, chatReplace, buttonReply, textBoxReply, replyDelayMs,
    )

    @Test fun newRuleDefaultsMatchFirestormNewNeedle() {
        val r = MessageRule(name = "fresh")
        assertFalse(r.enabled)
        assertEquals(FieldMatchKind.SUBSTRING, r.senderMatch)
        assertEquals(FieldMatchKind.SUBSTRING, r.contentMatch)
        assertTrue(r.senderCaseInsensitive)
        assertTrue(r.contentCaseInsensitive)
        assertTrue(r.types.isEmpty())
        assertEquals(0, r.replyDelayMs)
    }

    @Test fun exactSenderMatches() {
        val r = rule(sender = "Alice", senderMatch = FieldMatchKind.EXACT)
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(sender = "Alice")))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(sender = "Alice Cooper")))
    }

    @Test fun exactSenderCaseSensitiveFlag() {
        val sensitive = rule(sender = "Alice", senderMatch = FieldMatchKind.EXACT, senderCaseInsensitive = false)
        assertFalse(MessageRuleEngine.matches(sensitive, chatHaystack(sender = "alice")))
        val insensitive = rule(sender = "Alice", senderMatch = FieldMatchKind.EXACT, senderCaseInsensitive = true)
        assertTrue(MessageRuleEngine.matches(insensitive, chatHaystack(sender = "alice")))
    }

    @Test fun substringSenderMatches() {
        val r = rule(sender = "lic")
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(sender = "Alice")))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(sender = "Bob")))
    }

    @Test fun senderRegexIsAFullMatch() {
        val r = rule(sender = "Alice", senderMatch = FieldMatchKind.REGEX)
        // A bare "Alice" regex does NOT match "Alice Cooper" — Firestorm uses ll_regex_match (full).
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(sender = "Alice Cooper")))
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(sender = "Alice")))
        val starred = rule(sender = "Alice.*", senderMatch = FieldMatchKind.REGEX)
        assertTrue(MessageRuleEngine.matches(starred, chatHaystack(sender = "Alice Cooper")))
    }

    @Test fun contentRegexIsAPartialMatch() {
        val r = rule(content = "hello", contentMatch = FieldMatchKind.REGEX)
        // Content regex searches — Firestorm uses ll_regex_search.
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(content = "say hello world")))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(content = "goodbye world")))
    }

    @Test fun contentRegexCaseInsensitiveUsesIcaseOnOriginalStrings() {
        val r = rule(content = "HELLO", contentMatch = FieldMatchKind.REGEX, contentCaseInsensitive = true)
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(content = "say hello world")))
        val sensitive = rule(content = "HELLO", contentMatch = FieldMatchKind.REGEX, contentCaseInsensitive = false)
        assertFalse(MessageRuleEngine.matches(sensitive, chatHaystack(content = "say hello world")))
    }

    @Test fun invalidRegexNeverMatches() {
        val senderBad = rule(sender = "([", senderMatch = FieldMatchKind.REGEX)
        assertFalse(MessageRuleEngine.matches(senderBad, chatHaystack(sender = "Alice")))
        val contentBad = rule(content = "([", contentMatch = FieldMatchKind.REGEX)
        assertFalse(MessageRuleEngine.matches(contentBad, chatHaystack(content = "hello")))
    }

    @Test fun emptyContentMatchesAnything() {
        val r = rule(sender = "Alice")
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(content = "anything at all")))
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(content = "")))
    }

    @Test fun emptySenderMatchesAnything() {
        val r = rule(content = "hello")
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(sender = "Whoever")))
    }

    @Test fun emptyRuleMatchesEverything() {
        val r = rule()
        assertTrue(MessageRuleEngine.matches(r, chatHaystack()))
    }

    @Test fun disabledRuleNeverMatches() {
        val r = rule(enabled = false)
        assertFalse(MessageRuleEngine.matches(r, chatHaystack()))
    }

    @Test fun typeGateNarrowsAndEmptyTypesMatchAny() {
        val chatOnly = rule(types = setOf(MessageSourceType.LOCAL_CHAT))
        assertTrue(MessageRuleEngine.matches(chatOnly, chatHaystack(type = MessageSourceType.LOCAL_CHAT)))
        assertFalse(MessageRuleEngine.matches(chatOnly, chatHaystack(type = MessageSourceType.INSTANT_MESSAGE)))
        // An empty type set matches any type (Firestorm: the check is skipped when mTypes is empty).
        val anyType = rule()
        assertTrue(MessageRuleEngine.matches(anyType, chatHaystack(type = MessageSourceType.TP_REQUEST)))
        assertTrue(MessageRuleEngine.matches(anyType, chatHaystack(type = MessageSourceType.LOAD_URL)))
    }

    @Test fun allThirteenTypesAreDistinctOrdinals() {
        val ordinals = MessageSourceType.entries.map { it.firestormOrdinal }
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13), ordinals)
        // Ordinal 7 (ScriptError) has no entry — the dead type is not in the model (D65.2).
        assertNull(MessageSourceType.fromFirestormOrdinal(7))
        assertNull(MessageSourceType.fromFirestormOrdinal(14))
        assertNull(MessageSourceType.fromFirestormOrdinal(-1))
    }

    @Test fun regionGateIsExact() {
        val r = rule(region = "Home")
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(region = "Home")))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(region = "Elsewhere")))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(region = null)))
        // A blank region rule matches any region.
        assertTrue(MessageRuleEngine.matches(rule(), chatHaystack(region = "Elsewhere")))
    }

    @Test fun ownerGateIsExact() {
        val r = rule(ownerId = alice)
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(owner = alice)))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(owner = bob)))
        assertFalse(MessageRuleEngine.matches(r, chatHaystack(owner = null)))
        // A null owner rule matches any owner.
        assertTrue(MessageRuleEngine.matches(rule(), chatHaystack(owner = bob)))
    }

    @Test fun firstEnabledRuleInUserOrderWins() {
        val first = rule(name = "first", order = 1, content = "hello")
        val second = rule(name = "second", order = 2, content = "hello")
        val disabled = rule(name = "disabled", enabled = false, order = 0, content = "hello")
        assertEquals("first", MessageRuleEngine.match(listOf(second, first, disabled), chatHaystack())?.name)
        assertNull(MessageRuleEngine.match(listOf(disabled), chatHaystack()))
        assertNull(MessageRuleEngine.match(emptyList(), chatHaystack()))
    }

    @Test fun dialogHaystackCarriesButtonNameLines() {
        val haystack = MessageHaystack.forDialog(
            sender = "Vendor", message = "Buy this?", buttons = listOf("Buy", "Ignore"),
            region = "Home", ownerId = alice,
        )
        assertTrue(haystack.content.contains("\nbutton_name=Buy"))
        assertTrue(haystack.content.contains("\nbutton_name=Ignore"))
        assertEquals(MessageSourceType.DIALOG, haystack.type)
        val buttonRule = rule(content = "Ignore", types = setOf(MessageSourceType.DIALOG))
        assertTrue(MessageRuleEngine.matches(buttonRule, haystack))
        val noButtonRule = rule(content = "Refund", types = setOf(MessageSourceType.DIALOG))
        assertFalse(MessageRuleEngine.matches(noButtonRule, haystack))
    }

    @Test fun parseOfferRegionFromSlurlAndLocatedAt() {
        // The SL shape is the full offer description, not a bare SLURL:
        // "'Object Name'  ( http://slurl.com/secondlife/Region%20Name/x/y/z )"
        // — 7 tokens once empty tokens are dropped, region is token -4, URL-unescaped.
        assertEquals("Aditi", MessageHaystack.parseOfferRegion("'Vendor Box'  ( http://slurl.com/secondlife/Aditi/128/128/30 )"))
        assertEquals("Region Name", MessageHaystack.parseOfferRegion("'Vendor Box'  ( http://slurl.com/secondlife/Region%20Name/128/128/30 )"))
        // A wrong token count yields "UnknownRegion", exactly as Firestorm sets it.
        assertEquals("UnknownRegion", MessageHaystack.parseOfferRegion("'Vendor Box'  ( http://slurl.com/secondlife/Aditi/128 )"))
        assertEquals("My Region", MessageHaystack.parseOfferRegion("An item located at My Region <128, 128, 30>"))
        assertNull(MessageHaystack.parseOfferRegion("just a name"))
        assertNull(MessageHaystack.parseOfferRegion(""))
    }

    @Test fun replyDelaySecondsRoundTrips() {
        assertEquals(1.5, rule(replyDelayMs = 1500).replyDelaySeconds)
        assertEquals(0.0, rule(replyDelayMs = 0).replyDelaySeconds)
        assertEquals(3.0, rule(replyDelayMs = 3000).replyDelaySeconds)
    }

    @Test fun settingsRoundTrip() {
        val settings = OmnifilterSettings(
            enabled = true,
            selectedRuleSet = "Spam",
            ruleSets = listOf(
                OmnifilterRuleSet("Default", listOf(rule(name = "drop-spam", content = "spam", chatReplace = ""))),
                OmnifilterRuleSet(
                    "Spam",
                    listOf(
                        rule(
                            name = "vendor", order = 3, sender = "Vendor", content = "Buy",
                            types = setOf(MessageSourceType.DIALOG),
                            buttonReply = "Ignore", textBoxReply = "", replyDelayMs = 1500, ownerId = alice,
                        ),
                    ),
                ),
            ),
        )
        val parsed = OmnifilterSettings.parse(settings.serialize())
        assertEquals(settings, parsed)
        assertEquals("vendor", parsed.selectedRules().first().name)
        assertEquals(1500, parsed.selectedRules().first().replyDelayMs)
        assertEquals(alice, parsed.selectedRules().first().ownerId)
    }

    @Test fun settingsParseIsTolerantAndFailsSafeOff() {
        // Corrupt input, wrong header, and empty input all fail safe to OFF.
        assertEquals(OmnifilterSettings.DEFAULT, OmnifilterSettings.parse("not xml at all"))
        assertEquals(OmnifilterSettings.DEFAULT, OmnifilterSettings.parse(""))
        assertEquals(OmnifilterSettings.DEFAULT, OmnifilterSettings.parse("<llsd><map><key>header</key><string>other</string></map></llsd>"))
        // A missing "Default" set is restored.
        val noDefault = OmnifilterSettings(enabled = true, selectedRuleSet = "X", ruleSets = listOf(OmnifilterRuleSet("X", emptyList())))
        val parsed = OmnifilterSettings.parse(noDefault.serialize())
        assertTrue(parsed.ruleSets.any { it.name == "Default" })
        assertTrue(parsed.enabled)
    }

    @Test fun settingsSelectedFallsBackToDefault() {
        val settings = OmnifilterSettings(selectedRuleSet = "Gone", ruleSets = listOf(OmnifilterRuleSet("Default", listOf(rule(name = "a")))))
        assertEquals("Default", settings.selected().name)
        assertEquals(listOf("a"), settings.selectedRules().map { it.name })
    }

    @Test fun defaultSetCannotBeRemoved() {
        val settings = OmnifilterSettings.DEFAULT.withoutRuleSet("Default")
        assertTrue(settings.ruleSets.any { it.name == "Default" })
        assertEquals(OmnifilterSettings.DEFAULT, settings.withoutRuleSet("Default"))
    }

    @Test fun notecardRoundTrip() {
        val set = OmnifilterRuleSet(
            "Spam",
            listOf(
                rule(name = "vendor", sender = "Vendor", content = "Buy", buttonReply = "Ignore", replyDelayMs = 500),
                rule(name = "owner-rule", ownerId = alice, content = "hi"),
            ),
        )
        val body = OmnifilterNotecard.serialize(set)
        assertTrue(body.contains("omnifilter_rule_set"))
        val parsed = OmnifilterNotecard.parse(body)
        assertNotNull(parsed)
        assertEquals("Spam", parsed.name)
        assertEquals(set.rules, parsed.rules)
        assertEquals("[Omnifilter] Spam", OmnifilterNotecard.notecardName("Spam"))
    }

    @Test fun notecardParseRejectsBadHeaderAndNewVersion() {
        assertNull(OmnifilterNotecard.parse("not xml"))
        val v5 = OmnifilterNotecard.serialize(OmnifilterRuleSet("X", emptyList())).replace("<integer>4</integer>", "<integer>5</integer>")
        assertNull(OmnifilterNotecard.parse(v5))
        // An older version (v3, before reply_delay) still parses — the missing key defaults.
        val v3 = OmnifilterNotecard.serialize(OmnifilterRuleSet("X", listOf(rule(name = "a", replyDelayMs = 1500))))
            .replace("<integer>4</integer>", "<integer>3</integer>")
        val parsed = OmnifilterNotecard.parse(v3)
        assertNotNull(parsed)
        assertEquals("a", parsed.rules.first().name)
    }

    @Test fun notecardOwnerIsReadEvenWithoutEnabledKey() {
        // Firestorm's import quirk (owner read only when `enabled` is
        // present) is NOT reproduced (D65.12): the owner survives.
        val set = OmnifilterRuleSet("X", listOf(rule(name = "a", ownerId = alice)))
        val body = OmnifilterNotecard.serialize(set)
        val withoutEnabled = body.replace(Regex("<key>enabled</key><boolean>[01]</boolean>"), "")
        val parsed = OmnifilterNotecard.parse(withoutEnabled)
        assertNotNull(parsed)
        assertEquals(alice, parsed.rules.first().ownerId)
    }

    @Test fun safeRegexValidatorAcceptsLegitimatePatternsAndRejectsUnsafeOnes() {
        // Legitimate patterns continue to pass.
        assertTrue(MessageRuleEngine.isSafeRegex("Alice.*"))
        assertTrue(MessageRuleEngine.isSafeRegex("^hello\\s+world$"))
        assertTrue(MessageRuleEngine.isSafeRegex("(?i)buy.*?now"))
        assertTrue(MessageRuleEngine.isSafeRegex("(\\d{1,3}\\.){3}\\d{1,3}"))
        assertTrue(MessageRuleEngine.isSafeRegex("[a+*]+"))
        assertTrue(MessageRuleEngine.isSafeRegex("\\p{L}+"))
        assertTrue(MessageRuleEngine.isSafeRegex("a".repeat(MessageRuleEngine.MAX_REGEX_PATTERN_LENGTH)))

        // Unsafe / ReDoS patterns are rejected.
        assertFalse(MessageRuleEngine.isSafeRegex("(.*a){25}"))
        assertFalse(MessageRuleEngine.isSafeRegex("(a+)+$"))
        assertFalse(MessageRuleEngine.isSafeRegex("(a*)*"))
        assertFalse(MessageRuleEngine.isSafeRegex("((a+)b){2}"))
        assertFalse(MessageRuleEngine.isSafeRegex("(a?){25}a{25}"))
        assertFalse(MessageRuleEngine.isSafeRegex("(a)\\1"))
        assertFalse(MessageRuleEngine.isSafeRegex("(?<x>a)\\k<x>"))
        assertFalse(MessageRuleEngine.isSafeRegex("a".repeat(MessageRuleEngine.MAX_REGEX_PATTERN_LENGTH + 1)))
        assertFalse(MessageRuleEngine.isSafeRegex("a{101}"))
        assertFalse(MessageRuleEngine.isSafeRegex("a**"))
        assertFalse(MessageRuleEngine.isSafeRegex("(["))
    }

    @Test fun redosPatternsFailClosedWithinMilliseconds() {
        val evilInput = "a".repeat(26) + "!"
        val haystack = MessageHaystack("Resident", evilInput, null, null, MessageSourceType.LOCAL_CHAT)

        val notecardXml = OmnifilterNotecard.serialize(
            OmnifilterRuleSet(
                "Evil",
                listOf(rule(name = "redos", enabled = true, content = "(.*a){25}", contentMatch = FieldMatchKind.REGEX)),
            ),
        )
        assertNull(OmnifilterNotecard.parse(notecardXml))

        val mark = TimeSource.Monotonic.markNow()
        val directRule = rule(name = "redos", enabled = true, content = "(.*a){25}", contentMatch = FieldMatchKind.REGEX)
        assertNull(MessageRuleEngine.match(listOf(directRule), haystack))
        assertFalse(MessageRuleEngine.matchStrings("(.*a){25}", evilInput, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.searchStrings("(.*a){25}", evilInput, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.matchStrings("(a+)+$", evilInput, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.searchStrings("(a+)+$", evilInput, FieldMatchKind.REGEX, false))
        assertTrue(mark.elapsedNow() < 50.milliseconds, "ReDoS evaluation took too long: ${mark.elapsedNow()}")
    }

    @Test fun runtimeStepLimitStopsBacktrackingPatternsThatPassStaticCheck() {
        val adversarial = "a".repeat(40) + "!"
        // Patterns without nested quantifiers can still backtrack heavily; the
        // bounded CharSequence step limit must cut them off quickly.
        assertTrue(MessageRuleEngine.isSafeRegex("(a|aa)+$"))
        assertTrue(MessageRuleEngine.isSafeRegex("a+a+a+a+a+a+b"))

        val mark = TimeSource.Monotonic.markNow()
        assertFalse(MessageRuleEngine.matchStrings("(a|aa)+$", adversarial, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.searchStrings("(a|aa)+$", adversarial, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.matchStrings("a+a+a+a+a+a+b", adversarial, FieldMatchKind.REGEX, false))
        assertFalse(MessageRuleEngine.searchStrings("a+a+a+a+a+a+b", adversarial, FieldMatchKind.REGEX, false))
        assertTrue(mark.elapsedNow() < 2000.milliseconds, "Bounded regex step cutoff took too long: ${mark.elapsedNow()}")
    }

    @Test fun longLegitimateChatMessageStillMatchesSimpleRegex() {
        val longMessage = "hello ".repeat(500) + "target-token-42" + " world".repeat(500)
        val r = rule(content = "target-token-\\d+", contentMatch = FieldMatchKind.REGEX)
        assertTrue(MessageRuleEngine.matches(r, chatHaystack(content = longMessage)))
    }

    @Test fun notecardAndSettingsImportEnforceRegexSafety() {
        val safeNotecard = OmnifilterNotecard.serialize(
            OmnifilterRuleSet(
                "Safe",
                listOf(rule(name = "ok", enabled = true, sender = "Vendor.*", senderMatch = FieldMatchKind.REGEX)),
            ),
        )
        val parsedSafe = OmnifilterNotecard.parse(safeNotecard)
        assertNotNull(parsedSafe)
        assertTrue(parsedSafe.rules.first().enabled)

        val unsafeSenderNotecard = OmnifilterNotecard.serialize(
            OmnifilterRuleSet(
                "UnsafeSender",
                listOf(rule(name = "bad", enabled = true, sender = "(a+)+$", senderMatch = FieldMatchKind.REGEX)),
            ),
        )
        assertNull(OmnifilterNotecard.parse(unsafeSenderNotecard))

        // Settings parsing stays tolerant: valid rules remain enabled, unsafe regex rules are disabled.
        val settings = OmnifilterSettings(
            enabled = true,
            selectedRuleSet = "Default",
            ruleSets = listOf(
                OmnifilterRuleSet(
                    "Default",
                    listOf(
                        rule(name = "safe", order = 0, enabled = true, content = "spam\\d+", contentMatch = FieldMatchKind.REGEX),
                        rule(name = "unsafe", order = 1, enabled = true, content = "(.*a){25}", contentMatch = FieldMatchKind.REGEX),
                    ),
                ),
            ),
        )
        val reloaded = OmnifilterSettings.parse(settings.serialize())
        val byName = reloaded.selectedRules().associateBy { it.name }
        assertTrue(byName.getValue("safe").enabled)
        assertFalse(byName.getValue("unsafe").enabled)
    }
}
