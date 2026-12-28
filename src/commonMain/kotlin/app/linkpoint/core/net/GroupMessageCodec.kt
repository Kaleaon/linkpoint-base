@file:Suppress("LongParameterList", "TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.GroupMember
import app.linkpoint.core.model.GroupNoticeSummary
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.GroupRole
import app.linkpoint.core.model.GroupTitleChoice

internal object GroupMessageCodec {
    private const val MAX_BLOCK_COUNT = 255

    private fun agentData(
        agentId: Uuid,
        sessionId: Uuid,
    ) = WireWriter().uuid(agentId).uuid(sessionId)

    fun groupNoticesListRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ): Outgoing = Outgoing(Msg.GroupNoticesListRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    fun groupNoticeRequest(
        agentId: Uuid,
        sessionId: Uuid,
        noticeId: Uuid,
    ): Outgoing = Outgoing(Msg.GroupNoticeRequest, agentData(agentId, sessionId).uuid(noticeId).toByteArray(), true)

    fun groupProfileRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ): Outgoing = Outgoing(Msg.GroupProfileRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    fun groupMembersRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.GroupMembersRequest,
            agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(),
            true,
        )

    fun groupRoleDataRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.GroupRoleDataRequest,
            agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(),
            true,
        )

    fun groupTitlesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.GroupTitlesRequest,
            agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(),
            true,
        )

    fun createGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        name: String,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid,
        membershipFee: Int,
        openEnrollment: Boolean,
        allowPublish: Boolean,
        maturePublish: Boolean,
    ): Outgoing =
        Outgoing(
            Msg.CreateGroupRequest,
            agentData(agentId, sessionId)
                .str1(name)
                .str2(charter)
                .bool(showInList)
                .uuid(insigniaId)
                .s32(membershipFee)
                .bool(openEnrollment)
                .bool(allowPublish)
                .bool(maturePublish)
                .toByteArray(),
            true,
        )

    fun updateGroupInfo(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid,
        membershipFee: Int,
        openEnrollment: Boolean,
        allowPublish: Boolean,
        maturePublish: Boolean,
    ): Outgoing =
        Outgoing(
            Msg.UpdateGroupInfo,
            agentData(agentId, sessionId)
                .uuid(groupId)
                .str2(charter)
                .bool(showInList)
                .uuid(insigniaId)
                .s32(membershipFee)
                .bool(openEnrollment)
                .bool(allowPublish)
                .bool(maturePublish)
                .toByteArray(),
            true,
        )

    fun groupRoleChanges(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        changes: List<GroupRoleChange>,
    ): Outgoing {
        require(changes.size in 1..MAX_BLOCK_COUNT) { "1..255 role changes per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(changes.size)
        changes.forEach { w.uuid(it.roleId).uuid(it.memberId).u32(it.changeCode) }
        return Outgoing(Msg.GroupRoleChanges, w.toByteArray(), true)
    }

    fun joinGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ): Outgoing = Outgoing(Msg.JoinGroupRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    fun ejectGroupMemberRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        ejecteeIds: List<Uuid>,
    ): Outgoing {
        require(ejecteeIds.size in 1..MAX_BLOCK_COUNT) { "1..255 ejectees per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(ejecteeIds.size)
        ejecteeIds.forEach { w.uuid(it) }
        return Outgoing(Msg.EjectGroupMemberRequest, w.toByteArray(), true)
    }

    fun leaveGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ): Outgoing = Outgoing(Msg.LeaveGroupRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    fun inviteGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        invites: List<Pair<Uuid, Uuid>>,
    ): Outgoing {
        require(invites.size in 1..MAX_BLOCK_COUNT) { "1..255 invitees per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(invites.size)
        invites.forEach { (invitee, role) -> w.uuid(invitee).uuid(role) }
        return Outgoing(Msg.InviteGroupRequest, w.toByteArray(), true)
    }

    fun activateGroup(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ): Outgoing = Outgoing(Msg.ActivateGroup, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    fun groupTitleUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        titleRoleId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.GroupTitleUpdate,
            agentData(agentId, sessionId).uuid(groupId).uuid(titleRoleId).toByteArray(),
            true,
        )

    fun setGroupAcceptNotices(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        acceptNotices: Boolean,
        listInProfile: Boolean,
    ): Outgoing =
        Outgoing(
            Msg.SetGroupAcceptNotices,
            agentData(agentId, sessionId)
                .uuid(groupId)
                .bool(acceptNotices)
                .bool(listInProfile)
                .toByteArray(),
            true,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.GroupNoticesListReply -> parseGroupNoticesList(r)
            Msg.CreateGroupReply -> {
                r.uuid()
                Incoming.GroupCreated(r.uuid(), r.bool(), r.str1())
            }
            Msg.JoinGroupReply -> {
                r.uuid()
                Incoming.GroupJoined(r.uuid(), r.bool())
            }
            Msg.EjectGroupMemberReply -> {
                r.uuid()
                val group = r.uuid()
                Incoming.GroupMemberEjected(group, r.bool())
            }
            Msg.LeaveGroupReply -> {
                r.uuid()
                Incoming.GroupLeft(r.uuid(), r.bool())
            }
            Msg.InviteGroupResponse ->
                Incoming.GroupInviteResponse(
                    r.uuid(),
                    r.uuid(),
                    r.uuid(),
                    r.uuid(),
                    r.s32(),
                    r.s32(),
                )
            Msg.GroupProfileReply -> parseGroupProfile(r)
            Msg.GroupMembersReply -> parseGroupMembers(r)
            Msg.GroupRoleDataReply -> parseGroupRoles(r)
            Msg.GroupTitlesReply -> parseGroupTitles(r)
            Msg.GroupDataUpdate ->
                Incoming.GroupTitlesUpdate(
                    List(r.u8()) { GroupTitleEntry(r.uuid(), r.uuid(), r.u64(), r.str1()) },
                )
            Msg.AgentGroupDataUpdate -> parseAgentGroups(r)
            else -> null
        }

    private fun parseGroupNoticesList(r: WireReader): Incoming.GroupNoticesList {
        r.uuid()
        val group = r.uuid()
        val entries =
            List(r.u8()) {
                GroupNoticeSummary(r.uuid(), r.u32(), r.str2(), r.str2(), r.bool(), r.u8())
            }
        return Incoming.GroupNoticesList(group, entries)
    }

    private fun parseGroupProfile(r: WireReader): Incoming.GroupProfileReply {
        r.uuid()
        val id = r.uuid()
        val name = r.str1()
        val charter = r.str2()
        val show = r.bool()
        val title = r.str1()
        val powers = r.u64()
        val insignia = r.uuid().takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
        val founder = r.uuid()
        val fee = r.s32()
        val open = r.bool()
        val money = r.s32()
        val members = r.s32()
        val roles = r.s32()
        val publish = r.bool()
        val mature = r.bool()
        val ownerRole = r.uuid()
        return Incoming.GroupProfileReply(
            GroupProfile(
                id,
                name,
                charter,
                show,
                title,
                powers,
                insignia,
                founder,
                fee,
                open,
                money,
                members,
                roles,
                publish,
                mature,
                ownerRole,
            ),
        )
    }

    private fun parseGroupMembers(r: WireReader): Incoming.GroupMembersData {
        r.uuid()
        val group = r.uuid()
        val request = r.uuid()
        val count = r.s32()
        val members =
            List(r.u8()) {
                GroupMember(r.uuid(), r.s32(), r.str1(), r.u64(), r.str1(), r.bool())
            }
        return Incoming.GroupMembersData(group, request, count, members)
    }

    private fun parseGroupRoles(r: WireReader): Incoming.GroupRolesData {
        r.uuid()
        val group = r.uuid()
        val request = r.uuid()
        val count = r.s32()
        val roles =
            List(r.u8()) {
                GroupRole(r.uuid(), r.str1(), r.str1(), r.str1(), r.u64(), r.u32().toInt())
            }
        return Incoming.GroupRolesData(group, request, count, roles)
    }

    private fun parseGroupTitles(r: WireReader): Incoming.GroupTitlesData {
        r.uuid()
        val group = r.uuid()
        val request = r.uuid()
        val titles = List(r.u8()) { GroupTitleChoice(r.str1(), r.uuid(), r.bool()) }
        return Incoming.GroupTitlesData(group, request, titles)
    }

    private fun parseAgentGroups(r: WireReader): Incoming.AgentGroupsData {
        val agent = r.uuid()
        val groups =
            List(r.u8()) {
                val id = r.uuid()
                val powers = r.u64()
                val accept = r.bool()
                val insignia = r.uuid().takeIf { u -> u.mostSignificantBits != 0L || u.leastSignificantBits != 0L }
                val contribution = r.s32()
                val name = r.str1()
                GroupInfo(id, name, accept, powers, insignia, contribution)
            }
        return Incoming.AgentGroupsData(agent, groups)
    }
}
