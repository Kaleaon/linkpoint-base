package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.net.GroupRoleChange
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-14 group codecs: field orders are message_template.msg's, cross-checked
 * against LibreMetaverse's GroupManager senders and OpenSim's client stack.
 * Builders are read back field by field; replies are built in template order
 * and parsed.
 */
class GroupCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val group = Uuid(505L, 606L)
    private val other = Uuid(707L, 808L)
    private val role = Uuid(909L, 1010L)

    @Test fun noticesListRequestCarriesTheGroup() {
        val out = Messages.groupNoticesListRequest(agent, session, group)
        assertEquals(Msg.GroupNoticesListRequest, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(group, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun noticesListReplyParsesSummaries() {
        val notice = Uuid(111L, 222L)
        val body = WireWriter().uuid(agent).uuid(group)
            .u8(1).uuid(notice).u32(1_700_000_000L).str2("Poster Name").str2("A subject").bool(true).u8(3)
            .toByteArray()
        val m = Messages.parse(Msg.GroupNoticesListReply, body) as Incoming.GroupNoticesList
        assertEquals(group, m.groupId)
        assertEquals(1, m.entries.size)
        val e = m.entries[0]
        assertEquals(notice, e.id)
        assertEquals(1_700_000_000L, e.timestampSec)
        assertEquals("Poster Name", e.fromName)
        assertEquals("A subject", e.subject)
        assertTrue(e.hasAttachment)
        assertEquals(3, e.assetType)
    }

    @Test fun groupNoticeRequestCarriesOnlyTheNoticeId() {
        val notice = Uuid(111L, 222L)
        val out = Messages.groupNoticeRequest(agent, session, notice)
        assertEquals(Msg.GroupNoticeRequest, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(notice, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun profileRequestAndReply() {
        val out = Messages.groupProfileRequest(agent, session, group)
        assertEquals(Msg.GroupProfileRequest, out.id)
        val r0 = WireReader(out.body)
        assertEquals(agent, r0.uuid()); assertEquals(session, r0.uuid()); assertEquals(group, r0.uuid())

        val insignia = Uuid(1212L, 1313L)
        val body = WireWriter().uuid(agent)
            .uuid(group).str1("Test Group").str2("A charter").bool(true).str1("Member")
            .u64(0x1_0000_0001L).uuid(insignia).uuid(other).s32(100).bool(true).s32(42)
            .s32(17).s32(3).bool(false).bool(true).uuid(role)
            .toByteArray()
        val m = Messages.parse(Msg.GroupProfileReply, body) as Incoming.GroupProfileReply
        val p = m.profile
        assertEquals(group, p.id)
        assertEquals("Test Group", p.name)
        assertEquals("A charter", p.charter)
        assertTrue(p.showInList)
        assertEquals("Member", p.memberTitle)
        assertEquals(0x1_0000_0001L, p.powers)
        assertEquals(insignia, p.insigniaId)
        assertEquals(other, p.founderId)
        assertEquals(100, p.membershipFee)
        assertTrue(p.openEnrollment)
        assertEquals(42, p.money)
        assertEquals(17, p.memberCount)
        assertEquals(3, p.roleCount)
        assertFalse(p.allowPublish)
        assertTrue(p.maturePublish)
        assertEquals(role, p.ownerRoleId)
    }

    @Test fun membersRequestAndReply() {
        val request = Uuid(1414L, 1515L)
        val out = Messages.groupMembersRequest(agent, session, group, request)
        assertEquals(Msg.GroupMembersRequest, out.id)
        val r0 = WireReader(out.body)
        assertEquals(agent, r0.uuid()); assertEquals(session, r0.uuid()); assertEquals(group, r0.uuid()); assertEquals(request, r0.uuid())

        val body = WireWriter().uuid(agent).uuid(group).uuid(request).s32(2)
            .u8(2)
            .uuid(other).s32(512).str1("Online").u64(7L).str1("Officer").bool(false)
            .uuid(agent).s32(0).str1("Offline").u64(1L).str1("Member").bool(true)
            .toByteArray()
        val m = Messages.parse(Msg.GroupMembersReply, body) as Incoming.GroupMembersData
        assertEquals(group, m.groupId)
        assertEquals(request, m.requestId)
        assertEquals(2, m.memberCount)
        assertEquals(2, m.members.size)
        assertEquals(other, m.members[0].id)
        assertEquals(512, m.members[0].contribution)
        assertEquals("Online", m.members[0].onlineStatus)
        assertEquals(7L, m.members[0].powers)
        assertEquals("Officer", m.members[0].title)
        assertFalse(m.members[0].isOwner)
        assertTrue(m.members[1].isOwner)
    }

    @Test fun roleDataRequestAndReply() {
        val request = Uuid(1616L, 1717L)
        val out = Messages.groupRoleDataRequest(agent, session, group, request)
        assertEquals(Msg.GroupRoleDataRequest, out.id)
        val body = WireWriter().uuid(agent).uuid(group).uuid(request).s32(1)
            .u8(1).uuid(role).str1("Officers").str1("Officer").str1("Runs things").u64(0xFFL).u32(5)
            .toByteArray()
        val m = Messages.parse(Msg.GroupRoleDataReply, body) as Incoming.GroupRolesData
        assertEquals(group, m.groupId)
        assertEquals(1, m.roleCount)
        val parsed = m.roles[0]
        assertEquals(role, parsed.id)
        assertEquals("Officers", parsed.name)
        assertEquals("Officer", parsed.title)
        assertEquals("Runs things", parsed.description)
        assertEquals(0xFFL, parsed.powers)
        assertEquals(5, parsed.memberCount)
    }

    @Test fun titlesRequestAndReply() {
        val request = Uuid(1818L, 1919L)
        val out = Messages.groupTitlesRequest(agent, session, group, request)
        assertEquals(Msg.GroupTitlesRequest, out.id)
        val body = WireWriter().uuid(agent).uuid(group).uuid(request)
            .u8(2).str1("Member").uuid(role).bool(false).str1("Officer").uuid(other).bool(true)
            .toByteArray()
        val m = Messages.parse(Msg.GroupTitlesReply, body) as Incoming.GroupTitlesData
        assertEquals(group, m.groupId)
        assertEquals(2, m.titles.size)
        assertEquals("Member", m.titles[0].title)
        assertFalse(m.titles[0].selected)
        assertEquals("Officer", m.titles[1].title)
        assertTrue(m.titles[1].selected)
        assertEquals(other, m.titles[1].roleId)
    }

    @Test fun createGroupRequestFieldsAndReply() {
        val insignia = Uuid(1212L, 1313L)
        val out = Messages.createGroupRequest(agent, session, "New Group", "Charter text", true, insignia, 100, true, false, true)
        assertEquals(Msg.CreateGroupRequest, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals("New Group", r.str1()); assertEquals("Charter text", r.str2())
        assertTrue(r.bool()); assertEquals(insignia, r.uuid()); assertEquals(100, r.s32())
        assertTrue(r.bool()); assertFalse(r.bool()); assertTrue(r.bool())
        assertEquals(0, r.remaining)

        val body = WireWriter().uuid(agent).uuid(group).bool(true).str1("Success").toByteArray()
        val m = Messages.parse(Msg.CreateGroupReply, body) as Incoming.GroupCreated
        assertEquals(group, m.groupId); assertTrue(m.success); assertEquals("Success", m.message)
    }

    @Test fun joinLeaveEjectInviteRoundTrips() {
        val join = Messages.joinGroupRequest(agent, session, group)
        assertEquals(Msg.JoinGroupRequest, join.id)
        val rj = WireReader(join.body)
        assertEquals(agent, rj.uuid()); assertEquals(session, rj.uuid()); assertEquals(group, rj.uuid())

        val joinReply = Messages.parse(
            Msg.JoinGroupReply,
            WireWriter().uuid(agent).uuid(group).bool(true).toByteArray(),
        ) as Incoming.GroupJoined
        assertEquals(group, joinReply.groupId); assertTrue(joinReply.success)

        val leave = Messages.leaveGroupRequest(agent, session, group)
        assertEquals(Msg.LeaveGroupRequest, leave.id)
        val leaveReply = Messages.parse(
            Msg.LeaveGroupReply,
            WireWriter().uuid(agent).uuid(group).bool(false).toByteArray(),
        ) as Incoming.GroupLeft
        assertEquals(group, leaveReply.groupId); assertFalse(leaveReply.success)

        val eject = Messages.ejectGroupMemberRequest(agent, session, group, listOf(other, agent))
        assertEquals(Msg.EjectGroupMemberRequest, eject.id)
        val re = WireReader(eject.body)
        assertEquals(agent, re.uuid()); assertEquals(session, re.uuid()); assertEquals(group, re.uuid())
        assertEquals(2, re.u8()); assertEquals(other, re.uuid()); assertEquals(agent, re.uuid())

        val ejectReply = Messages.parse(
            Msg.EjectGroupMemberReply,
            WireWriter().uuid(agent).uuid(group).bool(true).toByteArray(),
        ) as Incoming.GroupMemberEjected
        assertEquals(group, ejectReply.groupId); assertTrue(ejectReply.success)

        val invite = Messages.inviteGroupRequest(agent, session, group, listOf(other to role))
        assertEquals(Msg.InviteGroupRequest, invite.id)
        val ri = WireReader(invite.body)
        assertEquals(agent, ri.uuid()); assertEquals(session, ri.uuid()); assertEquals(group, ri.uuid())
        assertEquals(1, ri.u8()); assertEquals(other, ri.uuid()); assertEquals(role, ri.uuid())

        val response = Messages.parse(
            Msg.InviteGroupResponse,
            WireWriter().uuid(agent).uuid(other).uuid(group).uuid(role).s32(100).s32(42).toByteArray(),
        ) as Incoming.GroupInviteResponse
        assertEquals(other, response.inviteeId)
        assertEquals(group, response.groupId)
        assertEquals(100, response.membershipFee)
        assertEquals(42, response.groupLimit)
    }

    @Test fun updateGroupInfoFields() {
        val insignia = Uuid(1212L, 1313L)
        val out = Messages.updateGroupInfo(agent, session, group, "New charter", false, insignia, 0, false, true, false)
        assertEquals(Msg.UpdateGroupInfo, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(group, r.uuid())
        assertEquals("New charter", r.str2()); assertFalse(r.bool()); assertEquals(insignia, r.uuid())
        assertEquals(0, r.s32()); assertFalse(r.bool()); assertTrue(r.bool()); assertFalse(r.bool())
        assertEquals(0, r.remaining)
    }

    @Test fun roleChangesUseTheLibreMetaverseCodes() {
        val out = Messages.groupRoleChanges(
            agent, session, group,
            listOf(GroupRoleChange(role, other, add = true), GroupRoleChange(role, agent, add = false)),
        )
        assertEquals(Msg.GroupRoleChanges, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(group, r.uuid())
        assertEquals(2, r.u8())
        assertEquals(role, r.uuid()); assertEquals(other, r.uuid()); assertEquals(0L, r.u32()) // add
        assertEquals(role, r.uuid()); assertEquals(agent, r.uuid()); assertEquals(1L, r.u32()) // remove
    }

    @Test fun activateGroupCarriesTheGroupInsideAgentData() {
        val out = Messages.activateGroup(agent, session, group)
        assertEquals(Msg.ActivateGroup, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(group, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun groupTitleUpdateFields() {
        val out = Messages.groupTitleUpdate(agent, session, group, role)
        assertEquals(Msg.GroupTitleUpdate, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()); assertEquals(group, r.uuid()); assertEquals(role, r.uuid())
    }

    @Test fun setGroupAcceptNoticesHasBothBlocks() {
        val out = Messages.setGroupAcceptNotices(agent, session, group, acceptNotices = false, listInProfile = true)
        assertEquals(Msg.SetGroupAcceptNotices, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(group, r.uuid()); assertFalse(r.bool()) // Data: AcceptNotices
        assertTrue(r.bool()) // NewData: ListInProfile
        assertEquals(0, r.remaining)
    }

    @Test fun agentGroupDataUpdateUdpParsesMemberships() {
        val insignia = Uuid(1212L, 1313L)
        val body = WireWriter().uuid(agent)
            .u8(2)
            .uuid(group).u64(9L).bool(true).uuid(insignia).s32(256).str1("Test Group")
            .uuid(other).u64(0L).bool(false).uuid(Uuid.ZERO).s32(0).str1("Other Group")
            .toByteArray()
        val m = Messages.parse(Msg.AgentGroupDataUpdate, body) as Incoming.AgentGroupsData
        assertEquals(agent, m.agentId)
        assertEquals(2, m.groups.size)
        assertEquals(GroupInfo(group, "Test Group", true, 9L, insignia, 256), m.groups[0])
        assertEquals(GroupInfo(other, "Other Group", false), m.groups[1])
        assertNull(m.groups[1].insigniaId)
    }

    @Test fun groupDataUpdateParsesTitles() {
        val body = WireWriter()
            .u8(1).uuid(other).uuid(group).u64(3L).str1("Officer")
            .toByteArray()
        val m = Messages.parse(Msg.GroupDataUpdate, body) as Incoming.GroupTitlesUpdate
        assertEquals(1, m.entries.size)
        assertEquals(other, m.entries[0].agentId)
        assertEquals(group, m.entries[0].groupId)
        assertEquals(3L, m.entries[0].powers)
        assertEquals("Officer", m.entries[0].title)
    }

    @Test fun instantMessageDefaultsStayByteIdentical() {
        // The pre-U-14 shape: FromGroup false, empty binary bucket.
        val out = Messages.instantMessage(agent, session, "Sender Name", other, "hello")
        val m = Messages.parse(Msg.ImprovedInstantMessage, out.body) as Incoming.InstantMessage
        assertFalse(m.fromGroup)
        assertEquals(0, m.dialog)
        assertEquals(0, m.binaryBucket.size)
        assertEquals(Messages.imSessionId(agent, other), m.sessionId)
    }

    @Test fun instantMessageCarriesFromGroupAndBucket() {
        val bucket = byteArrayOf(0)
        val out = Messages.instantMessage(
            agent, session, "Sender Name", group, "session text",
            dialog = 17, sessionIdForIm = group, fromGroup = true, binaryBucket = bucket,
        )
        val m = Messages.parse(Msg.ImprovedInstantMessage, out.body) as Incoming.InstantMessage
        assertTrue(m.fromGroup)
        assertEquals(17, m.dialog)
        assertEquals(group, m.sessionId)
        assertArrayEquals(bucket, m.binaryBucket)
    }
}
