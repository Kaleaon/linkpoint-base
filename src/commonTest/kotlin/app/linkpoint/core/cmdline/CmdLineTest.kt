package app.linkpoint.core.cmdline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CmdLine (U-65): word parsing, the calc evaluator, dice parsing, the
 * camera copy/paste spec, and the per-word settings round-trip. The
 * session dispatch (teleport/camera/AO/bandwidth verbs) is covered by
 * `OmnifilterSessionTest` on the JVM, where a scripted socket can
 * prove the wire.
 */
class CmdLineTest {

    @Test fun firstWordAndArgs() {
        assertEquals("gtp", CmdLine.firstWord("gtp 128 128 30"))
        assertEquals("gtp", CmdLine.firstWord("  gtp 128 128"))
        assertEquals("", CmdLine.firstWord("   "))
        assertEquals("/touch", CmdLine.firstWord("/touch 11111111-2222-3333-4444-555555555555"))
        assertEquals("128 128 30", CmdLine.argsAfter("gtp 128 128 30"))
        assertEquals("", CmdLine.argsAfter("tph"))
        assertEquals("a b", CmdLine.argsAfter("  calc   a b  "))
    }

    @Test fun parsePosition() {
        assertEquals(Triple(128f, 128f, 30f), CmdLine.parsePosition("128 128 30"))
        val noZ = CmdLine.parsePosition("128 128")
        assertNotNull(noZ)
        assertTrue(noZ.third.isNaN())
        assertNull(CmdLine.parsePosition("128"))
        assertNull(CmdLine.parsePosition("128 128 30 40"))
        assertNull(CmdLine.parsePosition("128 nope 30"))
        assertNull(CmdLine.parsePosition(""))
    }

    @Test fun parseDice() {
        assertEquals(1 to 6, CmdLine.parseDice(""))
        assertEquals(2 to 6, CmdLine.parseDice("2"))
        assertEquals(3 to 20, CmdLine.parseDice("3 20"))
        assertNull(CmdLine.parseDice("0"))
        assertNull(CmdLine.parseDice("101"))
        assertNull(CmdLine.parseDice("2 1"))
        assertNull(CmdLine.parseDice("2 1001"))
        assertNull(CmdLine.parseDice("a b"))
        assertNull(CmdLine.parseDice("1 2 3"))
    }

    @Test fun calcEvaluatesArithmetic() {
        assertEquals(4.0, CmdLine.evaluateCalc("2+2"))
        assertEquals(14.0, CmdLine.evaluateCalc("2 + 3 * 4"))
        assertEquals(20.0, CmdLine.evaluateCalc("(2 + 3) * 4"))
        assertEquals(2.5, CmdLine.evaluateCalc("5 / 2"))
        assertEquals(-3.0, CmdLine.evaluateCalc("-3"))
        assertEquals(1.0, CmdLine.evaluateCalc("10 - 3 * 3"))
        assertEquals(2.0, CmdLine.evaluateCalc("  8 / 4  "))
    }

    @Test fun calcRejectsBadInput() {
        assertNull(CmdLine.evaluateCalc(""))
        assertNull(CmdLine.evaluateCalc("2 +"))
        assertNull(CmdLine.evaluateCalc("(2 + 3"))
        assertNull(CmdLine.evaluateCalc("2 / 0"))
        assertNull(CmdLine.evaluateCalc("hello"))
        assertNull(CmdLine.evaluateCalc("2 % 3"))
        assertNull(CmdLine.evaluateCalc("2 + 2 junk"))
    }

    @Test fun formatNumberPrintsIntegralsPlainly() {
        assertEquals("4", CmdLine.formatNumber(4.0))
        assertEquals("2.5", CmdLine.formatNumber(2.5))
        assertEquals("-3", CmdLine.formatNumber(-3.0))
    }

    @Test fun cameraSpecRoundTrip() {
        val spec = CmdLine.CameraSpec(Triple(1f, 2f, 3f), Triple(4f, 5f, 6f), 0.5f)
        val text = CmdLine.formatCameraSpec(spec.position, spec.focus, spec.roll)
        assertEquals("1,2,3|4,5,6|0.5", text)
        assertEquals(spec, CmdLine.parseCameraSpec(text))
        assertNull(CmdLine.parseCameraSpec("1,2,3|4,5,6"))
        assertNull(CmdLine.parseCameraSpec("1,2|4,5,6|0"))
        assertNull(CmdLine.parseCameraSpec("a,b,c|d,e,f|g"))
        // Roll 0 prints plainly.
        assertEquals("1,2,3|4,5,6|0", CmdLine.formatCameraSpec(Triple(1f, 2f, 3f), Triple(4f, 5f, 6f), 0f))
    }

    @Test fun shippedDefaultsAreFirestormWords() {
        val settings = CmdLineSettings.DEFAULT
        assertTrue(settings.enabled)
        assertEquals("gtp", settings.word(CmdLine.Command.TELEPORT_POSITION))
        assertEquals("tph", settings.word(CmdLine.Command.TELEPORT_HOME))
        assertEquals("dd", settings.word(CmdLine.Command.DRAW_DISTANCE))
        assertEquals("bw", settings.word(CmdLine.Command.BANDWIDTH))
        assertEquals("rolld", settings.word(CmdLine.Command.DICE))
        assertEquals("calc", settings.word(CmdLine.Command.CALC))
        assertEquals("/touch", settings.word(CmdLine.Command.TOUCH))
        assertEquals(CmdLine.Command.TELEPORT_HOME, settings.commandForWord("tph"))
        assertNull(settings.commandForWord("notaword"))
        assertNull(settings.commandForWord(""))
    }

    @Test fun settingsRoundTrip() {
        val custom = CmdLineSettings(enabled = false, words = CmdLineSettings.DEFAULT.words + ("TELEPORT_HOME" to "gohome"))
        val parsed = CmdLineSettings.parse(custom.serialize())
        assertEquals(custom, parsed)
        assertEquals("gohome", parsed.word(CmdLine.Command.TELEPORT_HOME))
        assertFalse(parsed.enabled)
    }

    @Test fun settingsParseIsTolerant() {
        val parsed = CmdLineSettings.parse("# linkpoint-cmdline v1\nenabled=false\nword.TELEPORT_HOME=gohome\nword.BOGUS=x\nnonsense\n")
        assertFalse(parsed.enabled)
        assertEquals("gohome", parsed.word(CmdLine.Command.TELEPORT_HOME))
        // A missing word falls back to its Firestorm default.
        assertEquals("gtp", parsed.word(CmdLine.Command.TELEPORT_POSITION))
        // An empty word disables that command (it can never match).
        val disabled = CmdLineSettings.parse("word.TELEPORT_HOME=\n")
        assertEquals("", disabled.word(CmdLine.Command.TELEPORT_HOME))
        assertNull(disabled.commandForWord("tph"))
    }

    @Test fun everyCommandHasAWord() {
        // No command ships wordless (except by user configuration): the
        // dispatch can always name the word it consumed.
        for (command in CmdLine.Command.entries) {
            assertTrue(command.defaultWord.isNotEmpty(), command.name)
        }
        assertEquals(CmdLine.Command.entries.size, CmdLine.Command.entries.map { it.defaultWord }.toSet().size)
    }
}
