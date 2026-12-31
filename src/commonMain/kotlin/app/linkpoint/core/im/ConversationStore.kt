package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * How long a typing indication survives without its StopTyping.
 * The protocol has no expiry of its own — stops are authoritative and
 * a message from the typer clears the state — but typing IMs are
 * ordinary UDP traffic and a stop can be lost, so the core expires a
 * stale indication rather than showing "typing" forever. The value is
 * a local choice (no source pins one), set well above the few seconds
 * a sender's client takes to give up and send the stop itself.
 */
const val TYPING_EXPIRY_MS = 10_000L

/** Default Firestorm-aligned group chat snooze duration (15 minutes = 900 seconds). */
const val DEFAULT_GROUP_SNOOZE_DURATION_MS = 15L * 60L * 1_000L

/** Sentinel deadline indicating a conversation is snoozed until explicitly cleared. */
const val SNOOZE_INDEFINITE = Long.MAX_VALUE

/**
 * One IM conversation's shell-facing state (design §14 U-18).
 *
 * [key] is the conversation key the chat model already uses — the IM
 * session id on the conversation's [app.linkpoint.core.model.ChatEntry]
 * rows: the two agent ids XORed for a one-to-one conversation, the
 * group id for a group session, the session id for a conference.
 * [unread] counts inbound conversation text the shell has not marked
 * read. [typing] holds the agents currently shown as typing (never
 * ourselves — the session filters our own indications out before they
 * reach the store). [lastActivityMs] is the session clock of the last
 * message in either direction, for shells that sort conversations by
 * recency. [snoozedUntilMs] is the session-clock deadline until which
 * unread counts and alert triggers are suppressed (`null` when not
 * snoozed, [SNOOZE_INDEFINITE] when snoozed indefinitely).
 */
data class ConversationState(
    val key: Uuid,
    val unread: Int = 0,
    val typing: Set<Uuid> = emptySet(),
    val lastActivityMs: Long = 0,
    val snoozedUntilMs: Long? = null,
)

/**
 * Per-conversation unread counts and typing state (design §14 U-18),
 * fed by [app.linkpoint.core.ViewerSession] at its IM delivery points.
 *
 * Unread semantics follow the viewers this core mirrors: a message
 * counts when it is conversation text (a one-to-one IM, or session
 * traffic in a group/conference session) from someone else, delivered
 * while that conversation is not the shell's active one. System lines
 * (offers, notices, votes, friendship and teleport traffic) are not
 * conversation text and never count; neither do our own messages,
 * muted senders (the session suppresses those before they reach the
 * chat model, so they never arrive here), or object IMs (one-shot
 * deliveries with no conversation key in the chat model). Messages
 * the grid held for offline delivery count like any other inbound
 * text — they arrive at login, when no conversation is active yet.
 * Reading is the shell's call: it marks a conversation read when the
 * user opens it, and names the active conversation so its traffic
 * stops counting while it is on screen.
 *
 * Typing semantics: StartTyping (IM dialog 41) adds the sender to the
 * conversation's typing set, StopTyping (42) removes them, and a real
 * message from the sender removes them too (they stopped typing to
 * send it). An indication also expires after [TYPING_EXPIRY_MS] —
 * [sweepTyping] applies the expiry, driven by the session's watchdog;
 * [typingIn] filters expired entries on read as well, so a reader
 * never sees a stale typer even between sweeps.
 */
class ConversationStore {
    private val _conversations = MutableStateFlow<Map<Uuid, ConversationState>>(emptyMap())
    val conversations: StateFlow<Map<Uuid, ConversationState>> = _conversations

    /** Typing deadlines (session clock) per conversation, per agent; values are immutable snapshots. */
    private val typingDeadlines = SynchronizedMap<Uuid, Map<Uuid, Long>>()

    /** The unread count of one conversation (0 when it has no state). */
    fun unreadIn(key: Uuid): Int = _conversations.value[key]?.unread ?: 0

    /** The sum of every conversation's unread count — the shell's total badge. */
    val totalUnread: Int get() = _conversations.value.values.sumOf { it.unread }

    /** The agents currently typing in [key], with expired indications filtered out. */
    fun typingIn(
        key: Uuid,
        nowMs: Long,
    ): Set<Uuid> {
        val state = _conversations.value[key]
        return if (state == null || state.typing.isEmpty()) {
            emptySet()
        } else {
            val deadlines = typingDeadlines[key]
            if (deadlines == null) {
                state.typing
            } else {
                state.typing.filter { id -> (deadlines[id] ?: 0L) > nowMs }.toSet()
            }
        }
    }

    /**
     * Record inbound conversation text in [key]. Counts as unread
     * unless [active] (the shell has this conversation on screen) or
     * currently snoozed at [nowMs]. Either way the sender has stopped
     * typing to send, so their typing indication in this conversation
     * clears and [ConversationState.lastActivityMs] updates.
     */
    fun noteInbound(
        key: Uuid,
        fromId: Uuid,
        active: Boolean,
        nowMs: Long,
    ) {
        clearTyping(key, fromId)
        _conversations.update { cur ->
            val old = cur[key] ?: ConversationState(key)
            val until = old.snoozedUntilMs
            val snoozed = until != null && (until == SNOOZE_INDEFINITE || nowMs < until)
            val nextSnoozedUntil = if (snoozed) until else null
            cur + (
                key to
                    old.copy(
                        unread = if (active || snoozed) old.unread else old.unread + 1,
                        lastActivityMs = nowMs,
                        snoozedUntilMs = nextSnoozedUntil,
                    )
            )
        }
    }

    /**
     * Snooze [key] for [durationMs] starting at [nowMs] (or indefinitely
     * when [durationMs] is [SNOOZE_INDEFINITE]). While snoozed, inbound
     * messages stay in the chat log and update activity, but unread
     * counts do not increment. Passing a non-positive [durationMs] clears
     * any active snooze.
     */
    fun snooze(
        key: Uuid,
        durationMs: Long = DEFAULT_GROUP_SNOOZE_DURATION_MS,
        nowMs: Long,
    ) {
        if (durationMs <= 0L) {
            clearSnooze(key)
            return
        }
        val until =
            if (durationMs == SNOOZE_INDEFINITE || nowMs > Long.MAX_VALUE - durationMs) {
                SNOOZE_INDEFINITE
            } else {
                nowMs + durationMs
            }
        _conversations.update { cur ->
            val old = cur[key] ?: ConversationState(key)
            cur + (key to old.copy(snoozedUntilMs = until))
        }
    }

    /** Clear any active snooze on [key] so unread counting resumes immediately. */
    fun clearSnooze(key: Uuid) {
        _conversations.update { cur ->
            val old = cur[key] ?: return@update cur
            if (old.snoozedUntilMs == null) cur else cur + (key to old.copy(snoozedUntilMs = null))
        }
    }

    /** True when [key] is snoozed at [nowMs]. */
    fun isSnoozed(
        key: Uuid,
        nowMs: Long,
    ): Boolean {
        val until = _conversations.value[key]?.snoozedUntilMs ?: return false
        return until == SNOOZE_INDEFINITE || nowMs < until
    }

    /**
     * Expire timed snoozes whose deadline has passed. Returns true when
     * anything changed. Driven by the session's watchdog so snooze state
     * clears promptly even while a conversation is idle.
     */
    fun sweepSnoozes(nowMs: Long): Boolean {
        var changed = false
        _conversations.update { cur ->
            var next = cur
            for ((key, state) in cur) {
                val until = state.snoozedUntilMs ?: continue
                if (until != SNOOZE_INDEFINITE && until <= nowMs) {
                    changed = true
                    next = next + (key to state.copy(snoozedUntilMs = null))
                }
            }
            next
        }
        return changed
    }

    /** Record our own message in [key]: activity only — our sends never count as unread. */
    fun noteOutbound(
        key: Uuid,
        nowMs: Long,
    ) {
        _conversations.update { cur ->
            val old = cur[key] ?: ConversationState(key)
            cur + (key to old.copy(lastActivityMs = nowMs))
        }
    }

    /** The shell read [key]: its unread count resets to zero. */
    fun markRead(key: Uuid) {
        _conversations.update { cur ->
            val old = cur[key] ?: return@update cur
            if (old.unread == 0) cur else cur + (key to old.copy(unread = 0))
        }
    }

    /** A typing indication from [agentId] in [key]: dialog 41 starts (and refreshes), 42 stops. */
    fun noteTyping(
        key: Uuid,
        agentId: Uuid,
        typing: Boolean,
        nowMs: Long,
    ) {
        if (typing) {
            val cur = typingDeadlines[key] ?: emptyMap()
            typingDeadlines[key] = cur + (agentId to nowMs + TYPING_EXPIRY_MS)
            _conversations.update { map ->
                val old = map[key] ?: ConversationState(key)
                if (agentId in old.typing) map else map + (key to old.copy(typing = old.typing + agentId))
            }
        } else {
            clearTyping(key, agentId)
        }
    }

    /** Drop every typing indication in [key] (the session ended, so nobody is typing in it). */
    fun clearTyping(key: Uuid) {
        typingDeadlines.remove(key)
        _conversations.update { cur ->
            val old = cur[key] ?: return@update cur
            if (old.typing.isEmpty()) cur else cur + (key to old.copy(typing = emptySet()))
        }
    }

    private fun clearTyping(
        key: Uuid,
        agentId: Uuid,
    ) {
        val cur = typingDeadlines[key]
        if (cur != null && agentId in cur) {
            val next = cur - agentId
            if (next.isEmpty()) typingDeadlines.remove(key) else typingDeadlines[key] = next
        }
        _conversations.update { map ->
            val old = map[key] ?: return@update map
            if (agentId !in old.typing) map else map + (key to old.copy(typing = old.typing - agentId))
        }
    }

    /**
     * Expire typing indications whose deadline has passed. Returns
     * true when anything changed. Driven by the session's watchdog so
     * the published state clears even while the session is idle.
     */
    fun sweepTyping(nowMs: Long): Boolean {
        var changed = false
        for ((key, deadlines) in typingDeadlines.entriesSnapshot()) {
            val expired = deadlines.filterValues { it <= nowMs }.keys
            if (expired.isEmpty()) continue
            val kept = deadlines - expired
            if (kept.isEmpty()) typingDeadlines.remove(key) else typingDeadlines[key] = kept
            _conversations.update { cur ->
                val old = cur[key] ?: return@update cur
                val keptTyping = old.typing - expired
                if (keptTyping == old.typing) {
                    cur
                } else {
                    changed = true
                    cur + (key to old.copy(typing = keptTyping))
                }
            }
        }
        return changed
    }

    /** Forget one conversation's state entirely (the conversation itself is gone). */
    fun forget(key: Uuid) {
        typingDeadlines.remove(key)
        _conversations.update { it - key }
    }

    fun clear() {
        typingDeadlines.clear()
        _conversations.value = emptyMap()
    }
}
