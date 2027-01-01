@file:Suppress("LongParameterList", "MatchingDeclarationName", "ktlint:standard:filename")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.ClassifiedHit
import app.linkpoint.core.directory.DirectoryEventInfo
import app.linkpoint.core.directory.DirectoryParcelInfo
import app.linkpoint.core.directory.EventHit
import app.linkpoint.core.directory.GroupHit
import app.linkpoint.core.directory.LandHit
import app.linkpoint.core.directory.PlaceHit
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.GroupMember
import app.linkpoint.core.model.GroupNoticeSummary
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.GroupRole
import app.linkpoint.core.model.GroupTitleChoice
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.names.PeopleHit
import app.linkpoint.core.scene.ObjectProperties

/** Messages the viewer receives, decoded. Anything not listed arrives as [Unhandled]. */
sealed class Incoming {
    data class ChatFromSimulator(
        val fromName: String,
        val sourceId: Uuid,
        val ownerId: Uuid,
        val sourceType: Int,
        val chatType: Int,
        val audible: Int,
        val position: FloatArray,
        val message: String,
    ) : Incoming()

    data class InstantMessage(
        val fromGroup: Boolean,
        val fromAgentId: Uuid,
        val toAgentId: Uuid,
        val regionId: Uuid,
        val position: FloatArray,
        val offline: Int,
        val dialog: Int,
        val sessionId: Uuid,
        val timestamp: Long,
        val fromName: String,
        val message: String,
        val binaryBucket: ByteArray,
    ) : Incoming()

    /**
     * A scripted object's dialog (ScriptDialog, Low 190): no agent
     * block — the object names itself in [firstName]/[lastName] and
     * [objectName]. [ownerId] is null when the grid sent no OwnerData
     * block (older OpenSim shapes omit it).
     */
    data class ScriptDialog(
        val objectId: Uuid,
        val firstName: String,
        val lastName: String,
        val objectName: String,
        val message: String,
        val chatChannel: Int,
        val imageId: Uuid,
        val buttons: List<String>,
        val ownerId: Uuid?,
    ) : Incoming()

    /**
     * A script permission request (ScriptQuestion, Low 188):
     * [questions] is a `ScriptPermission` bit field. [experienceId]
     * is zero for an ordinary request.
     */
    data class ScriptQuestion(
        val taskId: Uuid,
        val itemId: Uuid,
        val objectName: String,
        val objectOwner: String,
        val questions: Int,
        val experienceId: Uuid,
    ) : Incoming()

    /** An object's offer to open a web page (LoadURL, Low 194). */
    data class LoadUrl(
        val objectName: String,
        val objectId: Uuid,
        val ownerId: Uuid,
        val ownerIsGroup: Boolean,
        val message: String,
        val url: String,
    ) : Incoming()

    /** Scripted object pay-price reply (PayPriceReply, Low 162). */
    data class PayPriceReply(
        val objectId: Uuid,
        val defaultPayPrice: Int,
        val buttons: List<Int>,
    ) : Incoming()

    data class RegionHandshake(
        val regionName: String,
        val simAccess: Int,
        val regionFlags: Long,
        val waterHeight: Float,
        val regionId: Uuid?,
        /** The four terrain detail texture ids, lowest layer first, or empty if the block was short. */
        val terrainDetail: List<Uuid> = emptyList(),
        /** Terrain start heights and height ranges at the SW, SE, NW, NE corners (message order 00, 01, 10, 11). */
        val terrainStartHeights: FloatArray? = null,
        val terrainHeightRanges: FloatArray? = null,
        /** The region owner, from the RegionInfo `SimOwner` field (U-62). */
        val simOwner: Uuid? = null,
        /** Whether we are an estate manager here, from the RegionInfo `IsEstateManager` flag (U-62). */
        val isEstateManager: Boolean = false,
    ) : Incoming()

    data class TerrainLayer(
        val type: Int,
        val data: ByteArray,
    ) : Incoming()

    data class AvatarProperties(
        val avatarId: Uuid,
        val imageId: Uuid,
        val partnerId: Uuid,
        val aboutText: String,
        val bornOn: String,
        val profileUrl: String,
        val flags: Long,
        /** First-life picture (the reply's FLImageID; U-26 — the pre-U-26 decode skipped it). */
        val flImageId: Uuid = Uuid.ZERO,
        /** First-life about text (FLAboutText; likewise newly carried). */
        val flAboutText: String = "",
        /**
         * The CharterMember field, interpreted the viewer's way
         * (`processAvatarLegacyPropertiesReply`): a one-byte field is a
         * caption index, a longer one is the caption text itself.
         */
        val captionIndex: Int? = null,
        val captionText: String? = null,
    ) : Incoming()

    /** AvatarInterestsReply (Low 172, zerocoded): sent alongside AvatarPropertiesReply for the same request. */
    data class AvatarInterests(
        val avatarId: Uuid,
        val wantToMask: Long,
        val wantToText: String,
        val skillsMask: Long,
        val skillsText: String,
        val languagesText: String,
    ) : Incoming()

    /** One GroupData block of an AvatarGroupsReply (Low 173, zerocoded). */
    data class AvatarGroupEntry(
        val groupPowers: Long,
        val acceptNotices: Boolean,
        val groupTitle: String,
        val groupId: Uuid,
        val groupName: String,
        val groupInsigniaId: Uuid,
    )

    /** AvatarGroupsReply: the groups an avatar lists in their profile, plus the reply-wide ListInProfile flag. */
    data class AvatarGroups(
        val avatarId: Uuid,
        val groups: List<AvatarGroupEntry>,
        val listInProfile: Boolean,
    ) : Incoming()

    /** One Data block of an AvatarPicksReply (Low 178): a pick's id and name — detail is a separate request. */
    data class AvatarPickEntry(
        val pickId: Uuid,
        val pickName: String,
    )

    /** AvatarPicksReply: the picks an avatar lists in their profile. */
    data class AvatarPicks(
        val targetId: Uuid,
        val picks: List<AvatarPickEntry>,
    ) : Incoming()

    /** PickInfoReply (Low 184): one pick in full. [posGlobal] is the LLVector3d, three doubles. */
    data class PickInfo(
        val pickId: Uuid,
        val creatorId: Uuid,
        val topPick: Boolean,
        val parcelId: Uuid,
        val name: String,
        val desc: String,
        val snapshotId: Uuid,
        val userName: String,
        val originalName: String,
        val simName: String,
        val posGlobal: DoubleArray,
        val sortOrder: Int,
        val enabled: Boolean,
    ) : Incoming()

    /** AvatarNotesReply (Low 176): our private notes on [targetId]. */
    data class AvatarNotes(
        val targetId: Uuid,
        val notes: String,
    ) : Incoming()

    /** One Data block of an AvatarClassifiedReply (Low 42): a classified's id and name. */
    data class AvatarClassifiedEntry(
        val classifiedId: Uuid,
        val name: String,
    )

    /** AvatarClassifiedReply: the classifieds an avatar lists in their profile. */
    data class AvatarClassifieds(
        val targetId: Uuid,
        val classifieds: List<AvatarClassifiedEntry>,
    ) : Incoming()

    /** ClassifiedInfoReply (Low 44): one classified in full. [posGlobal] is the LLVector3d, three doubles. */
    data class ClassifiedInfo(
        val classifiedId: Uuid,
        val creatorId: Uuid,
        val creationDate: Long,
        val expirationDate: Long,
        val category: Long,
        val name: String,
        val desc: String,
        val parcelId: Uuid,
        val parentEstate: Long,
        val snapshotId: Uuid,
        val simName: String,
        val posGlobal: DoubleArray,
        val parcelName: String,
        val classifiedFlags: Int,
        val priceForListing: Int,
    ) : Incoming()

    /**
     * An avatar's appearance as the simulator broadcasts it (Low 158, zerocoded): the baked
     * TextureEntry block, the positional visual-param bytes, the appearance/COF version data,
     * hover heights and the worn attachment list. Per-agent state built on this is AV-3's work;
     * this is the wire shape only.
     */
    data class AvatarAppearance(
        val agentId: Uuid,
        val isTrial: Boolean,
        val textureEntry: ByteArray,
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
        val agentId: Uuid,
        val serialNum: Long,
        val wearables: List<WearableEntry>,
    ) : Incoming()

    /** The notice summaries of one group (GroupNoticesListReply, Low 59). */
    data class GroupNoticesList(
        val groupId: Uuid,
        val entries: List<GroupNoticeSummary>,
    ) : Incoming()

    /** A group's profile (GroupProfileReply, Low 352). */
    data class GroupProfileReply(
        val profile: GroupProfile,
    ) : Incoming()

    /** The dataserver's answer to a group creation (CreateGroupReply, Low 340). */
    data class GroupCreated(
        val groupId: Uuid,
        val success: Boolean,
        val message: String,
    ) : Incoming()

    /** The dataserver's answer to a join (JoinGroupReply, Low 344). */
    data class GroupJoined(
        val groupId: Uuid,
        val success: Boolean,
    ) : Incoming()

    /** The dataserver's answer to an ejection (EjectGroupMemberReply, Low 346). */
    data class GroupMemberEjected(
        val groupId: Uuid,
        val success: Boolean,
    ) : Incoming()

    /** The dataserver's answer to leaving a group (LeaveGroupReply, Low 348). */
    data class GroupLeft(
        val groupId: Uuid,
        val success: Boolean,
    ) : Incoming()

    /** Confirmation that a group invitation was recorded (InviteGroupResponse, Low 350). */
    data class GroupInviteResponse(
        val agentId: Uuid,
        val inviteeId: Uuid,
        val groupId: Uuid,
        val roleId: Uuid,
        val membershipFee: Int,
        val groupLimit: Int,
    ) : Incoming()

    /** A group's member list (GroupMembersReply, Low 367). */
    data class GroupMembersData(
        val groupId: Uuid,
        val requestId: Uuid,
        val memberCount: Int,
        val members: List<GroupMember>,
    ) : Incoming()

    /** A group's role list (GroupRoleDataReply, Low 372). */
    data class GroupRolesData(
        val groupId: Uuid,
        val requestId: Uuid,
        val roleCount: Int,
        val roles: List<GroupRole>,
    ) : Incoming()

    /** Our titles in one group (GroupTitlesReply, Low 376); the selected one is the title we show. */
    data class GroupTitlesData(
        val groupId: Uuid,
        val requestId: Uuid,
        val titles: List<GroupTitleChoice>,
    ) : Incoming()

    /** Per-agent group titles (GroupDataUpdate, Low 388): how name tags learn an agent's title in a group. */
    data class GroupTitlesUpdate(
        val entries: List<GroupTitleEntry>,
    ) : Incoming()

    /** Our own group memberships over UDP (AgentGroupDataUpdate, Low 389, UDPDeprecated but still sent). */
    data class AgentGroupsData(
        val agentId: Uuid,
        val groups: List<GroupInfo>,
    ) : Incoming()

    /**
     * The grid has a mute list for us (MuteListUpdate, Low 318):
     * the list itself is the named file, fetched over Xfer.
     */
    data class MuteListUpdate(
        val agentId: Uuid,
        val filename: String,
    ) : Incoming()

    /** The grid says our mute list is already current (UseCachedMuteList, Low 319). */
    data class UseCachedMuteList(
        val agentId: Uuid,
    ) : Incoming()

    /**
     * A GenericMessage (Low 261): a method name and opaque parameter blobs.
     * OpenSim answers an empty mute list this way ("emptymutelist").
     */
    data class GenericMessage(
        val transactionId: Uuid,
        val method: String,
        val parameters: List<ByteArray>,
    ) : Incoming()

    /**
     * A GenericStreamingMessage (High 31): [method] is the U16 method
     * id and [data] the Variable-2 payload. Method 0x4175 carries
     * per-face glTF material overrides (LLSD Notation or binary);
     * anything else arrives here too and the session counts it.
     */
    data class GenericStreaming(
        val method: Int,
        val data: ByteArray,
    ) : Incoming()

    /**
     * One packet of an Xfer download (SendXferPacket, High 18);
     * [packet] is the raw U32 — its top bit marks the last packet.
     */
    data class XferPacket(
        val id: ULong,
        val packet: Long,
        val data: ByteArray,
    ) : Incoming()

    /** The grid aborted an Xfer download (AbortXfer, Low 157); [result] is its error code. */
    data class XferAborted(
        val id: ULong,
        val result: Int,
    ) : Incoming()

    data class AgentMovementComplete(
        val position: FloatArray,
        val lookAt: FloatArray,
        val regionHandle: Long,
    ) : Incoming()

    data class OnlineStatus(
        val ids: List<Uuid>,
        val online: Boolean,
    ) : Incoming()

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
    data class FriendRightsChanged(
        val granterId: Uuid,
        val changes: List<Pair<Uuid, Int>>,
    ) : Incoming()

    /**
     * The other side ended the friendship (TerminateFriendship, Low 300,
     * sim→viewer): [otherId] is the ex-friend to drop. (The same message
     * number carries our own outbound termination; inbound, the packet's
     * AgentData names us and the ExBlock names them — OpenSim's
     * SendTerminateFriend, mirrored by LibreMetaverse's handler.)
     */
    data class FriendshipTerminated(
        val otherId: Uuid,
    ) : Incoming()

    data class UuidNames(
        val names: List<Triple<Uuid, String, String>>,
    ) : Incoming()

    /**
     * One page of a people directory search (DirPeopleReply, Low 36,
     * zerocoded): the [queryId] the search was started with, and its
     * hits in the dataserver's order. An empty hit list is a real
     * answer (nobody matched), not a failure — OpenSim replies with
     * zero blocks for an empty or unmatched query.
     */
    data class PeopleSearchResults(
        val queryId: Uuid,
        val hits: List<PeopleHit>,
    ) : Incoming()

    /**
     * One packet of a places directory search (DirPlacesReply, Low
     * 35, zerocoded): the [queryId] the search was started with, its
     * hits in the dataserver's order, and the reply's [status] (a
     * [app.linkpoint.core.directory.DirSearchStatus] bit set; the
     * first StatusData block's value — the viewer reads block 0,
     * and grids that send one block per hit repeat the value). An
     * empty hit list is a real answer, as with people.
     */
    data class PlacesSearchResults(
        val queryId: Uuid,
        val hits: List<PlaceHit>,
        val status: Int,
    ) : Incoming()

    /**
     * One packet of an events directory search (DirEventsReply, Low
     * 37, zerocoded): the [queryId] the search was started with, its
     * hits in the dataserver's order, and the reply's [status] (a
     * [app.linkpoint.core.directory.DirSearchStatus] bit set, read
     * like the places one).
     */
    data class EventsSearchResults(
        val queryId: Uuid,
        val hits: List<EventHit>,
        val status: Int,
    ) : Incoming()

    /** One packet of a groups directory search (DirGroupsReply, Low 38, zerocoded). */
    data class GroupsSearchResults(
        val queryId: Uuid,
        val hits: List<GroupHit>,
    ) : Incoming()

    /** One packet of a classifieds directory search (DirClassifiedReply, Low 41, zerocoded). */
    data class ClassifiedsSearchResults(
        val queryId: Uuid,
        val hits: List<ClassifiedHit>,
        val status: Int,
    ) : Incoming()

    /** One packet of a land-for-sale directory search (DirLandReply, Low 50, zerocoded). */
    data class LandSearchResults(
        val queryId: Uuid,
        val hits: List<LandHit>,
    ) : Incoming()

    /** Parcel metadata reply (ParcelInfoReply, Low 55, zerocoded). */
    data class ParcelInfoReply(
        val info: DirectoryParcelInfo,
    ) : Incoming()

    /** Event metadata reply (EventInfoReply, Low 180). */
    data class EventInfoReply(
        val info: DirectoryEventInfo,
    ) : Incoming()

    /**
     * One object's extended properties (ObjectPropertiesFamily,
     * Medium 10, zerocoded): the reply to a
     * RequestObjectPropertiesFamily, decoded directly into
     * [ObjectProperties] per message_template.msg. The
     * [ObjectProperties.requestFlags] the request carried are echoed
     * back (LibreMetaverse reads them as a ReportType — a plain
     * request sends 0; non-zero is the bug-report echo). There is no
     * CreatorID and no position in the reply: Area Search filters on
     * name/owner/description from here and takes distance from the
     * SceneStore object. Masks are the permission-mask U32s widened
     * to Long unsigned; [ObjectProperties.saleType] is the template's
     * SaleType U8 (0 = not for sale).
     */
    data class ObjectPropertiesFamily(
        val properties: ObjectProperties,
    ) : Incoming()

    /**
     * ReplyTaskInventory (Low 290): names the Xfer file carrying an object's
     * task inventory (empty filename = empty task inventory).
     */
    data class ReplyTaskInventory(
        val taskId: Uuid,
        val serial: Int,
        val filename: String,
    ) : Incoming()

    /** UpdateCreateInventoryItem (Low 267): simulator confirmation of a newly created or updated inventory item. */
    data class UpdateCreateInventoryItem(
        val agentId: Uuid,
        val simApproved: Boolean,
        val transactionId: Uuid,
        val items: List<InventoryItem>,
    ) : Incoming()

    /**
     * BulkUpdateInventory (Low 281): simulator push of newly delivered folders
     * and items (e.g. from MoveTaskInventory or offers).
     */
    data class BulkUpdateInventory(
        val agentId: Uuid,
        val transactionId: Uuid,
        val folders: List<InventoryFolder>,
        val items: List<InventoryItem>,
    ) : Incoming()

    data class CoarseLocations(
        val locations: List<IntArray>,
        val youIndex: Int,
        val ids: List<Uuid>,
    ) : Incoming()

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

    data class TeleportStart(
        val flags: Long,
    ) : Incoming()

    data class TeleportProgress(
        val flags: Long,
        val message: String,
    ) : Incoming()

    data class TeleportFailed(
        val reason: String,
    ) : Incoming()

    data class TeleportLocal(
        val position: FloatArray,
        val lookAt: FloatArray,
        val flags: Long,
    ) : Incoming()

    data class CrossedRegion(
        val ip: String,
        val port: Int,
        val regionHandle: Long,
        val seedCap: String,
        val position: FloatArray,
        val lookAt: FloatArray,
    ) : Incoming()

    /** A one-shot sound played at a place (llTriggerSound, collision sounds, UI sounds from the simulator). */
    data class SoundTrigger(
        val soundId: Uuid,
        val ownerId: Uuid,
        val objectId: Uuid,
        val parentId: Uuid,
        val regionHandle: Long,
        val position: FloatArray,
        val gain: Float,
    ) : Incoming()

    /**
     * A sound attached to an object (llPlaySound / llLoopSound);
     * [flags] are the [app.linkpoint.core.scene.SoundFlags] bits.
     */
    data class AttachedSound(
        val soundId: Uuid,
        val objectId: Uuid,
        val ownerId: Uuid,
        val gain: Float,
        val flags: Int,
    ) : Incoming()

    data class AttachedSoundGainChange(
        val objectId: Uuid,
        val gain: Float,
    ) : Incoming()

    /** (objectId, ownerId, soundId) triples the simulator suggests fetching before they are needed. */
    data class PreloadSound(
        val entries: List<Triple<Uuid, Uuid, Uuid>>,
    ) : Incoming()

    data class ParcelMediaUpdate(
        val url: String,
        val mediaId: Uuid,
        val autoScale: Boolean,
        val type: String,
        val description: String,
        val width: Int,
        val height: Int,
        val loop: Boolean,
    ) : Incoming()

    data class ParcelMediaCommand(
        val flags: Long,
        val command: Long,
        val time: Float,
    ) : Incoming()

    /** Reply to EstateCovenantRequest (EstateCovenantReply, Low 204). */
    data class EstateCovenantReply(
        val covenantId: Uuid,
        val covenantTimestamp: Long,
        val estateName: String,
        val estateOwnerId: Uuid,
    ) : Incoming()

    data class MapBlocks(
        val blocks: List<MapBlockInfo>,
    ) : Incoming()

    data class KickUser(
        val reason: String,
    ) : Incoming()

    data object LogoutReply : Incoming()

    data class Unhandled(
        val id: Int,
    ) : Incoming()
}
