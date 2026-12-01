package app.linkpoint.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-63: the hand-rolled strings table (D63.1) + the canonical inventory
 * (StringKeys). Pure, no sockets. The inventory is generated from
 * inventory.py — these tests pin its invariants, not its contents.
 */
class StringsTableTest {

    @Test fun inventoryHasEveryKeyOnceWithEnglish() {
        val keys = StringKeys.ALL.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(keys.isNotEmpty())
        for (entry in StringKeys.ALL) {
            assertTrue(entry.en.isNotBlank())
            assertFalse(entry.key.contains(" "))
        }
        assertEquals(StringKeys.COUNT, StringKeys.ALL.size)
    }

    @Test fun everyKeyHasFrenchAndJapanese() {
        // Full parity in this chunk: en/fr/ja for every key. The table
        // reports the counts so a later chunk can prove a regression.
        assertEquals(StringKeys.COUNT, StringsTable.coverage("en"))
        assertEquals(StringKeys.COUNT, StringsTable.coverage("fr"))
        assertEquals(StringKeys.COUNT, StringsTable.coverage("ja"))
        assertTrue(StringsTable.missing("fr").isEmpty())
        assertTrue(StringsTable.missing("ja").isEmpty())
        assertEquals(0, StringsTable.coverage("de")) // community catalogue: known, unshipped
    }

    @Test fun variableParityAcrossLanguages() {
        // Aurora F335.1: messages are keys with named variables, identical
        // in every language. A translation that drops or renames a
        // variable fails here, not in a user's chat window.
        val varPat = Regex("\\{([a-zA-Z_]+)\\}")
        for (entry in StringKeys.ALL) {
            val enVars = varPat.findAll(entry.en).map { it.groupValues[1] }.toSet()
            for (lang in listOf("fr", "ja")) {
                val text = StringsTable.text(entry.key, lang)
                val langVars = varPat.findAll(text).map { it.groupValues[1] }.toSet()
                assertEquals("variable mismatch ${entry.key} in $lang", enVars, langVars)
            }
        }
    }

    @Test fun lookupsReturnTheRightLanguage() {
        assertEquals("Save", StringsTable.text("common.save", "en"))
        assertEquals("Enregistrer", StringsTable.text("common.save", "fr"))
        assertEquals("保存", StringsTable.text("common.save", "ja"))
        assertEquals("Paramètres", StringsTable.text("screen.settings", "fr"))
        assertEquals("設定", StringsTable.text("screen.settings", "ja"))
        assertEquals("インベントリ", StringsTable.text("screen.inventory", "ja"))
    }

    @Test fun unknownLanguageFallsBackToEnglish() {
        assertEquals("Save", StringsTable.text("common.save", "de"))
        assertEquals("Save", StringsTable.text("common.save", "xx"))
        assertEquals("Save", StringsTable.text("common.save", ""))
    }

    @Test fun unknownKeyReturnsTheKey() {
        assertEquals("no.such.key", StringsTable.text("no.such.key", "en"))
        assertEquals("no.such.key", StringsTable.text("no.such.key", "fr"))
    }

    @Test fun variablesSubstituteInEveryLanguage() {
        val vars = mapOf("name" to "Kit Sandalwood")
        assertEquals("Kit Sandalwood is online.", StringsTable.text("friends.is_online", "en", vars))
        assertEquals("Kit Sandalwood est en ligne.", StringsTable.text("friends.is_online", "fr", vars))
        assertEquals("Kit Sandalwoodがオンラインです。", StringsTable.text("friends.is_online", "ja", vars))
        val vars2 = mapOf("reason" to "handshake timed out")
        assertEquals(
            "Teleport failed: handshake timed out",
            StringsTable.text("session.teleport.failed", "en", vars2),
        )
        assertEquals(
            "Échec de la téléportation : handshake timed out",
            StringsTable.text("session.teleport.failed", "fr", vars2),
        )
    }

    @Test fun unsubstitutedVariablesStayVisible() {
        // A missing variable is left in place (visible, debuggable) —
        // never silently swallowed.
        assertTrue(StringsTable.text("friends.is_online", "en").contains("{name}"))
    }

    @Test fun screenTitlesCoverAllTwentyTwoScreens() {
        val screens = listOf(
            "login", "world3d", "chat", "inventory", "map", "radar", "search",
            "settings", "teleport", "transactions", "profile", "friends",
            "groups", "notices", "objects", "outfits", "parcel", "mutelist",
            "diagnostics", "gridconsole", "cache", "offlinegrid",
        )
        assertEquals(22, screens.size)
        for (screen in screens) {
            val key = "screen.$screen"
            assertTrue("$key missing from the inventory", StringKeys.ALL.any { it.key == key })
            // Non-blank in every shipped language (some translations are
            // legitimately identical to English — Chat, Diagnostics,
            // Transactions, Radar, Cache — so this asserts presence,
            // not difference).
            assertTrue(StringsTable.text(key, "en").isNotBlank())
            assertTrue(StringsTable.text(key, "fr").isNotBlank())
            assertTrue(StringsTable.text(key, "ja").isNotBlank())
        }
    }
}
