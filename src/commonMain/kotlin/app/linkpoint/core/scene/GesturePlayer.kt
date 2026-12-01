package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/**
 * What a gesture step needs from its host (U-60): the session
 * implements this over its own verbs, so the player itself stays
 * testable without a session. [sleepMs] is injectable so tests never
 * really sleep; [isAnimationPlaying] answers from the sim-signaled
 * set, which is the only prompt signal that an animation has ended.
 */
interface GestureActions {
    suspend fun startAnimation(id: Uuid)
    suspend fun stopAnimation(id: Uuid)
    suspend fun say(text: String)
    suspend fun triggerSound(id: Uuid)
    suspend fun sleepMs(ms: Long)
    fun isAnimationPlaying(id: Uuid): Boolean
}

/**
 * Plays a parsed [Gesture] step by step (U-60, design §14): Animation
 * steps start / stop through the host's verbs, Chat steps are said in
 * local chat, Sound steps are triggered at the avatar, Wait steps
 * sleep (forTime) or poll the animations this gesture started until
 * none is playing (forAnimation). The for-animation wait is capped at
 * [waitForAnimationCapMs] — a gesture animation the sim never
 * re-signals as ended must not hang the gesture forever (F60.1);
 * after the cap the player moves on. A play runs to completion unless
 * the caller cancels its scope; steps are sequential, never parallel.
 */
class GesturePlayer(
    private val actions: GestureActions,
    private val waitForAnimationCapMs: Long = 30_000L,
    private val waitPollMs: Long = 100L,
) {
    suspend fun play(gesture: Gesture) {
        val started = LinkedHashSet<Uuid>()
        for (step in gesture.steps) {
            when (step) {
                is GestureStep.Animation -> {
                    if (step.start) {
                        actions.startAnimation(step.id)
                        started += step.id
                    } else {
                        actions.stopAnimation(step.id)
                        started -= step.id
                    }
                }
                is GestureStep.Sound -> actions.triggerSound(step.id)
                is GestureStep.Chat -> actions.say(step.text)
                is GestureStep.Wait -> {
                    if (step.forTime) actions.sleepMs((step.seconds * 1000f).toLong().coerceAtLeast(0L))
                    if (step.forAnimation) {
                        // Wait until none of this gesture's started
                        // animations is still playing, capped at
                        // [waitForAnimationCapMs] of waited time — a
                        // gesture animation the sim never re-signals
                        // as ended must not hang the gesture forever
                        // (F60.1). Elapsed time is counted from the
                        // polls themselves, never the wall clock, so
                        // the cap is exact even when sleep is injected.
                        var elapsed = 0L
                        while (started.any { actions.isAnimationPlaying(it) } && elapsed < waitForAnimationCapMs) {
                            actions.sleepMs(waitPollMs)
                            elapsed += waitPollMs
                        }
                        started.removeAll { !actions.isAnimationPlaying(it) }
                    }
                }
            }
        }
    }
}
