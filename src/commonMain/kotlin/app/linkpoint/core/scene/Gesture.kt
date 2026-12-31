package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/**
 * A gesture asset (U-60, design §14): the viewer's keyframed
 * animation / sound / chat sequence, stored as an inventory item
 * (asset type 21) and played by [GesturePlayer].
 *
 * Format (LibreMetaverse `AssetGesture`, mirroring the official
 * viewer's LLGesture — version 2 line-oriented text):
 * ```
 * 2
 * <trigger key byte>
 * <trigger key mask uint>
 * <trigger string>
 * <replace-with string>
 * <step count>
 * <step type int>            (0 Animation, 1 Sound, 2 Chat, 3 Wait, 4 EOF)
 *   Animation: <name> / <animation uuid> / <flags: 0 = start, 1 = stop>
 *   Sound:     <name> / <sound uuid> / <flags, ignored>
 *   Chat:      <text> / <flags, ignored>
 *   Wait:      <seconds, 6 decimals> / <flags: bit0 wait-for-time, bit1 wait-for-animation>
 *   EOF:       ends the sequence (remaining lines are ignored)
 * ```
 * [parse] is strict: a bad version, a truncated body, a negative or
 * oversized step count (greater than [MAX_STEPS]), or an unknown step
 * type returns null rather than a half-parsed gesture.
 */
data class Gesture(
    val triggerKey: Int,
    val triggerKeyMask: Long,
    val trigger: String,
    val replaceWith: String,
    val steps: List<GestureStep>,
) {
    companion object {
        const val MAX_STEPS: Int = 4_096
        private const val MAX_INITIAL_STEP_CAPACITY: Int = 256

        fun parse(bytes: ByteArray): Gesture? {
            val lines = bytes.decodeToString().split('\n')
            var i = 0

            fun next(): String? = if (i < lines.size) lines[i++] else null
            val version = next()?.trim()?.toIntOrNull() ?: return null
            if (version != 2) return null
            val key = next()?.trim()?.toIntOrNull() ?: return null
            val mask = next()?.trim()?.toLongOrNull() ?: return null
            val trigger = next() ?: return null
            val replaceWith = next() ?: return null
            val count = next()?.trim()?.toIntOrNull() ?: return null
            if (count < 0 || count > MAX_STEPS) return null
            val initialCapacity = minOf(count, lines.size - i, MAX_INITIAL_STEP_CAPACITY)
            val steps = ArrayList<GestureStep>(initialCapacity)
            repeat(count) {
                val type = next()?.trim()?.toIntOrNull() ?: return null
                when (type) {
                    4 -> return Gesture(key, mask, trigger, replaceWith, steps)
                    0 -> {
                        val name = next() ?: return null
                        val id = next()?.trim()?.let { runCatching { Uuid.fromString(it) }.getOrNull() } ?: return null
                        val flags = next()?.trim()?.toIntOrNull() ?: return null
                        steps += GestureStep.Animation(id, name, flags == 0)
                    }
                    1 -> {
                        val name = next()?.replace("\r", "") ?: return null
                        val id = next()?.trim()?.let { runCatching { Uuid.fromString(it) }.getOrNull() } ?: return null
                        next() ?: return null // flags, ignored (libomv writes "0")
                        steps += GestureStep.Sound(id, name)
                    }
                    2 -> {
                        val text = next() ?: return null
                        next() ?: return null // flags, ignored (libomv writes "0")
                        steps += GestureStep.Chat(text)
                    }
                    3 -> {
                        val seconds = next()?.trim()?.toFloatOrNull() ?: return null
                        val flags = next()?.trim()?.toIntOrNull() ?: return null
                        steps += GestureStep.Wait(seconds, flags and 0x01 != 0, flags and 0x02 != 0)
                    }
                    else -> return null
                }
            }
            return Gesture(key, mask, trigger, replaceWith, steps)
        }
    }
}

/** One step of a gesture sequence ([Gesture]). */
sealed interface GestureStep {
    /** Start (or stop) an animation by asset id. */
    data class Animation(
        val id: Uuid,
        val name: String,
        val start: Boolean,
    ) : GestureStep

    /** Play a sound by asset id. */
    data class Sound(
        val id: Uuid,
        val name: String,
    ) : GestureStep

    /** Say text in local chat. */
    data class Chat(
        val text: String,
    ) : GestureStep

    /**
     * Wait. [forTime] waits [seconds]; [forAnimation] waits until the
     * animations this gesture started are no longer playing (capped —
     * see [GesturePlayer]). A step with neither flag set is a no-op.
     */
    data class Wait(
        val seconds: Float,
        val forTime: Boolean,
        val forAnimation: Boolean,
    ) : GestureStep
}
