package app.linkpoint.core.net

import app.linkpoint.base.Uuid

/**
 * Instant-message dialog codes (message_template.msg's ImprovedInstantMessage
 * Dialog field; values mirror the official viewer's IM_DIALOG enum as carried
 * by LibreMetaverse's InstantMessageDialog). Only the codes the core routes or
 * sends are named here.
 */
object ImDialog {
    const val MESSAGE_FROM_AGENT = 0
    const val MESSAGE_BOX = 1
    const val GROUP_INVITATION = 3
    const val INVENTORY_OFFERED = 4
    const val INVENTORY_ACCEPTED = 5
    const val INVENTORY_DECLINED = 6

    /** A group vote / proposal notification. (Not a group notice: notices are 32/37.) */
    const val GROUP_VOTE = 7
    const val TASK_INVENTORY_OFFERED = 9
    const val TASK_INVENTORY_ACCEPTED = 10
    const val TASK_INVENTORY_DECLINED = 11
    const val SESSION_ADD = 13
    const val SESSION_OFFLINE_ADD = 14

    /** Start (or join) a group chat session; the session id is the group id. */
    const val SESSION_GROUP_START = 15

    /** Start a conference (cardless) chat session. */
    const val SESSION_CARDLESS_START = 16

    /** A message inside a group or conference chat session. */
    const val SESSION_SEND = 17

    /** Leave a chat session. */
    const val SESSION_DROP = 18
    const val MESSAGE_FROM_OBJECT = 19

    /** Automatic reply sent while Away, Busy, or using an IM autoresponse mode. */
    const val BUSY_AUTO_RESPONSE = 20
    const val REQUEST_TELEPORT = 22
    const val ACCEPT_TELEPORT = 23
    const val DENY_TELEPORT = 24
    const val REQUEST_LURE = 26

    /** A system offer to open a web page; the URL rides in the binary bucket, NUL-terminated. */
    const val GOTO_URL = 28

    /** A group notice, pushed by the grid. The notice id is the IM session id. */
    const val GROUP_NOTICE = 32
    const val GROUP_NOTICE_INVENTORY_ACCEPTED = 33
    const val GROUP_NOTICE_INVENTORY_DECLINED = 34
    const val GROUP_INVITATION_ACCEPT = 35
    const val GROUP_INVITATION_DECLINE = 36

    /** A group notice answering a GroupNoticeRequest; same shape as 32. */
    const val GROUP_NOTICE_REQUESTED = 37
    const val FRIENDSHIP_OFFERED = 38
    const val FRIENDSHIP_ACCEPTED = 39
    const val FRIENDSHIP_DECLINED = 40
    const val START_TYPING = 41
    const val STOP_TYPING = 42
}

/** A message ready to be sent on a circuit. */
class Outgoing(
    val id: Int,
    val body: ByteArray,
    val reliable: Boolean,
)

data class MapBlockInfo(
    val x: Int,
    val y: Int,
    val name: String,
    val access: Int,
    val regionFlags: Long,
    val waterHeight: Int,
    val agents: Int,
    val mapImageId: Uuid,
)

/**
 * One AppearanceData block of AvatarAppearance: appearance version, COF version
 * (the appearance-sync handshake) and flags (read-and-ignore, as the viewer does).
 */
data class AppearanceDataBlock(
    val version: Int,
    val cofVersion: Int,
    val flags: Long,
)

/**
 * One WearableData entry of the wearable messages: the worn item, its asset,
 * and its wearable type (a [app.linkpoint.core.scene.WearableType] id).
 */
data class WearableEntry(
    val itemId: Uuid,
    val assetId: Uuid,
    val wearableType: Int,
)

/** One AnimationList entry of AvatarAnimation: the animation and its sequence id. */
data class AnimationRef(
    val animId: Uuid,
    val sequenceId: Int,
)

/** One AgentGroupData entry of GroupDataUpdate: an agent's powers and shown title in one group. */
data class GroupTitleEntry(
    val agentId: Uuid,
    val groupId: Uuid,
    val powers: Long,
    val title: String,
)

/** One RoleChange entry of GroupRoleChanges: add a member to a role, or remove them from it. */
data class GroupRoleChange(
    val roleId: Uuid,
    val memberId: Uuid,
    val add: Boolean,
) {
    /** The wire Change code (LibreMetaverse's GroupRoleChangeType): 0 = add to role, 1 = remove from role. */
    val changeCode: Long get() = if (add) 0L else 1L
}

/**
 * One item entry of a MoveInventoryItem message: the item, its new folder,
 * and an optional rename carried by the same message.
 */
data class InvItemMove(
    val itemId: Uuid,
    val folderId: Uuid,
    val newName: String = "",
)

/**
 * One folder record of an UpdateInventoryFolder message: the folder's full
 * identity (id, parent, preferred type, name).
 */
data class InvFolderRecord(
    val folderId: Uuid,
    val parentId: Uuid,
    val type: Int,
    val name: String,
)
