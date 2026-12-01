package app.linkpoint.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-63: the language preference value + the per-account file format
 * (the ViewerMode precedent, D56.5 — shell owns the file, core owns the
 * format). Pure, no sockets.
 */
class LanguagePreferenceTest {

    @Test fun defaultIsSystemLanguagePublicNoPurge() {
        val p = LanguagePreference.DEFAULT
        assertEquals(LanguagePreference.DEFAULT_CODE, p.language)
        assertEquals("default", p.language)
        assertTrue(p.languageIsPublic)
        assertFalse(p.purgeCacheOnNextStartup)
    }

    @Test fun serializeRoundTrips() {
        val p = LanguagePreference(language = "fr", languageIsPublic = false, purgeCacheOnNextStartup = true)
        val reparsed = LanguagePreference.parse(p.serialize())
        assertEquals(p, reparsed)
        assertTrue(p.serialize().startsWith("# linkpoint-language-preference v1\n"))
    }

    @Test fun parseAcceptsAllThreeCatalogues() {
        assertEquals("en", LanguagePreference.parse("language=en").language)
        assertEquals("fr", LanguagePreference.parse("language=fr").language)
        assertEquals("ja", LanguagePreference.parse("language=ja").language)
        assertEquals("en-GB", LanguagePreference.parse("language=en-GB").language)
    }

    @Test fun parseIsTolerant() {
        // Blank / null / unknown keys / comments are ignored; missing language is the default.
        assertEquals(LanguagePreference.DEFAULT, LanguagePreference.parse(null))
        assertEquals(LanguagePreference.DEFAULT, LanguagePreference.parse(""))
        assertEquals(LanguagePreference.DEFAULT, LanguagePreference.parse("# just a comment\n"))
        val p = LanguagePreference.parse("# linkpoint-language-preference v1\nlanguage=fr\nbogus_key=x\nlanguage_is_public=nope\n")
        assertEquals("fr", p.language)
        assertTrue(p.languageIsPublic) // unparseable bool fails safe to the default (public)
        assertFalse(p.purgeCacheOnNextStartup)
    }

    @Test fun parseKeepsUnknownCodesVerbatim() {
        // An unknown code is kept — the resolver fails it to English, and
        // keeping it preserves the choice for when a catalogue arrives
        // (Aurora: adding a file adds the language).
        assertEquals("de", LanguagePreference.parse("language=de").language)
        assertEquals("xx-YY", LanguagePreference.parse("language=xx-YY").language)
        assertEquals("default", LanguagePreference.parse("language=").language)
    }

    @Test fun parseReadsBooleans() {
        assertFalse(LanguagePreference.parse("language_is_public=false").languageIsPublic)
        assertFalse(LanguagePreference.parse("language_is_public=0").languageIsPublic)
        assertTrue(LanguagePreference.parse("language_is_public=1").languageIsPublic)
        assertTrue(LanguagePreference.parse("purge_cache_on_next_startup=true").purgeCacheOnNextStartup)
        assertTrue(LanguagePreference.parse("purge_cache_on_next_startup=1").purgeCacheOnNextStartup)
    }
}
