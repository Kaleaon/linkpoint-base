package app.linkpoint.core.model

import app.linkpoint.base.Uuid
import kotlin.time.Clock

enum class ChatKind { LOCAL, IM, OBJECT_IM, SYSTEM }

/** One line of conversation. Everything here came from the grid or the resident; nothing is invented. */
data class ChatEntry(
    val id: Long,
    val kind: ChatKind,
    val fromId: Uuid?,
    val fromName: String,
    val text: String,
    /** Local chat: 0 whisper, 1 say, 2 shout. */
    val chatType: Int = 1,
    /** IM conversation key (the IM session id); null for local chat. */
    val sessionId: Uuid? = null,
    val outgoing: Boolean = false,
    val timestampMs: Long,
    /**
     * True when the grid held this message for offline delivery (U-19):
     * it reached us at login through the offline retrieval, and
     * [timestampMs] is when the sender actually sent it, not when we
     * received it. Shells render the viewer's "saved message" time
     * decoration from these two fields.
     */
    val offline: Boolean = false,
    /**
     * True when this line is a row of the chat service's stored
     * history (U-54), not a message that arrived live this login:
     * it came from the `PersistentChatHistoryRequest` capability (or
     * from the shell's per-resident CSV archive) and carries the
     * service's `created_at` as [timestampMs]. Shells render history
     * lines with the viewer's history styling, not as new arrivals —
     * they do not count as unread and never trigger a notification.
     */
    val history: Boolean = false,
    /**
     * Wire `ChatFromSimulator` OwnerID provenance: the resident who
     * owns a speaking object, for object-owner mute purge and
     * llSay-object anchoring in shells. Null when the feed carries
     * none (IM, history, outbound, system, or a zero UUID on the
     * wire) — never the speaker id substituted.
     */
    val ownerId: Uuid? = null,
)

data class Friend(
    val id: Uuid,
    val name: String?,
    val online: Boolean?,
    val rightsGiven: Int,
    val rightsHas: Int,
)

/**
 * The rights one side of a friendship holds over the other (design §14
 * U-16), as carried by GrantUserRights'/ChangeUserRights' RelatedRights
 * S32 and by the login buddy list's buddy_rights_given / buddy_rights_has.
 * Bit values mirror LibreMetaverse's FriendRights (its protocol tests pin
 * 1/2/4) and OpenSim's FriendsModule. A [Friend]'s [Friend.rightsGiven]
 * is the set the friend holds over us (the rights we granted); [Friend.rightsHas]
 * is the set we hold over the friend. The map bit is only meaningful
 * together with the online bit — that dependency lives in the semantics
 * (LibreMetaverse's FriendInfo encodes it in its property setters), the
 * wire and the store carry the raw bit set.
 */
object FriendRights {
    const val NONE = 0

    /** They may see whether the other side is online. */
    const val SEE_ONLINE = 1

    /** They may locate the other side on the world map. */
    const val SEE_ON_MAP = 2

    /** They may modify the other side's objects. */
    const val MODIFY_OBJECTS = 4
    const val ALL = 7
}

/** Whether this friend may see us online: a [FriendRights] bit of [Friend.rightsGiven]. */
val Friend.givenSeeOnline: Boolean get() = rightsGiven and FriendRights.SEE_ONLINE != 0

/** Whether this friend may locate us on the map: a [FriendRights] bit of [Friend.rightsGiven]. */
val Friend.givenSeeOnMap: Boolean get() = rightsGiven and FriendRights.SEE_ON_MAP != 0

/** Whether this friend may modify our objects: a [FriendRights] bit of [Friend.rightsGiven]. */
val Friend.givenModifyObjects: Boolean get() = rightsGiven and FriendRights.MODIFY_OBJECTS != 0

/** Whether we may see this friend online: a [FriendRights] bit of [Friend.rightsHas]. */
val Friend.hasSeeOnline: Boolean get() = rightsHas and FriendRights.SEE_ONLINE != 0

/** Whether we may locate this friend on the map: a [FriendRights] bit of [Friend.rightsHas]. */
val Friend.hasSeeOnMap: Boolean get() = rightsHas and FriendRights.SEE_ON_MAP != 0

/** Whether we may modify this friend's objects: a [FriendRights] bit of [Friend.rightsHas]. */
val Friend.hasModifyObjects: Boolean get() = rightsHas and FriendRights.MODIFY_OBJECTS != 0

/** A nearby avatar from the simulator's coarse location list. Positions are region metres; z is quantised to 4 m. */
data class NearbyAvatar(
    val id: Uuid,
    val name: String?,
    val x: Int,
    val y: Int,
    val z: Int,
    val distance: Double?,
    val firstSeenAtMs: Long? = null,
    val isTyping: Boolean = false,
    val isSitting: Boolean = false,
)

/** Direction of a nearby avatar presence transition on radar sweeps. */
enum class RadarPresenceTransition {
    ENTER,
    LEAVE,
}

/** Enter/leave transition emitted when a nearby avatar appears or disappears between coarse location sweeps. */
data class RadarPresenceEvent(
    val avatarId: Uuid,
    val displayName: String?,
    val transition: RadarPresenceTransition,
    val distance: Double?,
    val timestampMs: Long,
)

data class RegionInfo(
    val name: String?,
    val access: Int?,
    val handle: Long,
    val position: FloatArray?,
    /** Region water level in metres, from the region handshake. */
    val waterHeight: Float? = null,
    val terrain: TerrainInfo? = null,
    /** The region owner, from the RegionHandshake `SimOwner` field (U-62). */
    val simOwner: Uuid? = null,
    /** Whether we are an estate manager here, from the RegionHandshake `IsEstateManager` flag (U-62). */
    val isEstateManager: Boolean = false,
) {
    /** Region grid coordinates (region index, not metres) from the region handle. */
    val gridX: Int get() = ((handle ushr 32) / 256).toInt()
    val gridY: Int get() = ((handle and 0xFFFFFFFFL) / 256).toInt()
}

/** Terrain texturing parameters from the region handshake. */
class TerrainInfo(
    val detailTextureIds: List<Uuid>,
    val startHeights: FloatArray,
    val heightRanges: FloatArray,
)

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECOVERING, LOGGING_OUT }

/** Lifecycle phase of automatic session recovery, aligned with the shell recovery state machine. */
enum class RecoveryPhase { IDLE, DETECTING, RECONNECTING, RECOVERED, FAILED }

/** Read-only snapshot of session recovery progress exposed to platform shells. */
data class SessionRecoveryState(
    val phase: RecoveryPhase = RecoveryPhase.IDLE,
    val attempts: Int = 0,
    val maxRetries: Int = 0,
    val isOnline: Boolean = true,
    val message: String? = null,
    val activeError: app.linkpoint.core.net.DiagnosticError? = null,
    val canRetry: Boolean = false,
)

sealed class ViewerNotice {
    data class Teleport(
        val text: String,
    ) : ViewerNotice()

    data class Disconnected(
        val reason: String,
    ) : ViewerNotice()

    data class Error(
        val text: String,
    ) : ViewerNotice()
}

// InventoryFolder moved to commonMain (same package) with the Login move —
// see model/InventoryFolder.kt in commonMain for why its ids are the common Uuid.

data class InventoryItem(
    val id: Uuid,
    val parentId: Uuid,
    val name: String,
    /** Asset type: 0 texture, 1 sound, 3 landmark, 5 clothing, 6 object, 7 notecard, 10 script, 13 body part, 20 animation, 21 gesture, 49 mesh. */
    val assetType: Int,
    val invType: Int,
    val description: String,
    val assetId: Uuid?,
    // The full record, carried since U-22: the UDP UpdateInventoryItem
    // message (the fallback for AIS3 updates) writes the whole item —
    // permissions, sale info, flags, creation date — so the model
    // holds it all. Fields a fetch did not carry keep the defaults;
    // the folder-contents parser fills every one the service sends.
    val creatorId: Uuid = Uuid.ZERO,
    val ownerId: Uuid = Uuid.ZERO,
    val groupId: Uuid = Uuid.ZERO,
    /** Permission masks as U32 bit patterns (base / owner / group / everyone / next-owner). */
    val baseMask: Int = 0,
    val ownerMask: Int = 0,
    val groupMask: Int = 0,
    val everyoneMask: Int = 0,
    val nextOwnerMask: Int = 0,
    /** True when the item is owned by its group (the permissions' is_owner_group). */
    val groupOwned: Boolean = false,
    val flags: Int = 0,
    /** Sale type (0 not for sale, 1 original, 2 copy, 3 contents) and price in L$. */
    val saleType: Int = 0,
    val salePrice: Int = 0,
    /** Creation time as Unix seconds, as the wire carries it. */
    val creationDate: Int = 0,
) {
    /** True for inventory links: asset type 24 (AT_LINK) or 25 (AT_LINK_FOLDER). */
    val isLink: Boolean get() = assetType == 24 || assetType == 25
}

/** One item inside an in-world object's task inventory (parsed from ReplyTaskInventory Xfer file). */
data class TaskInventoryItem(
    val itemId: Uuid,
    val parentId: Uuid,
    val name: String,
    val description: String = "",
    val assetType: Int = 0,
    val invType: Int = 0,
    val flags: Int = 0,
    val baseMask: Int = 0,
    val ownerMask: Int = 0,
    val groupMask: Int = 0,
    val everyoneMask: Int = 0,
    val nextOwnerMask: Int = 0,
    val creatorId: Uuid = Uuid.ZERO,
    val ownerId: Uuid = Uuid.ZERO,
    val groupId: Uuid = Uuid.ZERO,
    val saleType: Int = 0,
    val salePrice: Int = 0,
    val creationDate: Int = 0,
) {
    /** True when the owner copy permission bit (`PERM_COPY = 0x8000`) is set. */
    val canCopy: Boolean get() = (ownerMask and 0x8000) != 0

    /** True for LSL scripts (`AT_LSL_TEXT = 10` or `AT_LSL_BYTECODE = 11`). */
    val isScript: Boolean get() = assetType == 10 || assetType == 11
}

/** The resident's inventory as far as it has been fetched: the folder tree from login plus folder contents on demand. */
data class InventoryState(
    val rootId: Uuid? = null,
    val folders: Map<Uuid, InventoryFolder> = emptyMap(),
    val items: Map<Uuid, List<InventoryItem>> = emptyMap(),
    /** Folders whose contents have been fetched. */
    val loaded: Set<Uuid> = emptySet(),
) {
    private val childrenByParent: Map<Uuid, List<InventoryFolder>> by lazy {
        val grouped = HashMap<Uuid, MutableList<InventoryFolder>>()
        for (folder in folders.values) {
            val parentId = folder.parentId ?: continue
            grouped.getOrPut(parentId) { ArrayList() }.add(folder)
        }
        for (list in grouped.values) {
            if (list.size > 1) list.sortBy { it.name.lowercase() }
        }
        grouped
    }

    fun children(folder: Uuid): List<InventoryFolder> = childrenByParent[folder].orEmpty()

    /** The known local record for [itemId] in any fetched folder, or null. */
    fun findItem(itemId: Uuid): InventoryItem? =
        items.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.id == itemId } }

    /** The Trash folder's id (folder type 14, FT_TRASH), or null when the skeleton carries none. */
    fun trashFolderId(): Uuid? = folders.values.firstOrNull { it.typeDefault == 14 }?.id

    /** [root] plus every descendant folder id (cycle-safe breadth-first walk). */
    fun subtreeFolderIds(root: Uuid): Set<Uuid> {
        val seen = LinkedHashSet<Uuid>()
        val queue = ArrayDeque<Uuid>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!seen.add(cur)) continue
            for (child in children(cur)) queue.add(child.id)
        }
        return seen
    }
}

data class GroupInfo(
    val id: Uuid,
    val name: String,
    val acceptNotices: Boolean,
    /** Our group powers in this group (GroupPowers bitmask); 0 when the feed did not carry them. */
    val powers: Long = 0,
    /** The group's insignia texture id, when the feed carried one. */
    val insigniaId: Uuid? = null,
    /** Our land contribution to this group, in square metres; 0 when the feed did not carry it. */
    val contribution: Int = 0,
    /** Whether the group shows in our profile; null when the feed did not carry it. */
    val listInProfile: Boolean? = null,
)

/** A group's profile as the dataserver reports it (GroupProfileReply, Low 352). */
data class GroupProfile(
    val id: Uuid,
    val name: String,
    val charter: String,
    val showInList: Boolean,
    /** Our own active title in this group. */
    val memberTitle: String,
    /** Our group powers in this group (bitmask). */
    val powers: Long,
    val insigniaId: Uuid?,
    val founderId: Uuid,
    val membershipFee: Int,
    val openEnrollment: Boolean,
    val money: Int,
    val memberCount: Int,
    val roleCount: Int,
    val allowPublish: Boolean,
    val maturePublish: Boolean,
    val ownerRoleId: Uuid,
)

/** One role of a group (GroupRoleDataReply, Low 372). */
data class GroupRole(
    val id: Uuid,
    val name: String,
    val title: String,
    val description: String,
    /** The role's powers bitmask. */
    val powers: Long,
    val memberCount: Int,
)

/** One member of a group (GroupMembersReply, Low 367, or the GroupMemberData capability). */
data class GroupMember(
    val id: Uuid,
    val contribution: Int,
    /** The member's online status string as the grid reports it ("Online" / "Offline" on the UDP path). */
    val onlineStatus: String,
    /** The member's group powers in this group (bitmask). */
    val powers: Long,
    val title: String,
    val isOwner: Boolean,
)

/** One of our titles in a group (GroupTitlesReply, Low 376); [selected] marks the one currently shown. */
data class GroupTitleChoice(
    val title: String,
    val roleId: Uuid,
    val selected: Boolean,
)

/** One row of a group's notice list (GroupNoticesListReply, Low 59): the summary; the body is fetched per notice. */
data class GroupNoticeSummary(
    val id: Uuid,
    val timestampSec: Long,
    val fromName: String,
    val subject: String,
    val hasAttachment: Boolean,
    val assetType: Int,
)

/** The attachment a group notice carries, as the notice IM's binary bucket describes it. */
data class GroupNoticeAttachment(
    val assetType: Int,
    val name: String,
)

/**
 * A full group notice, from a pushed notice IM (dialog 32) or the answer to a
 * GroupNoticeRequest (dialog 37). The list path and the IM path feed one store,
 * deduplicated by [id].
 */
data class GroupNotice(
    val id: Uuid,
    val groupId: Uuid,
    val fromName: String,
    val subject: String,
    val body: String,
    val timestampSec: Long,
    val attachment: GroupNoticeAttachment? = null,
)

/** A chat session we know about, keyed by session id; for group sessions the session id IS the group id. */
data class GroupChatSession(
    val sessionId: Uuid,
    val name: String? = null,
    val tempSessionId: Uuid? = null,
    /** True once the simulator has confirmed the session start. */
    val joined: Boolean = false,
)

/** An invitation to a chat session (ChatterBoxInvitation): a group session when [sessionId] is one of our groups. */
data class GroupChatInvite(
    val sessionId: Uuid,
    val fromId: Uuid,
    val fromName: String,
    val text: String,
    /** True for the voice-session form of the invitation (no instantmessage block). */
    val voice: Boolean = false,
)

/**
 * Standard Second Life `ParcelFlags` bitmask constants (`indra/llinventory/llparcelflags.h`).
 */
object ParcelFlags {
    const val FOR_SALE: Int = 0x00000008
    const val USE_ACCESS_GROUP: Int = 0x00000100
    const val USE_ACCESS_LIST: Int = 0x00000200
    const val USE_BAN_LIST: Int = 0x00000400
    const val USE_PASS_LIST: Int = 0x00000800
    const val ALLOW_DEED_TO_GROUP: Int = 0x00002000
    const val CONTRIBUTE_WITH_DEED: Int = 0x00004000
    const val FOR_SALE_OBJECTS: Int = 0x00010000
    const val ALLOW_VOICE_CHAT: Int = 0x20000000
    const val USE_ESTATE_VOICE_CHAN: Int = 0x40000000
}

data class ParcelInfo(
    val localId: Int,
    val name: String,
    val description: String,
    val areaSqm: Int,
    val ownerId: Uuid?,
    val maxPrims: Int?,
    val totalPrims: Int?,
    val musicUrl: String,
    val mediaUrl: String,
    /** The parcel's media settings, or null when it has no media. */
    val media: ParcelMedia? = null,
    /**
     * The ParcelProperties `ParcelFlags` U32 (U-62): bit 29
     * (`PF_ALLOW_VOICE_CHAT`) says voice is allowed here, bit 30
     * (`PF_USE_ESTATE_VOICE_CHAN`) says the parcel uses the estate
     * voice channel. Null when the parcel arrived before this parse
     * (older fixtures) — the moderation check treats that as unknown.
     */
    val parcelFlags: Int? = null,
    /** The ParcelProperties `GroupID` — the group that owns this parcel, when it is group-owned. */
    val groupId: Uuid? = null,
    /** The ParcelProperties `IsGroupOwned` flag. */
    val isGroupOwned: Boolean = false,
    /** The ParcelProperties `SalePrice` in L$, or 0 when not for sale. */
    val salePrice: Int = 0,
    /** The ParcelProperties `AuthBuyerID` when sale is restricted to a specific buyer, or null. */
    val authBuyerId: Uuid? = null,
    /** The ParcelProperties `PassPrice` in L$ for timed access passes. */
    val passPrice: Int = 0,
    /** The ParcelProperties `PassHours` duration in hours for timed access passes. */
    val passHours: Float = 0f,
) {
    /** True when `PF_FOR_SALE` is set in [parcelFlags]. */
    val isForSale: Boolean
        get() = ((parcelFlags ?: 0) and ParcelFlags.FOR_SALE) != 0

    /** True when `PF_USE_PASS_LIST` is set in [parcelFlags]. */
    val usesPassList: Boolean
        get() = ((parcelFlags ?: 0) and ParcelFlags.USE_PASS_LIST) != 0

    /** True when the parcel sells timed access passes (`PF_USE_PASS_LIST` and positive [passPrice]). */
    val canBuyPass: Boolean
        get() = usesPassList && passPrice > 0
}

/** A parcel's media: [url] is a stream or page, [mediaId] is the texture the media replaces on objects that use it. */
data class ParcelMedia(
    val url: String,
    val mediaId: Uuid?,
    val autoScale: Boolean,
    val type: String,
    val description: String,
    val width: Int,
    val height: Int,
    val loop: Boolean,
) {
    /** True when the type or address says this is sound only (an Internet radio stream) rather than video or a page. */
    val isAudioOnly: Boolean get() =
        type.startsWith("audio/", true) ||
            url.substringBefore('?').lowercase().let { u ->
                listOf(".mp3", ".ogg", ".aac", ".m3u", ".pls").any { u.endsWith(it) }
            }
}

enum class MediaState { STOPPED, PLAYING, PAUSED }

/** What the simulator has told us about playback of the parcel media (ParcelMediaCommandMessage). */
data class MediaPlayback(
    val state: MediaState = MediaState.STOPPED,
    val timeSeconds: Float = 0f,
    val loop: Boolean = false,
)

/**
 * A resident's profile properties (AvatarPropertiesReply, or the
 * AgentProfile capability's answer mapped onto the same shape).
 * [flags] is the raw AvatarPropertiesReply Flags word — see
 * `app.linkpoint.core.profile.ProfileFlags` for the bits. The
 * first-life fields and image ids ride along since U-26; the
 * pre-U-26 model dropped them even though the wire carried them.
 * [captionIndex] / [captionText] are the CharterMember field read
 * the viewer's way: a one-byte value is an index into the viewer's
 * charter-member captions, a longer one is the caption itself.
 */
data class AvatarProfile(
    val id: Uuid,
    val about: String,
    val bornOn: String,
    val partnerId: Uuid?,
    val profileUrl: String,
    val flags: Long,
    val imageId: Uuid = Uuid.ZERO,
    val flImageId: Uuid = Uuid.ZERO,
    val flAbout: String = "",
    val captionIndex: Int? = null,
    val captionText: String? = null,
    val groups: List<String> = emptyList(),
)

/**
 * Something another resident, group, or object asked of us that needs
 * an answer (U-24). The session collects these in `ViewerSession.offers`;
 * a shell renders them and answers through `acceptOffer` / `declineOffer`
 * (plus `respondToScriptDialog` for a dialog's individual buttons and
 * `respondToGroupNoticeAttachment` for notice attachments, which live
 * in the group store rather than here).
 *
 * [id] is the offer's key in the offers list. Where the protocol gives
 * the offer a transaction id (teleport lures, friendship, inventory
 * offers, online group invitations) the key is that id — the viewer's
 * offer records are single-use in exactly the same way. The script and
 * URL kinds carry no transaction id, so their key is a local random id
 * and the protocol identifiers ride along as fields.
 */
sealed class PendingOffer {
    abstract val id: Uuid

    /** Who the offer came from: an agent, a group, or an object, by kind. */
    abstract val fromId: Uuid
    abstract val fromName: String
    abstract val text: String

    /** A teleport lure (IM dialog 22). Accept teleports; decline answers with IM dialog 24. */
    data class Lure(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
    ) : PendingOffer()

    /**
     * A friendship offer (IM dialog 38). Online offers carry a
     * [transactionId] (which is also [id]) and answer via UDP
     * AcceptFriendship / DeclineFriendship. Offers that arrived
     * offline carry no transaction id ([transactionId] null, and [id]
     * falls back to [fromId] as the unique list key); when [offline]
     * is set the answer goes through the AcceptFriendship /
     * DeclineFriendship HTTP capabilities instead of UDP.
     */
    data class Friend(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val transactionId: Uuid? = null,
        val offline: Boolean = false,
    ) : PendingOffer()

    /**
     * An inventory offer: dialog 4 from an agent ([fromTask] false,
     * [objectId] the offered item or folder) or dialog 9 from an
     * in-world object ([fromTask] true; the protocol names no item id,
     * so [objectId] is null). [id] is the offer's transaction id.
     * Accept files the item into its type's folder; decline answers
     * with the decline dialog and an empty bucket.
     */
    data class Inventory(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val assetType: Int,
        val objectId: Uuid?,
        val fromTask: Boolean,
    ) : PendingOffer()

    /**
     * An invitation to join a group (IM dialog 3), sent from the group
     * itself: [fromId] is the group id and [fromName] the inviting
     * member's name as the grid sent it. [fee] and [roleId] decode
     * from the invitation's binary bucket. An invitation that arrived
     * offline carries no transaction id ([transactionId] null, and
     * [id] falls back to the group id as the list key); when
     * [offline] is set the answer goes through the AcceptGroupInvite
     * / DeclineGroupInvite capabilities instead of an instant
     * message — the viewer's rule (offline + no transaction id).
     */
    data class GroupInvite(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val fee: Int,
        val roleId: Uuid,
        val transactionId: Uuid?,
        val offline: Boolean,
    ) : PendingOffer()

    /**
     * A scripted object's dialog (ScriptDialog, Low 190): [text] is
     * the dialog's message, [buttons] its button labels in order.
     * Answering sends ScriptDialogReply with the chosen button's
     * index and label; dismissing sends nothing (the viewer's
     * "ignore" path). [fromId] is the object's owner when the grid
     * sent one, else the object itself.
     */
    data class ScriptDialog(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val objectId: Uuid,
        val ownerId: Uuid?,
        val chatChannel: Int,
        val buttons: List<String>,
    ) : PendingOffer()

    /**
     * A script permission request (ScriptQuestion, Low 188): the
     * object [fromName] (task [taskId], script item [itemId]) asks
     * for the [questions] permission bits (`ScriptPermission`).
     * Granting and denying both answer with ScriptAnswerYes — denial
     * is a reply carrying no permissions, not silence. A non-zero
     * [experienceId] marks an experience-permissions request.
     */
    data class ScriptPermissions(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val taskId: Uuid,
        val itemId: Uuid,
        val questions: Int,
        val experienceId: Uuid,
    ) : PendingOffer()

    /**
     * An offer to open a web page: from a scripted object (LoadURL,
     * Low 194 — [objectId] set, [fromId] the owner) or from the
     * system (IM dialog 28 — [objectId] null). Neither form has a
     * protocol reply: accepting means the shell opens [url], and the
     * offer simply leaves the list either way.
     */
    data class LoadUrl(
        override val id: Uuid,
        override val fromId: Uuid,
        override val fromName: String,
        override val text: String,
        val url: String,
        val objectId: Uuid?,
        val ownerIsGroup: Boolean,
    ) : PendingOffer()
}

enum class TeleportPhase {
    INITIATING,
    CONTACTING,
    PREPARING,
    ARRIVING,
    COMPLETED,
    FAILED,
    CANCELLED,
    ;

    val wireName: String get() = name.lowercase()
}

/** Active teleport session state for mobile modal overlay and visual progress indicators. */
data class TeleportSessionState(
    val active: Boolean = true,
    val destination: String,
    val regionName: String? = null,
    val phase: TeleportPhase = TeleportPhase.INITIATING,
    val stepPercent: Int = 10,
    val statusText: String = "",
    val error: String? = null,
    val startedAt: Long = Clock.System.now().toEpochMilliseconds(),
    val completedAt: Long? = null,
)

/** Scripted object pay-price reply from PayPriceReply (Low 162). */
data class ObjectPayPriceInfo(
    val objectId: Uuid,
    val defaultPayPrice: Int,
    val buttons: List<Int>,
)

/** Outcome of an in-world object purchase request (`ObjectBuy`, Low 102). */
sealed class BuyObjectResult {
    /** Single-shot `ObjectBuy` was sent; purchased item/contents will be delivered to [destinationFolderId]. */
    data class Sent(
        val destinationFolderId: Uuid,
    ) : BuyObjectResult()

    /** Known L$ balance is below the requested [price]; no packet was transmitted. */
    data class InsufficientBalance(
        val balance: Int,
        val price: Int,
    ) : BuyObjectResult()

    /** Sale parameters were invalid (`saleType !in 1..3` or `salePrice < 0`); no packet was transmitted. */
    data class InvalidSale(
        val reason: String,
    ) : BuyObjectResult()

    /** Session is not currently connected; no packet was transmitted. */
    data object Disconnected : BuyObjectResult()
}

/**
 * Estate covenant metadata returned by [app.linkpoint.core.ViewerSession.requestEstateCovenant]
 * (`EstateCovenantReply`, Low 204).
 */
data class EstateCovenantInfo(
    val covenantId: Uuid,
    val covenantTimestamp: Long,
    val estateName: String,
    val estateOwnerId: Uuid,
    val covenantText: String = "",
    val estateOwnerName: String? = null,
)
