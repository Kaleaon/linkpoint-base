package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.ImDialog
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Resident presence status shared across Linkpoint shells.
 *
 * [AWAY] and [BUSY] both set `AgentControl.AWAY` (`0x8000000L`) in outgoing
 * `AgentUpdate` packets so remote viewers and scripts observe simulator Away
 * state, while [ONLINE] clears the flag.
 */
enum class PresenceStatus(
    val label: String,
    val shortLabel: String,
) {
    ONLINE("Online", "Online"),
    AWAY("Away", "Away"),
    BUSY("Busy (Do Not Disturb)", "Busy"),
    ;

    companion object {
        fun fromKey(raw: String?): PresenceStatus {
            val key = raw?.trim() ?: return ONLINE
            return entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: ONLINE
        }
    }
}

/**
 * Multi-mode IM autoresponse configuration aligned with Firestorm privacy
 * preferences (Away, Busy, standalone Online, non-friend, and muted modes).
 */
data class PresenceAutoResponseConfig(
    val awayMessage: String = DEFAULT_AWAY_MESSAGE,
    val busyMessage: String = DEFAULT_BUSY_MESSAGE,
    val onlineAutoResponseEnabled: Boolean = false,
    val onlineAutoResponseMessage: String = DEFAULT_ONLINE_AUTO_RESPONSE_MESSAGE,
    val nonFriendAutoResponseEnabled: Boolean = false,
    val nonFriendAutoResponseMessage: String = DEFAULT_NON_FRIEND_AUTO_RESPONSE_MESSAGE,
    val mutedAutoResponseEnabled: Boolean = false,
    val mutedAutoResponseMessage: String = DEFAULT_MUTED_AUTO_RESPONSE_MESSAGE,
) {
    companion object {
        const val DEFAULT_AWAY_MESSAGE =
            "I am currently away from my device and will reply when I return."
        const val DEFAULT_BUSY_MESSAGE =
            "I am in Busy mode right now and cannot respond to messages."
        const val DEFAULT_ONLINE_AUTO_RESPONSE_MESSAGE =
            "I am currently online, but using auto-response and will reply when available."
        const val DEFAULT_NON_FRIEND_AUTO_RESPONSE_MESSAGE =
            "I am currently only responding to friends and will reply when available."
        const val DEFAULT_MUTED_AUTO_RESPONSE_MESSAGE =
            "You have been muted and your messages are not being received."
    }
}

/** Autoresponse mode matched by [PresenceAutoResponsePolicy.evaluateReply], ordered by precedence. */
enum class PresenceAutoResponseMode(
    val label: String,
) {
    MUTED("Muted"),
    BUSY("Busy"),
    AWAY("Away"),
    ONLINE("Auto-Response"),
    NON_FRIEND("Non-Friend"),
}

/** Typed autoresponse decision returned by [PresenceAutoResponsePolicy.evaluateReply]. */
data class PresenceAutoResponseDecision(
    val mode: PresenceAutoResponseMode,
    val message: String,
)

/**
 * Loop-safe, per-sender rate-limited IM autoresponse policy.
 *
 * Evaluates inbound 1:1 IMs against [PresenceStatus] and
 * [PresenceAutoResponseConfig], sending at most one dialog-20
 * (`ImDialog.BUSY_AUTO_RESPONSE`) reply per unique sender within [cooldownMs]
 * (default 10 minutes).
 *
 * Never replies to offline IMs, group IMs, object IMs, self messages, zero-UUID
 * senders, or inbound dialog-20 autoresponses.
 */
class PresenceAutoResponsePolicy(
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val lock = SynchronizedObject()
    private val lastRepliedBySender = LinkedHashMap<Uuid, Long>()

    fun clearHistory() {
        synchronized(lock) {
            lastRepliedBySender.clear()
        }
    }

    /**
     * Evaluates whether an inbound IM should trigger a dialog-20 autoresponse.
     *
     * Precedence order:
     * 1. Muted (when [isMuted] is true: sends muted reply if enabled, otherwise suppresses all replies)
     * 2. Busy ([PresenceStatus.BUSY])
     * 3. Away ([PresenceStatus.AWAY])
     * 4. Standalone Online autoresponse ([PresenceAutoResponseConfig.onlineAutoResponseEnabled])
     * 5. Non-friend autoresponse ([PresenceAutoResponseConfig.nonFriendAutoResponseEnabled] when `!isFriend`)
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun evaluateReply(
        status: PresenceStatus,
        config: PresenceAutoResponseConfig,
        senderId: Uuid,
        selfId: Uuid?,
        dialog: Int,
        fromGroup: Boolean,
        offline: Int,
        nowMs: Long,
        isFriend: Boolean = false,
        isMuted: Boolean = false,
    ): PresenceAutoResponseDecision? {
        if (dialog != ImDialog.MESSAGE_FROM_AGENT || fromGroup || offline != 0) return null
        if (senderId == Uuid.ZERO || senderId == selfId) return null

        val decision =
            selectDecision(status, config, isFriend = isFriend, isMuted = isMuted) ?: return null

        synchronized(lock) {
            val prev = lastRepliedBySender[senderId]
            if (prev != null && (nowMs - prev) in 0L until cooldownMs) {
                return null
            }
            // Refresh insertion order so eviction always drops the oldest reply.
            lastRepliedBySender.remove(senderId)
            lastRepliedBySender[senderId] = nowMs
            if (lastRepliedBySender.size > MAX_TRACKED_SENDERS) {
                val oldestKey = lastRepliedBySender.keys.firstOrNull()
                if (oldestKey != null) {
                    lastRepliedBySender.remove(oldestKey)
                }
            }
        }
        return decision
    }

    private fun selectDecision(
        status: PresenceStatus,
        config: PresenceAutoResponseConfig,
        isFriend: Boolean,
        isMuted: Boolean,
    ): PresenceAutoResponseDecision? =
        when {
            isMuted ->
                if (config.mutedAutoResponseEnabled) {
                    PresenceAutoResponseDecision(
                        mode = PresenceAutoResponseMode.MUTED,
                        message =
                            config.mutedAutoResponseMessage
                                .trim()
                                .ifBlank { PresenceAutoResponseConfig.DEFAULT_MUTED_AUTO_RESPONSE_MESSAGE },
                    )
                } else {
                    null
                }
            status == PresenceStatus.BUSY ->
                PresenceAutoResponseDecision(
                    mode = PresenceAutoResponseMode.BUSY,
                    message =
                        config.busyMessage
                            .trim()
                            .ifBlank { PresenceAutoResponseConfig.DEFAULT_BUSY_MESSAGE },
                )
            status == PresenceStatus.AWAY ->
                PresenceAutoResponseDecision(
                    mode = PresenceAutoResponseMode.AWAY,
                    message =
                        config.awayMessage
                            .trim()
                            .ifBlank { PresenceAutoResponseConfig.DEFAULT_AWAY_MESSAGE },
                )
            config.onlineAutoResponseEnabled ->
                PresenceAutoResponseDecision(
                    mode = PresenceAutoResponseMode.ONLINE,
                    message =
                        config.onlineAutoResponseMessage
                            .trim()
                            .ifBlank { PresenceAutoResponseConfig.DEFAULT_ONLINE_AUTO_RESPONSE_MESSAGE },
                )
            config.nonFriendAutoResponseEnabled && !isFriend ->
                PresenceAutoResponseDecision(
                    mode = PresenceAutoResponseMode.NON_FRIEND,
                    message =
                        config.nonFriendAutoResponseMessage
                            .trim()
                            .ifBlank { PresenceAutoResponseConfig.DEFAULT_NON_FRIEND_AUTO_RESPONSE_MESSAGE },
                )
            else -> null
        }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 10L * 60L * 1_000L
        private const val MAX_TRACKED_SENDERS = 256
    }
}
