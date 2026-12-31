@file:Suppress(
    "ktlint:standard:max-line-length",
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "MaxLineLength",
    "NestedBlockDepth",
    "ReturnCount",
    "SwallowedException",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.GroupChatInvite
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.GroupRoleChange
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class SessionGroupDelegate(
    private val ctx: SessionContext,
) {
    internal fun groupChatIm(
        sessionId: Uuid,
        text: String,
        dialog: Int,
        binaryBucket: ByteArray,
    ) = with(ctx) {
        Messages.instantMessage(
            agentId,
            sessionId,
            login!!.fullName,
            sessionId,
            text,
            dialog = dialog,
            sessionIdForIm = sessionId,
            binaryBucket = binaryBucket,
        )
    }

    fun openGroupChat(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            groupStore.noteSession(groupId, _groups.value.firstOrNull { it.id == groupId }?.name)
            circuit!!.send(groupChatIm(groupId, "", ImDialog.SESSION_GROUP_START, ByteArray(0)))
        }
    }

    fun sendGroupChat(
        groupId: Uuid,
        text: String,
    ) {
        with(ctx) {
            requireConnected()
            val t = text.trim()
            if (t.isEmpty()) return
            circuit!!.send(groupChatIm(groupId, t, ImDialog.SESSION_SEND, byteArrayOf(0)))
            addChat(ChatEntry(nextId(), ChatKind.IM, agentId, login!!.fullName, t, 1, groupId, true, clock()))
            conversationStore.noteOutbound(groupId, clock())
        }
    }

    fun leaveGroupChat(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(groupChatIm(groupId, "", ImDialog.SESSION_DROP, ByteArray(0)))
            groupStore.forgetSession(groupId)
        }
    }

    fun acceptGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) {
        with(ctx) {
            requireConnected()
            val cap = _capabilities.value["ChatSessionRequest"]
            groupStore.removeInvite(invite.sessionId)
            if (cap == null) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CHAT_SESSION_NO_CAP)))
                return
            }
            groupStore.noteSession(invite.sessionId)
            scope.launch {
                try {
                    val body =
                        Llsd.toXml(
                            app.linkpoint.core.groups.GroupCapsProtocol
                                .acceptInvitationBody(invite.sessionId),
                        )
                    val r =
                        http.post(
                            cap,
                            body.encodeToByteArray(),
                            "application/llsd+xml",
                            mapOf(
                                "Accept" to "application/llsd+xml",
                            ),
                            30_000,
                        )
                    if (!r.ok) {
                        _notices.tryEmit(
                            ViewerNotice.Error(
                                t(
                                    StringKeys.CHAT_INVITE_REFUSED,
                                    mapOf(
                                        "status" to r.status.toString(),
                                    ),
                                ),
                            ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _notices.tryEmit(
                        ViewerNotice.Error(t(StringKeys.CHAT_INVITE_FAILED, mapOf("reason" to (e.message ?: "")))),
                    )
                }
            }
        }
    }

    fun dismissGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) {
        with(ctx) {
            groupStore.removeInvite(invite.sessionId)
        }
    }

    fun requestGroupNotices(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupNoticesListRequest(agentId, sessionId, groupId))
        }
    }

    fun requestGroupNotice(noticeId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupNoticeRequest(agentId, sessionId, noticeId))
        }
    }

    fun sendGroupNotice(
        groupId: Uuid,
        subject: String,
        body: String,
        attachmentItemId: Uuid? = null,
    ) {
        with(ctx) {
            requireConnected()
            val bucket =
                if (attachmentItemId != null) {
                    Llsd.toXml(mapOf("item_id" to attachmentItemId, "owner_id" to agentId)).encodeToByteArray()
                } else {
                    ByteArray(0)
                }
            circuit!!.send(
                Messages.instantMessage(
                    agentId,
                    sessionId,
                    login!!.fullName,
                    groupId,
                    "${subject.trim()}|${body.trim()}",
                    dialog = ImDialog.GROUP_NOTICE,
                    sessionIdForIm = Uuid.ZERO,
                    binaryBucket = bucket,
                ),
            )
        }
    }

    fun requestGroupProfile(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupProfileRequest(agentId, sessionId, groupId))
        }
    }

    suspend fun requestGroupProfileAsync(
        groupId: Uuid,
        timeoutMs: Long = ctx.directoryTimeoutMs,
    ): GroupProfile? {
        return with(ctx) {
            requireConnected()
            val waiter = CompletableDeferred<GroupProfile>()
            groupProfileWaits[groupId]?.cancel()
            groupProfileWaits[groupId] = waiter
            circuit!!.send(Messages.groupProfileRequest(agentId, sessionId, groupId))
            return try {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
            } finally {
                if (groupProfileWaits[groupId] === waiter) groupProfileWaits.remove(groupId)
            }
        }
    }

    fun requestGroupRoles(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupRoleDataRequest(agentId, sessionId, groupId, Uuid.random()))
        }
    }

    fun requestGroupTitles(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupTitlesRequest(agentId, sessionId, groupId, Uuid.random()))
        }
    }

    suspend fun requestGroupMembers(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            val cap = _capabilities.value["GroupMemberData"]
            if (cap == null) {
                circuit!!.send(Messages.groupMembersRequest(agentId, sessionId, groupId, Uuid.random()))
                return
            }
            val body =
                Llsd.toXml(
                    app.linkpoint.core.groups.GroupCapsProtocol
                        .memberDataRequestBody(groupId),
                )
            val r =
                http.post(
                    cap,
                    body.encodeToByteArray(),
                    "application/llsd+xml",
                    mapOf(
                        "Accept" to "application/llsd+xml",
                    ),
                    60_000,
                )
            if (!r.ok) throw HttpException("Group member service answered HTTP ${r.status}", r.status)
            val parsed =
                app.linkpoint.core.groups.GroupCapsProtocol
                    .parseMemberDataResponse(Llsd.parseXml(r.body))
                    ?: throw HttpException("Group member service answered an unreadable response")
            groupStore.applyMembers(parsed.first, parsed.second)
        }
    }

    fun createGroup(
        name: String,
        charter: String = "",
        showInList: Boolean = true,
        insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0,
        openEnrollment: Boolean = false,
        allowPublish: Boolean = false,
        maturePublish: Boolean = false,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(
                Messages.createGroupRequest(
                    agentId,
                    sessionId,
                    name.trim(),
                    charter,
                    showInList,
                    insigniaId,
                    membershipFee,
                    openEnrollment,
                    allowPublish,
                    maturePublish,
                ),
            )
        }
    }

    fun joinGroup(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.joinGroupRequest(agentId, sessionId, groupId))
        }
    }

    suspend fun joinGroupAsync(
        groupId: Uuid,
        timeoutMs: Long = ctx.directoryTimeoutMs,
    ): Boolean? {
        return with(ctx) {
            requireConnected()
            val waiter = CompletableDeferred<Boolean>()
            joinGroupWaits[groupId]?.cancel()
            joinGroupWaits[groupId] = waiter
            circuit!!.send(Messages.joinGroupRequest(agentId, sessionId, groupId))
            return try {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
            } finally {
                if (joinGroupWaits[groupId] === waiter) joinGroupWaits.remove(groupId)
            }
        }
    }

    fun leaveGroup(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.leaveGroupRequest(agentId, sessionId, groupId))
        }
    }

    fun inviteToGroup(
        groupId: Uuid,
        inviteeId: Uuid,
        roleId: Uuid = Uuid.ZERO,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.inviteGroupRequest(agentId, sessionId, groupId, listOf(inviteeId to roleId)))
        }
    }

    fun ejectGroupMember(
        groupId: Uuid,
        memberId: Uuid,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.ejectGroupMemberRequest(agentId, sessionId, groupId, listOf(memberId)))
        }
    }

    fun updateGroupInfo(
        groupId: Uuid,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0,
        openEnrollment: Boolean = false,
        allowPublish: Boolean = false,
        maturePublish: Boolean = false,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(
                Messages.updateGroupInfo(
                    agentId,
                    sessionId,
                    groupId,
                    charter,
                    showInList,
                    insigniaId,
                    membershipFee,
                    openEnrollment,
                    allowPublish,
                    maturePublish,
                ),
            )
        }
    }

    fun setGroupRoleMembership(
        groupId: Uuid,
        roleId: Uuid,
        memberId: Uuid,
        add: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(
                Messages.groupRoleChanges(agentId, sessionId, groupId, listOf(GroupRoleChange(roleId, memberId, add))),
            )
        }
    }

    fun activateGroup(groupId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.activateGroup(agentId, sessionId, groupId))
        }
    }

    fun setGroupTitleRole(
        groupId: Uuid,
        roleId: Uuid,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.groupTitleUpdate(agentId, sessionId, groupId, roleId))
        }
    }

    fun setGroupAcceptNotices(
        groupId: Uuid,
        acceptNotices: Boolean,
        listInProfile: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            // Keep the local copy in step, as the viewer does; the next
            // AgentGroupDataUpdate confirms it.
            _groups.update { list ->
                list.map {
                    if (it.id ==
                        groupId
                    ) {
                        it.copy(acceptNotices = acceptNotices, listInProfile = listInProfile)
                    } else {
                        it
                    }
                }
            }
            circuit!!.send(Messages.setGroupAcceptNotices(agentId, sessionId, groupId, acceptNotices, listInProfile))
        }
    }
}
