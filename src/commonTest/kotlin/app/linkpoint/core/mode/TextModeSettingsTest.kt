package app.linkpoint.core.mode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextModeSettingsTest {

    @Test fun defaultsToFetchingAssets() {
        assertFalse(TextModeSettings.DEFAULT.noAssetFetch)
    }

    @Test fun roundTrip() {
        for (settings in listOf(TextModeSettings(false), TextModeSettings(true))) {
            assertEquals(settings, TextModeSettings.parse(settings.serialize()))
        }
    }

    @Test fun parseRecognizesBooleanFormsAndIgnoresNoise() {
        assertTrue(
            TextModeSettings.parse(
                "# linkpoint-text-mode-settings v1\n" +
                    "\n" +
                    "malformed_line\n" +
                    "unknown_key=true\n" +
                    "  no_asset_fetch = TRUE  \n",
            ).noAssetFetch,
        )
        assertTrue(TextModeSettings.parse("no_asset_fetch=1\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=false\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=FALSE\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=0\n").noAssetFetch)
    }

    @Test fun parseFailsSafeToFalseOnInvalidOrEmptyInput() {
        assertFalse(TextModeSettings.parse("").noAssetFetch)
        assertFalse(TextModeSettings.parse("# only comments\n\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=yes\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=2\n").noAssetFetch)
        assertFalse(TextModeSettings.parse("no_asset_fetch=\n").noAssetFetch)
        // Last key wins, and an invalid boolean still evaluates to false.
        assertFalse(TextModeSettings.parse("no_asset_fetch=true\nno_asset_fetch=banana\n").noAssetFetch)
        assertTrue(TextModeSettings.parse("no_asset_fetch=banana\nno_asset_fetch=1\n").noAssetFetch)
    }
}
