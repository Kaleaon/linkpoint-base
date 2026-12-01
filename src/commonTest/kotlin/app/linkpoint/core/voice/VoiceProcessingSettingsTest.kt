package app.linkpoint.core.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * U-62 voice-processing settings tests (pure, commonTest): the viewer
 * defaults (`VoiceEchoCancellation` 1, `VoiceAutomaticGainControl` 1,
 * `VoiceNoiseSuppressionLevel` 4 = VeryHigh, `llwebrtc.cpp:579-612` @
 * cf586871) and the `# linkpoint-voice-processing-settings v1` format
 * round-trip, including its tolerant parse.
 */
class VoiceProcessingSettingsTest {

    @Test fun defaultsMatchTheViewer() {
        val s = VoiceProcessingSettings.DEFAULT
        assertTrue(s.echoCancellation)
        assertTrue(s.automaticGainControl)
        assertEquals(VoiceProcessingSettings.NS_VERY_HIGH, s.noiseSuppressionLevel)
        assertEquals(4, s.noiseSuppressionLevel)
    }

    @Test fun roundTrip() {
        val s = VoiceProcessingSettings(echoCancellation = false, automaticGainControl = false, noiseSuppressionLevel = 2)
        assertEquals(s, VoiceProcessingSettings.parse(s.serialize()))
        assertEquals(VoiceProcessingSettings.DEFAULT, VoiceProcessingSettings.parse(VoiceProcessingSettings.DEFAULT.serialize()))
    }

    @Test fun parseIsTolerant() {
        val s = VoiceProcessingSettings.parse(
            "# linkpoint-voice-processing-settings v1\n" +
                "# a comment\n" +
                "\n" +
                "echo_cancellation=false\n" +
                "noise_suppression_level=1\n" +
                "unknown_key=whatever\n" +
                "automatic_gain_control=banana\n",
        )
        assertFalse(s.echoCancellation)
        assertTrue(s.automaticGainControl) // unparseable bool fails safe to the default (on)
        assertEquals(1, s.noiseSuppressionLevel)
    }

    @Test fun noiseLevelClamps() {
        assertEquals(4, VoiceProcessingSettings.parse("noise_suppression_level=9").noiseSuppressionLevel)
        assertEquals(0, VoiceProcessingSettings.parse("noise_suppression_level=-3").noiseSuppressionLevel)
        assertEquals(4, VoiceProcessingSettings.parse("noise_suppression_level=xyz").noiseSuppressionLevel)
        assertEquals(0, VoiceProcessingSettings.parse("noise_suppression_level=0").noiseSuppressionLevel)
    }

    @Test fun emptyTextIsDefaults() {
        assertEquals(VoiceProcessingSettings.DEFAULT, VoiceProcessingSettings.parse(""))
        assertEquals(VoiceProcessingSettings.DEFAULT, VoiceProcessingSettings.parse("# only a comment\n"))
    }
}
