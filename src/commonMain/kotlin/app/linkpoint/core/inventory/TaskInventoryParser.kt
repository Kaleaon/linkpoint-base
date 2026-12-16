package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.TaskInventoryItem

/**
 * Parses Second Life / OpenSim task-inventory text files downloaded via Xfer
 * after `ReplyTaskInventory` (Low 290).
 *
 * Each `inv_item` block has key-value lines with nested `permissions` and
 * `sale_info` blocks. `name` and `desc` fields are terminated by a trailing `|`
 * character in Linden text format.
 */
object TaskInventoryParser {
    private val ASSET_TYPES = mapOf(
        "texture" to 0,
        "sound" to 1,
        "callcard" to 2,
        "landmark" to 3,
        "script" to 4,
        "clothing" to 5,
        "object" to 6,
        "notecard" to 7,
        "category" to 8,
        "lsltext" to 10,
        "lslbyte" to 11,
        "txtr_tga" to 12,
        "bodypart" to 13,
        "snd_wav" to 17,
        "img_tga" to 18,
        "jpeg" to 19,
        "animatn" to 20,
        "gesture" to 21,
        "simstate" to 22,
        "link" to 24,
        "link_f" to 25,
        "mesh" to 49,
        "settings" to 56,
        "material" to 57,
    )

    private val INV_TYPES = mapOf(
        "texture" to 0,
        "sound" to 1,
        "callcard" to 2,
        "landmark" to 3,
        "object" to 6,
        "notecard" to 7,
        "category" to 8,
        "root" to 9,
        "script" to 10,
        "snapshot" to 15,
        "attach" to 17,
        "wearable" to 18,
        "animation" to 19,
        "gesture" to 20,
        "mesh" to 22,
        "settings" to 25,
        "material" to 26,
    )

    private val SALE_TYPES = mapOf(
        "not" to 0,
        "orig" to 1,
        "copy" to 2,
        "cntn" to 3,
    )

    fun parse(bytes: ByteArray): List<TaskInventoryItem> {
        if (bytes.isEmpty()) return emptyList()
        val text = bytes.decodeToString()
        val lines = text.lines()
        val items = mutableListOf<TaskInventoryItem>()
        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("inv_item")) {
                val (item, nextIndex) = parseItemBlock(lines, i + 1)
                if (item != null) items.add(item)
                i = nextIndex
            } else {
                i++
            }
        }
        return items
    }

    private fun parseItemBlock(lines: List<String>, startIndex: Int): Pair<TaskInventoryItem?, Int> {
        var i = startIndex
        var depth = 0
        var started = false

        var itemId: Uuid? = null
        var parentId: Uuid = Uuid.ZERO
        var name = ""
        var description = ""
        var assetType = 0
        var invType = 0
        var flags = 0
        var baseMask = 0
        var ownerMask = 0
        var groupMask = 0
        var everyoneMask = 0
        var nextOwnerMask = 0
        var creatorId: Uuid = Uuid.ZERO
        var ownerId: Uuid = Uuid.ZERO
        var groupId: Uuid = Uuid.ZERO
        var saleType = 0
        var salePrice = 0
        var creationDate = 0

        while (i < lines.size) {
            val line = lines[i].trim()
            i++
            if (line.isEmpty()) continue
            if (line == "{") {
                depth++
                started = true
                continue
            }
            if (line == "}") {
                depth--
                if (started && depth <= 0) break
                continue
            }
            if (!started) continue

            val splitIdx = line.indexOfFirst { it == ' ' || it == '\t' }
            if (splitIdx <= 0) continue
            val key = line.substring(0, splitIdx)
            val rawValue = line.substring(splitIdx + 1).trim()
            when (key) {
                "item_id" -> itemId = parseUuid(rawValue)
                "parent_id" -> parseUuid(rawValue)?.let { parentId = it }
                "creator_id" -> parseUuid(rawValue)?.let { creatorId = it }
                "owner_id" -> parseUuid(rawValue)?.let { ownerId = it }
                "group_id" -> parseUuid(rawValue)?.let { groupId = it }
                "base_mask" -> baseMask = parseHexOrInt(rawValue)
                "owner_mask" -> ownerMask = parseHexOrInt(rawValue)
                "group_mask" -> groupMask = parseHexOrInt(rawValue)
                "everyone_mask" -> everyoneMask = parseHexOrInt(rawValue)
                "next_owner_mask" -> nextOwnerMask = parseHexOrInt(rawValue)
                "flags" -> flags = parseHexOrInt(rawValue)
                "type" -> assetType = ASSET_TYPES[rawValue.lowercase()] ?: rawValue.toIntOrNull() ?: 0
                "inv_type" -> invType = INV_TYPES[rawValue.lowercase()] ?: rawValue.toIntOrNull() ?: 0
                "sale_type" -> saleType = SALE_TYPES[rawValue.lowercase()] ?: rawValue.toIntOrNull() ?: 0
                "sale_price" -> salePrice = rawValue.toIntOrNull() ?: 0
                "creation_date" -> creationDate = rawValue.toIntOrNull() ?: 0
                "name" -> name = stripPipe(rawValue)
                "desc" -> description = stripPipe(rawValue)
            }
        }

        val resolvedId = itemId ?: return null to i
        if (resolvedId == Uuid.ZERO) return null to i
        return TaskInventoryItem(
            itemId = resolvedId,
            parentId = parentId,
            name = name,
            description = description,
            assetType = assetType,
            invType = invType,
            flags = flags,
            baseMask = baseMask,
            ownerMask = ownerMask,
            groupMask = groupMask,
            everyoneMask = everyoneMask,
            nextOwnerMask = nextOwnerMask,
            creatorId = creatorId,
            ownerId = ownerId,
            groupId = groupId,
            saleType = saleType,
            salePrice = salePrice,
            creationDate = creationDate,
        ) to i
    }

    private fun stripPipe(value: String): String =
        if (value.endsWith("|")) value.dropLast(1) else value

    private fun parseUuid(value: String): Uuid? =
        runCatching { Uuid.fromString(value) }.getOrNull()

    private fun parseHexOrInt(value: String): Int =
        value.toLongOrNull(16)?.toInt() ?: value.toIntOrNull() ?: 0
}
