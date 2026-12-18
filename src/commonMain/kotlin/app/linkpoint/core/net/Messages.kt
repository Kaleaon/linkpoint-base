package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.directory.EventHit
import app.linkpoint.core.directory.PlaceHit
import app.linkpoint.core.names.PeopleHit
import app.linkpoint.core.model.GroupMember
import app.linkpoint.core.model.GroupNoticeSummary
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.GroupRole
import app.linkpoint.core.model.GroupTitleChoice
import kotlin.math.PI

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
class Outgoing(val id: Int, val body: ByteArray, val reliable: Boolean)

/** Messages the viewer receives, decoded. Anything not listed arrives as [Unhandled]. */
sealed class Incoming {
    data class ChatFromSimulator(
        val fromName: String, val sourceId: Uuid, val ownerId: Uuid, val sourceType: Int,
        val chatType: Int, val audible: Int, val position: FloatArray, val message: String,
    ) : Incoming()

    data class InstantMessage(
        val fromGroup: Boolean, val fromAgentId: Uuid, val toAgentId: Uuid, val regionId: Uuid,
        val position: FloatArray, val offline: Int, val dialog: Int, val sessionId: Uuid,
        val timestamp: Long, val fromName: String, val message: String, val binaryBucket: ByteArray,
    ) : Incoming()

    /**
     * A scripted object's dialog (ScriptDialog, Low 190): no agent
     * block — the object names itself in [firstName]/[lastName] and
     * [objectName]. [ownerId] is null when the grid sent no OwnerData
     * block (older OpenSim shapes omit it).
     */
    data class ScriptDialog(
        val objectId: Uuid, val firstName: String, val lastName: String, val objectName: String,
        val message: String, val chatChannel: Int, val imageId: Uuid,
        val buttons: List<String>, val ownerId: Uuid?,
    ) : Incoming()

    /**
     * A script permission request (ScriptQuestion, Low 188):
     * [questions] is a `ScriptPermission` bit field. [experienceId]
     * is zero for an ordinary request.
     */
    data class ScriptQuestion(
        val taskId: Uuid, val itemId: Uuid, val objectName: String, val objectOwner: String,
        val questions: Int, val experienceId: Uuid,
    ) : Incoming()

    /** An object's offer to open a web page (LoadURL, Low 194). */
    data class LoadUrl(
        val objectName: String, val objectId: Uuid, val ownerId: Uuid, val ownerIsGroup: Boolean,
        val message: String, val url: String,
    ) : Incoming()

    data class RegionHandshake(
        val regionName: String, val simAccess: Int, val regionFlags: Long, val waterHeight: Float, val regionId: Uuid?,
        /** The four terrain detail texture ids, lowest layer first, or empty if the block was short. */
        val terrainDetail: List<Uuid> = emptyList(),
        /** Terrain start heights and height ranges at the SW, SE, NW, NE corners (message order 00, 01, 10, 11). */
        val terrainStartHeights: FloatArray? = null, val terrainHeightRanges: FloatArray? = null,
        /** The region owner, from the RegionInfo `SimOwner` field (U-62). */
        val simOwner: Uuid? = null,
        /** Whether we are an estate manager here, from the RegionInfo `IsEstateManager` flag (U-62). */
        val isEstateManager: Boolean = false,
    ) : Incoming()
    data class TerrainLayer(val type: Int, val data: ByteArray) : Incoming()
    data class AvatarProperties(
        val avatarId: Uuid, val imageId: Uuid, val partnerId: Uuid, val aboutText: String, val bornOn: String,
        val profileUrl: String, val flags: Long,
        /** First-life picture (the reply's FLImageID; U-26 — the pre-U-26 decode skipped it). */
        val flImageId: Uuid = Uuid.ZERO,
        /** First-life about text (FLAboutText; likewise newly carried). */
        val flAboutText: String = "",
        /**
         * The CharterMember field, interpreted the viewer's way
         * (`processAvatarLegacyPropertiesReply`): a one-byte field is a
         * caption index, a longer one is the caption text itself.
         */
        val captionIndex: Int? = null, val captionText: String? = null,
    ) : Incoming()

    /** AvatarInterestsReply (Low 172, zerocoded): sent alongside AvatarPropertiesReply for the same request. */
    data class AvatarInterests(
        val avatarId: Uuid, val wantToMask: Long, val wantToText: String,
        val skillsMask: Long, val skillsText: String, val languagesText: String,
    ) : Incoming()

    /** One GroupData block of an AvatarGroupsReply (Low 173, zerocoded). */
    data class AvatarGroupEntry(
        val groupPowers: Long, val acceptNotices: Boolean, val groupTitle: String,
        val groupId: Uuid, val groupName: String, val groupInsigniaId: Uuid,
    )

    /** AvatarGroupsReply: the groups an avatar lists in their profile, plus the reply-wide ListInProfile flag. */
    data class AvatarGroups(
        val avatarId: Uuid, val groups: List<AvatarGroupEntry>, val listInProfile: Boolean,
    ) : Incoming()

    /** One Data block of an AvatarPicksReply (Low 178): a pick's id and name — detail is a separate request. */
    data class AvatarPickEntry(val pickId: Uuid, val pickName: String)

    /** AvatarPicksReply: the picks an avatar lists in their profile. */
    data class AvatarPicks(val targetId: Uuid, val picks: List<AvatarPickEntry>) : Incoming()

    /** PickInfoReply (Low 184): one pick in full. [posGlobal] is the LLVector3d, three doubles. */
    data class PickInfo(
        val pickId: Uuid, val creatorId: Uuid, val topPick: Boolean, val parcelId: Uuid,
        val name: String, val desc: String, val snapshotId: Uuid,
        val userName: String, val originalName: String, val simName: String,
        val posGlobal: DoubleArray, val sortOrder: Int, val enabled: Boolean,
    ) : Incoming()

    /** AvatarNotesReply (Low 176): our private notes on [targetId]. */
    data class AvatarNotes(val targetId: Uuid, val notes: String) : Incoming()

    /** One Data block of an AvatarClassifiedReply (Low 42): a classified's id and name. */
    data class AvatarClassifiedEntry(val classifiedId: Uuid, val name: String)

    /** AvatarClassifiedReply: the classifieds an avatar lists in their profile. */
    data class AvatarClassifieds(val targetId: Uuid, val classifieds: List<AvatarClassifiedEntry>) : Incoming()

    /** ClassifiedInfoReply (Low 44): one classified in full. [posGlobal] is the LLVector3d, three doubles. */
    data class ClassifiedInfo(
        val classifiedId: Uuid, val creatorId: Uuid, val creationDate: Long, val expirationDate: Long,
        val category: Long, val name: String, val desc: String, val parcelId: Uuid, val parentEstate: Long,
        val snapshotId: Uuid, val simName: String, val posGlobal: DoubleArray, val parcelName: String,
        val classifiedFlags: Int, val priceForListing: Int,
    ) : Incoming()

    /**
     * An avatar's appearance as the simulator broadcasts it (Low 158, zerocoded): the baked
     * TextureEntry block, the positional visual-param bytes, the appearance/COF version data,
     * hover heights and the worn attachment list. Per-agent state built on this is AV-3's work;
     * this is the wire shape only.
     */
    data class AvatarAppearance(
        val agentId: Uuid, val isTrial: Boolean, val textureEntry: ByteArray,
        /** Bare U8 param values; the index is positional (visual-param index in LAD order). */
        val visualParams: List<Int>,
        val appearanceData: List<AppearanceDataBlock>,
        val hoverHeights: List<FloatArray>,
        /** (attachment object id, attachment point) pairs. */
        val attachments: List<Pair<Uuid, Int>>,
    ) : Incoming()

    /**
     * An avatar's running animations (High 20, unencoded): the signaled animations with their
     * sequence ids, the source objects driving them, and the physical-avatar event payloads —
     * carried raw, because that payload's shape is not yet captured (do not guess it).
     */
    data class AvatarAnimation(
        val agentId: Uuid,
        val animations: List<AnimationRef>,
        val sourceObjects: List<Uuid>,
        val physicalEvents: List<ByteArray>,
    ) : Incoming()
    /**
     * An animesh object's running animations (ObjectAnimation, High 30,
     * unencoded): the signaled animations with their sequence ids — the
     * same list shape as [AvatarAnimation] minus its source/event blocks
     * (the template: "basically identical to AvatarAnimation"). The
     * sender is the object's full id; the pose feed, never the detector
     * (detection is the 0x70 extended-mesh flag — U-58).
     */
    data class ObjectAnimation(
        val objectId: Uuid,
        val animations: List<AnimationRef>,
    ) : Incoming()
    /**
     * What the dataserver says our own avatar is wearing (AgentWearablesUpdate,
     * Low 382, zerocoded): the full worn set, with a serial that increases
     * every time the wearables change so out-of-order copies can be dropped.
     * The template is explicit that this message is NEVER sent from viewer to
     * sim — the viewer-to-sim twin is AgentIsNowWearing (Low 383).
     */
    data class AgentWearablesUpdate(
        val agentId: Uuid, val serialNum: Long, val wearables: List<WearableEntry>,
    ) : Incoming()
    /** The notice summaries of one group (GroupNoticesListReply, Low 59). */
    data class GroupNoticesList(val groupId: Uuid, val entries: List<GroupNoticeSummary>) : Incoming()
    /** A group's profile (GroupProfileReply, Low 352). */
    data class GroupProfileReply(val profile: GroupProfile) : Incoming()
    /** The dataserver's answer to a group creation (CreateGroupReply, Low 340). */
    data class GroupCreated(val groupId: Uuid, val success: Boolean, val message: String) : Incoming()
    /** The dataserver's answer to a join (JoinGroupReply, Low 344). */
    data class GroupJoined(val groupId: Uuid, val success: Boolean) : Incoming()
    /** The dataserver's answer to an ejection (EjectGroupMemberReply, Low 346). */
    data class GroupMemberEjected(val groupId: Uuid, val success: Boolean) : Incoming()
    /** The dataserver's answer to leaving a group (LeaveGroupReply, Low 348). */
    data class GroupLeft(val groupId: Uuid, val success: Boolean) : Incoming()
    /** Confirmation that a group invitation was recorded (InviteGroupResponse, Low 350). */
    data class GroupInviteResponse(
        val agentId: Uuid, val inviteeId: Uuid, val groupId: Uuid, val roleId: Uuid,
        val membershipFee: Int, val groupLimit: Int,
    ) : Incoming()
    /** A group's member list (GroupMembersReply, Low 367). */
    data class GroupMembersData(
        val groupId: Uuid, val requestId: Uuid, val memberCount: Int, val members: List<GroupMember>,
    ) : Incoming()
    /** A group's role list (GroupRoleDataReply, Low 372). */
    data class GroupRolesData(
        val groupId: Uuid, val requestId: Uuid, val roleCount: Int, val roles: List<GroupRole>,
    ) : Incoming()
    /** Our titles in one group (GroupTitlesReply, Low 376); the selected one is the title we show. */
    data class GroupTitlesData(val groupId: Uuid, val requestId: Uuid, val titles: List<GroupTitleChoice>) : Incoming()
    /** Per-agent group titles (GroupDataUpdate, Low 388): how name tags learn an agent's title in a group. */
    data class GroupTitlesUpdate(val entries: List<GroupTitleEntry>) : Incoming()
    /** Our own group memberships over UDP (AgentGroupDataUpdate, Low 389, UDPDeprecated but still sent). */
    data class AgentGroupsData(val agentId: Uuid, val groups: List<GroupInfo>) : Incoming()
    /** The grid has a mute list for us (MuteListUpdate, Low 318): the list itself is the named file, fetched over Xfer. */
    data class MuteListUpdate(val agentId: Uuid, val filename: String) : Incoming()
    /** The grid says our mute list is already current (UseCachedMuteList, Low 319). */
    data class UseCachedMuteList(val agentId: Uuid) : Incoming()
    /** A GenericMessage (Low 261): a method name and opaque parameter blobs. OpenSim answers an empty mute list this way ("emptymutelist"). */
    data class GenericMessage(val transactionId: Uuid, val method: String, val parameters: List<ByteArray>) : Incoming()
    /**
     * A GenericStreamingMessage (High 31): [method] is the U16 method
     * id and [data] the Variable-2 payload. Method 0x4175 carries
     * per-face glTF material overrides (LLSD Notation or binary);
     * anything else arrives here too and the session counts it.
     */
    data class GenericStreaming(val method: Int, val data: ByteArray) : Incoming()
    /** One packet of an Xfer download (SendXferPacket, High 18); [packet] is the raw U32 — its top bit marks the last packet. */
    data class XferPacket(val id: ULong, val packet: Long, val data: ByteArray) : Incoming()
    /** The grid aborted an Xfer download (AbortXfer, Low 157); [result] is its error code. */
    data class XferAborted(val id: ULong, val result: Int) : Incoming()
    data class AgentMovementComplete(val position: FloatArray, val lookAt: FloatArray, val regionHandle: Long) : Incoming()
    data class OnlineStatus(val ids: List<Uuid>, val online: Boolean) : Incoming()

    /**
     * A friend-rights change the simulator reports (ChangeUserRights, Low
     * 321, sim→viewer): [granterId] (the packet's AgentData) set the rights
     * each related agent holds over them. [changes] pairs each related
     * agent id with its new rights bit set (a
     * [app.linkpoint.core.model.FriendRights] set). The message goes to
     * the granter as the echo of their GrantUserRights and to the target
     * when map/modify rights change; a see-online-only change reaches the
     * target as an online/offline notification instead (the template's own
     * note). How the session applies a change depends on which side of it
     * names us — see ViewerSession.
     */
    data class FriendRightsChanged(val granterId: Uuid, val changes: List<Pair<Uuid, Int>>) : Incoming()

    /**
     * The other side ended the friendship (TerminateFriendship, Low 300,
     * sim→viewer): [otherId] is the ex-friend to drop. (The same message
     * number carries our own outbound termination; inbound, the packet's
     * AgentData names us and the ExBlock names them — OpenSim's
     * SendTerminateFriend, mirrored by LibreMetaverse's handler.)
     */
    data class FriendshipTerminated(val otherId: Uuid) : Incoming()
    data class UuidNames(val names: List<Triple<Uuid, String, String>>) : Incoming()

    /**
     * One page of a people directory search (DirPeopleReply, Low 36,
     * zerocoded): the [queryId] the search was started with, and its
     * hits in the dataserver's order. An empty hit list is a real
     * answer (nobody matched), not a failure — OpenSim replies with
     * zero blocks for an empty or unmatched query.
     */
    data class PeopleSearchResults(val queryId: Uuid, val hits: List<PeopleHit>) : Incoming()

    /**
     * One packet of a places directory search (DirPlacesReply, Low
     * 35, zerocoded): the [queryId] the search was started with, its
     * hits in the dataserver's order, and the reply's [status] (a
     * [app.linkpoint.core.directory.DirSearchStatus] bit set; the
     * first StatusData block's value — the viewer reads block 0,
     * and grids that send one block per hit repeat the value). An
     * empty hit list is a real answer, as with people.
     */
    data class PlacesSearchResults(val queryId: Uuid, val hits: List<PlaceHit>, val status: Int) : Incoming()

    /**
     * One packet of an events directory search (DirEventsReply, Low
     * 37, zerocoded): the [queryId] the search was started with, its
     * hits in the dataserver's order, and the reply's [status] (a
     * [app.linkpoint.core.directory.DirSearchStatus] bit set, read
     * like the places one).
     */
    data class EventsSearchResults(val queryId: Uuid, val hits: List<EventHit>, val status: Int) : Incoming()

    /**
     * One object's extended properties (ObjectPropertiesFamily,
     * Medium 10, zerocoded): the reply to a
     * RequestObjectPropertiesFamily, field for field per
     * message_template.msg. The [requestFlags] the request carried
     * are echoed back (LibreMetaverse reads them as a ReportType —
     * a plain request sends 0; non-zero is the bug-report echo).
     * There is no CreatorID and no position in the reply: Area
     * Search filters on name/owner/description from here and takes
     * distance from the SceneStore object. Masks are the
     * permission-mask U32s widened to Long unsigned; [saleType] is
     * the template's SaleType U8 (0 = not for sale).
     */
    data class ObjectPropertiesFamily(
        val requestFlags: Long,
        val objectId: Uuid,
        val ownerId: Uuid,
        val groupId: Uuid,
        val baseMask: Long,
        val ownerMask: Long,
        val groupMask: Long,
        val everyoneMask: Long,
        val nextOwnerMask: Long,
        val ownershipCost: Int,
        val saleType: Int,
        val salePrice: Int,
        val category: Long,
        val lastOwnerId: Uuid,
        val name: String,
        val description: String,
    ) : Incoming()
    /** ReplyTaskInventory (Low 290): names the Xfer file carrying an object's task inventory (empty filename = empty task inventory). */
    data class ReplyTaskInventory(val taskId: Uuid, val serial: Int, val filename: String) : Incoming()
    /** UpdateCreateInventoryItem (Low 267): simulator confirmation of a newly created or updated inventory item. */
    data class UpdateCreateInventoryItem(
        val agentId: Uuid,
        val simApproved: Boolean,
        val transactionId: Uuid,
        val items: List<InventoryItem>,
    ) : Incoming()
    /** BulkUpdateInventory (Low 281): simulator push of newly delivered folders and items (e.g. from MoveTaskInventory or offers). */
    data class BulkUpdateInventory(
        val agentId: Uuid,
        val transactionId: Uuid,
        val folders: List<InventoryFolder>,
        val items: List<InventoryItem>,
    ) : Incoming()
    data class CoarseLocations(val locations: List<IntArray>, val youIndex: Int, val ids: List<Uuid>) : Incoming()
    /**
     * A MoneyBalanceReply (Low 314): the agent's [balance] after the
     * fact, whether the transaction it answers succeeded, and the
     * grid's description of it. [transactionId] identifies the
     * transaction the reply belongs to (the official viewer reads it
     * to suppress duplicate notifications about one transaction);
     * [transaction] is the reply's TransactionInfo block — the
     * payment confirmation — or null when the packet ends after the
     * description (the pre-1.40 shape).
     */
    data class MoneyBalance(
        val balance: Int,
        val success: Boolean,
        val description: String,
        val transactionId: Uuid = Uuid.ZERO,
        val transaction: MoneyTransaction? = null,
    ) : Incoming()
    data class TeleportStart(val flags: Long) : Incoming()
    data class TeleportProgress(val flags: Long, val message: String) : Incoming()
    data class TeleportFailed(val reason: String) : Incoming()
    data class TeleportLocal(val position: FloatArray, val lookAt: FloatArray, val flags: Long) : Incoming()
    data class CrossedRegion(val ip: String, val port: Int, val regionHandle: Long, val seedCap: String, val position: FloatArray, val lookAt: FloatArray) : Incoming()
    /** A one-shot sound played at a place (llTriggerSound, collision sounds, UI sounds from the simulator). */
    data class SoundTrigger(val soundId: Uuid, val ownerId: Uuid, val objectId: Uuid, val parentId: Uuid, val regionHandle: Long, val position: FloatArray, val gain: Float) : Incoming()
    /** A sound attached to an object (llPlaySound / llLoopSound); [flags] are the [app.linkpoint.core.scene.SoundFlags] bits. */
    data class AttachedSound(val soundId: Uuid, val objectId: Uuid, val ownerId: Uuid, val gain: Float, val flags: Int) : Incoming()
    data class AttachedSoundGainChange(val objectId: Uuid, val gain: Float) : Incoming()
    /** (objectId, ownerId, soundId) triples the simulator suggests fetching before they are needed. */
    data class PreloadSound(val entries: List<Triple<Uuid, Uuid, Uuid>>) : Incoming()
    data class ParcelMediaUpdate(
        val url: String, val mediaId: Uuid, val autoScale: Boolean,
        val type: String, val description: String, val width: Int, val height: Int, val loop: Boolean,
    ) : Incoming()
    data class ParcelMediaCommand(val flags: Long, val command: Long, val time: Float) : Incoming()
    data class MapBlocks(val blocks: List<MapBlockInfo>) : Incoming()
    data class KickUser(val reason: String) : Incoming()
    data object LogoutReply : Incoming()
    data class Unhandled(val id: Int) : Incoming()
}

data class MapBlockInfo(val x: Int, val y: Int, val name: String, val access: Int, val regionFlags: Long, val waterHeight: Int, val agents: Int, val mapImageId: Uuid)

/** One AppearanceData block of AvatarAppearance: appearance version, COF version (the appearance-sync handshake) and flags (read-and-ignore, as the viewer does). */
data class AppearanceDataBlock(val version: Int, val cofVersion: Int, val flags: Long)

/** One WearableData entry of the wearable messages: the worn item, its asset, and its wearable type (a [app.linkpoint.core.scene.WearableType] id). */
data class WearableEntry(val itemId: Uuid, val assetId: Uuid, val wearableType: Int)

/** One AnimationList entry of AvatarAnimation: the animation and its sequence id. */
data class AnimationRef(val animId: Uuid, val sequenceId: Int)

/** One AgentGroupData entry of GroupDataUpdate: an agent's powers and shown title in one group. */
data class GroupTitleEntry(val agentId: Uuid, val groupId: Uuid, val powers: Long, val title: String)

/** One RoleChange entry of GroupRoleChanges: add a member to a role, or remove them from it. */
data class GroupRoleChange(val roleId: Uuid, val memberId: Uuid, val add: Boolean) {
    /** The wire Change code (LibreMetaverse's GroupRoleChangeType): 0 = add to role, 1 = remove from role. */
    val changeCode: Long get() = if (add) 0L else 1L
}

/** One item entry of a MoveInventoryItem message: the item, its new folder, and an optional rename carried by the same message. */
data class InvItemMove(val itemId: Uuid, val folderId: Uuid, val newName: String = "")

/** One folder record of an UpdateInventoryFolder message: the folder's full identity (id, parent, preferred type, name). */
data class InvFolderRecord(val folderId: Uuid, val parentId: Uuid, val type: Int, val name: String)

object Messages {
    private val NULL_UUID = Uuid.ZERO

    private fun agentData(agentId: Uuid, sessionId: Uuid) = WireWriter().uuid(agentId).uuid(sessionId)

    fun useCircuitCode(code: Int, sessionId: Uuid, agentId: Uuid) =
        Outgoing(Msg.UseCircuitCode, WireWriter().u32(code.toLong() and 0xFFFFFFFFL).uuid(sessionId).uuid(agentId).toByteArray(), true)

    fun completeAgentMovement(agentId: Uuid, sessionId: Uuid, code: Int) =
        Outgoing(Msg.CompleteAgentMovement, agentData(agentId, sessionId).u32(code.toLong() and 0xFFFFFFFFL).toByteArray(), true)

    fun regionHandshakeReply(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.RegionHandshakeReply, agentData(agentId, sessionId).u32(0).toByteArray(), true)

    /** Bandwidth in bits/s for resend, land, wind, cloud, task, texture and asset. */
    fun agentThrottle(agentId: Uuid, sessionId: Uuid, code: Int, bps: List<Float> = DEFAULT_THROTTLE): Outgoing {
        val t = WireWriter().apply { bps.forEach { f32(it) } }.toByteArray()
        return Outgoing(Msg.AgentThrottle, agentData(agentId, sessionId).u32(code.toLong() and 0xFFFFFFFFL).u32(0).bin1(t).toByteArray(), true)
    }

    /** Wrap an angle to [-pi, pi] so the quaternion's implied w (cos of half the angle) is never negative. */
    fun wrapAngle(a: Float): Float {
        val twoPi = (2.0 * PI).toFloat()
        var x = a % twoPi
        if (x > PI) x -= twoPi else if (x < -PI) x += twoPi
        return x
    }

    val DEFAULT_THROTTLE = listOf(150_000f, 170_000f, 34_000f, 34_000f, 446_000f, 446_000f, 220_000f)

    /** An idle AgentUpdate: standing still, camera at the origin looking along +X. Keeps the agent alive in the region. */
    fun agentUpdate(agentId: Uuid, sessionId: Uuid, cameraX: Float = 0f, cameraY: Float = 0f, cameraZ: Float = 0f, farMeters: Float = 128f, controlFlags: Long = 0, bodyYaw: Float = 0f): Outgoing {
        val w = agentData(agentId, sessionId)
            .quat(0f, 0f, kotlin.math.sin(wrapAngle(bodyYaw) / 2f)) // body rotation about Z; w is implied and positive in [-pi, pi]
            .quat(0f, 0f, 0f)                    // head rotation
            .u8(0)                                // state
            .vec3(cameraX, cameraY, cameraZ)      // camera centre: the simulator sends objects near here
            .vec3(1f, 0f, 0f).vec3(0f, 1f, 0f).vec3(0f, 0f, 1f)
            .f32(farMeters).u32(controlFlags).u8(0)
        return Outgoing(Msg.AgentUpdate, w.toByteArray(), false)
    }

    /**
     * Game controller state for scripts (GameControlData, High 33 — U-55).
     * The packing is the official viewer's `sendGameControlData`
     * (llappviewer.cpp @ cf586871): every value packed every message, no
     * per-field diffing; trailing zero axes truncated; the Buttons block
     * skipped entirely when zero; ModeAxes truncated per the mode's slot
     * count (the server computes its own expected count from the mode);
     * ModeButtons skipped when zero; the server zeroes anything not packed.
     * [packet] is the per-message U8 sequence (wraps after 255) the server
     * uses to ignore late/out-of-order arrivals; [mode] is the ActionMode
     * (0 Avatar, 1 Mouselook, 2 Flycam, 3 Captive, 4 Cursor); [axes] the
     * canonical S16 values (≤6, LEFTX/LEFTY/RIGHTX/RIGHTY/L_TRIG/R_TRIG);
     * [modeAxes] the semantic S16 values in the mode's slot order.
     * Unreliable, like the viewer's send (it resends on its own schedule).
     * Send-only: there is no parse arm — the simulator never sends this.
     * Zerocoded in the template, but like every other zerocoded-template
     * builder here (e.g. AvatarAppearance) it goes out through
     * [Circuit.send]'s plain encode — the base never zero-encodes outbound
     * packets, and the live legs pass (F55.3).
     */
    fun gameControlData(
        agentId: Uuid, sessionId: Uuid, packet: Int, mode: Int,
        axes: List<Int>, buttons: Long, modeAxes: List<Int>, modeButtons: Long,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(packet and 0xFF).u8(mode and 0xFF)
        var n = axes.size
        while (n > 0 && axes[n - 1] == 0) n--
        w.u8(n)
        for (i in 0 until n) w.s16(axes[i])
        if (buttons != 0L) {
            w.u8(1).u32(buttons)
        } else {
            w.u8(0)
        }
        var m = modeAxes.size
        while (m > 0 && modeAxes[m - 1] == 0) m--
        w.u8(m)
        for (i in 0 until m) w.s16(modeAxes[i])
        if (modeButtons != 0L) {
            w.u8(1).u32(modeButtons)
        } else {
            w.u8(0)
        }
        return Outgoing(Msg.GameControlData, w.toByteArray(), false)
    }

    /**
     * Ask to sit on an object (AgentRequestSit, High 6 — U-55): AgentData +
     * TargetObject (TargetID + Offset). The sit-on-ground and stand-up
     * verbs are AgentUpdate control flags (SIT_ON_GROUND / STAND_UP), not
     * messages; this one is for sitting on a specific object.
     */
    fun agentRequestSit(agentId: Uuid, sessionId: Uuid, targetId: Uuid, offsetX: Float = 0f, offsetY: Float = 0f, offsetZ: Float = 0f): Outgoing {
        val w = agentData(agentId, sessionId).uuid(targetId).vec3(offsetX, offsetY, offsetZ)
        return Outgoing(Msg.AgentRequestSit, w.toByteArray(), true)
    }

    /** chatType: 0 whisper, 1 normal, 2 shout. */
    fun chatFromViewer(agentId: Uuid, sessionId: Uuid, text: String, chatType: Int, channel: Int) =
        Outgoing(Msg.ChatFromViewer, agentData(agentId, sessionId).str2(text).u8(chatType).s32(channel).toByteArray(), true)

    /**
     * An ImprovedInstantMessage (Low 254). [fromGroup] is the message's
     * FromGroup flag — a real parameter, not a hardcoded false: the group
     * paths set it deliberately (LibreMetaverse sends group chat with it
     * false and the simulator marks the copies it redistributes; a pushed
     * group notice arrives with it true). [binaryBucket] carries the
     * dialog-specific payload (a single zero byte for group chat sends, a
     * notice's attachment LLSD for group notices, empty otherwise).
     */
    fun instantMessage(
        agentId: Uuid, sessionId: Uuid, fromName: String, toId: Uuid, text: String, dialog: Int = 0,
        sessionIdForIm: Uuid = imSessionId(agentId, toId),
        fromGroup: Boolean = false, binaryBucket: ByteArray = ByteArray(0),
    ) =
        Outgoing(
            Msg.ImprovedInstantMessage,
            agentData(agentId, sessionId)
                .bool(fromGroup).uuid(toId).u32(0).uuid(NULL_UUID).vec3(0f, 0f, 0f)
                .u8(0).u8(dialog).uuid(sessionIdForIm).u32(0).str1(fromName).str2(text).bin2(binaryBucket)
                .u32(0) // EstateBlock
                .toByteArray(),
            true,
        )

    /**
     * Ask the simulator to deliver the instant messages it stored while
     * we were offline (RetrieveInstantMessages, Low 255): AgentData only,
     * reliable — the legacy offline-IM retrieval request, sent once per
     * login when the ReadOfflineMsgs capability path does not apply
     * (message_template.msg; the official viewer's
     * requestOfflineMessagesLegacy). The stored messages come back as
     * ordinary ImprovedInstantMessages with the Offline byte set.
     */
    fun retrieveInstantMessages(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.RetrieveInstantMessages, agentData(agentId, sessionId).toByteArray(), true)

    /** The id of a one-to-one IM session: the two agent ids combined with XOR. */
    fun imSessionId(a: Uuid, b: Uuid) = Uuid(a.mostSignificantBits xor b.mostSignificantBits, a.leastSignificantBits xor b.leastSignificantBits)

    /** Ask for objects the simulator announced by id only (cache miss type 0 = full update). */
    fun requestMultipleObjects(agentId: Uuid, sessionId: Uuid, localIds: List<Long>): Outgoing {
        require(localIds.size in 1..255)
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u8(0).u32(it) }
        return Outgoing(Msg.RequestMultipleObjects, w.toByteArray(), true)
    }

    // ---- object properties (U-51) -------------------------------------------------------------------
    // Area Search's query fields (name/owner/description) live in
    // ObjectPropertiesFamily, not in SimObject. The request is one
    // object per message — ObjectData is Single, so there is no bulk
    // query in the template; the session sends one message per id
    // through a deduped, bounded queue (see
    // ViewerSession.requestObjectProperties). Firestorm's Area Search
    // triggers the same answers with ObjectSelect instead; we use
    // the Family request because selecting hundreds of objects to
    // read their names would disturb the user's selection state and
    // show selection outlines. Field order is message_template.msg's:
    // AgentData (AgentID, SessionID), then ObjectData (RequestFlags
    // U32, ObjectID). [requestFlags] is 0 for a plain request
    // (LibreMetaverse: non-zero is only the bug-report echo, which
    // the reply then carries back as a ReportType). Zerocoded in the
    // template; like the other zerocoded-template builders here the
    // packet goes out uncompressed — the circuit never zerocodes
    // outbound, and grids accept the plain form.

    /** Ask for one object's extended properties (RequestObjectPropertiesFamily, Medium 5). */
    fun requestObjectPropertiesFamily(agentId: Uuid, sessionId: Uuid, requestFlags: Long, objectId: Uuid) =
        Outgoing(Msg.RequestObjectPropertiesFamily, agentData(agentId, sessionId).u32(requestFlags).uuid(objectId).toByteArray(), true)

    fun avatarPropertiesRequest(agentId: Uuid, sessionId: Uuid, avatarId: Uuid) =
        Outgoing(Msg.AvatarPropertiesRequest, agentData(agentId, sessionId).uuid(avatarId).toByteArray(), true)

    // ---- profiles and picks (U-26) ------------------------------------------------------------------
    // The profile family's request side, per the official viewer's
    // LLAvatarPropertiesProcessor and LibreMetaverse's AvatarManager:
    // properties/interests/groups share the one AvatarPropertiesRequest
    // above (the simulator answers with three replies); picks, pick
    // detail, the classifieds list and notes are GenericMessage method
    // calls whose parameters are the ids as NUL-terminated strings
    // (both references encode them that way); classified detail has
    // its own message. Field orders are message_template.msg's.

    /** Ask for an avatar's picks list (GenericMessage "avatarpicksrequest", one parameter: the avatar id). */
    fun avatarPicksRequest(agentId: Uuid, sessionId: Uuid, avatarId: Uuid) =
        genericMessage(agentId, sessionId, NULL_UUID, "avatarpicksrequest", NULL_UUID,
            listOf(avatarId.toString().encodeToByteArray() + 0))

    /** Ask for one pick in full (GenericMessage "pickinforequest", parameters: creator id, then pick id). */
    fun pickInfoRequest(agentId: Uuid, sessionId: Uuid, creatorId: Uuid, pickId: Uuid) =
        genericMessage(agentId, sessionId, NULL_UUID, "pickinforequest", NULL_UUID,
            listOf(creatorId.toString().encodeToByteArray() + 0, pickId.toString().encodeToByteArray() + 0))

    /** Ask for an avatar's classifieds list (GenericMessage "avatarclassifiedsrequest", one parameter: the avatar id). */
    fun avatarClassifiedsRequest(agentId: Uuid, sessionId: Uuid, avatarId: Uuid) =
        genericMessage(agentId, sessionId, NULL_UUID, "avatarclassifiedsrequest", NULL_UUID,
            listOf(avatarId.toString().encodeToByteArray() + 0))

    /** Ask for our notes on an avatar (GenericMessage "avatarnotesrequest", one parameter: the avatar id). */
    fun avatarNotesRequest(agentId: Uuid, sessionId: Uuid, avatarId: Uuid) =
        genericMessage(agentId, sessionId, NULL_UUID, "avatarnotesrequest", NULL_UUID,
            listOf(avatarId.toString().encodeToByteArray() + 0))

    /** Ask for one classified in full (ClassifiedInfoRequest, Low 43, zerocoded). */
    fun classifiedInfoRequest(agentId: Uuid, sessionId: Uuid, classifiedId: Uuid) =
        Outgoing(Msg.ClassifiedInfoRequest, agentData(agentId, sessionId).uuid(classifiedId).toByteArray(), true)

    /** Store our notes on an avatar (AvatarNotesUpdate, Low 177). Notes are Variable 2: the text is capped at 64 KiB. */
    fun avatarNotesUpdate(agentId: Uuid, sessionId: Uuid, targetId: Uuid, notes: String) =
        Outgoing(Msg.AvatarNotesUpdate, agentData(agentId, sessionId).uuid(targetId).str2(notes.take(65534)).toByteArray(), true)

    /** Offer a teleport to [targetId]: the simulator turns it into a lure instant message for them. */
    fun startLure(agentId: Uuid, sessionId: Uuid, targetId: Uuid, message: String) =
        Outgoing(Msg.StartLure, agentData(agentId, sessionId).u8(0).str1(message.take(254)).u8(1).uuid(targetId).toByteArray(), true)

    fun teleportLureRequest(agentId: Uuid, sessionId: Uuid, lureId: Uuid, flags: Long = 0) =
        Outgoing(Msg.TeleportLureRequest, agentData(agentId, sessionId).uuid(lureId).u32(flags).toByteArray(), true)

    fun acceptFriendship(agentId: Uuid, sessionId: Uuid, transactionId: Uuid, callingCardFolder: Uuid) =
        Outgoing(Msg.AcceptFriendship, agentData(agentId, sessionId).uuid(transactionId).u8(1).uuid(callingCardFolder).toByteArray(), true)

    fun declineFriendship(agentId: Uuid, sessionId: Uuid, transactionId: Uuid) =
        Outgoing(Msg.DeclineFriendship, agentData(agentId, sessionId).uuid(transactionId).toByteArray(), true)

    /**
     * Answer a scripted object's dialog (ScriptDialogReply, Low 191):
     * the object, the channel the dialog listens on, and the chosen
     * button's index and label (message_template.msg; the official
     * viewer's callback_script_dialog sends exactly these fields).
     */
    fun scriptDialogReply(agentId: Uuid, sessionId: Uuid, objectId: Uuid, chatChannel: Int, buttonIndex: Int, buttonLabel: String) =
        Outgoing(
            Msg.ScriptDialogReply,
            agentData(agentId, sessionId).uuid(objectId).s32(chatChannel).s32(buttonIndex).str1(buttonLabel).toByteArray(),
            true,
        )

    /**
     * Answer a script permission request (ScriptAnswerYes, Low 132):
     * the permissions being granted, as a `ScriptPermission` bit
     * field. Denial is this same message with [questions] == 0 — the
     * official viewer replies either way, and LibreMetaverse's
     * ScriptQuestionReply agrees.
     */
    fun scriptAnswerYes(agentId: Uuid, sessionId: Uuid, taskId: Uuid, itemId: Uuid, questions: Int) =
        Outgoing(Msg.ScriptAnswerYes, agentData(agentId, sessionId).uuid(taskId).uuid(itemId).s32(questions).toByteArray(), true)

    /**
     * End the friendship with [otherId] (TerminateFriendship, Low 300):
     * AgentData, then the single ExBlock carrying the ex-friend's id.
     * Unencoded per the template.
     */
    fun terminateFriendship(agentId: Uuid, sessionId: Uuid, otherId: Uuid) =
        Outgoing(Msg.TerminateFriendship, agentData(agentId, sessionId).uuid(otherId).toByteArray(), true)

    /**
     * Set the rights [friendId] holds over us (GrantUserRights, Low 320):
     * AgentData, then one Rights block — the friend's id and the new
     * [app.linkpoint.core.model.FriendRights] bit set as an S32. The set
     * replaces the old one wholesale (LibreMetaverse's GrantRights sends
     * exactly one block; OpenSim reads Rights[0]).
     */
    fun grantUserRights(agentId: Uuid, sessionId: Uuid, friendId: Uuid, rights: Int) =
        Outgoing(Msg.GrantUserRights, agentData(agentId, sessionId).u8(1).uuid(friendId).s32(rights).toByteArray(), true)

    /**
     * Rez a prim (ObjectAdd, Medium 1): the viewer's "build floaters"
     * box — PCode 9 (prim), wood, a straight path and square profile
     * at full size, at the end of the given ray. Defaults match the
     * viewer's LLToolPlacer defaults; [state] is the ObjectData State
     * byte (the grass species for a PCode-95 rez).
     */
    fun objectAdd(
        agentId: Uuid, sessionId: Uuid, groupId: Uuid = Uuid.ZERO,
        pcode: Int = 9, material: Int = 3, addFlags: Long = 0,
        pathCurve: Int = 16, profileCurve: Int = 0,
        pathBegin: Int = 0, pathEnd: Int = 100, pathScaleX: Int = 100, pathScaleY: Int = 100,
        pathShearX: Int = 0, pathShearY: Int = 0, pathTwist: Int = 0, pathTwistBegin: Int = 0,
        pathRadiusOffset: Int = 0, pathTaperX: Int = 0, pathTaperY: Int = 0, pathRevolutions: Int = 67,
        pathSkew: Int = 0, profileBegin: Int = 0, profileEnd: Int = 100, profileHollow: Int = 0,
        bypassRaycast: Int = 1, rayStartX: Float = 0f, rayStartY: Float = 0f, rayStartZ: Float = 0f,
        rayEndX: Float, rayEndY: Float, rayEndZ: Float, rayTargetId: Uuid = Uuid.ZERO,
        rayEndIsIntersection: Int = 0, scaleX: Float = 0.5f, scaleY: Float = 0.5f, scaleZ: Float = 0.5f,
        rotationX: Float = 0f, rotationY: Float = 0f, rotationZ: Float = 0f, state: Int = 0,
    ) = Outgoing(
        Msg.ObjectAdd,
        agentData(agentId, sessionId).uuid(groupId)
            .u8(pcode).u8(material).u32(addFlags)
            .u8(pathCurve).u8(profileCurve)
            .u16(pathBegin).u16(pathEnd).u8(pathScaleX).u8(pathScaleY)
            .u8(pathShearX).u8(pathShearY).u8(pathTwist).u8(pathTwistBegin)
            .u8(pathRadiusOffset).u8(pathTaperX).u8(pathTaperY).u8(pathRevolutions).u8(pathSkew)
            .u16(profileBegin).u16(profileEnd).u16(profileHollow)
            .u8(bypassRaycast).vec3(rayStartX, rayStartY, rayStartZ).vec3(rayEndX, rayEndY, rayEndZ)
            .uuid(rayTargetId).u8(rayEndIsIntersection)
            // Rotation is a template LLQuaternion: 12 bytes, packed x/y/z, w implied (F269.2 — F267.1's 4-float
            // form was the identical mistake as F268.1, withdrawn the same way).
            .vec3(scaleX, scaleY, scaleZ).vec3(rotationX, rotationY, rotationZ).u8(state)
            .toByteArray(),
        true,
    )

    /**
     * Set an object's extra parameters (ObjectExtraParams, Low 99):
     * one ObjectData block — the local id, the [paramType] (0x80 is
     * PARAMS_RENDER_MATERIAL, whose [paramData] is the
     * LLRenderMaterialParams payload), whether the parameter is in use,
     * and the payload itself.
     */
    fun objectExtraParams(
        agentId: Uuid, sessionId: Uuid, objectLocalId: Long, paramType: Int, paramInUse: Boolean, paramData: ByteArray,
    ) = Outgoing(
        Msg.ObjectExtraParams,
        agentData(agentId, sessionId).u8(1).u32(objectLocalId).u16(paramType).bool(paramInUse).u32(paramData.size.toLong()).bin1(paramData).toByteArray(),
        true,
    )

    /**
     * Delete objects by local id (ObjectDelete, Low 89): AgentData with
     * the [force] flag (a god trying to force the delete), then one
     * ObjectData block per id.
     */
    fun objectDelete(agentId: Uuid, sessionId: Uuid, localIds: List<Long>, force: Boolean = false): Outgoing {
        val w = agentData(agentId, sessionId).bool(force).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDelete, w.toByteArray(), true)
    }

    /**
     * Attach in-world objects to our avatar (ObjectAttach, Low 112):
     * AgentData carrying the attachment point, then one ObjectData block
     * per object: local id + Rotation. The rotation is a template
     * LLQuaternion — 12 bytes, packed x/y/z with w implied (F269.1:
     * the 4-float form was a withdrawn finding; the message system
     * packs every LLQuaternion this way).
     */
    fun objectAttach(
        agentId: Uuid, sessionId: Uuid, point: Int, localIds: List<Long>,
        rotation: app.linkpoint.core.scene.Quat = app.linkpoint.core.scene.Quat.IDENTITY,
    ): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to attach" }
        val w = agentData(agentId, sessionId).u8(point).u8(localIds.size)
        localIds.forEach { w.u32(it).quat(rotation.x, rotation.y, rotation.z) }
        return Outgoing(Msg.ObjectAttach, w.toByteArray(), true)
    }

    /**
     * Detach attachments by object local id (ObjectDetach, Low 113):
     * AgentData, then one ObjectData block per id. The inventory item is
     * marked not worn; the object itself is derezzed.
     */
    fun objectDetach(agentId: Uuid, sessionId: Uuid, localIds: List<Long>): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to detach" }
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDetach, w.toByteArray(), true)
    }

    /**
     * Drop attachments onto the ground (ObjectDrop, Low 114): AgentData,
     * then one ObjectData block per id. Same shape as [objectDetach].
     */
    fun objectDrop(agentId: Uuid, sessionId: Uuid, localIds: List<Long>): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to drop" }
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDrop, w.toByteArray(), true)
    }

    /**
     * One SurfaceInfo entry for the ObjectGrab family (template:
     * UVCoord / STCoord / FaceIndex S32 / Position / Normal / Binormal,
     * all LLVector3 except the face). The viewer sends exactly one entry
     * per grab (LibreMetaverse's ClickObject does the same); a null
     * surface sends zero entries, which the template's Variable block
     * also allows. [faceIndex] is the prim face that was picked (0 when
     * the click had no pick). All vectors are region-space.
     */
    data class GrabSurfaceInfo(
        val uvCoord: FloatArray, val stCoord: FloatArray, val faceIndex: Int,
        val position: FloatArray, val normal: FloatArray, val binormal: FloatArray,
    ) {
        init {
            require(uvCoord.size == 3 && stCoord.size == 3 && position.size == 3 && normal.size == 3 && binormal.size == 3) {
                "grab surface vectors are LLVector3 (3 floats each)"
            }
        }

        companion object {
            /** The no-pick click: all-zero vectors, face 0 (libomv's `ClickObject(localID)` default). */
            val ZERO = GrabSurfaceInfo(
                floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f), 0,
                floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f),
            )
        }
    }

    private fun WireWriter.surfaceInfo(surface: GrabSurfaceInfo?) = apply {
        if (surface == null) {
            u8(0)
        } else {
            u8(1)
            vec3(surface.uvCoord[0], surface.uvCoord[1], surface.uvCoord[2])
            vec3(surface.stCoord[0], surface.stCoord[1], surface.stCoord[2])
            s32(surface.faceIndex)
            vec3(surface.position[0], surface.position[1], surface.position[2])
            vec3(surface.normal[0], surface.normal[1], surface.normal[2])
            vec3(surface.binormal[0], surface.binormal[1], surface.binormal[2])
        }
    }

    /**
     * Grab an object (ObjectGrab, Low 117, zerocoded in the template):
     * AgentData + ObjectData{LocalID U32, GrabOffset LLVector3} +
     * SurfaceInfo Variable. [grabOffset] is the region-space offset
     * from the object's position to the grab point; Zero is what
     * LibreMetaverse sends and what a plain click uses. The grab is
     * held until [objectDeGrab]; a touch is grab + de-grab
     * ([ViewerSession.touchObject]).
     */
    fun objectGrab(
        agentId: Uuid, sessionId: Uuid, localId: Long,
        grabOffset: FloatArray = floatArrayOf(0f, 0f, 0f),
        surface: GrabSurfaceInfo? = null,
    ): Outgoing {
        require(grabOffset.size == 3) { "grabOffset is an LLVector3 (3 floats)" }
        return Outgoing(
            Msg.ObjectGrab,
            agentData(agentId, sessionId).u32(localId)
                .vec3(grabOffset[0], grabOffset[1], grabOffset[2])
                .surfaceInfo(surface).toByteArray(),
            true,
        )
    }

    /**
     * Move a grabbed object (ObjectGrabUpdate, Low 118, zerocoded):
     * AgentData + ObjectData{ObjectID LLUUID, GrabOffsetInitial
     * LLVector3, GrabPosition LLVector3, TimeSinceLast U32} +
     * SurfaceInfo Variable. Unlike the grab itself this takes the
     * object's full id, per the template. [timeSinceLastMs] is the
     * milliseconds since the last update (the sim caps it at 100).
     */
    fun objectGrabUpdate(
        agentId: Uuid, sessionId: Uuid, objectId: Uuid,
        grabOffsetInitial: FloatArray, grabPosition: FloatArray, timeSinceLastMs: Long,
        surface: GrabSurfaceInfo? = null,
    ): Outgoing {
        require(grabOffsetInitial.size == 3 && grabPosition.size == 3) { "grab vectors are LLVector3 (3 floats each)" }
        return Outgoing(
            Msg.ObjectGrabUpdate,
            agentData(agentId, sessionId).uuid(objectId)
                .vec3(grabOffsetInitial[0], grabOffsetInitial[1], grabOffsetInitial[2])
                .vec3(grabPosition[0], grabPosition[1], grabPosition[2])
                .u32(timeSinceLastMs)
                .surfaceInfo(surface).toByteArray(),
            true,
        )
    }

    /**
     * Release a grabbed object (ObjectDeGrab, Low 119, Unencoded):
     * AgentData + ObjectData{LocalID U32} + SurfaceInfo Variable.
     * The same surface that went out with the grab goes out here
     * (LibreMetaverse sends the identical entry in both packets).
     */
    fun objectDeGrab(
        agentId: Uuid, sessionId: Uuid, localId: Long,
        surface: GrabSurfaceInfo? = null,
    ) = Outgoing(
        Msg.ObjectDeGrab,
        agentData(agentId, sessionId).u32(localId).surfaceInfo(surface).toByteArray(),
        true,
    )

    /**
     * Teleport to a landmark (TeleportLandmarkRequest, Low 65): AgentData
     * + the landmark item id. The same message with a null landmark is
     * "home" ([teleportHome]).
     */
    fun teleportLandmark(agentId: Uuid, sessionId: Uuid, landmarkId: Uuid) =
        Outgoing(Msg.TeleportLandmarkRequest, agentData(agentId, sessionId).uuid(landmarkId).toByteArray(), true)

    /** One item for a RezMultipleAttachmentsFromInv compound message. */
    data class RezAttachment(
        val itemId: Uuid, val ownerId: Uuid, val point: Int,
        val itemFlags: Long = 0, val groupMask: Long = 0, val everyoneMask: Long = 0, val nextOwnerMask: Long = 0,
        val name: String = "", val description: String = "",
    )

    private fun WireWriter.rezAttachmentBlock(item: RezAttachment) =
        uuid(item.itemId).uuid(item.ownerId).u8(item.point)
            .u32(item.itemFlags).u32(item.groupMask).u32(item.everyoneMask).u32(item.nextOwnerMask)
            .str1(item.name).str1(item.description)

    /**
     * Rez one inventory object as an attachment (RezSingleAttachmentFromInv,
     * Low 395): AgentData + one ObjectData block. [point] 0 means "the item's
     * default point" (its last point, or the right hand when it has none).
     * [itemFlags] carries the inventory flags; the three masks are the
     * next-owner permission masks the rez applies.
     */
    fun rezSingleAttachmentFromInv(agentId: Uuid, sessionId: Uuid, item: RezAttachment) =
        Outgoing(
            Msg.RezSingleAttachmentFromInv,
            agentData(agentId, sessionId).rezAttachmentBlock(item).toByteArray(),
            true,
        )

    /**
     * Rez several inventory objects as attachments (RezMultipleAttachmentsFromInv,
     * Low 396): AgentData + HeaderData (one compound id for the whole set, the
     * total object count, whether to detach everything first) + one ObjectData
     * block per item, 1–4 per packet. [items] is one packet's worth; the caller
     * chunks a larger outfit and reuses [compoundId] with [totalObjects] as the
     * whole set's size.
     */
    fun rezMultipleAttachmentsFromInv(
        agentId: Uuid, sessionId: Uuid, compoundId: Uuid, totalObjects: Int, firstDetachAll: Boolean,
        items: List<RezAttachment>,
    ): Outgoing {
        require(items.size in 1..4) { "1..4 items per packet" }
        require(totalObjects >= items.size) { "totalObjects covers this packet" }
        val w = agentData(agentId, sessionId).uuid(compoundId).u8(totalObjects).bool(firstDetachAll).u8(items.size)
        items.forEach { w.rezAttachmentBlock(it) }
        return Outgoing(Msg.RezMultipleAttachmentsFromInv, w.toByteArray(), true)
    }

    /**
     * Detach an attachment back into inventory (DetachAttachmentIntoInv,
     * Low 397): a single ObjectData block with the agent id and the
     * *inventory item* id — not the object id. The caller must know the
     * item id (our own rez records it; see AttachmentStore.noteRezzed).
     */
    fun detachAttachmentIntoInv(agentId: Uuid, itemId: Uuid) =
        Outgoing(Msg.DetachAttachmentIntoInv, WireWriter().uuid(agentId).uuid(itemId).toByteArray(), true)

    /**
     * "Make New Outfit": copy worn attachments into a new folder
     * (CreateNewOutfitAttachments, Low 398): AgentData + HeaderData (the
     * new folder id) + one ObjectData block per attachment (old item id +
     * old folder id).
     */
    fun createNewOutfitAttachments(
        agentId: Uuid, sessionId: Uuid, newFolderId: Uuid, items: List<Pair<Uuid, Uuid>>,
    ): Outgoing {
        require(items.isNotEmpty()) { "at least one attachment to copy" }
        val w = agentData(agentId, sessionId).uuid(newFolderId).u8(items.size)
        items.forEach { (itemId, folderId) -> w.uuid(itemId).uuid(folderId) }
        return Outgoing(Msg.CreateNewOutfitAttachments, w.toByteArray(), true)
    }

    fun uuidNameRequest(ids: List<Uuid>): Outgoing {
        require(ids.size in 1..255) { "1..255 ids per request" }
        val w = WireWriter().u8(ids.size)
        ids.forEach { w.uuid(it) }
        return Outgoing(Msg.UUIDNameRequest, w.toByteArray(), true)
    }

    /**
     * Start a directory query (DirFindQuery, Low 31, zerocoded in the
     * template; like every builder here the body is sent unencoded —
     * the packet flag, not the template, says how a packet is read).
     * QueryData order is the template's: QueryID, QueryText (Variable
     * 1), QueryFlags U32, QueryStart S32. People searches carry
     * [app.linkpoint.core.names.DirFindFlags.PEOPLE] and answer with
     * DirPeopleReply under the same [queryId] (LibreMetaverse's
     * StartPeopleSearch sends exactly this shape).
     */
    fun dirFindQuery(agentId: Uuid, sessionId: Uuid, queryId: Uuid, text: String, flags: Int, queryStart: Int) =
        Outgoing(
            Msg.DirFindQuery,
            agentData(agentId, sessionId).uuid(queryId).str1(text).u32(flags.toLong() and 0xFFFFFFFFL).s32(queryStart).toByteArray(),
            true,
        )

    /**
     * Start a places directory query (DirPlacesQuery, Low 33,
     * zerocoded in the template). QueryData order is the template's:
     * QueryID, QueryText (Variable 1), QueryFlags U32, Category S8
     * (a [app.linkpoint.core.directory.ParcelCategory] value),
     * SimName (Variable 1), QueryStart S32. Places is the one
     * directory family with its own query message; the official
     * viewer's places panel sends exactly this shape, always with
     * an empty SimName (queries by region name are no longer
     * supported there) — LibreMetaverse's StartDirPlacesSearch
     * matches it field for field.
     */
    fun dirPlacesQuery(
        agentId: Uuid, sessionId: Uuid, queryId: Uuid, text: String,
        flags: Int, category: Int, simName: String, queryStart: Int,
    ) = Outgoing(
        Msg.DirPlacesQuery,
        agentData(agentId, sessionId).uuid(queryId).str1(text)
            .u32(flags.toLong() and 0xFFFFFFFFL).u8(category).str1(simName).s32(queryStart).toByteArray(),
        true,
    )

    fun moneyBalanceRequest(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.MoneyBalanceRequest, agentData(agentId, sessionId).uuid(NULL_UUID).toByteArray(), true)

    /**
     * MoneyTransferRequest (Low 311, zerocoded, reliable): move
     * [amount] L$ from the agent to [destId]. Field order is
     * message_template.msg's MoneyData block; the shape is the
     * official viewer's `give_money` (llviewermessage.cpp), which
     * LibreMetaverse's GiveMoney matches field for field: SourceID
     * is the agent itself, both AggregatePerm fields are AP_EMPTY
     * (0), and the packet goes out reliable.
     *
     * There is no acknowledgement for this message: the grid
     * confirms (or refuses) the transfer with a MoneyBalanceReply
     * carrying a TransactionInfo block — see [Incoming.MoneyBalance].
     * Callers must send exactly once per intended payment; the
     * session surface validates amount and destination before this
     * builder is reached.
     */
    fun moneyTransferRequest(
        agentId: Uuid, sessionId: Uuid, destId: Uuid, amount: Int,
        transactionType: Int, flags: Int, description: String,
    ) = Outgoing(
        Msg.MoneyTransferRequest,
        agentData(agentId, sessionId)
            .uuid(agentId) // SourceID: the payer is the agent itself
            .uuid(destId)
            .u8(flags)
            .s32(amount)
            .u8(0) // AggregatePermNextOwner: AP_EMPTY, as the viewer sends
            .u8(0) // AggregatePermInventory: AP_EMPTY
            .s32(transactionType)
            .str1(description)
            .toByteArray(),
        true,
    )

    fun mapNameRequest(agentId: Uuid, sessionId: Uuid, name: String) =
        Outgoing(Msg.MapNameRequest, agentData(agentId, sessionId).u32(0).u32(0).bool(false).str1(name).toByteArray(), true)

    fun teleportLocationRequest(agentId: Uuid, sessionId: Uuid, regionHandle: Long, x: Float, y: Float, z: Float) =
        Outgoing(
            Msg.TeleportLocationRequest,
            agentData(agentId, sessionId).u64(regionHandle).vec3(x, y, z).vec3(0f, 1f, 0f).toByteArray(),
            true,
        )

    /** Teleport to the home location (a null landmark means "home"). */
    fun teleportHome(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.TeleportLandmarkRequest, agentData(agentId, sessionId).uuid(NULL_UUID).toByteArray(), true)

    fun logoutRequest(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.LogoutRequest, agentData(agentId, sessionId).toByteArray(), true)

    /**
     * Start/stop animations on our own avatar (AgentAnimation, High 5): one
     * AnimationList entry per (animation, start) toggle, and the
     * PhysicalAvatarEventList carried as a single empty TypeData block —
     * the viewer sends 0-byte TypeData; nothing is invented for it.
     */
    fun agentAnimation(agentId: Uuid, sessionId: Uuid, toggles: List<Pair<Uuid, Boolean>>): Outgoing {
        val w = agentData(agentId, sessionId).u8(toggles.size)
        for ((animId, start) in toggles) w.uuid(animId).bool(start)
        w.u8(1).bin1(ByteArray(0))
        return Outgoing(Msg.AgentAnimation, w.toByteArray(), true)
    }

    /**
     * Our own appearance, sent to the simulator (AvatarAppearance, Low 158 —
     * the `LLVOAvatarSelf::sendAppearanceToServer` equivalent): Sender,
     * the ObjectData TextureEntry blob, the positional visual-param bytes,
     * exactly one AppearanceData block (Flags always 0 — the field is never
     * read, on either end), the AppearanceHover block when a hover offset
     * is carried, and the worn AttachmentBlock list. The TextureEntry blob
     * is the caller's composition; [app.linkpoint.core.scene.OwnAppearance]
     * applies the viewer's baked-only nulling rule before packing it.
     */
    fun avatarAppearance(
        agentId: Uuid, isTrial: Boolean, textureEntry: ByteArray, visualParams: List<Int>,
        appearanceVersion: Int, cofVersion: Int, hover: FloatArray?,
        attachments: List<Pair<Uuid, Int>>,
    ): Outgoing {
        require(visualParams.size <= 255) { "visual param block is a U8 count" }
        require(attachments.size <= 255) { "attachment block is a U8 count" }
        val w = WireWriter().uuid(agentId).bool(isTrial).bin2(textureEntry)
        w.u8(visualParams.size)
        visualParams.forEach { w.u8(it) }
        w.u8(1).u8(appearanceVersion).s32(cofVersion).u32(0)
        if (hover != null) {
            require(hover.size == 3) { "hover is an LLVector3" }
            w.u8(1).vec3(hover[0], hover[1], hover[2])
        } else {
            w.u8(0)
        }
        w.u8(attachments.size)
        attachments.forEach { (id, point) -> w.uuid(id).u8(point) }
        return Outgoing(Msg.AvatarAppearance, w.toByteArray(), true)
    }

    /**
     * "Here's what I'm wearing now" (AgentIsNowWearing, Low 383): the full
     * worn set as (item, wearable type) pairs, sent on every wearable
     * change. This — not AgentWearablesUpdate, which the template marks
     * "NEVER from viewer to sim" — is the wearable message a viewer sends.
     */
    fun agentIsNowWearing(agentId: Uuid, sessionId: Uuid, wearables: List<Pair<Uuid, Int>>): Outgoing {
        require(wearables.size <= 255) { "wearable block is a U8 count" }
        val w = agentData(agentId, sessionId).u8(wearables.size)
        wearables.forEach { (itemId, type) -> w.uuid(itemId).u8(type) }
        return Outgoing(Msg.AgentIsNowWearing, w.toByteArray(), true)
    }

    /** A GenericMessage (Low 261): a method name, an invoice, and opaque parameter blobs. */
    fun genericMessage(
        agentId: Uuid, sessionId: Uuid, transactionId: Uuid, method: String, invoice: Uuid,
        parameters: List<ByteArray>,
    ): Outgoing {
        require(parameters.size <= 255) { "param list is a U8 count" }
        val w = agentData(agentId, sessionId).uuid(transactionId)
            .bin1(method.encodeToByteArray()).uuid(invoice)
            .u8(parameters.size)
        parameters.forEach { w.bin1(it) }
        return Outgoing(Msg.GenericMessage, w.toByteArray(), true)
    }

    /**
     * Ask the simulator to re-push our own avatar's appearance
     * ("avatartexturesrequest" — the viewer's
     * `LLAvatarPropertiesProcessor::sendAvatarTexturesRequest`): zero
     * transaction and invoice, and the single parameter is our agent id
     * as a string. The COF-mismatch resync: the sim's answer arrives as
     * an ordinary AvatarAppearance, which is what lets the bake flow's
     * received-COF watermark advance.
     */
    fun avatarTexturesRequest(agentId: Uuid, sessionId: Uuid): Outgoing =
        genericMessage(
            agentId, sessionId, NULL_UUID, "avatartexturesrequest", NULL_UUID,
            listOf(agentId.toString().encodeToByteArray()),
        )

    // ---- groups (U-14) ---------------------------------------------------------------------------
    // Field orders are message_template.msg's, cross-checked against
    // LibreMetaverse's GroupManager senders and OpenSim's client stack.

    /** Ask for a group's notice summaries (GroupNoticesListRequest, Low 58). */
    fun groupNoticesListRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid) =
        Outgoing(Msg.GroupNoticesListRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    /** Ask for one notice's full text (GroupNoticeRequest, Low 60); the answer is an IM with dialog 37. */
    fun groupNoticeRequest(agentId: Uuid, sessionId: Uuid, noticeId: Uuid) =
        Outgoing(Msg.GroupNoticeRequest, agentData(agentId, sessionId).uuid(noticeId).toByteArray(), true)

    /** Ask for a group's profile (GroupProfileRequest, Low 351). */
    fun groupProfileRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid) =
        Outgoing(Msg.GroupProfileRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    /** Ask for a group's members over UDP (GroupMembersRequest, Low 366); the capability path is preferred when offered. */
    fun groupMembersRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid, requestId: Uuid) =
        Outgoing(Msg.GroupMembersRequest, agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(), true)

    /** Ask for a group's roles (GroupRoleDataRequest, Low 371). */
    fun groupRoleDataRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid, requestId: Uuid) =
        Outgoing(Msg.GroupRoleDataRequest, agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(), true)

    /** Ask which of a group's titles are ours and which is selected (GroupTitlesRequest, Low 375). */
    fun groupTitlesRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid, requestId: Uuid) =
        Outgoing(Msg.GroupTitlesRequest, agentData(agentId, sessionId).uuid(groupId).uuid(requestId).toByteArray(), true)

    /** Create a group (CreateGroupRequest, Low 339, zerocoded). */
    fun createGroupRequest(
        agentId: Uuid, sessionId: Uuid, name: String, charter: String, showInList: Boolean,
        insigniaId: Uuid, membershipFee: Int, openEnrollment: Boolean, allowPublish: Boolean, maturePublish: Boolean,
    ) = Outgoing(
        Msg.CreateGroupRequest,
        agentData(agentId, sessionId).str1(name).str2(charter).bool(showInList).uuid(insigniaId)
            .s32(membershipFee).bool(openEnrollment).bool(allowPublish).bool(maturePublish).toByteArray(),
        true,
    )

    /** Replace a group's editable profile fields (UpdateGroupInfo, Low 341, zerocoded). */
    fun updateGroupInfo(
        agentId: Uuid, sessionId: Uuid, groupId: Uuid, charter: String, showInList: Boolean,
        insigniaId: Uuid, membershipFee: Int, openEnrollment: Boolean, allowPublish: Boolean, maturePublish: Boolean,
    ) = Outgoing(
        Msg.UpdateGroupInfo,
        agentData(agentId, sessionId).uuid(groupId).str2(charter).bool(showInList).uuid(insigniaId)
            .s32(membershipFee).bool(openEnrollment).bool(allowPublish).bool(maturePublish).toByteArray(),
        true,
    )

    /** Add members to / remove members from roles (GroupRoleChanges, Low 342). */
    fun groupRoleChanges(agentId: Uuid, sessionId: Uuid, groupId: Uuid, changes: List<GroupRoleChange>): Outgoing {
        require(changes.size in 1..255) { "1..255 role changes per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(changes.size)
        changes.forEach { w.uuid(it.roleId).uuid(it.memberId).u32(it.changeCode) }
        return Outgoing(Msg.GroupRoleChanges, w.toByteArray(), true)
    }

    /** Join a group (JoinGroupRequest, Low 343, zerocoded). */
    fun joinGroupRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid) =
        Outgoing(Msg.JoinGroupRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    /** Eject members from a group (EjectGroupMemberRequest, Low 345). */
    fun ejectGroupMemberRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid, ejecteeIds: List<Uuid>): Outgoing {
        require(ejecteeIds.size in 1..255) { "1..255 ejectees per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(ejecteeIds.size)
        ejecteeIds.forEach { w.uuid(it) }
        return Outgoing(Msg.EjectGroupMemberRequest, w.toByteArray(), true)
    }

    /** Leave a group (LeaveGroupRequest, Low 347). */
    fun leaveGroupRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid) =
        Outgoing(Msg.LeaveGroupRequest, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    /** Invite residents into a group, each with a starting role (InviteGroupRequest, Low 349). */
    fun inviteGroupRequest(agentId: Uuid, sessionId: Uuid, groupId: Uuid, invites: List<Pair<Uuid, Uuid>>): Outgoing {
        require(invites.size in 1..255) { "1..255 invitees per message" }
        val w = agentData(agentId, sessionId).uuid(groupId).u8(invites.size)
        invites.forEach { (invitee, role) -> w.uuid(invitee).uuid(role) }
        return Outgoing(Msg.InviteGroupRequest, w.toByteArray(), true)
    }

    /** Make a group our active group (ActivateGroup, Low 368, zerocoded): the group id rides inside AgentData. */
    fun activateGroup(agentId: Uuid, sessionId: Uuid, groupId: Uuid) =
        Outgoing(Msg.ActivateGroup, agentData(agentId, sessionId).uuid(groupId).toByteArray(), true)

    /** Choose which of our roles' titles we show in a group (GroupTitleUpdate, Low 377). */
    fun groupTitleUpdate(agentId: Uuid, sessionId: Uuid, groupId: Uuid, titleRoleId: Uuid) =
        Outgoing(Msg.GroupTitleUpdate, agentData(agentId, sessionId).uuid(groupId).uuid(titleRoleId).toByteArray(), true)

    /** Set whether a group's notices reach us, and whether the group lists in our profile (SetGroupAcceptNotices, Low 370). */
    fun setGroupAcceptNotices(agentId: Uuid, sessionId: Uuid, groupId: Uuid, acceptNotices: Boolean, listInProfile: Boolean) =
        Outgoing(
            Msg.SetGroupAcceptNotices,
            agentData(agentId, sessionId).uuid(groupId).bool(acceptNotices).bool(listInProfile).toByteArray(),
            true,
        )

    // ---- mute list (U-15) ------------------------------------------------------------------------
    // Field orders are message_template.msg's, cross-checked against
    // LibreMetaverse's AgentManager senders and OpenSim's MuteListModule.

    // The smallest a MoneyBalanceReply TransactionInfo block can be:
    // S32 type + UUID + BOOL + UUID + BOOL + S32 amount + a 1-byte
    // (length-only) ItemDescription string.
    private const val TRANSACTION_INFO_MIN_BYTES = 4 + 16 + 1 + 16 + 1 + 4 + 1

    /**
     * Ask for our mute list (MuteListRequest, Low 262). The CRC is always
     * 0: the core keeps no on-disk cache to validate, so the grid always
     * answers with the list itself (or its empty-list reply) — the same
     * choice LibreMetaverse's RequestMuteList makes.
     */
    fun muteListRequest(agentId: Uuid, sessionId: Uuid) =
        Outgoing(Msg.MuteListRequest, agentData(agentId, sessionId).u32(0).toByteArray(), true)

    /** Add an entry to the mute list, or replace the entry with the same id + name (UpdateMuteListEntry, Low 263). */
    fun updateMuteListEntry(agentId: Uuid, sessionId: Uuid, entry: app.linkpoint.core.mute.MuteEntry) =
        Outgoing(
            Msg.UpdateMuteListEntry,
            agentData(agentId, sessionId).uuid(entry.id).str1(entry.name)
                .s32(entry.type.code).u32(entry.flags.toLong() and 0xFFFFFFFFL).toByteArray(),
            true,
        )

    /** Remove an entry from the mute list (RemoveMuteListEntry, Low 264); entries are keyed by id + name. */
    fun removeMuteListEntry(agentId: Uuid, sessionId: Uuid, id: Uuid, name: String) =
        Outgoing(Msg.RemoveMuteListEntry, agentData(agentId, sessionId).uuid(id).str1(name).toByteArray(), true)

    // ---- inventory mutations (U-22) ---------------------------------------------------------------
    // The UDP half of the inventory-mutation surface: the fallback
    // path of the AIS3 policy (design §8) and the operations that
    // are UDP in every reference implementation — moves, item
    // creation, item copy (the official viewer sends those over UDP
    // even on AIS3 grids; see lumiya-repair/AIS3-DESIGN.md §4).
    // Field order is message_template.msg's throughout; the field
    // values are LibreMetaverse's InventoryManager ones. All are
    // sent reliable, as the viewer sends them.

    /**
     * The LLUUID CRC of LibreMetaverse (`UUID.CRC()`): the sum,
     * mod 2^32, of the UUID's four big-endian U32 words. Returned
     * as a Long holding the unsigned value.
     */
    fun uuidCrc(u: Uuid): Long {
        fun w(v: Long) = v and 0xFFFFFFFFL
        return (w(u.mostSignificantBits ushr 32) + w(u.mostSignificantBits) +
            w(u.leastSignificantBits ushr 32) + w(u.leastSignificantBits)) and 0xFFFFFFFFL
    }

    /**
     * The CRC an UpdateInventoryItem block carries, computed
     * exactly as LibreMetaverse's `InventoryManager.ItemCRC`:
     * the UUID CRCs of asset / parent / item / creator / owner /
     * group, the owner / next-owner / everyone / group masks, then
     * flags, inventory type, asset type, creation date, sale price
     * and the sale type times 0x07073096 — all mod 2^32.
     */
    fun itemCrc(item: InventoryItem): Long {
        fun u(v: Int) = v.toLong() and 0xFFFFFFFFL
        val crc = uuidCrc(item.assetId ?: NULL_UUID) + uuidCrc(item.parentId) + uuidCrc(item.id) +
            uuidCrc(item.creatorId) + uuidCrc(item.ownerId) + uuidCrc(item.groupId) +
            u(item.ownerMask) + u(item.nextOwnerMask) + u(item.everyoneMask) + u(item.groupMask) +
            u(item.flags) + u(item.invType) + u(item.assetType) + u(item.creationDate) + u(item.salePrice) +
            ((item.saleType.toLong() and 0xFF) * 0x07073096L)
        return crc and 0xFFFFFFFFL
    }

    /**
     * UpdateInventoryItem (Low 266, zerocoded in the template):
     * write each item's full record. The message-level TransactionID
     * is the caller's (asset-upload flows own it; inventory edits
     * pass the null UUID, as Lumiya does), and each block's own
     * TransactionID is null for the same reason — the viewer's
     * transaction ids are set by upload flows, never by edits.
     * CallbackID is 0: the core does not correlate async responses.
     */
    fun updateInventoryItem(agentId: Uuid, sessionId: Uuid, items: List<InventoryItem>, transactionId: Uuid = NULL_UUID): Outgoing {
        val w = agentData(agentId, sessionId).uuid(transactionId).u8(items.size)
        for (item in items) {
            w.uuid(item.id).uuid(item.parentId).u32(0)
                .uuid(item.creatorId).uuid(item.ownerId).uuid(item.groupId)
                .u32(item.baseMask.toLong() and 0xFFFFFFFFL).u32(item.ownerMask.toLong() and 0xFFFFFFFFL)
                .u32(item.groupMask.toLong() and 0xFFFFFFFFL).u32(item.everyoneMask.toLong() and 0xFFFFFFFFL)
                .u32(item.nextOwnerMask.toLong() and 0xFFFFFFFFL).bool(item.groupOwned)
                .uuid(NULL_UUID)
                .u8(item.assetType).u8(item.invType).u32(item.flags.toLong() and 0xFFFFFFFFL)
                .u8(item.saleType).s32(item.salePrice)
                .str1(item.name).str1(item.description)
                .s32(item.creationDate).u32(itemCrc(item))
        }
        return Outgoing(Msg.UpdateInventoryItem, w.toByteArray(), true)
    }

    /**
     * MoveInventoryItem (Low 268, zerocoded in the template):
     * reparent items, each optionally renamed by the same message.
     * Stamp is false (LibreMetaverse's value — the server does not
     * re-timestamp moved items).
     */
    fun moveInventoryItem(agentId: Uuid, sessionId: Uuid, moves: List<InvItemMove>): Outgoing {
        val w = agentData(agentId, sessionId).bool(false).u8(moves.size)
        for (m in moves) w.uuid(m.itemId).uuid(m.folderId).str1(m.newName)
        return Outgoing(Msg.MoveInventoryItem, w.toByteArray(), true)
    }

    /**
     * CopyInventoryItem (Low 269, zerocoded in the template): copy
     * one item into a destination folder, optionally under a new
     * name. CallbackID is 0 (no async-response correlation).
     */
    fun copyInventoryItem(agentId: Uuid, sessionId: Uuid, oldAgentId: Uuid, oldItemId: Uuid, newFolderId: Uuid, newName: String = "") =
        Outgoing(
            Msg.CopyInventoryItem,
            agentData(agentId, sessionId).u8(1).u32(0).uuid(oldAgentId).uuid(oldItemId).uuid(newFolderId).str1(newName).toByteArray(),
            true,
        )

    /** RemoveInventoryItem (Low 270): delete items outright (not a move to Trash — callers move to Trash explicitly). */
    fun removeInventoryItem(agentId: Uuid, sessionId: Uuid, itemIds: List<Uuid>): Outgoing {
        val w = agentData(agentId, sessionId).u8(itemIds.size)
        for (id in itemIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryItem, w.toByteArray(), true)
    }

    /**
     * CreateInventoryFolder (Low 273): create a folder under a
     * client-generated id (the UDP path's contract — AIS3 assigns
     * ids server-side instead; see the session's create surface).
     */
    fun createInventoryFolder(agentId: Uuid, sessionId: Uuid, folderId: Uuid, parentId: Uuid, type: Int, name: String) =
        Outgoing(
            Msg.CreateInventoryFolder,
            agentData(agentId, sessionId).uuid(folderId).uuid(parentId).u8(type).str1(name).toByteArray(),
            true,
        )

    /** UpdateInventoryFolder (Low 274): write folders' full records (parent, preferred type, name). */
    fun updateInventoryFolder(agentId: Uuid, sessionId: Uuid, folders: List<InvFolderRecord>): Outgoing {
        val w = agentData(agentId, sessionId).u8(folders.size)
        for (f in folders) w.uuid(f.folderId).uuid(f.parentId).u8(f.type).str1(f.name)
        return Outgoing(Msg.UpdateInventoryFolder, w.toByteArray(), true)
    }

    /**
     * MoveInventoryFolder (Low 275, zerocoded in the template):
     * reparent folders. Stamp is false, as in LibreMetaverse.
     */
    fun moveInventoryFolder(agentId: Uuid, sessionId: Uuid, moves: List<Pair<Uuid, Uuid>>): Outgoing {
        val w = agentData(agentId, sessionId).bool(false).u8(moves.size)
        for ((folderId, parentId) in moves) w.uuid(folderId).uuid(parentId)
        return Outgoing(Msg.MoveInventoryFolder, w.toByteArray(), true)
    }

    /** RemoveInventoryFolder (Low 276): delete folders (and, grid-side, their contents). */
    fun removeInventoryFolder(agentId: Uuid, sessionId: Uuid, folderIds: List<Uuid>): Outgoing {
        val w = agentData(agentId, sessionId).u8(folderIds.size)
        for (id in folderIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryFolder, w.toByteArray(), true)
    }

    /**
     * RemoveInventoryObjects (Low 284): delete a mixed set of
     * folders and items in one message (FolderData blocks precede
     * ItemData blocks, per the template).
     */
    fun removeInventoryObjects(agentId: Uuid, sessionId: Uuid, folderIds: List<Uuid>, itemIds: List<Uuid>): Outgoing {
        val w = agentData(agentId, sessionId).u8(folderIds.size)
        for (id in folderIds) w.uuid(id)
        w.u8(itemIds.size)
        for (id in itemIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryObjects, w.toByteArray(), true)
    }

    /**
     * RequestTaskInventory (Low 289): ask the simulator for the contents of an
     * in-world object's task inventory. The simulator replies with
     * `ReplyTaskInventory` (Low 290) naming an Xfer file.
     */
    fun requestTaskInventory(agentId: Uuid, sessionId: Uuid, localId: Long): Outgoing =
        Outgoing(
            Msg.RequestTaskInventory,
            agentData(agentId, sessionId).u32(localId).toByteArray(),
            true,
        )

    /**
     * MoveTaskInventory (Low 288): copy (or move if no-copy) an item from an
     * in-world object's task inventory into an agent inventory folder.
     */
    fun moveTaskInventory(agentId: Uuid, sessionId: Uuid, localId: Long, folderId: Uuid, itemId: Uuid): Outgoing =
        Outgoing(
            Msg.MoveTaskInventory,
            agentData(agentId, sessionId).u32(localId).uuid(folderId).uuid(itemId).toByteArray(),
            true,
        )

    /**
     * Build the 17-byte binary bucket for `ImprovedInstantMessage` dialog 4
     * (`IM_INVENTORY_OFFERED`): 1-byte asset type followed by 16-byte item UUID.
     */
    fun inventoryOfferBucket(assetType: Int, itemId: Uuid): ByteArray =
        WireWriter().u8(assetType and 0xFF).uuid(itemId).toByteArray()


    /**
     * CreateInventoryItem (Low 305, zerocoded in the template):
     * ask the simulator to create an item of an existing asset
     * transaction ([transactionId] names the uploaded asset, or is
     * null for the grid's default content, e.g. a new script). The
     * created item's id is assigned by the simulator and arrives
     * in UpdateCreateInventoryItem; CallbackID is 0.
     */
    fun createInventoryItem(
        agentId: Uuid, sessionId: Uuid, folderId: Uuid, transactionId: Uuid,
        nextOwnerMask: Int, type: Int, invType: Int, wearableType: Int,
        name: String, description: String,
    ) = Outgoing(
        Msg.CreateInventoryItem,
        agentData(agentId, sessionId).u32(0).uuid(folderId).uuid(transactionId)
            .u32(nextOwnerMask.toLong() and 0xFFFFFFFFL).u8(type).u8(invType).u8(wearableType)
            .str1(name).str1(description).toByteArray(),
        true,
    )

    /**
     * LinkInventoryItem (Low 426, zerocoded in the template):
     * create a link in [folderId] pointing at [oldItemId]. [type]
     * is the asset type — 24 (link to an item) or 25 (link to a
     * folder) — and [invType] the target's inventory type (8 for a
     * folder target), per the cross-viewer link shape
     * (lumiya-repair/AIS3-DESIGN.md §11). CallbackID is 0.
     */
    fun linkInventoryItem(
        agentId: Uuid, sessionId: Uuid, folderId: Uuid, transactionId: Uuid,
        oldItemId: Uuid, type: Int, invType: Int, name: String, description: String,
    ) = Outgoing(
        Msg.LinkInventoryItem,
        agentData(agentId, sessionId).u32(0).uuid(folderId).uuid(transactionId).uuid(oldItemId)
            .u8(type).u8(invType).str1(name).str1(description).toByteArray(),
        true,
    )

    // ---- xfer downloads --------------------------------------------------------------------------
    // The mute list's transport; field order is message_template.msg's,
    // the request's field values are LibreMetaverse's mute-list ones.

    /**
     * Ask the simulator to send us a named file (RequestXfer, Low 156,
     * zerocoded in the template; like every builder here it is sent
     * unencoded — the flag bit, not the template, tells the receiver
     * how to read a packet). FilePath 4 is the cache path, the value
     * LibreMetaverse's mute-list download sends; the file is deleted
     * grid-side on completion; VFileID/VFileType name no asset (Zero /
     * -1 = AssetType.Unknown) because the file is named, not an asset.
     */
    fun requestXfer(id: ULong, filename: String) =
        Outgoing(
            Msg.RequestXfer,
            WireWriter().u64(id.toLong()).str1(filename).u8(4).bool(true).bool(false)
                .uuid(NULL_UUID).u16(0xFFFF).toByteArray(),
            true,
        )

    /** Confirm one packet of an Xfer download (ConfirmXferPacket, High 19); [packet] is the number without the last-packet bit. */
    fun confirmXferPacket(id: ULong, packet: Int) =
        Outgoing(Msg.ConfirmXferPacket, WireWriter().u64(id.toLong()).u32(packet.toLong() and 0xFFFFFFFFL).toByteArray(), false)

    fun completePingCheck(pingId: Int) = Outgoing(Msg.CompletePingCheck, WireWriter().u8(pingId).toByteArray(), false)

    fun packetAck(sequences: List<Int>): Outgoing {
        require(sequences.size in 1..255)
        val w = WireWriter().u8(sequences.size)
        sequences.forEach { w.u32(it.toLong() and 0xFFFFFFFFL) }
        return Outgoing(Msg.PacketAck, w.toByteArray(), false)
    }

    /** Decode a received message. Returns null for a start-ping/ack that the circuit handles itself. */
    fun parse(id: Int, body: ByteArray): Incoming = try {
        parseOrThrow(id, body)
    } catch (e: IllegalArgumentException) {
        Incoming.Unhandled(id)
    }

    private fun parseOrThrow(id: Int, body: ByteArray): Incoming {
        val r = WireReader(body)
        return when (id) {
            Msg.ChatFromSimulator -> Incoming.ChatFromSimulator(
                r.str1(), r.uuid(), r.uuid(), r.u8(), r.u8(), r.u8(), r.vec3(), r.str2(),
            )
            Msg.ImprovedInstantMessage -> {
                val sender = r.uuid(); r.uuid() // AgentData: the sender's agent id, then session id
                Incoming.InstantMessage(
                    fromGroup = r.bool(), toAgentId = r.uuid(), regionId = r.run { u32(); uuid() },
                    position = r.vec3(), offline = r.u8(), dialog = r.u8(), sessionId = r.uuid(),
                    timestamp = r.u32(), fromName = r.str1(), message = r.str2(), binaryBucket = r.bin2(),
                    fromAgentId = sender,
                )
            }
            Msg.ScriptDialog -> {
                // No AgentData block: the Data block leads. The
                // OwnerData block is variable and may be absent
                // entirely on older OpenSim shapes.
                val objectId = r.uuid()
                val firstName = r.str1(); val lastName = r.str1(); val objectName = r.str1()
                val message = r.str2(); val chatChannel = r.s32(); val imageId = r.uuid()
                val buttons = List(r.u8()) { r.str1() }
                val ownerId = if (r.remaining > 0) {
                    val count = r.u8()
                    if (count > 0) r.uuid().also { repeat(count - 1) { r.uuid() } } else null
                } else null
                Incoming.ScriptDialog(objectId, firstName, lastName, objectName, message, chatChannel, imageId, buttons, ownerId)
            }
            Msg.ScriptQuestion -> {
                val taskId = r.uuid(); val itemId = r.uuid()
                val objectName = r.str1(); val objectOwner = r.str1(); val questions = r.s32()
                // The Experience block is a single block in the
                // template; tolerate its absence in older packets.
                val experienceId = if (r.remaining >= 16) r.uuid() else Uuid.ZERO
                Incoming.ScriptQuestion(taskId, itemId, objectName, objectOwner, questions, experienceId)
            }
            Msg.LoadURL -> Incoming.LoadUrl(r.str1(), r.uuid(), r.uuid(), r.bool(), r.str1(), r.str1())
            Msg.RegionHandshake -> {
                val flags = r.u32(); val access = r.u8(); val name = r.str1()
                val simOwner = r.uuid().takeIf { it != Uuid.ZERO }; val estateManager = r.bool()
                val water = r.f32()
                // The terrain block is optional for our purposes: a short message still names the region.
                try {
                    r.f32(); r.uuid()                       // billable factor, cache id
                    repeat(4) { r.uuid() }                  // terrain base textures (unused)
                    val detail = List(4) { r.uuid() }
                    val starts = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
                    val ranges = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
                    Incoming.RegionHandshake(name, access, flags, water, null, detail, starts, ranges, simOwner, estateManager)
                } catch (_: IllegalArgumentException) {
                    Incoming.RegionHandshake(name, access, flags, water, null, simOwner = simOwner, isEstateManager = estateManager)
                }
            }
            Msg.AgentMovementComplete -> {
                r.uuid(); r.uuid()
                Incoming.AgentMovementComplete(r.vec3(), r.vec3(), r.u64())
            }
            Msg.OnlineNotification, Msg.OfflineNotification -> {
                val n = r.u8()
                Incoming.OnlineStatus(List(n) { r.uuid() }, id == Msg.OnlineNotification)
            }
            Msg.ChangeUserRights -> {
                // AgentData carries only the granter's id (no session id);
                // then the variable Rights blocks.
                val granter = r.uuid()
                val n = r.u8()
                Incoming.FriendRightsChanged(granter, List(n) { r.uuid() to r.s32() })
            }
            Msg.TerminateFriendship -> {
                r.uuid(); r.uuid() // AgentData: our agent id, then our session id
                Incoming.FriendshipTerminated(r.uuid())
            }
            Msg.UUIDNameReply -> {
                val n = r.u8()
                Incoming.UuidNames(List(n) { Triple(r.uuid(), r.str1(), r.str1()) })
            }
            Msg.DirPeopleReply -> {
                r.uuid() // AgentData: our agent id
                val queryId = r.uuid()
                val n = r.u8()
                // QueryReplies order is the template's: AgentID,
                // FirstName, LastName, Group, Online, Reputation.
                Incoming.PeopleSearchResults(queryId, List(n) { PeopleHit(r.uuid(), r.str1(), r.str1(), r.str1(), r.bool(), r.s32()) })
            }
            Msg.DirPlacesReply -> {
                r.uuid() // AgentData: our agent id
                // QueryData is a Variable block in the template (the
                // viewer's own copy agrees): a count, then that many
                // QueryIDs of which the first is the query's.
                val queryBlocks = r.u8()
                require(queryBlocks > 0) { "DirPlacesReply with no QueryData block" }
                val queryId = r.uuid()
                repeat(queryBlocks - 1) { r.uuid() }
                val n = r.u8()
                // QueryReplies order is the template's: ParcelID,
                // Name, ForSale, Auction, Dwell.
                val hits = List(n) { PlaceHit(r.uuid(), r.str1(), r.bool(), r.bool(), r.f32()) }
                // StatusData is Variable too; the status is block
                // 0's (the viewer reads only it). Absent on a
                // truncated packet — then the status is 0.
                val status = if (r.remaining >= 1 && r.u8() > 0) r.s32() else 0
                Incoming.PlacesSearchResults(queryId, hits, status)
            }
            Msg.DirEventsReply -> {
                r.uuid() // AgentData: our agent id
                // QueryData is a Single block here — no count byte.
                // (The viewer's current template and LibreMetaverse
                // agree; a stale Linden template copy says Variable,
                // which would misalign every field after it.)
                val queryId = r.uuid()
                val n = r.u8()
                // QueryReplies order is the template's: OwnerID,
                // Name, EventID, Date, UnixTime, EventFlags. The
                // U32s widen to Long unsigned — an event id or a
                // timestamp must never go negative.
                val hits = List(n) {
                    EventHit(r.uuid(), r.str1(), r.u32(), r.str1(), r.u32(), r.s32())
                }
                val status = if (r.remaining >= 1 && r.u8() > 0) r.s32() else 0
                Incoming.EventsSearchResults(queryId, hits, status)
            }
            Msg.ObjectPropertiesFamily -> {
                // ObjectData is Single: no count byte. Field order
                // is the template's — RequestFlags, ObjectID,
                // OwnerID, GroupID, the five masks, OwnershipCost,
                // SaleType, SalePrice, Category, LastOwnerID, Name,
                // Description. The packet arrives zerocoded on the
                // wire; PacketCodec.decode has already undone that
                // before this runs, so the body reads plain.
                Incoming.ObjectPropertiesFamily(
                    r.u32(), r.uuid(), r.uuid(), r.uuid(),
                    r.u32(), r.u32(), r.u32(), r.u32(), r.u32(),
                    r.s32(), r.u8(), r.s32(), r.u32(), r.uuid(), r.str1(), r.str1(),
                )
            }
            Msg.CoarseLocationUpdate -> {
                val n = r.u8()
                val locs = List(n) { intArrayOf(r.u8(), r.u8(), r.u8()) }
                val you = r.s16(); r.s16()
                val count = r.u8()
                Incoming.CoarseLocations(locs, you, List(count) { r.uuid() })
            }
            Msg.MoneyBalanceReply -> {
                r.uuid() // AgentID (ours)
                val tid = r.uuid() // TransactionID: the transaction this reply answers
                val ok = r.bool(); val bal = r.s32(); r.s32(); r.s32()
                val desc = r.str1()
                // TransactionInfo (server 1.40 / viewer 2.1+): the
                // payment confirmation. Guarded on the full block
                // being present so a truncated reply still yields
                // its balance.
                val txn = if (r.remaining >= TRANSACTION_INFO_MIN_BYTES) {
                    val type = r.s32()
                    val src = r.uuid(); val srcGroup = r.bool()
                    val dst = r.uuid(); val dstGroup = r.bool()
                    val amt = r.s32(); val item = r.str1()
                    MoneyTransaction(type, src, srcGroup, dst, dstGroup, amt, item, ok)
                } else null
                Incoming.MoneyBalance(bal, ok, desc, tid, txn)
            }
            Msg.TeleportStart -> Incoming.TeleportStart(r.u32())
            Msg.TeleportProgress -> { r.uuid(); Incoming.TeleportProgress(r.u32(), r.str1()) }
            Msg.TeleportFailed -> { r.uuid(); Incoming.TeleportFailed(r.str1()) }
            Msg.TeleportLocal -> { r.uuid(); r.u32(); Incoming.TeleportLocal(r.vec3(), r.vec3(), r.u32()) }
            Msg.CrossedRegion -> {
                r.uuid(); r.uuid()
                val ip = r.ipv4(); val port = r.port(); val handle = r.u64(); val seed = r.str2()
                val pos = r.vec3(); val lookAt = r.vec3()
                Incoming.CrossedRegion(ip, port, handle, seed, pos, lookAt)
            }
            Msg.SoundTrigger -> Incoming.SoundTrigger(r.uuid(), r.uuid(), r.uuid(), r.uuid(), r.u64(), r.vec3(), r.f32())
            Msg.AttachedSound -> Incoming.AttachedSound(r.uuid(), r.uuid(), r.uuid(), r.f32(), r.u8())
            Msg.AttachedSoundGainChange -> Incoming.AttachedSoundGainChange(r.uuid(), r.f32())
            Msg.PreloadSound -> Incoming.PreloadSound(List(r.u8()) { Triple(r.uuid(), r.uuid(), r.uuid()) })
            Msg.ParcelMediaUpdate -> {
                val url = r.str1(); val id = r.uuid(); val auto = r.u8() != 0
                // The extended block is missing from older simulators.
                if (r.remaining >= 2) Incoming.ParcelMediaUpdate(url, id, auto, r.str1(), r.str1(), r.s32(), r.s32(), r.u8() != 0)
                else Incoming.ParcelMediaUpdate(url, id, auto, "", "", 0, 0, false)
            }
            Msg.ParcelMediaCommandMessage -> Incoming.ParcelMediaCommand(r.u32(), r.u32(), r.f32())
            Msg.MapBlockReply -> {
                r.uuid(); r.u32()
                val n = r.u8()
                Incoming.MapBlocks(List(n) {
                    MapBlockInfo(r.u16(), r.u16(), r.str1(), r.u8(), r.u32(), r.u8(), r.u8(), r.uuid())
                })
            }
            Msg.KickUser -> { r.bytes(6); r.uuid(); r.uuid(); Incoming.KickUser(r.str2()) }
            Msg.AvatarPropertiesReply -> {
                r.uuid(); val avatar = r.uuid()
                val image = r.uuid(); val flImage = r.uuid(); val partner = r.uuid()
                val about = r.str2(); val flAbout = r.str1(); val born = r.str1(); val url = r.str1()
                val charter = r.bin1()
                // CharterMember, the viewer's reading: one byte is a
                // caption index, anything longer is the caption text.
                val captionIndex = if (charter.size == 1) charter[0].toInt() and 0xFF else null
                val captionText = if (charter.size > 1) charter.decodeToString().trimEnd('\u0000') else null
                Incoming.AvatarProperties(avatar, image, partner, about, born, url, r.u32(), flImage, flAbout, captionIndex, captionText)
            }
            Msg.AvatarInterestsReply -> {
                r.uuid(); val avatar = r.uuid()
                Incoming.AvatarInterests(avatar, r.u32(), r.str1(), r.u32(), r.str1(), r.str1())
            }
            Msg.AvatarGroupsReply -> {
                r.uuid(); val avatar = r.uuid()
                val groups = List(r.u8()) {
                    Incoming.AvatarGroupEntry(r.u64(), r.bool(), r.str1(), r.uuid(), r.str1(), r.uuid())
                }
                Incoming.AvatarGroups(avatar, groups, r.bool())
            }
            Msg.AvatarPicksReply -> {
                r.uuid(); val target = r.uuid()
                Incoming.AvatarPicks(target, List(r.u8()) { Incoming.AvatarPickEntry(r.uuid(), r.str1()) })
            }
            Msg.PickInfoReply -> {
                r.uuid()
                Incoming.PickInfo(
                    r.uuid(), r.uuid(), r.bool(), r.uuid(), r.str1(), r.str2(), r.uuid(),
                    r.str1(), r.str1(), r.str1(), r.vec3d(), r.s32(), r.bool(),
                )
            }
            Msg.AvatarNotesReply -> {
                r.uuid()
                Incoming.AvatarNotes(r.uuid(), r.str2())
            }
            // Send-only in practice (our own notes write); parsed so
            // the family's shapes round-trip in tests and tooling.
            // Layout: AgentData { AgentID, SessionID } + Data.
            Msg.AvatarNotesUpdate -> {
                r.uuid(); r.uuid()
                Incoming.AvatarNotes(r.uuid(), r.str2())
            }
            Msg.AvatarClassifiedReply -> {
                r.uuid(); val target = r.uuid()
                Incoming.AvatarClassifieds(target, List(r.u8()) { Incoming.AvatarClassifiedEntry(r.uuid(), r.str1()) })
            }
            Msg.ClassifiedInfoReply -> {
                r.uuid()
                Incoming.ClassifiedInfo(
                    r.uuid(), r.uuid(), r.u32(), r.u32(), r.u32(), r.str1(), r.str2(), r.uuid(), r.u32(),
                    r.uuid(), r.str1(), r.vec3d(), r.str1(), r.u8(), r.s32(),
                )
            }
            Msg.AvatarAppearance -> {
                val sender = r.uuid(); val trial = r.bool()
                val textureEntry = r.bin2()
                // VisualParam is a variable block of bare U8s: the param index is the position.
                val params = List(r.u8()) { r.u8() }
                val appearanceData = List(r.u8()) { AppearanceDataBlock(r.u8(), r.s32(), r.u32()) }
                val hovers = List(r.u8()) { r.vec3() }
                val attachments = List(r.u8()) { r.uuid() to r.u8() }
                Incoming.AvatarAppearance(sender, trial, textureEntry, params, appearanceData, hovers, attachments)
            }
            Msg.AvatarAnimation -> {
                val sender = r.uuid()
                val animations = List(r.u8()) { AnimationRef(r.uuid(), r.s32()) }
                val sources = List(r.u8()) { r.uuid() }
                // TypeData payloads are carried raw: their shape is not yet captured.
                val events = List(r.u8()) { r.bin1() }
                Incoming.AvatarAnimation(sender, animations, sources, events)
            }
            Msg.ObjectAnimation -> {
                val sender = r.uuid()
                val animations = List(r.u8()) { AnimationRef(r.uuid(), r.s32()) }
                Incoming.ObjectAnimation(sender, animations)
            }
            Msg.AgentWearablesUpdate -> {
                val agent = r.uuid(); r.uuid() // AgentData: the agent id, then the session id (not carried)
                val serial = r.u32()
                val wearables = List(r.u8()) { WearableEntry(r.uuid(), r.uuid(), r.u8()) }
                Incoming.AgentWearablesUpdate(agent, serial, wearables)
            }
            Msg.GroupNoticesListReply -> {
                r.uuid() // AgentData: our agent id
                val group = r.uuid()
                val entries = List(r.u8()) {
                    GroupNoticeSummary(r.uuid(), r.u32(), r.str2(), r.str2(), r.bool(), r.u8())
                }
                Incoming.GroupNoticesList(group, entries)
            }
            Msg.CreateGroupReply -> {
                r.uuid() // AgentData
                Incoming.GroupCreated(r.uuid(), r.bool(), r.str1())
            }
            Msg.JoinGroupReply -> {
                r.uuid() // AgentData
                Incoming.GroupJoined(r.uuid(), r.bool())
            }
            Msg.EjectGroupMemberReply -> {
                r.uuid() // AgentData
                val group = r.uuid(); Incoming.GroupMemberEjected(group, r.bool())
            }
            Msg.LeaveGroupReply -> {
                r.uuid() // AgentData
                Incoming.GroupLeft(r.uuid(), r.bool())
            }
            Msg.InviteGroupResponse -> {
                val agent = r.uuid(); val invitee = r.uuid(); val group = r.uuid(); val role = r.uuid()
                val fee = r.s32(); val limit = r.s32()
                Incoming.GroupInviteResponse(agent, invitee, group, role, fee, limit)
            }
            Msg.GroupProfileReply -> {
                r.uuid() // AgentData
                val id = r.uuid(); val name = r.str1(); val charter = r.str2(); val show = r.bool()
                val title = r.str1(); val powers = r.u64()
                val insignia = r.uuid().takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
                val founder = r.uuid(); val fee = r.s32(); val open = r.bool(); val money = r.s32()
                val members = r.s32(); val roles = r.s32(); val publish = r.bool(); val mature = r.bool()
                val ownerRole = r.uuid()
                Incoming.GroupProfileReply(
                    GroupProfile(id, name, charter, show, title, powers, insignia, founder, fee, open, money, members, roles, publish, mature, ownerRole),
                )
            }
            Msg.GroupMembersReply -> {
                r.uuid() // AgentData
                val group = r.uuid(); val request = r.uuid(); val count = r.s32()
                val members = List(r.u8()) {
                    GroupMember(r.uuid(), r.s32(), r.str1(), r.u64(), r.str1(), r.bool())
                }
                Incoming.GroupMembersData(group, request, count, members)
            }
            Msg.GroupRoleDataReply -> {
                r.uuid() // AgentData
                val group = r.uuid(); val request = r.uuid(); val count = r.s32()
                val roles = List(r.u8()) {
                    GroupRole(r.uuid(), r.str1(), r.str1(), r.str1(), r.u64(), r.u32().toInt())
                }
                Incoming.GroupRolesData(group, request, count, roles)
            }
            Msg.GroupTitlesReply -> {
                r.uuid() // AgentData: our agent id
                val group = r.uuid(); val request = r.uuid()
                val titles = List(r.u8()) { GroupTitleChoice(r.str1(), r.uuid(), r.bool()) }
                Incoming.GroupTitlesData(group, request, titles)
            }
            Msg.GroupDataUpdate -> {
                val entries = List(r.u8()) { GroupTitleEntry(r.uuid(), r.uuid(), r.u64(), r.str1()) }
                Incoming.GroupTitlesUpdate(entries)
            }
            Msg.AgentGroupDataUpdate -> {
                val agent = r.uuid() // AgentData
                val groups = List(r.u8()) {
                    val id = r.uuid(); val powers = r.u64(); val accept = r.bool()
                    val insignia = r.uuid().takeIf { u -> u.mostSignificantBits != 0L || u.leastSignificantBits != 0L }
                    val contribution = r.s32(); val name = r.str1()
                    GroupInfo(id, name, accept, powers, insignia, contribution)
                }
                Incoming.AgentGroupsData(agent, groups)
            }
            Msg.MuteListUpdate -> Incoming.MuteListUpdate(r.uuid(), r.str1())
            Msg.UseCachedMuteList -> Incoming.UseCachedMuteList(r.uuid())
            Msg.GenericMessage -> {
                r.uuid(); r.uuid() // AgentData: our agent id, then the session id
                val transaction = r.uuid()
                val method = r.str1(); r.uuid() // MethodData: the method name, then the invoice (not carried)
                Incoming.GenericMessage(transaction, method, List(r.u8()) { r.bin1() })
            }
            Msg.GenericStreamingMessage -> Incoming.GenericStreaming(r.u16(), r.bin2())
            Msg.ReplyTaskInventory -> Incoming.ReplyTaskInventory(r.uuid(), r.s16(), r.str1())
            Msg.UpdateCreateInventoryItem -> {
                val agentId = r.uuid()
                val simApproved = r.bool()
                val transactionId = r.uuid()
                val count = r.u8()
                val items = List(count) { readInventoryItemBlock(r, bulkOrder = false) }
                Incoming.UpdateCreateInventoryItem(agentId, simApproved, transactionId, items)
            }
            Msg.BulkUpdateInventory -> {
                val agentId = r.uuid()
                val transactionId = r.uuid()
                val folderCount = r.u8()
                val folders = List(folderCount) {
                    val folderId = r.uuid()
                    val parentRaw = r.uuid()
                    val typeDefault = r.u8().toByte().toInt()
                    val name = r.str1()
                    InventoryFolder(folderId, if (parentRaw == NULL_UUID) null else parentRaw, name, typeDefault, 0)
                }
                val itemCount = r.u8()
                val items = List(itemCount) { readInventoryItemBlock(r, bulkOrder = true) }
                Incoming.BulkUpdateInventory(agentId, transactionId, folders, items)
            }
            Msg.SendXferPacket -> {
                val id = r.u64().toULong(); val packet = r.u32()
                Incoming.XferPacket(id, packet, r.bin2())
            }
            Msg.AbortXfer -> Incoming.XferAborted(r.u64().toULong(), r.s32())
            Msg.LayerData -> { val t = r.u8(); Incoming.TerrainLayer(t, r.bin2()) }
            Msg.LogoutReply -> Incoming.LogoutReply
            else -> Incoming.Unhandled(id)
        }
    }

    private fun readInventoryItemBlock(r: WireReader, bulkOrder: Boolean): InventoryItem {
        val itemId = r.uuid()
        val folderId = if (bulkOrder) {
            r.u32() // CallbackID
            r.uuid()
        } else {
            val f = r.uuid()
            r.u32() // CallbackID
            f
        }
        val creatorId = r.uuid()
        val ownerId = r.uuid()
        val groupId = r.uuid()
        val baseMask = r.u32().toInt()
        val ownerMask = r.u32().toInt()
        val groupMask = r.u32().toInt()
        val everyoneMask = r.u32().toInt()
        val nextOwnerMask = r.u32().toInt()
        val groupOwned = r.bool()
        val assetRaw = r.uuid()
        val assetType = r.u8().toByte().toInt()
        val invType = r.u8().toByte().toInt()
        val flags = r.u32().toInt()
        val saleType = r.u8()
        val salePrice = r.s32()
        val name = r.str1()
        val description = r.str1()
        val creationDate = r.s32()
        r.u32() // CRC
        return InventoryItem(
            id = itemId,
            parentId = folderId,
            name = name,
            assetType = assetType,
            invType = invType,
            description = description,
            assetId = if (assetRaw == NULL_UUID) null else assetRaw,
            creatorId = creatorId,
            ownerId = ownerId,
            groupId = groupId,
            baseMask = baseMask,
            ownerMask = ownerMask,
            groupMask = groupMask,
            everyoneMask = everyoneMask,
            nextOwnerMask = nextOwnerMask,
            groupOwned = groupOwned,
            flags = flags,
            saleType = saleType,
            salePrice = salePrice,
            creationDate = creationDate,
        )
    }
}
