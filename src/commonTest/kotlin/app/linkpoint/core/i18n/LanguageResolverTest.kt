package app.linkpoint.core.i18n

import app.linkpoint.base.systemLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-63: the resolve ladder + grid code — Aurora's selection model
 * (session 335 survey, F335.1), pinned from Aurora's own sources
 * (`aurora-i18n-lib.rs`, `resolve_language` / `select`). Pure, no sockets.
 */
class LanguageResolverTest {

    @Test fun defaultFollowsSystemLanguage() {
        assertEquals("fr", LanguageResolver.resolve("default", "fr-FR"))
        assertEquals("ja", LanguageResolver.resolve("default", "ja-JP"))
        assertEquals("en", LanguageResolver.resolve("default", "en-US"))
        // An unshipped system language falls back to English.
        assertEquals("en", LanguageResolver.resolve("default", "de-DE"))
    }

    @Test fun savedChoiceWinsOverSystem() {
        assertEquals("fr", LanguageResolver.resolve("fr", "ja-JP"))
        assertEquals("ja", LanguageResolver.resolve("ja", "fr-FR"))
        assertEquals("en", LanguageResolver.resolve("en", "fr-FR"))
    }

    @Test fun regionalMappingsNeverSwapScripts() {
        // zh-CN / zh-SG read the Simplified catalogue; zh-TW / zh-HK /
        // zh-MO read Traditional — scripts are never swapped.
        assertEquals("zh-Hans", LanguageResolver.mapRegional("zh-CN"))
        assertEquals("zh-Hans", LanguageResolver.mapRegional("zh-SG"))
        assertEquals("zh-Hant", LanguageResolver.mapRegional("zh-TW"))
        assertEquals("zh-Hant", LanguageResolver.mapRegional("zh-HK"))
        assertEquals("zh-Hant", LanguageResolver.mapRegional("zh-MO"))
        assertEquals("pt-PT", LanguageResolver.mapRegional("pt-AO"))
        assertEquals("pt-PT", LanguageResolver.mapRegional("pt-MZ"))
        assertEquals("nb", LanguageResolver.mapRegional("no"))
        assertEquals("nb", LanguageResolver.mapRegional("nn"))
    }

    @Test fun englishVariantsPreferGb() {
        // en-AU tries en-GB before en; en-NZ/IE/ZA/IN/SG/HK/MY/MT select
        // en-GB; en-CA selects en.
        val available = listOf("en", "en-GB", "fr", "ja")
        assertEquals("en-GB", LanguageResolver.resolve("default", "en-AU", available))
        assertEquals("en-GB", LanguageResolver.resolve("default", "en-NZ", available))
        assertEquals("en-GB", LanguageResolver.resolve("default", "en-IE", available))
        assertEquals("en", LanguageResolver.resolve("default", "en-CA", available))
        assertEquals("en", LanguageResolver.resolve("default", "en-US", available))
    }

    @Test fun parentThenSameLanguageRegionThenEnglish() {
        val available = listOf("en", "fr", "ja", "pt-BR")
        // es-MX: no es catalogue, no es parent, no same-language region → en.
        assertEquals("en", LanguageResolver.resolve("es-MX", "es-MX", available))
        // pt-PT reads pt-BR when its own catalogue is missing.
        assertEquals("pt-BR", LanguageResolver.resolve("pt-PT", "pt-PT", available))
        // A parent match wins over the same-language region step.
        assertEquals("pt-BR", LanguageResolver.resolve("pt-BR-x", "pt-BR-x", available))
        // Unknown codes fail to English, never to a crash.
        assertEquals("en", LanguageResolver.resolve("xx-YY", "xx-YY", available))
    }

    @Test fun resolveNeverLeavesTheAvailableSet() {
        val available = listOf("en", "fr", "ja")
        for (wanted in listOf("de", "zh-Hant", "pt-PT", "es-MX", "xx", "en-AU", "nb")) {
            assertTrue(LanguageResolver.resolve(wanted, wanted, available) in available)
        }
    }

    @Test fun gridCodeIsTheFirstSubtag() {
        assertEquals("zh", LanguageResolver.gridCode("zh-Hans"))
        assertEquals("zh", LanguageResolver.gridCode("zh-Hant"))
        assertEquals("pt", LanguageResolver.gridCode("pt-BR"))
        assertEquals("en", LanguageResolver.gridCode("en-GB"))
        assertEquals("fr", LanguageResolver.gridCode("fr"))
        assertEquals("ja", LanguageResolver.gridCode("ja"))
    }

    @Test fun normalizeHandlesUnderscoresAndEncoding() {
        assertEquals("en-US", LanguageResolver.normalize("en_US.UTF-8"))
        assertEquals("zh-Hans", LanguageResolver.normalize("zh_hans"))
        assertEquals("en", LanguageResolver.normalize("C"))
        assertEquals("en", LanguageResolver.normalize("POSIX"))
        assertEquals("en", LanguageResolver.normalize(""))
    }

    @Test fun nativeNamesAreNative() {
        assertEquals("English (US)", LanguageResolver.nativeName("en"))
        assertEquals("Français", LanguageResolver.nativeName("fr"))
        assertEquals("日本語", LanguageResolver.nativeName("ja"))
        assertEquals("Deutsch", LanguageResolver.nativeName("de"))
        // Unknown codes echo the code itself.
        assertEquals("xx", LanguageResolver.nativeName("xx"))
    }

    @Test fun systemLanguageSeamAnswers() {
        // The expect/actual seam beside platformName(): the JVM actual
        // answers the default locale's BCP 47 tag, never blank.
        val code = systemLanguage()
        assertTrue(code.isNotBlank())
        assertTrue(code.matches(Regex("[a-z]{2,3}(-[A-Za-z0-9]+)*")))
    }
}
