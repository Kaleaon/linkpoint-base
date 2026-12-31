package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.ImDialog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PresenceAndAutoResponseTest {
    private val selfId = Uuid.parse("11111111-1111-1111-1111-111111111111")!!
    private val friendId = Uuid.parse("22222222-2222-2222-2222-222222222222")!!
    private val strangerId = Uuid.parse("33333333-3333-3333-3333-333333333333")!!

    private val fullConfig =
        PresenceAutoResponseConfig(
            awayMessage = "Away text",
            busyMessage = "Busy text",
            onlineAutoResponseEnabled = true,
            onlineAutoResponseMessage = "Online text",
            nonFriendAutoResponseEnabled = true,
            nonFriendAutoResponseMessage = "Non-friend text",
            mutedAutoResponseEnabled = true,
            mutedAutoResponseMessage = "Muted text",
        )

    @Suppress("LongParameterList")
    private fun eval(
        policy: PresenceAutoResponsePolicy = PresenceAutoResponsePolicy(),
        status: PresenceStatus = PresenceStatus.ONLINE,
        config: PresenceAutoResponseConfig = fullConfig,
        senderId: Uuid = strangerId,
        dialog: Int = ImDialog.MESSAGE_FROM_AGENT,
        fromGroup: Boolean = false,
        offline: Int = 0,
        nowMs: Long = 1_000L,
        isFriend: Boolean = false,
        isMuted: Boolean = false,
    ): PresenceAutoResponseDecision? =
        policy.evaluateReply(
            status = status,
            config = config,
            senderId = senderId,
            selfId = selfId,
            dialog = dialog,
            fromGroup = fromGroup,
            offline = offline,
            nowMs = nowMs,
            isFriend = isFriend,
            isMuted = isMuted,
        )

    @Test
    fun presenceStatusFromKeyParsesCaseInsensitivelyAndDefaultsOnline() {
        assertEquals(PresenceStatus.AWAY, PresenceStatus.fromKey("away"))
        assertEquals(PresenceStatus.BUSY, PresenceStatus.fromKey("  BUSY "))
        assertEquals(PresenceStatus.ONLINE, PresenceStatus.fromKey("online"))
        assertEquals(PresenceStatus.ONLINE, PresenceStatus.fromKey("unknown"))
        assertEquals(PresenceStatus.ONLINE, PresenceStatus.fromKey(null))
    }

    @Test
    fun evaluatesMutedBusyAndAwayPrecedence() {
        val mutedDecision = eval(status = PresenceStatus.BUSY, isMuted = true)
        assertEquals(PresenceAutoResponseMode.MUTED, mutedDecision?.mode)
        assertEquals("Muted text", mutedDecision?.message)

        val mutedSuppressed =
            eval(
                status = PresenceStatus.BUSY,
                config = fullConfig.copy(mutedAutoResponseEnabled = false),
                isMuted = true,
            )
        assertNull(mutedSuppressed)

        val busyDecision = eval(status = PresenceStatus.BUSY, senderId = friendId, isFriend = true)
        assertEquals(PresenceAutoResponseMode.BUSY, busyDecision?.mode)
        assertEquals("Busy text", busyDecision?.message)

        val awayDecision = eval(status = PresenceStatus.AWAY, senderId = friendId, isFriend = true)
        assertEquals(PresenceAutoResponseMode.AWAY, awayDecision?.mode)
        assertEquals("Away text", awayDecision?.message)
    }

    @Test
    fun evaluatesOnlineAndNonFriendModes() {
        val onlineDecision = eval(status = PresenceStatus.ONLINE, senderId = friendId, isFriend = true)
        assertEquals(PresenceAutoResponseMode.ONLINE, onlineDecision?.mode)
        assertEquals("Online text", onlineDecision?.message)

        val nonFriendConfig = fullConfig.copy(onlineAutoResponseEnabled = false)
        assertNull(eval(config = nonFriendConfig, senderId = friendId, isFriend = true))

        val nonFriendDecision = eval(config = nonFriendConfig, senderId = strangerId, isFriend = false)
        assertEquals(PresenceAutoResponseMode.NON_FRIEND, nonFriendDecision?.mode)
        assertEquals("Non-friend text", nonFriendDecision?.message)
    }

    @Test
    fun blocksReplyLoopsOfflineGroupObjectAndSelfMessages() {
        val policy = PresenceAutoResponsePolicy()
        val config = PresenceAutoResponseConfig(awayMessage = "AFK")

        assertNull(eval(policy, PresenceStatus.AWAY, config, dialog = ImDialog.BUSY_AUTO_RESPONSE))
        assertNull(eval(policy, PresenceStatus.AWAY, config, offline = 1))
        assertNull(eval(policy, PresenceStatus.AWAY, config, fromGroup = true))
        assertNull(eval(policy, PresenceStatus.AWAY, config, dialog = ImDialog.MESSAGE_FROM_OBJECT))
        assertNull(eval(policy, PresenceStatus.AWAY, config, senderId = selfId))
        assertNull(eval(policy, PresenceStatus.AWAY, config, senderId = Uuid.ZERO))
    }

    @Test
    fun enforcesPerSenderCooldownAndClearHistory() {
        val policy = PresenceAutoResponsePolicy(cooldownMs = 60_000L)
        val config = PresenceAutoResponseConfig(awayMessage = "BRB")

        assertNotNull(eval(policy, PresenceStatus.AWAY, config, senderId = friendId, nowMs = 10_000L))
        assertNull(eval(policy, PresenceStatus.AWAY, config, senderId = friendId, nowMs = 69_999L))
        assertNotNull(eval(policy, PresenceStatus.AWAY, config, senderId = strangerId, nowMs = 10_500L))
        assertNotNull(eval(policy, PresenceStatus.AWAY, config, senderId = friendId, nowMs = 70_000L))

        policy.clearHistory()
        assertNotNull(eval(policy, PresenceStatus.AWAY, config, senderId = friendId, nowMs = 70_001L))
    }
}
