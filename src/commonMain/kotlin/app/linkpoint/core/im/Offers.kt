package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.tools.WebAddress

/**
 * The pure protocol rules behind actionable offers and dialogs (U-24):
 * how the binary buckets of offer instant messages are read, which
 * dialog code answers an offer, and where an accepted item belongs.
 *
 * Every rule here was established from the reference implementations
 * before design (official viewer @ develop — `llimprocessing.cpp`,
 * `llviewermessage.cpp`, `llinstantmessage.h`, `llfoldertype.cpp`,
 * fetched 2026-11-29 — and LibreMetaverse's InventoryManager /
 * GroupManager / AgentManager), and the WORK-QUEUE's U-24 record
 * carries the citations. Where the two disagree the viewer governs.
 */

/** Script permission bits (the ScriptQuestion message's Questions field; LSL's PERMISSION_* constants). */
object ScriptPermission {
    const val NONE = 0
    const val DEBIT = 1 shl 1
    const val TAKE_CONTROLS = 1 shl 2
    const val REMAP_CONTROLS = 1 shl 3
    const val TRIGGER_ANIMATION = 1 shl 4
    const val ATTACH = 1 shl 5
    const val RELEASE_OWNERSHIP = 1 shl 6
    const val CHANGE_LINKS = 1 shl 7
    const val CHANGE_JOINTS = 1 shl 8
    const val CHANGE_PERMISSIONS = 1 shl 9
    const val TRACK_CAMERA = 1 shl 10
    const val CONTROL_CAMERA = 1 shl 11
    const val TELEPORT = 1 shl 12
}

/** Read a UUID from 16 raw bytes at [offset] (most significant byte first, as on the wire). */
fun uuidFromBytes(bytes: ByteArray, offset: Int): Uuid {
    var msb = 0L
    var lsb = 0L
    for (i in 0 until 8) msb = (msb shl 8) or (bytes[offset + i].toLong() and 0xFF)
    for (i in 8 until 16) lsb = (lsb shl 8) or (bytes[offset + i].toLong() and 0xFF)
    return Uuid(msb, lsb)
}

/** The 16 raw bytes of this UUID, most significant first — the shape an offer reply's binary bucket carries. */
fun Uuid.toRawBytes(): ByteArray {
    val out = ByteArray(16)
    for (i in 0 until 8) out[i] = ((mostSignificantBits ushr (56 - 8 * i)) and 0xFF).toByte()
    for (i in 0 until 8) out[8 + i] = ((leastSignificantBits ushr (56 - 8 * i)) and 0xFF).toByte()
    return out
}

/** An agent's inventory offer (dialog 4), decoded: the offered asset's type and the item/category id. */
data class AgentOffer(val assetType: Int, val objectId: Uuid)

/**
 * Decode an agent inventory offer's binary bucket: exactly 17 bytes —
 * one asset-type byte, then the offered item's (or folder's) id. Any
 * other size is malformed and the offer is dropped: the official
 * viewer warns and discards it, and LibreMetaverse does the same.
 */
fun parseAgentOfferBucket(bucket: ByteArray): AgentOffer? {
    if (bucket.size != 17) return null
    return AgentOffer(bucket[0].toInt() and 0xFF, uuidFromBytes(bucket, 1))
}

/**
 * Decode a task (object) inventory offer's asset type (dialog 9). The
 * current protocol carries exactly one byte. Older simulators sent a
 * `"type|…"` string instead; the viewer still salvages the leading
 * number from that shape, so we do the same. Returns -1 when no type
 * can be determined (the offer is still surfaced — the viewer shows
 * the popup with a best-effort type).
 */
fun parseTaskOfferBucket(bucket: ByteArray): Int {
    if (bucket.size == 1) return bucket[0].toInt() and 0xFF
    val text = bucket.decodeToString()
    return text.substringBefore('|').trim().toIntOrNull() ?: -1
}

/** A group invitation's decoded bucket: the membership fee and the role the invitee would join with. */
data class GroupInviteBucket(val fee: Int, val roleId: Uuid)

/**
 * Decode a group invitation's binary bucket (dialog 3): exactly 20
 * bytes — a big-endian S32 membership fee, then the role id. Any
 * other size is malformed and the viewer drops the invitation.
 */
fun parseGroupInviteBucket(bucket: ByteArray): GroupInviteBucket? {
    if (bucket.size != 20) return null
    var fee = 0
    for (i in 0 until 4) fee = (fee shl 8) or (bucket[i].toInt() and 0xFF)
    return GroupInviteBucket(fee, uuidFromBytes(bucket, 4))
}

/**
 * Validate an untrusted URL from a LoadURL packet or IM dialog 28
 * bucket. Only well-formed `http://` and `https://` URLs with a valid
 * host, no embedded credentials, and no control characters are
 * accepted; everything else returns null so downstream shells never
 * hand arbitrary URI schemes to OS handlers.
 */
fun validateLoadUrl(raw: String): String? {
    if (raw.any { it < ' ' || it == '\u007F' }) return null
    val trimmed = raw.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return null
    }
    val addr = WebAddress.parse(trimmed) ?: return null
    val scheme = addr.scheme.lowercase()
    if (scheme != "http" && scheme != "https") return null
    if (addr.userInfo != null) return null
    if (addr.host.isNullOrEmpty()) return null
    return addr.text
}

/**
 * Decode a system load-URL offer's binary bucket (IM dialog 28): the
 * URL is the bucket's bytes minus an optional trailing NUL the sender
 * packs, validated as an `http://` or `https://` URL. An empty bucket
 * or an invalid URL is rejected.
 */
fun parseGotoUrlBucket(bucket: ByteArray): String? {
    if (bucket.isEmpty()) return null
    val end = if (bucket.last() == 0.toByte()) bucket.size - 1 else bucket.size
    if (end == 0) return null
    return validateLoadUrl(bucket.decodeToString(0, end))
}

/**
 * The dialog code that answers an inventory-style offer: accept is
 * the offer's dialog + 1, decline is + 2 — the arithmetic the
 * viewer's `LLOfferInfo::sendReceiveResponse` relies on, covering
 * agent offers (4 → 5/6), task offers (9 → 10/11) and group-notice
 * attachments (32 → 33/34).
 */
fun offerResponseDialog(offerDialog: Int, accept: Boolean): Int = offerDialog + if (accept) 1 else 2

/**
 * The folder type an asset type files into: the viewer's
 * `LLFolderType::assetTypeToFolderType` is an identity mapping (with
 * a validity check), so the destination folder for an offered asset
 * is the folder whose preferred type equals the asset type.
 */
fun folderTypeForAssetType(assetType: Int): Int = assetType

/**
 * Where an accepted offer of [assetType] belongs in [inventory]: the
 * root's own child folder carrying that type (LibreMetaverse's
 * FindFolderForType scans the root's contents), else any folder
 * carrying it, else the inventory root itself — including for
 * folder offers, whose type maps onto the root's own type.
 */
fun destinationFolderId(inventory: InventoryState, assetType: Int): Uuid? {
    val rootId = inventory.rootId ?: return null
    val type = folderTypeForAssetType(assetType)
    inventory.folders.values.firstOrNull { it.parentId == rootId && it.typeDefault == type }?.let { return it.id }
    inventory.folders.values.firstOrNull { it.typeDefault == type }?.let { return it.id }
    return rootId
}
