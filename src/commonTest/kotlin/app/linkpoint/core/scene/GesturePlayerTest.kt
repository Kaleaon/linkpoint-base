package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * U-60: the gesture player walks its steps in order — animation starts
 * and stops, chat is said, sounds trigger, waits sleep, and a
 * wait-for-animation polls the sim-signaled set with the 30 s cap.
 */
class GesturePlayerTest {

    private val animId = Uuid(11L, 22L)
    private val soundId = Uuid(33L, 44L)

    private class FakeActions : GestureActions {
        val calls = ArrayList<String>()
        var playingForPolls = -1 // polls for which isAnimationPlaying stays true (-1 = never)
        var alwaysPlaying = false
        private var polls = 0

        override suspend fun startAnimation(id: Uuid) {
            calls += "start:$id"
        }

        override suspend fun stopAnimation(id: Uuid) {
            calls += "stop:$id"
        }

        override suspend fun say(text: String) {
            calls += "say:$text"
        }

        override suspend fun triggerSound(id: Uuid) {
            calls += "sound:$id"
        }

        override suspend fun sleepMs(ms: Long) {
            calls += "sleep:$ms"
        }

        override fun isAnimationPlaying(id: Uuid): Boolean {
            polls++
            if (alwaysPlaying) return true
            return playingForPolls >= 0 && polls <= playingForPolls
        }
    }

    @Test fun playsStepsInOrder() = runTest {
        val actions = FakeActions()
        val player = GesturePlayer(actions)
        val gesture = Gesture(
            triggerKey = 0, triggerKeyMask = 0, trigger = "", replaceWith = "",
            steps = listOf(
                GestureStep.Animation(animId, "Wave", start = true),
                GestureStep.Chat("Hello!"),
                GestureStep.Sound(soundId, "Boom"),
                GestureStep.Wait(1.5f, forTime = true, forAnimation = false),
                GestureStep.Animation(animId, "Wave", start = false),
            ),
        )
        player.play(gesture)
        assertEquals(
            listOf(
                "start:$animId",
                "say:Hello!",
                "sound:$soundId",
                "sleep:1500",
                "stop:$animId",
            ),
            actions.calls,
        )
    }

    @Test fun waitForAnimationPollsUntilPlaying() = runTest {
        val actions = FakeActions().also { it.playingForPolls = 2 }
        val player = GesturePlayer(actions)
        player.play(
            Gesture(
                triggerKey = 0, triggerKeyMask = 0, trigger = "", replaceWith = "",
                steps = listOf(
                    GestureStep.Animation(animId, "Wave", start = true),
                    GestureStep.Wait(0f, forTime = false, forAnimation = true),
                ),
            ),
        )
        // Playing for the first two polls, then ended: two 100 ms polls.
        assertEquals(listOf("start:$animId", "sleep:100", "sleep:100"), actions.calls)
    }

    @Test fun waitForAnimationCapsAtThirtySeconds() = runTest {
        val actions = FakeActions().also { it.alwaysPlaying = true }
        val player = GesturePlayer(actions)
        player.play(
            Gesture(
                triggerKey = 0, triggerKeyMask = 0, trigger = "", replaceWith = "",
                steps = listOf(
                    GestureStep.Animation(animId, "Wave", start = true),
                    GestureStep.Wait(0f, forTime = false, forAnimation = true),
                ),
            ),
        )
        // The animation never ends: 30 s / 100 ms polls, then the cap stops the wait.
        assertEquals(1 + 300, actions.calls.size)
        assertEquals("start:$animId", actions.calls.first())
        assertEquals("sleep:100", actions.calls.last())
    }
}
