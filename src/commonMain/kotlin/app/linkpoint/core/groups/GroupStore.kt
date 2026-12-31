package app.linkpoint.core.groups

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.model.GroupChatInvite
import app.linkpoint.core.model.GroupChatSession
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.GroupMember
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.GroupNoticeAttachment
import app.linkpoint.core.model.GroupNoticeSummary
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.GroupRole
import app.linkpoint.core.model.GroupTitleChoice
import app.linkpoint.core.net.GroupTitleEntry
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Group state beyond the membership list itself (design §14 U-14): notices,
 * profiles, roles, members, titles and chat sessions. [ViewerSession] feeds
 * it from decoded messages and caps events; the shells read the flows. The
 * membership list stays on the session (it also arrives at login-adjacent
 * times); everything here is keyed by group id except notices (notice id)
 * and chat sessions (session id — for a group session, the group id).
 */
class GroupStore {
    private val _notices = MutableStateFlow<Map<Uuid, GroupNotice>>(emptyMap())

    /** Full notices by notice id. The list path and the IM path feed this one store, deduplicated by id. */
    val notices: StateFlow<Map<Uuid, GroupNotice>> = _notices
    private val _noticeLists = MutableStateFlow<Map<Uuid, List<GroupNoticeSummary>>>(emptyMap())

    /** Notice summaries per group, from the last GroupNoticesListReply for that group. */
    val noticeLists: StateFlow<Map<Uuid, List<GroupNoticeSummary>>> = _noticeLists
    private val _profiles = MutableStateFlow<Map<Uuid, GroupProfile>>(emptyMap())
    val profiles: StateFlow<Map<Uuid, GroupProfile>> = _profiles
    private val _roles = MutableStateFlow<Map<Uuid, List<GroupRole>>>(emptyMap())
    val roles: StateFlow<Map<Uuid, List<GroupRole>>> = _roles
    private val _members = MutableStateFlow<Map<Uuid, List<GroupMember>>>(emptyMap())
    val members: StateFlow<Map<Uuid, List<GroupMember>>> = _members
    private val _titleChoices = MutableStateFlow<Map<Uuid, List<GroupTitleChoice>>>(emptyMap())

    /** Our title choices per group, from the last GroupTitlesReply. */
    val titleChoices: StateFlow<Map<Uuid, List<GroupTitleChoice>>> = _titleChoices
    private val _ownTitles = MutableStateFlow<Map<Uuid, String>>(emptyMap())

    /** The title we currently show per group, as the grid reports it (GroupDataUpdate, profiles, selected title choices). */
    val ownTitles: StateFlow<Map<Uuid, String>> = _ownTitles
    private val _chats = MutableStateFlow<Map<Uuid, GroupChatSession>>(emptyMap())

    /** Chat sessions by session id; a group session's id is its group id. */
    val chats: StateFlow<Map<Uuid, GroupChatSession>> = _chats
    private val _invites = MutableStateFlow<List<GroupChatInvite>>(emptyList())

    /** Chat-session invitations we have not answered yet. */
    val invites: StateFlow<List<GroupChatInvite>> = _invites

    fun applyNoticesList(
        groupId: Uuid,
        entries: List<GroupNoticeSummary>,
    ) {
        _noticeLists.update { it + (groupId to entries) }
    }

    /** Record a full notice; a copy already in the store (same id) is kept — the two paths carry the same notice. */
    fun applyNotice(notice: GroupNotice) {
        _notices.update { if (notice.id in it) it else it + (notice.id to notice) }
    }

    fun applyProfile(profile: GroupProfile) {
        _profiles.update { it + (profile.id to profile) }
        if (profile.memberTitle.isNotEmpty()) {
            _ownTitles.update { it + (profile.id to profile.memberTitle) }
        }
    }

    fun applyRoles(
        groupId: Uuid,
        roles: List<GroupRole>,
    ) {
        _roles.update { it + (groupId to roles) }
    }

    fun applyMembers(
        groupId: Uuid,
        members: List<GroupMember>,
    ) {
        _members.update { it + (groupId to members) }
    }

    fun applyTitleChoices(
        groupId: Uuid,
        choices: List<GroupTitleChoice>,
    ) {
        _titleChoices.update { it + (groupId to choices) }
        choices.firstOrNull { it.selected }?.let { sel ->
            _ownTitles.update { it + (groupId to sel.title) }
        }
    }

    /** GroupDataUpdate (Low 388) entries: only the ones about [selfId] change the title we show. */
    fun applyTitlesUpdate(
        entries: List<GroupTitleEntry>,
        selfId: Uuid?,
    ) {
        if (selfId == null) return
        val mine = entries.filter { it.agentId == selfId && it.title.isNotEmpty() }
        if (mine.isEmpty()) return
        _ownTitles.update { cur -> cur + mine.associate { it.groupId to it.title } }
    }

    /** Record that a chat session exists (a start we sent, or traffic in it). */
    fun noteSession(
        sessionId: Uuid,
        name: String? = null,
    ) {
        _chats.update { cur ->
            val old = cur[sessionId]
            if (old == null) {
                cur + (sessionId to GroupChatSession(sessionId, name))
            } else if (name != null && old.name == null) {
                cur + (sessionId to old.copy(name = name))
            } else {
                cur
            }
        }
    }

    /** Mark a session joined (the simulator confirmed the start) or closed. */
    fun markChatJoined(
        sessionId: Uuid,
        joined: Boolean,
    ) {
        _chats.update { cur ->
            val old = cur[sessionId] ?: return@update cur
            cur + (sessionId to old.copy(joined = joined))
        }
    }

    fun forgetSession(sessionId: Uuid) {
        _chats.update { it - sessionId }
    }

    /**
     * A ChatterBoxSessionStartReply caps event. On success the session is
     * joined under its real id (with the temporary id kept); on failure it is
     * marked not joined. Returns the session id, or null when the body does
     * not carry one.
     */
    fun applySessionStartReply(body: Map<String, Any?>): Uuid? {
        val sessionId = body["session_id"] as? Uuid ?: return null
        val success = body["success"] == true
        val tempId = body["temp_session_id"] as? Uuid
        val name = body["session_info"].asLlsdMap()?.get("session_name")?.toString()
        _chats.update { cur ->
            val old = cur[sessionId] ?: tempId?.let { cur[it] }
            val base = if (tempId != null) cur - tempId else cur
            base + (
                sessionId to
                    GroupChatSession(
                        sessionId,
                        name ?: old?.name,
                        tempId ?: old?.tempSessionId,
                        success,
                    )
            )
        }
        return sessionId
    }

    /**
     * A ChatterBoxSessionEventReply caps event. Returns the session id when
     * the event reports failure (LibreMetaverse re-joins on failure; the
     * session decides), null otherwise.
     */
    fun applySessionEventReply(body: Map<String, Any?>): Uuid? {
        val sessionId = body["session_id"] as? Uuid ?: return null
        return if (body["success"] == false) sessionId else null
    }

    /** Record a parsed chat-session invitation (deduplicated by session id) and return it. */
    fun applyInvitation(invite: GroupChatInvite): GroupChatInvite {
        _invites.update { list -> if (list.any { it.sessionId == invite.sessionId }) list else list + invite }
        return invite
    }

    /** A ChatterBoxInvitation caps event: record the invitation and return it (null when unparseable). */
    fun applyInvitation(body: Map<String, Any?>): GroupChatInvite? {
        val invite = parseInvitation(body) ?: return null
        return applyInvitation(invite)
    }

    fun removeInvite(sessionId: Uuid) {
        _invites.update { list -> list.filterNot { it.sessionId == sessionId } }
    }

    fun removeInvitesMatching(predicate: (GroupChatInvite) -> Boolean) {
        _invites.update { list -> list.filterNot(predicate) }
    }

    fun clear() {
        _notices.value = emptyMap()
        _noticeLists.value = emptyMap()
        _profiles.value = emptyMap()
        _roles.value = emptyMap()
        _members.value = emptyMap()
        _titleChoices.value = emptyMap()
        _ownTitles.value = emptyMap()
        _chats.value = emptyMap()
        _invites.value = emptyList()
    }
}

/**
 * The membership list from an AgentGroupDataUpdate caps event body, with the
 * extended fields the Linden form carries (GroupPowers, GroupInsigniaID,
 * Contribution, and the parallel NewGroupData block's ListInProfile) read
 * when present — OpenSim's form carries only the four basic fields. The
 * result is a FULL replacement for the list, an empty list included: the
 * dataserver sends the whole membership set every time, so an empty answer
 * means "no groups", never "no news".
 */
fun groupInfosFromEvent(body: Map<String, Any?>): List<GroupInfo> {
    val newData = body["NewGroupData"].asLlsdList().orEmpty()
    return body["GroupData"]
        .asLlsdList()
        .orEmpty()
        .mapIndexedNotNull { i, g ->
            val m = g.asLlsdMap() ?: return@mapIndexedNotNull null
            val id = m["GroupID"] as? Uuid ?: return@mapIndexedNotNull null
            GroupInfo(
                id,
                m["GroupName"]?.toString() ?: "",
                m["AcceptNotices"] == true,
                powers = (m["GroupPowers"] as? Number)?.toLong() ?: 0L,
                insigniaId =
                    (m["GroupInsigniaID"] as? Uuid)?.takeIf {
                        it.mostSignificantBits != 0L ||
                            it.leastSignificantBits != 0L
                    },
                contribution = (m["Contribution"] as? Number)?.toInt() ?: 0,
                listInProfile = newData.getOrNull(i).asLlsdMap()?.get("ListInProfile") as? Boolean,
            )
        }.sortedBy { it.name.lowercase() }
}

/**
 * Decode a group notice from its instant-message form (dialog 32 pushed,
 * dialog 37 answering a GroupNoticeRequest; null for any other dialog).
 * The wire packing, mirrored from the grid's own composition (OpenSim's
 * CreateGroupNoticeIM, matching the viewer's reader): the sender id is the
 * group id, the IM session id is the notice id, the text is
 * `subject + "|" + body`, and the binary bucket — when at least 19 bytes —
 * is [has-attachment flag, attachment asset type, group id (16 bytes),
 * attachment name (NUL-terminated)].
 */
fun groupNoticeFromIm(m: Incoming.InstantMessage): GroupNotice? {
    if (m.dialog != ImDialog.GROUP_NOTICE && m.dialog != ImDialog.GROUP_NOTICE_REQUESTED) return null
    val sep = m.message.indexOf('|')
    val subject = if (sep >= 0) m.message.substring(0, sep) else m.message
    val text = if (sep >= 0) m.message.substring(sep + 1) else ""
    val bucket = m.binaryBucket
    val attachment =
        if (bucket.size >= 19 && bucket[0].toInt() != 0) {
            val nameBytes = bucket.copyOfRange(18, bucket.size)
            var end = nameBytes.indexOf(0)
            if (end < 0) end = nameBytes.size
            GroupNoticeAttachment(bucket[1].toInt() and 0xFF, nameBytes.decodeToString(0, end))
        } else {
            null
        }
    return GroupNotice(m.sessionId, m.fromAgentId, m.fromName, subject, text, m.timestamp, attachment)
}

/** A ChatterBoxInvitation caps event body, in either its IM form or its voice form. */
fun parseInvitation(body: Map<String, Any?>): GroupChatInvite? {
    val im = body["instantmessage"].asLlsdMap()
    if (im != null) {
        val params = im["message_params"].asLlsdMap() ?: return null
        val fromId = params["from_id"] as? Uuid ?: return null
        val sessionId = params["id"] as? Uuid ?: return null
        return GroupChatInvite(
            sessionId,
            fromId,
            params["from_name"]?.toString() ?: "",
            params["message"]?.toString() ?: "",
            voice = false,
        )
    }
    val fromId = body["from_id"] as? Uuid ?: return null
    val sessionId = body["session_id"] as? Uuid ?: return null
    return GroupChatInvite(sessionId, fromId, body["from_name"]?.toString() ?: "", "", voice = true)
}

/** Pure LLSD transforms for the group capabilities (ChatSessionRequest, GroupMemberData). */
object GroupCapsProtocol {
    /**
     * The ChatSessionRequest body that accepts a chat-session invitation
     * (LibreMetaverse's ChatSessionAcceptInvitationMessage: the method name
     * and the session id are the whole body).
     */
    fun acceptInvitationBody(sessionId: Uuid): Map<String, Any?> =
        mapOf("method" to "accept invitation", "session-id" to sessionId)

    /** The GroupMemberData request body: the group id alone. */
    fun memberDataRequestBody(groupId: Uuid): Map<String, Any?> = mapOf("group_id" to groupId)

    /**
     * A GroupMemberData response: `{ group_id, member_count, titles: [..],
     * defaults: { default_powers }, members: { "<id>": { donated_square_meters,
     * owner: "Y"/"N", last_login, powers?, title: <index into titles> } } }`.
     * A member without its own powers entry carries the defaults. Returns the
     * group id with its members, or null when the body is not that shape.
     */
    fun parseMemberDataResponse(root: Any?): Pair<Uuid, List<GroupMember>>? {
        val m = root.asLlsdMap() ?: return null
        val groupId = m["group_id"] as? Uuid ?: return null
        val titles = m["titles"].asLlsdList().orEmpty().map { it?.toString() ?: "" }
        val defaultPowers = (m["defaults"].asLlsdMap()?.get("default_powers") as? Number)?.toLong() ?: 0L
        val membersMap = m["members"].asLlsdMap() ?: return groupId to emptyList()
        val members =
            membersMap.mapNotNull { (key, value) ->
                val id = runCatching { Uuid.fromString(key) }.getOrNull() ?: return@mapNotNull null
                val mm = value.asLlsdMap() ?: return@mapNotNull null
                GroupMember(
                    id = id,
                    contribution = (mm["donated_square_meters"] as? Number)?.toInt() ?: 0,
                    onlineStatus = mm["last_login"]?.toString() ?: "",
                    powers = (mm["powers"] as? Number)?.toLong() ?: defaultPowers,
                    title = titles.getOrNull((mm["title"] as? Number)?.toInt() ?: -1) ?: "",
                    isOwner = mm["owner"]?.toString() == "Y",
                )
            }
        return groupId to members
    }
}
