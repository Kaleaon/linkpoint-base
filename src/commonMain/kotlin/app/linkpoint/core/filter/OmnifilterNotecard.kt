package app.linkpoint.core.filter

import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap

/**
 * Firestorm Omnifilter notecard import/export (U-65, D65.12).
 *
 * A rule set travels as an inventory notecard named
 * `[Omnifilter] <name>`, carrying LLSD XML. The shape is pinned from
 * `OmnifilterEngine::exportNotecardCreatedCallback` /
 * `importFromLLSD` / `importRuleSetFromLLSD` (phoenix-firestorm, read
 * 2026-12-01):
 *
 * ```
 * { header: "omnifilter_rule_set", version: 4,
 *   rule_set: { "<rule>": { <needle keys> } }, name: "<set name>" }
 * ```
 *
 * Import validates the header and `version <= 4` (v1 had no rule sets,
 * v2 added order, v3 rule sets, v4 `reply_delay` — a v1–v3 body parses
 * with the missing keys at their defaults). Duplicate rule-set names
 * are rejected by the session's import verb, not here — this module
 * only parses one body into one set.
 *
 * Deliberate non-reproduction (D65.12): Firestorm's import guards the
 * `owner_id` read with `has("enabled")`, so a needle exported without
 * `enabled` loses its owner on import. Linkpoint reads the owner
 * whenever it is present. The shipped export-description string
 * misspells "Omnifiler" — that string lives on the inventory item, not
 * in the body, so there is nothing to reproduce here.
 *
 * The inventory write itself (creating the notecard item) is shell
 * work — this module only builds and parses the body text.
 */
object OmnifilterNotecard {
    const val HEADER = "omnifilter_rule_set"
    const val VERSION = 4
    /** The notecard-name filter Firestorm shows for these items. */
    const val FILTER_NAME = "[Omnifilter]"

    /** The notecard's inventory name for a rule set. */
    fun notecardName(setName: String): String = "$FILTER_NAME $setName"

    /**
     * Parses a notecard body into a rule set, or null when the header
     * is wrong, the version is newer than [VERSION], or the body is
     * not LLSD. Rules keep their stored order; a missing `order` key
     * falls back to file order.
     */
    fun parse(text: String): OmnifilterRuleSet? {
        val root = runCatching { Llsd.parseXml(text).asLlsdMap() }.getOrNull() ?: return null
        if (root["header"] != HEADER) return null
        val version = (root["version"] as? Number)?.toInt() ?: return null
        if (version > VERSION) return null
        val name = root["name"] as? String ?: return null
        val ruleMap = root["rule_set"].asLlsdMap() ?: return null
        val rules = rulesFromLlsd(ruleMap)
        if (rules.any { !MessageRuleEngine.hasSafeRegexPatterns(it) }) return null
        return OmnifilterRuleSet(name, rules)
    }

    /** Serializes one rule set to a notecard body (version [VERSION]). */
    fun serialize(set: OmnifilterRuleSet): String {
        val rules = LinkedHashMap<String, Any?>()
        // The stored order is preserved (Firestorm's exportToLLSD
        // writes each needle's own order, it does not renumber).
        set.rules.sortedBy { it.order }.forEach { rule ->
            rules[rule.name] = needleToLlsd(rule)
        }
        return Llsd.toXml(mapOf(
            "header" to HEADER,
            "version" to VERSION,
            "rule_set" to rules,
            "name" to set.name,
        ))
    }
}
