package app.linkpoint.core.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * U-62 trust-rank tests (pure, commonTest): the client-side ladder and
 * the local-default policy. The thresholds are Linkpoint-chosen
 * heuristics (see [TrustRank]) — VRChat's inner workings are hidden,
 * so no threshold here is VRChat's.
 */
class TrustRankTest {

    private fun rank(ageDays: Long?, friend: Boolean = false, groups: Int = 0, muted: Boolean = false) =
        TrustRank.forAvatar(ageDays, friend, groups, muted)

    @Test fun ladderByAge() {
        assertEquals(TrustRank.VISITOR, rank(null))
        assertEquals(TrustRank.VISITOR, rank(0))
        assertEquals(TrustRank.VISITOR, rank(6))
        assertEquals(TrustRank.NEW_USER, rank(7))
        assertEquals(TrustRank.NEW_USER, rank(29))
        assertEquals(TrustRank.USER, rank(30))
        assertEquals(TrustRank.USER, rank(179))
        assertEquals(TrustRank.KNOWN_USER, rank(180))
        assertEquals(TrustRank.KNOWN_USER, rank(364))
        // A year old with no friend and no shared group stops at Known.
        assertEquals(TrustRank.KNOWN_USER, rank(365))
        assertEquals(TrustRank.KNOWN_USER, rank(900))
    }

    @Test fun trustedNeedsAYearPlusATie() {
        assertEquals(TrustRank.TRUSTED_USER, rank(365, friend = true))
        assertEquals(TrustRank.TRUSTED_USER, rank(365, groups = 1))
        assertEquals(TrustRank.TRUSTED_USER, rank(900, friend = true, groups = 3))
    }

    @Test fun friendIsAtLeastAUser() {
        assertEquals(TrustRank.USER, rank(null, friend = true))
        assertEquals(TrustRank.USER, rank(3, friend = true))
        assertEquals(TrustRank.USER, rank(20, friend = true))
        // A friend's age still counts above User.
        assertEquals(TrustRank.KNOWN_USER, rank(200, friend = true))
    }

    @Test fun nuisanceAlwaysWins() {
        assertEquals(TrustRank.NUISANCE, rank(900, friend = true, groups = 5, muted = true))
        assertEquals(TrustRank.NUISANCE, rank(null, muted = true))
    }

    @Test fun labels() {
        assertEquals("Visitor", TrustRank.VISITOR.label)
        assertEquals("New User", TrustRank.NEW_USER.label)
        assertEquals("User", TrustRank.USER.label)
        assertEquals("Known User", TrustRank.KNOWN_USER.label)
        assertEquals("Trusted User", TrustRank.TRUSTED_USER.label)
        assertEquals("Nuisance", TrustRank.NUISANCE.label)
    }

    @Test fun suggestLocalMutePolicy() {
        assertTrue(TrustRank.suggestLocalMute(TrustRank.NUISANCE, 1))
        assertTrue(TrustRank.suggestLocalMute(TrustRank.NUISANCE, 100))
        assertTrue(TrustRank.suggestLocalMute(TrustRank.VISITOR, 10))
        assertTrue(TrustRank.suggestLocalMute(TrustRank.VISITOR, 50))
        assertFalse(TrustRank.suggestLocalMute(TrustRank.VISITOR, 9))
        assertFalse(TrustRank.suggestLocalMute(TrustRank.VISITOR, 1))
        assertFalse(TrustRank.suggestLocalMute(TrustRank.NEW_USER, 100))
        assertFalse(TrustRank.suggestLocalMute(TrustRank.USER, 100))
        assertFalse(TrustRank.suggestLocalMute(TrustRank.TRUSTED_USER, 100))
    }
}
