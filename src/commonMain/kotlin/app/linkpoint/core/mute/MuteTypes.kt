package app.linkpoint.core.mute

import app.linkpoint.base.Uuid

/**
 * The kind of a mute-list entry (design §14 U-15). The numeric codes are
 * the wire codes of UpdateMuteListEntry's MuteType field (an S32 in
 * message_template.msg) and of the mute-list file's first column; values
 * mirror LibreMetaverse's MuteType.
 */
enum class MuteType(val code: Int) {
    BY_NAME(0),
    RESIDENT(1),
    OBJECT(2),
    GROUP(3),
    EXTERNAL(4);

    companion object {
        fun fromCode(code: Int): MuteType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * The per-entry channel bits of a mute (UpdateMuteListEntry's MuteFlags
 * U32, and the mute-list file's `|flags` suffix). Values mirror
 * LibreMetaverse's MuteFlags. There is deliberately no "inventory offers"
 * bit: the protocol has none — offers from a muted sender are blocked by
 * the entry's existence, not by a flag (see [MuteStore.isMutedAny]).
 */
object MuteFlags {
    const val TEXT_CHAT = 0x1
    const val VOICE_CHAT = 0x2
    const val PARTICLES = 0x4
    const val OBJECT_SOUNDS = 0x8
    const val ALL = 0xF
}

/**
 * One entry of the grid-synced mute list. [flags] is a [MuteFlags] bit
 * set; **0 is the legacy full mute** — the file format's flags column is
 * optional and parses to 0, and LibreMetaverse's plain "mute this" call
 * sends 0, so an entry with no bits set mutes every channel (the store's
 * matching rule, [MuteStore.isMuted], encodes this). A modern full mute
 * is spelled [MuteFlags.ALL]; both forms behave identically.
 */
data class MuteEntry(
    val type: MuteType,
    val id: Uuid,
    val name: String,
    val flags: Int,
)

// The mute-list file's line shape, LibreMetaverse's MuteListEntryRegex:
// a type code, a UUID key, a name (everything up to the flags bar, inner
// spaces kept), and an optional |flags suffix. Unanchored at the end,
// like the original.
private val ENTRY_LINE = Regex("""^\s*(\d{1,9})\s+([a-zA-Z0-9-]{1,36})\s+([^|]+)(?:\|(\d{1,9}))?""")

/**
 * Parse one line of the mute-list file, or return null when the line is
 * not an entry (LibreMetaverse throws for the line and its handler skips
 * it; the store-level effect is the same). Lines whose type code names
 * no known [MuteType] are also skipped — the grid's writer only ever
 * emits the five known codes.
 */
fun parseMuteListEntry(line: String): MuteEntry? {
    val m = ENTRY_LINE.find(line) ?: return null
    val type = MuteType.fromCode(m.groupValues[1].toInt()) ?: return null
    val id = Uuid.parse(m.groupValues[2]) ?: return null
    val flags = m.groupValues[4].toIntOrNull() ?: 0
    return MuteEntry(type, id, m.groupValues[3], flags)
}

/**
 * Parse a whole mute-list file (the bytes a MuteListUpdate's Xfer
 * download delivers): one entry per line, blank and unparseable lines
 * skipped, exactly as LibreMetaverse's MuteListUpdate handler treats it.
 */
fun parseMuteListFile(bytes: ByteArray): List<MuteEntry> =
    bytes.decodeToString().split('\n').mapNotNull { line ->
        if (line.isBlank()) null else parseMuteListEntry(line)
    }
