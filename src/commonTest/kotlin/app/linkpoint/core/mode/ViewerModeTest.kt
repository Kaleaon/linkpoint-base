package app.linkpoint.core.mode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-56: the mode enum, the per-mode defaults bundle, and the
 * per-account file format — pure, no sockets. Every pinned value is
 * traced to the session-297 survey (Scenegate SceneGate branch +
 * official viewer @ cf586871); the simplified 64 m draw distance is
 * this chunk's own choice (D56.1), not a Scenegate fact.
 */
class ViewerModeTest {

    @Test fun parseAcceptsSimplifiedCaseInsensitively() {
        assertEquals(ViewerMode.Simplified, ViewerMode.parse("simplified"))
        assertEquals(ViewerMode.Simplified, ViewerMode.parse("Simplified"))
        assertEquals(ViewerMode.Simplified, ViewerMode.parse("  SIMPLIFIED  "))
    }

    @Test fun parseFailsOpenToExtended() {
        assertEquals(ViewerMode.Extended, ViewerMode.parse("extended"))
        assertEquals(ViewerMode.Extended, ViewerMode.parse(null))
        assertEquals(ViewerMode.Extended, ViewerMode.parse(""))
        assertEquals(ViewerMode.Extended, ViewerMode.parse("bogus"))
        assertEquals(ViewerMode.Extended, ViewerMode.parse("basic"))
    }

    @Test fun freshInstallDefaultsToSimplifiedWithFirstRunPending() {
        val fresh = ViewerModeState.fresh()
        assertEquals(ViewerMode.Simplified, fresh.mode)
        assertTrue(fresh.firstRun)
        assertEquals(ViewerMode.DEFAULT_MODE, ViewerMode.Simplified)
    }

    @Test fun simplifiedDefaultsAreTheScenegateFaithfulValues() {
        val d = ViewerMode.Simplified.defaults
        // 64 m is D56.1 (chosen): half the 128f agentUpdate default,
        // double the official 32.0 auto-tune floor.
        assertEquals(64f, d.drawDistanceMeters)
        assertTrue(d.firstPersonAvatarVisible)
        assertEquals(CameraOffset(-2.0f, 0.0f, -0.4f), d.cameraOffsetRearView)
        assertEquals(1.3f, d.cameraOffsetScale)
    }

    @Test fun extendedDefaultsAreTheOfficialViewerValues() {
        val d = ViewerMode.Extended.defaults
        assertEquals(128f, d.drawDistanceMeters)
        assertFalse(d.firstPersonAvatarVisible)
        assertEquals(CameraOffset(-3.0f, 0.0f, 0.75f), d.cameraOffsetRearView)
        assertEquals(1.0f, d.cameraOffsetScale)
    }

    @Test fun serializeParseRoundTripsBothModes() {
        for (state in listOf(
            ViewerModeState(ViewerMode.Simplified, true),
            ViewerModeState(ViewerMode.Simplified, false),
            ViewerModeState(ViewerMode.Extended, true),
            ViewerModeState(ViewerMode.Extended, false),
        )) {
            assertEquals(state, ViewerModeState.parse(state.serialize()))
        }
    }

    @Test fun parseIgnoresCommentsBlankLinesAndUnknownKeys() {
        val parsed = ViewerModeState.parse(
            "# linkpoint-viewer-mode v1\n\nmode=extended\nskin=dark\nfirst_run=false\n",
        )
        assertEquals(ViewerModeState(ViewerMode.Extended, false), parsed)
    }

    @Test fun parseOfCorruptFileFailsOpenAndFailsSafe() {
        // Unknown mode -> Extended (never strip features on corrupt input);
        // unparseable first_run -> true (show onboarding once, never skip
        // it forever on a corrupt file).
        val parsed = ViewerModeState.parse("mode=bogus\nfirst_run=nope\n")
        assertEquals(ViewerMode.Extended, parsed.mode)
        assertTrue(parsed.firstRun)
        // A file with no mode line at all is a corrupt file, not a fresh
        // install: Extended, not the Simplified fresh default.
        assertEquals(ViewerMode.Extended, ViewerModeState.parse("first_run=false\n").mode)
        assertEquals(ViewerMode.Extended, ViewerModeState.parse("").mode)
    }

    @Test fun storedNamesAreScenegatesValues() {
        assertEquals("simplified", ViewerMode.Simplified.storedName)
        assertEquals("extended", ViewerMode.Extended.storedName)
    }
}
