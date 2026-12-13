package app.linkpoint.core.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KeyValueSettingsParserTest {

    @Test fun forEachContentLineSkipsNullBlankAndComments() {
        val fromNull = mutableListOf<String>()
        KeyValueSettingsParser.forEachContentLine(null) { fromNull += it }
        assertEquals(emptyList(), fromNull)

        val lines = mutableListOf<String>()
        KeyValueSettingsParser.forEachContentLine(
            "\n" +
                "   \t  \n" +
                "# top comment\n" +
                "   # indented comment\n" +
                "  [preset \"Close\"]  \r\n" +
                "key=value # inline hash stays\n",
        ) { lines += it }

        assertEquals(
            listOf(
                "[preset \"Close\"]",
                "key=value # inline hash stays",
            ),
            lines,
        )
    }

    @Test fun parseEntrySplitsOnFirstEqualsAndTrims() {
        val entries = mutableListOf<Pair<String, String>>()
        val inputs = listOf(
            "no_equals_here",
            "simple=value",
            "  spaced_key  =  spaced_value  ",
            "multi=a=b=c",
            "empty_value=",
            "=empty_key",
        )
        for (input in inputs) {
            KeyValueSettingsParser.parseEntry(input) { key, value ->
                entries += key to value
            }
        }

        assertEquals(
            listOf(
                "simple" to "value",
                "spaced_key" to "spaced_value",
                "multi" to "a=b=c",
                "empty_value" to "",
                "" to "empty_key",
            ),
            entries,
        )
    }

    @Test fun forEachEntryStreamsFilteredEntriesInOrder() {
        val fromNull = mutableListOf<Pair<String, String>>()
        KeyValueSettingsParser.forEachEntry(null) { k, v -> fromNull += k to v }
        assertEquals(emptyList(), fromNull)

        val entries = mutableListOf<Pair<String, String>>()
        KeyValueSettingsParser.forEachEntry(
            "# header\n" +
                "\n" +
                "malformed line without equals\n" +
                "  alpha = 1  \r\n" +
                "   # another comment\n" +
                "expr = x=y=z\n" +
                "alpha = 2\n",
        ) { key, value ->
            entries += key to value
        }

        assertEquals(
            listOf(
                "alpha" to "1",
                "expr" to "x=y=z",
                "alpha" to "2",
            ),
            entries,
        )
    }

    @Test fun parseBooleanOrNullDecodesValidAndRejectsInvalid() {
        for (truthy in listOf("true", "TRUE", "True", "tRuE", "1")) {
            assertEquals(true, KeyValueSettingsParser.parseBooleanOrNull(truthy), "expected true for '$truthy'")
        }
        for (falsy in listOf("false", "FALSE", "False", "fAlSe", "0")) {
            assertEquals(false, KeyValueSettingsParser.parseBooleanOrNull(falsy), "expected false for '$falsy'")
        }
        for (invalid in listOf("", "yes", "no", "on", "off", "2", "-1", "banana", " true ")) {
            assertNull(KeyValueSettingsParser.parseBooleanOrNull(invalid), "expected null for '$invalid'")
        }
    }
}
