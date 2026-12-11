package app.linkpoint.core.filter

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap

/**
 * Omnifilter settings (U-65) — the CORE half of the rule store.
 *
 * Split (D65.1, the U-63/U-64 precedent): core owns the FORMAT, the
 * shell owns the FILE (the per-account file, like `omnifilter.xml` in
 * Firestorm's user-settings dir). The format is LLSD XML — the same
 * shape Firestorm's `exportToLLSD()` writes, so the local file and a
 * Firestorm notecard are the same family of document:
 *
 * ```
 * { header: "linkpoint-omnifilter", version: 1, enabled: bool,
 *   selected: "<rule set name>",
 *   rule_sets: { "<name>": { "rule_set": { "<rule>": { <needle keys> } },
 *                             "order": n }, ... } }
 * ```
 *
 * Needle keys are Firestorm's, pinned from
 * `OmnifilterEngine::exportToLLSD` / `importRuleSetFromLLSD`
 * (phoenix-firestorm, read 2026-12-01): `sender_name`, `content`,
 * `region_name`, `chat_replace`, `button_reply`, `textbox_reply`,
 * `sender_name_match_type`, `content_match_type` (ints, Exact = 0,
 * Substring = 1, Regex = 2), `types` (array of `eType` ints),
 * `enabled`, `sender_name_case_insensitive`,
 * `content_case_insensitive`, `reply_delay` (REAL seconds, v4),
 * `owner_id` (string), `order` (int).
 *
 * Parsing is tolerant by design (the MacroSettings precedent): a
 * missing or unparseable value fails safe to its default, and a wholly
 * corrupt file fails safe to [DEFAULT] — with `enabled = false`, so a
 * corrupt file can never silently turn auto-replies on. Unknown keys
 * are ignored. The "Default" rule set always exists and cannot be
 * removed (Firestorm: `removeCurrentRuleSet` returns 0 at index 0).
 */
/** The result of importing one Omnifilter notecard body (U-65): [Imported] carries the stored set, [Rejected] the reason. */
sealed class OmnifilterImportResult {
    data class Imported(val ruleSet: OmnifilterRuleSet) : OmnifilterImportResult()
    data class Rejected(val reason: String) : OmnifilterImportResult()
}

data class OmnifilterRuleSet(
    val name: String,
    val rules: List<MessageRule>,
)

/**
 * One row of the visible filter log (U-65 scope guard): every
 * auto-reply and every drop is logged here for the shell to show, so
 * the filter's actions are inspectable, never silent.
 */
data class FilterLogEntry(
    val timestampMs: Long,
    val ruleName: String,
    val action: String,
)

data class OmnifilterSettings(
    val enabled: Boolean = false,
    val selectedRuleSet: String = DEFAULT_SET_NAME,
    val ruleSets: List<OmnifilterRuleSet> = listOf(OmnifilterRuleSet(DEFAULT_SET_NAME, emptyList())),
) {
    /** The selected set, or "Default" when the selection names nothing that exists. */
    fun selected(): OmnifilterRuleSet =
        ruleSets.firstOrNull { it.name == selectedRuleSet } ?: ruleSets.firstOrNull { it.name == DEFAULT_SET_NAME }
            ?: OmnifilterRuleSet(DEFAULT_SET_NAME, emptyList())

    /** The selected set's rules in user order. */
    fun selectedRules(): List<MessageRule> = selected().rules.sortedBy { it.order }

    /** Adds a rule set (replaces one of the same name). "Default" is never lost. */
    fun withRuleSet(set: OmnifilterRuleSet): OmnifilterSettings =
        copy(ruleSets = ruleSets.filterNot { it.name == set.name } + set)

    /** Removes a rule set by name; "Default" cannot be removed and the call is a no-op for it. */
    fun withoutRuleSet(name: String): OmnifilterSettings =
        if (name == DEFAULT_SET_NAME) this else copy(ruleSets = ruleSets.filterNot { it.name == name })

    /** Serializes to the shell's per-account file format. */
    fun serialize(): String {
        val sets = LinkedHashMap<String, Any?>()
        ruleSets.forEachIndexed { index, set ->
            sets[set.name] = mapOf(
                "rule_set" to set.rules.associate { it.name to needleToLlsd(it) },
                "order" to index,
            )
        }
        return Llsd.toXml(mapOf(
            "header" to HEADER,
            "version" to VERSION,
            "enabled" to enabled,
            "selected" to selectedRuleSet,
            "rule_sets" to sets,
        ))
    }

    companion object {
        const val HEADER = "linkpoint-omnifilter"
        const val VERSION = 1
        const val DEFAULT_SET_NAME = "Default"
        val DEFAULT = OmnifilterSettings()

        /** Parses the per-account file format; corrupt input fails safe to [DEFAULT] (OFF). */
        fun parse(text: String): OmnifilterSettings {
            val root = runCatching { Llsd.parseXml(text).asLlsdMap() }.getOrNull() ?: return DEFAULT
            if (root["header"] != HEADER) return DEFAULT
            val enabled = root["enabled"] as? Boolean ?: false
            val selected = root["selected"] as? String ?: DEFAULT_SET_NAME
            val setsMap = root["rule_sets"].asLlsdMap() ?: return DEFAULT.copy(enabled = enabled, selectedRuleSet = selected)
            val sets = mutableListOf<OmnifilterRuleSet>()
            val ordered = setsMap.entries
                .mapNotNull { (name, v) ->
                    val setMap = v.asLlsdMap() ?: return@mapNotNull null
                    val order = (setMap["order"] as? Number)?.toInt() ?: Int.MAX_VALUE
                    name to (order to (setMap["rule_set"].asLlsdMap() ?: emptyMap()))
                }
                .sortedBy { it.second.first }
            for ((name, pair) in ordered) {
                sets += OmnifilterRuleSet(name, rulesFromLlsd(pair.second))
            }
            if (sets.none { it.name == DEFAULT_SET_NAME }) {
                sets.add(0, OmnifilterRuleSet(DEFAULT_SET_NAME, emptyList()))
            }
            return OmnifilterSettings(enabled, selected, sets)
        }
    }
}

/** One rule as an LLSD map, with Firestorm's keys (see the file KDoc). */
internal fun needleToLlsd(rule: MessageRule): Map<String, Any?> = mapOf(
    "order" to rule.order,
    "sender_name" to rule.sender,
    "content" to rule.content,
    "region_name" to rule.region,
    "chat_replace" to rule.chatReplace,
    "button_reply" to rule.buttonReply,
    "textbox_reply" to rule.textBoxReply,
    "sender_name_match_type" to rule.senderMatch.firestormOrdinal,
    "content_match_type" to rule.contentMatch.firestormOrdinal,
    "owner_id" to (rule.ownerId?.toString() ?: ""),
    "types" to rule.types.map { it.firestormOrdinal },
    "enabled" to rule.enabled,
    "sender_name_case_insensitive" to rule.senderCaseInsensitive,
    "content_case_insensitive" to rule.contentCaseInsensitive,
    "reply_delay" to rule.replyDelaySeconds,
)

/**
 * Rules out of an LLSD rule map (`{ "<name>": { <needle keys> } }`).
 * Unknown/missing keys fall back to the needle defaults; a type ordinal
 * of 7 (ScriptError) or unknown is dropped (D65.2); `reply_delay` is
 * seconds, clamped to 0..3 (Firestorm's 0–3 s).
 *
 * The owner is read whenever `owner_id` is present (D65.12): Firestorm
 * guards the owner read with `has("enabled")`, so a needle exported
 * without `enabled` loses its owner on import — Linkpoint does not
 * reproduce that quirk.
 */
internal fun rulesFromLlsd(ruleMap: Map<String, Any?>): List<MessageRule> {
    val out = mutableListOf<MessageRule>()
    var fallbackOrder = 0
    for ((name, raw) in ruleMap) {
        val m = raw.asLlsdMap() ?: continue
        val types = m["types"].asLlsdList()
            ?.mapNotNull { (it as? Number)?.toInt() }
            ?.mapNotNull { MessageSourceType.fromFirestormOrdinal(it) }
            ?.toSet() ?: emptySet()
        val ownerText = m["owner_id"] as? String ?: ""
        val owner = ownerText.takeIf { it.isNotEmpty() }?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
        val delaySeconds = (m["reply_delay"] as? Number)?.toDouble() ?: 0.0
        val rule = MessageRule(
            name = name,
            enabled = m["enabled"] as? Boolean ?: false,
            order = (m["order"] as? Number)?.toInt() ?: fallbackOrder,
            sender = m["sender_name"] as? String ?: "",
            senderMatch = ((m["sender_name_match_type"] as? Number)?.toInt()
                ?.let { FieldMatchKind.fromFirestormOrdinal(it) }) ?: FieldMatchKind.SUBSTRING,
            senderCaseInsensitive = m["sender_name_case_insensitive"] as? Boolean ?: true,
            content = m["content"] as? String ?: "",
            contentMatch = ((m["content_match_type"] as? Number)?.toInt()
                ?.let { FieldMatchKind.fromFirestormOrdinal(it) }) ?: FieldMatchKind.SUBSTRING,
            contentCaseInsensitive = m["content_case_insensitive"] as? Boolean ?: true,
            region = m["region_name"] as? String ?: "",
            ownerId = owner,
            types = types,
            chatReplace = m["chat_replace"] as? String ?: "",
            buttonReply = m["button_reply"] as? String ?: "",
            // Firestorm writes textbox_reply always; an empty string is
            // a real action (submit blank — see MessageRule).
            textBoxReply = m["textbox_reply"] as? String ?: "",
            replyDelayMs = (delaySeconds * 1000).toInt().coerceIn(0, 3000),
        )
        out += if (MessageRuleEngine.hasSafeRegexPatterns(rule)) rule else rule.copy(enabled = false)
        fallbackOrder++
    }
    return out.sortedBy { it.order }
}
