package app.linkpoint.core.filter

import app.linkpoint.base.Uuid

/**
 * Omnifilter + CmdLine (U-65, design §14) — the CORE half: the message-rule
 * model and matcher, ported as a concept from Firestorm 7.2.5's
 * `OmnifilterEngine` (Zi Ree, 2025, LGPL; `indra/newview/omnifilterengine.h`
 * + `.cpp`, default branch, read 2026-12-01 from
 * `FirestormViewer/phoenix-firestorm`). No Firestorm code is lifted — the
 * model is Linkpoint's own; only the pinned behaviours are carried over,
 * and each divergence is a numbered decision (D65.x) in DESIGN.md.
 *
 * One rule = one "needle" in a named rule set. First enabled rule in user
 * order wins, one match per message. A needle matches sender (exact /
 * substring / regex — sender regex is a FULL match), content (same three —
 * content regex is a PARTIAL/search match; the asymmetry is in Firestorm's
 * code and is kept deliberately, so imported rule sets behave the same),
 * region (exact), owner UUID (exact), and one of the source types below.
 * Empty content matches anything; new rules default to case-insensitive
 * substring on both fields (Firestorm's `newNeedle` defaults).
 *
 * The source types are Firestorm's `eType` minus the dead one (D65.2):
 * `ScriptError` has an enum value + UI toggle in Firestorm but NO hook
 * assigns it — script debug chat arrives through the chat hook as
 * NearbyChat/ObjectChat by source type — so a rule matching only Error
 * can never fire in 7.2.5. Linkpoint does not carry the dead type: debug
 * chat maps to [LOCAL_CHAT]/[OBJECT_CHAT] by source type, exactly as
 * Firestorm's hooks deliver it. The [firestormOrdinal] column is the
 * `eType` ordinal, kept so notecard import/export round-trips
 * (ordinal 7, ScriptError, is dropped on import).
 */
enum class MessageSourceType(val firestormOrdinal: Int) {
    /** Nearby chat, incl. system/debug chat (Firestorm `NearbyChat` = 0). */
    LOCAL_CHAT(0),
    /** Group / conference session chat (`GroupChat` = 1). */
    GROUP_CHAT(1),
    /** Group notices (`GroupNotice` = 2). */
    NOTICE(2),
    /** Group invitations (`GroupInvite` = 3). */
    INVITE(3),
    /** One-to-one IMs (`InstantMessage` = 4). */
    INSTANT_MESSAGE(4),
    /** Chat from a scripted object (`ObjectChat` = 5). */
    OBJECT_CHAT(5),
    /** IMs from a scripted object, dialog 19 (`ObjectInstantMessage` = 6). */
    OBJECT_IM(6),
    /** Script dialogs, Low 190 (`ScriptDialog` = 8). */
    DIALOG(8),
    /** Friendship offers, dialog 38 (`FriendshipOffer` = 9). */
    FRIENDSHIP(9),
    /** Inventory offers, dialogs 4/9 (`InventoryOffer` = 10). */
    OFFER(10),
    /** Teleport lures, dialog 22 (`Lure` = 11). */
    TP_LURE(11),
    /** Teleport requests, dialog 26 (`TeleportRequest` = 12). No v1 hook
     * assigns it — the base drops dialog 26 silently today — so a
     * TP-request-only rule cannot fire yet (D65.4, follow-up). */
    TP_REQUEST(12),
    /** Load-URL offers, dialog 28 + Low 194 (`URLRequest` = 13). */
    LOAD_URL(13);

    companion object {
        /** Firestorm `eType` ordinal → type, or null for 7 (ScriptError, dropped) and unknowns. */
        fun fromFirestormOrdinal(ordinal: Int): MessageSourceType? =
            entries.firstOrNull { it.firestormOrdinal == ordinal }
    }
}

/** The three field match kinds (Firestorm `eMatchType`: Exact = 0, Substring = 1, Regex = 2). */
enum class FieldMatchKind(val firestormOrdinal: Int) {
    EXACT(0),
    SUBSTRING(1),
    REGEX(2);

    companion object {
        fun fromFirestormOrdinal(ordinal: Int): FieldMatchKind? =
            entries.firstOrNull { it.firestormOrdinal == ordinal }
    }
}

/**
 * One Omnifilter rule ("needle"). The field names follow Firestorm's
 * LLSD keys (`sender_name`, `content`, `region_name`, `chat_replace`,
 * `button_reply`, `textbox_reply`, `reply_delay`, `owner_id`) so the
 * notecard shape round-trips; see [OmnifilterNotecard].
 *
 * Actions, by hook (Firestorm's split, kept): on chat/IM paths only
 * [chatReplace] acts — empty means DROP the message, non-empty rewrites
 * it as `Omnifilter Replacement: [REPLACEMENT]`; on notification paths
 * (dialogs/offers) only [buttonReply]/[textBoxReply] act — [chatReplace]
 * is ignored there. A rule whose button label does not exist on the
 * dialog answers nothing and the offer surfaces normally instead (the
 * safe failure mode, D65.7).
 *
 * [replyDelayMs] is 0..3000 (Firestorm's 0–3 s in 0.1 s steps).
 */
data class MessageRule(
    val name: String,
    val enabled: Boolean = false,
    val order: Int = 0,
    val sender: String = "",
    val senderMatch: FieldMatchKind = FieldMatchKind.SUBSTRING,
    /** Firestorm's stored flag is `*_case_insensitive`; new needles default true. */
    val senderCaseInsensitive: Boolean = true,
    val content: String = "",
    val contentMatch: FieldMatchKind = FieldMatchKind.SUBSTRING,
    val contentCaseInsensitive: Boolean = true,
    val region: String = "",
    /** Null = any owner; a set owner must equal the haystack's owner exactly. */
    val ownerId: Uuid? = null,
    /** Empty = any type. */
    val types: Set<MessageSourceType> = emptySet(),
    val chatReplace: String = "",
    val buttonReply: String = "",
    /**
     * The textbox reply, used only for textbox dialogs (a ScriptDialog
     * with zero buttons — the llTextBox shape). An empty string is a
     * real action: it submits a blank, which the wire carries as
     * boolean `true` so submitted-blank differs from ignored
     * (Firestorm). Whether the action applies is decided by the dialog
     * kind, not by this field — Firestorm writes the key always.
     */
    val textBoxReply: String = "",
    val replyDelayMs: Int = 0,
) {
    /** The delay Firestorm stores (seconds, 0.1 s steps) — the file/notecard unit. */
    val replyDelaySeconds: Double get() = replyDelayMs / 1000.0
}

/**
 * What a rule matches against. [region] is the current region's name
 * (null when unknown — a rule with a region set never matches an
 * unknown region). [ownerId] follows Firestorm's per-type semantics
 * (survey F337.2): group invites → the group's UUID; object chat /
 * object IMs → the object's owner UUID (null when the packet does not
 * carry it); everything else → the sender avatar's UUID.
 */
data class MessageHaystack(
    val sender: String,
    val content: String,
    val region: String? = null,
    val ownerId: Uuid? = null,
    val type: MessageSourceType,
) {
    companion object {
        /**
         * A script dialog's haystack (FIRE-36647): the dialog message
         * plus one `\nbutton_name=<label>` line per dialog button, so a
         * rule can match on a button label.
         */
        fun forDialog(sender: String, message: String, buttons: List<String>, region: String?, ownerId: Uuid?): MessageHaystack {
            val content = buildString {
                append(message)
                for (label in buttons) append("\nbutton_name=").append(label)
            }
            return MessageHaystack(sender, content, region, ownerId, MessageSourceType.DIALOG)
        }

        /**
         * The region out of an inventory-offer description (Firestorm's
         * `llscriptfloater.cpp` ObjectGiveItem arm, pinned live
         * 2026-12-01). Two shapes, decided by the description itself
         * (Firestorm branches on the grid; the SL shape always
         * carries a URL):
         * - SL grids: `'Object Name'  ( http://slurl.com/secondlife/
         *   Region%20Name/x/y/z )` — split on "/", dropping empty
         *   tokens (`LLStringUtil::getTokens`); 7 tokens, region is
         *   token -4, URL-unescaped. A wrong token count yields
         *   "UnknownRegion", exactly as Firestorm sets it.
         * - OpenSim: `located at <region> <x, y, z>` — the region is
         *   the text between "located at " and the following " <".
         * Anything else yields null (no region gate).
         */
        fun parseOfferRegion(description: String): String? {
            val trimmed = description.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains("://")) {
                val tokens = trimmed.split("/").filter { it.isNotEmpty() }
                if (tokens.size != 7) return "UnknownRegion"
                return urlUnescape(tokens[tokens.size - 4])
            }
            val located = Regex("located at (.+?) <").find(trimmed)?.groupValues?.getOrNull(1)
            return located
        }

        /** Decodes %XX sequences (UTF-8) — the SLURL region unescape. */
        private fun urlUnescape(s: String): String {
            if (!s.contains('%')) return s
            val bytes = ArrayList<Byte>()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val value = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (value != null) {
                        bytes += value.toByte()
                        i += 3
                        continue
                    }
                }
                bytes += c.code.toByte()
                i++
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}

/**
 * The pure matcher (Firestorm's `OmnifilterEngine::match`, `matchStrings`,
 * `searchStrings` — same order of checks, same semantics):
 *
 * 1. Disabled rules are skipped silently.
 * 2. Non-empty sender must pass — sender regex is a FULL match.
 * 3. A set owner must equal exactly (a rule with an owner set never
 *    matches a haystack whose owner is unknown).
 * 4. A non-empty region must equal exactly (case-sensitive).
 * 5. A non-empty type set must contain the haystack's type.
 * 6. Empty content matches anything; otherwise the content check —
 *    content regex is a PARTIAL/search match.
 *
 * Case-insensitive matching lowercases both sides for Exact/Substring;
 * for Regex it uses the regex case-insensitive flag on the ORIGINAL
 * strings (Firestorm builds the regex from the original needle and
 * matches the original haystack). An invalid regex never matches.
 * First enabled rule in user order wins ([order], stable).
 */
object MessageRuleEngine {
    /** First enabled rule in user order that matches, or null. */
    fun match(rules: List<MessageRule>, haystack: MessageHaystack): MessageRule? {
        val ordered = rules.sortedBy { it.order }
        return ordered.firstOrNull { matches(it, haystack) }
    }

    fun matches(rule: MessageRule, haystack: MessageHaystack): Boolean {
        if (!rule.enabled) return false
        if (rule.sender.isNotEmpty() &&
            !matchStrings(rule.sender, haystack.sender, rule.senderMatch, rule.senderCaseInsensitive)
        ) return false
        if (rule.ownerId != null && rule.ownerId != haystack.ownerId) return false
        if (rule.region.isNotEmpty() && rule.region != haystack.region) return false
        if (rule.types.isNotEmpty() && haystack.type !in rule.types) return false
        if (rule.content.isNotEmpty() &&
            !searchStrings(rule.content, haystack.content, rule.contentMatch, rule.contentCaseInsensitive)
        ) return false
        return true
    }

    /** Sender-side match: regex is a FULL match. */
    fun matchStrings(needle: String, haystack: String, kind: FieldMatchKind, caseInsensitive: Boolean): Boolean =
        when (kind) {
            FieldMatchKind.REGEX -> {
                val regex = runCatching {
                    if (caseInsensitive) Regex(needle, RegexOption.IGNORE_CASE) else Regex(needle)
                }.getOrNull() ?: return false
                regex.matches(haystack)
            }
            FieldMatchKind.SUBSTRING -> {
                val n = if (caseInsensitive) needle.lowercase() else needle
                val h = if (caseInsensitive) haystack.lowercase() else haystack
                h.contains(n)
            }
            FieldMatchKind.EXACT -> {
                val n = if (caseInsensitive) needle.lowercase() else needle
                val h = if (caseInsensitive) haystack.lowercase() else haystack
                h == n
            }
        }

    /** Content-side match: regex is a PARTIAL/search match. */
    fun searchStrings(needle: String, haystack: String, kind: FieldMatchKind, caseInsensitive: Boolean): Boolean =
        when (kind) {
            FieldMatchKind.REGEX -> {
                val regex = runCatching {
                    if (caseInsensitive) Regex(needle, RegexOption.IGNORE_CASE) else Regex(needle)
                }.getOrNull() ?: return false
                regex.containsMatchIn(haystack)
            }
            FieldMatchKind.SUBSTRING -> {
                val n = if (caseInsensitive) needle.lowercase() else needle
                val h = if (caseInsensitive) haystack.lowercase() else haystack
                h.contains(n)
            }
            FieldMatchKind.EXACT -> {
                val n = if (caseInsensitive) needle.lowercase() else needle
                val h = if (caseInsensitive) haystack.lowercase() else haystack
                h == n
            }
        }
}
