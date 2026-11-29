package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.FriendRights
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-16 friend removal + rights codecs: field orders are
 * message_template.msg's (TerminateFriendship Low 300, GrantUserRights
 * Low 320, ChangeUserRights Low 321), cross-checked against
 * LibreMetaverse's FriendsManager senders/handlers and OpenSim's
 * FriendsModule / LLClientView. Builders are read back field by field;
 * replies are built in template order and parsed.
 */
class FriendCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val friend = Uuid(505L, 606L)
    private val other = Uuid(707L, 808L)

    @Test fun terminateFriendshipCarriesAgentSessionAndOther() {
        val out = Messages.terminateFriendship(agent, session, friend)
        assertEquals(Msg.TerminateFriendship, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(friend, r.uuid()) // ExBlock.OtherID
        assertEquals(0, r.remaining)
    }

    @Test fun grantUserRightsCarriesOneRightsBlock() {
        val out = Messages.grantUserRights(agent, session, friend, FriendRights.SEE_ONLINE or FriendRights.MODIFY_OBJECTS)
        assertEquals(Msg.GrantUserRights, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(1, r.u8()) // one Rights block
        assertEquals(friend, r.uuid()) // AgentRelated
        assertEquals(5, r.s32()) // RelatedRights: see-online (1) | modify-objects (4)
        assertEquals(0, r.remaining)
    }

    @Test fun grantUserRightsFullRevokeIsZero() {
        val out = Messages.grantUserRights(agent, session, friend, FriendRights.NONE)
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); assertEquals(1, r.u8()); assertEquals(friend, r.uuid())
        assertEquals(0, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test fun friendRightsBitValuesMatchTheProtocol() {
        // LibreMetaverse's FriendRights, pinned by its own protocol tests.
        assertEquals(0, FriendRights.NONE)
        assertEquals(1, FriendRights.SEE_ONLINE)
        assertEquals(2, FriendRights.SEE_ON_MAP)
        assertEquals(4, FriendRights.MODIFY_OBJECTS)
        assertEquals(7, FriendRights.ALL)
    }

    @Test fun changeUserRightsParsesGranterAndBlocks() {
        // Template order: AgentData{AgentID} (no session id), then the
        // variable Rights blocks {AgentRelated, RelatedRights S32}.
        val body = WireWriter().uuid(agent).u8(2)
            .uuid(friend).s32(3)
            .uuid(other).s32(0)
            .toByteArray()
        val m = Messages.parse(Msg.ChangeUserRights, body) as Incoming.FriendRightsChanged
        assertEquals(agent, m.granterId)
        assertEquals(listOf(friend to 3, other to 0), m.changes)
    }

    @Test fun changeUserRightsWithNoBlocksParsesEmpty() {
        val body = WireWriter().uuid(agent).u8(0).toByteArray()
        val m = Messages.parse(Msg.ChangeUserRights, body) as Incoming.FriendRightsChanged
        assertEquals(agent, m.granterId)
        assertTrue(m.changes.isEmpty())
    }

    @Test fun terminateFriendshipParsesOtherId() {
        // Inbound shape (OpenSim's SendTerminateFriend): AgentData names
        // the recipient, ExBlock.OtherID names the ex-friend.
        val body = WireWriter().uuid(agent).uuid(session).uuid(friend).toByteArray()
        val m = Messages.parse(Msg.TerminateFriendship, body) as Incoming.FriendshipTerminated
        assertEquals(friend, m.otherId)
    }
}
