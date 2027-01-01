package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-60: the LibreMetaverse v2 gesture asset format (AssetGesture.cs,
 * as implemented in [Gesture.parse] — one field per line: version,
 * trigger key, trigger key mask, trigger string, replace-with string,
 * step count, then per step a type line (0 Animation, 1 Sound,
 * 2 Chat, 3 Wait, 4 EOF) followed by that step's own lines).
 * Strict parse: malformed shapes return null, never a half-gesture.
 */
class GestureTest {
    private val animId = Uuid(11L, 22L)
    private val soundId = Uuid(33L, 44L)

    private fun gestureText(
        stepLines: List<String>,
        count: Int,
        version: String = "2",
    ) = (listOf(version, "65", "2", "hello", "") + count.toString() + stepLines)
        .joinToString("\n")
        .encodeToByteArray()

    @Test fun parsesEveryStepKind() {
        val bytes =
            gestureText(
                listOf(
                    "0",
                    "Wave",
                    animId.toString(),
                    "0",
                    "1",
                    "Boom",
                    soundId.toString(),
                    "0",
                    "2",
                    "Hello, world!",
                    "0",
                    "3",
                    "1.500000",
                    "1",
                    "3",
                    "0.000000",
                    "2",
                ),
                count = 5,
            )
        val g = Gesture.parse(bytes)
        assertTrue(g != null, "expected a gesture, got null")
        assertEquals(65, g.triggerKey)
        assertEquals(2L, g.triggerKeyMask)
        assertEquals("hello", g.trigger)
        assertEquals("", g.replaceWith)
        assertEquals(5, g.steps.size)
        assertEquals(GestureStep.Animation(animId, "Wave", start = true), g.steps[0])
        assertEquals(GestureStep.Sound(soundId, "Boom"), g.steps[1])
        assertEquals(GestureStep.Chat("Hello, world!"), g.steps[2])
        assertEquals(GestureStep.Wait(1.5f, forTime = true, forAnimation = false), g.steps[3])
        assertEquals(GestureStep.Wait(0f, forTime = false, forAnimation = true), g.steps[4])
    }

    @Test fun animationStopFlagParses() {
        val bytes = gestureText(listOf("0", "Wave", animId.toString(), "1"), count = 1)
        val g = Gesture.parse(bytes)
        assertTrue(g != null)
        assertEquals(GestureStep.Animation(animId, "Wave", start = false), g.steps[0])
    }

    @Test fun eofStepEndsTheSequenceEarly() {
        val bytes =
            gestureText(
                listOf("0", "Wave", animId.toString(), "0", "4"),
                count = 3,
            )
        val g = Gesture.parse(bytes)
        assertTrue(g != null)
        assertEquals(1, g.steps.size)
        assertEquals(GestureStep.Animation(animId, "Wave", start = true), g.steps[0])
    }

    @Test fun zeroStepsParses() {
        val bytes = gestureText(emptyList(), count = 0)
        val g = Gesture.parse(bytes)
        assertTrue(g != null)
        assertTrue(g.steps.isEmpty())
    }

    @Test fun badVersionIsNull() {
        assertNull(Gesture.parse(gestureText(listOf("0", "Wave", animId.toString(), "0"), count = 1, version = "1")))
    }

    @Test fun truncatedStepsAreNull() {
        assertNull(Gesture.parse(gestureText(listOf("0", "Wave", animId.toString(), "0"), count = 2)))
    }

    @Test fun negativeCountIsNull() {
        assertNull(Gesture.parse(gestureText(emptyList(), count = -1)))
    }

    @Test fun intMaxValueCountIsNullWithoutOom() {
        val crafted = "2\n0\n0\n\n\n2147483647\n".encodeToByteArray()
        assertNull(Gesture.parse(crafted))
        assertNull(Gesture.parse(gestureText(emptyList(), count = Int.MAX_VALUE)))
    }

    @Test fun largeStepCountIsNullWithoutOom() {
        assertNull(Gesture.parse(gestureText(emptyList(), count = 100_000_000)))
        assertNull(Gesture.parse(gestureText(emptyList(), count = Gesture.MAX_STEPS + 1)))
    }

    @Test fun unknownStepIsNull() {
        assertNull(Gesture.parse(gestureText(listOf("9"), count = 1)))
    }

    @Test fun garbageIsNull() {
        assertNull(Gesture.parse("not a gesture".encodeToByteArray()))
        assertNull(Gesture.parse(ByteArray(0)))
    }

    @Test fun encodeRoundTripsAllStepKinds() {
        val original =
            Gesture(
                triggerKey = 113,
                triggerKeyMask = 3L,
                trigger = "/wave",
                replaceWith = "*waves warmly*",
                steps =
                    listOf(
                        GestureStep.Animation(animId, "Wave Start", start = true),
                        GestureStep.Animation(animId, "Wave Stop", start = false),
                        GestureStep.Sound(soundId, "Chime"),
                        GestureStep.Chat("Hello everyone!"),
                        GestureStep.Wait(1.25f, forTime = true, forAnimation = false),
                        GestureStep.Wait(0f, forTime = false, forAnimation = true),
                        GestureStep.Wait(2.5f, forTime = true, forAnimation = true),
                        GestureStep.Wait(0f, forTime = false, forAnimation = false),
                    ),
            )
        val encoded = Gesture.encode(original)
        val parsed = Gesture.parse(encoded)
        assertEquals(original, parsed)
        assertEquals(original, Gesture.parse(original.encode()))
    }

    @Test fun encodeRoundTripsEmptySteps() {
        val original =
            Gesture(
                triggerKey = 0,
                triggerKeyMask = 0L,
                trigger = "",
                replaceWith = "",
                steps = emptyList(),
            )
        val parsed = Gesture.parse(Gesture.encode(original))
        assertEquals(original, parsed)
    }
}
