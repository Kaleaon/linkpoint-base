package app.linkpoint.core.i18n

/**
 * The language resolve ladder + grid code (U-63) — Aurora's selection
 * model (session 335 survey, F335.1), pinned from Aurora's own sources
 * (`aurora-i18n-lib.rs`, `resolve_language` / `select`) and the official
 * viewer's tier-one set.
 *
 * Ladder, for a wanted code (the saved preference, or the system
 * language when the preference is `"default"`):
 * 1. the regional mapping below (scripts are never swapped);
 * 2. the exact catalogue;
 * 3. the parent (strip subtags one at a time: `zh-Hant-TW` → `zh-Hant` → `zh`);
 * 4. another region of the same language (`pt-PT` reads `pt-BR` when its
 *    own catalogue is missing);
 * 5. English.
 *
 * The ladder takes the available set as a parameter and never hardcodes
 * three languages: a community catalogue (German first — tier-one in the
 * official viewer, next in Aurora's queue) joins by being added to the
 * available set, with no code change here. The shipped catalogues in this
 * chunk are en/fr/ja — Aurora's complete trio AND two of the official
 * viewer's tier-one languages (fr, ja) plus canonical en.
 */
object LanguageResolver {
    /** Catalogue codes with a shipped translation in this chunk. */
    val SUPPORTED: List<String> = listOf("en", "fr", "ja")

    /** Community catalogue codes Aurora ships at release (known, unshipped here — the resolver knows them, coverage() reports them absent). */
    val COMMUNITY: List<String> = listOf(
        "de", "es", "it", "nb", "pl", "pt-BR", "pt-PT", "ru", "tr", "uk", "zh-Hans", "zh-Hant",
    )

    /** The native name shown in a Preferences list (`日本語 (ja)` — Aurora's convention). */
    fun nativeName(code: String): String = when (code) {
        "en" -> "English (US)"
        "en-GB" -> "English (UK)"
        "en-AU" -> "English (AU)"
        "fr" -> "Français"
        "ja" -> "日本語"
        "de" -> "Deutsch"
        "es" -> "Español"
        "it" -> "Italiano"
        "nb" -> "Norsk (bokmål)"
        "pl" -> "Polski"
        "pt-BR" -> "Português (Brasil)"
        "pt-PT" -> "Português (Portugal)"
        "ru" -> "Русский"
        "tr" -> "Türkçe"
        "uk" -> "Українська"
        "zh-Hans" -> "中文 (简体)"
        "zh-Hant" -> "中文 (繁體)"
        else -> code
    }

    /**
     * Normalizes a BCP 47 code: `_` → `-`, language subtag lowercase,
     * 4-letter script Titlecase, 2-letter region UPPERCASE
     * (`en_US.UTF-8` → `en-US`, `zh_hans` → `zh-Hans`). Junk → `"en"`.
     */
    fun normalize(code: String): String {
        val base = code.substringBefore(".").substringBefore("@").trim().replace('_', '-')
        if (base.isEmpty() || base == "C" || base.equals("POSIX", ignoreCase = true)) return "en"
        val parts = base.split("-").filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "en"
        val out = ArrayList<String>(parts.size)
        for ((i, p) in parts.withIndex()) {
            out += when {
                i == 0 -> p.lowercase()
                p.length == 4 -> p.lowercase().replaceFirstChar { it.uppercaseChar() }
                p.length == 2 -> p.uppercase()
                else -> p.lowercase()
            }
        }
        return out.joinToString("-")
    }

    /**
     * The pinned regional mappings (F335.1): `zh-CN`/`zh-SG` → `zh-Hans`,
     * `zh-TW`/`zh-HK`/`zh-MO` → `zh-Hant` (scripts never swapped);
     * `pt-AO`/`pt-MZ` → `pt-PT`; `no`/`nn` → `nb` (Bokmål); `en-AU`
     * tries `en-GB` before `en`; `en-NZ`/`IE`/`ZA`/`IN`/`SG`/`HK`/`MY`/`MT`
     * select `en-GB`; `en-CA` selects `en`. Anything else passes through.
     */
    fun mapRegional(code: String): String = when (normalize(code)) {
        "zh-CN", "zh-SG" -> "zh-Hans"
        "zh-TW", "zh-HK", "zh-MO" -> "zh-Hant"
        "pt-AO", "pt-MZ" -> "pt-PT"
        "no", "nn" -> "nb"
        "en-AU" -> "en-GB"
        "en-NZ", "en-IE", "en-ZA", "en-IN", "en-SG", "en-HK", "en-MY", "en-MT" -> "en-GB"
        "en-CA" -> "en"
        else -> normalize(code)
    }

    /**
     * Resolves [preference] against [systemLanguage] and [available].
     * `"default"` follows the system language; anything else is the saved
     * choice and wins. Falls back exact → parent → same-language region →
     * English (see the class doc). Never returns a code outside
     * [available] except `"en"` when even that is absent (it never is).
     */
    fun resolve(preference: String, systemLanguage: String, available: List<String> = SUPPORTED): String {
        val wanted = mapRegional(if (preference == LanguagePreference.DEFAULT_CODE) systemLanguage else preference)
        if (wanted in available) return wanted
        var cur = wanted
        while ("-" in cur) {
            cur = cur.substringBeforeLast("-")
            if (cur in available) return cur
        }
        val primary = wanted.substringBefore("-")
        available.firstOrNull { it.substringBefore("-").equals(primary, ignoreCase = true) }?.let { return it }
        return if ("en" in available) "en" else available.firstOrNull() ?: "en"
    }

    /**
     * The grid code for a resolved language (F335.3): the first subtag
     * (`zh-Hans`/`zh-Hant` → `zh`, `pt-BR` → `pt`) — the grid gets the
     * Legacy Viewer code, which scripts compare with `llGetAgentLanguage`.
     */
    fun gridCode(resolvedLanguage: String): String =
        normalize(resolvedLanguage).substringBefore("-").lowercase()
}
