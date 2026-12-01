package app.linkpoint.core.scene

import kotlinx.datetime.Clock

/**
 * The Director playback clock (§14 U-66 (15)): the wall clock the
 * playback machine runs on. U-72's recorder reuses this same clock —
 * it must not re-implement pace/lock. Tests substitute [FakeDirectorClock].
 */
fun interface DirectorClock {
    fun nowMs(): Long
}

/** The real wall clock. */
object SystemDirectorClock : DirectorClock {
    override fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()
}

/** A controllable clock for tests. */
class FakeDirectorClock(var nowMs: Long = 0L) : DirectorClock {
    override fun nowMs(): Long = nowMs
    fun advance(ms: Long) { nowMs += ms }
}

/**
 * The recorder seam's frame clock (survey (7)): the film keeps real
 * time — a late frame is repeated. Frame [index] covers the wall-time
 * window [index × 1000/fps, (index+1) × 1000/fps), so any present time
 * inside the window re-presents the same frame; frames are never
 * skipped to catch up. Pure, no state.
 */
object DirectorFrameClock {
    /** The frame index live at [elapsedMs] after playback started, at [fps]. */
    fun frameIndexAt(elapsedMs: Long, fps: Int): Long {
        require(fps > 0) { "fps must be > 0" }
        return elapsedMs * fps / 1000
    }

    /** The presentation time of frame [index] at [fps] (ms after playback start). */
    fun presentationTimeMs(frameIndex: Long, fps: Int): Long {
        require(fps > 0) { "fps must be > 0" }
        return frameIndex * 1000 / fps
    }
}
