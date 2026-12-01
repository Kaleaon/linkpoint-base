package app.linkpoint.core.i18n

/**
 * The UI-language preference (U-63) — the CORE half of i18n.
 *
 * Aurora's model (session 335 survey, F335.1/F335.4): the saved choice
 * wins; "System language" (the default) follows the OS; then English.
 * The stored value is the catalogue code — `"default"` means the system
 * language (Aurora's convention) — never a display name.
 *
 * Persistence follows the [ViewerMode] precedent (D56.5): the shell owns
 * the per-account file, core owns the format. The preference survives
 * disconnect/relog — it is a per-account preference, not per-login state.
 * `languageIsPublic` is what scripts read via `llGetAgentLanguage` — a
 * privacy-visible choice, not just a UI one (F335.3). A change in the
 * resolved language sets [purgeCacheOnNextStartup] (EXT-8308): the shell
 * purges the inventory-name cache on the next startup so default item
 * names retranslate, then clears the flag via
 * [app.linkpoint.core.ViewerSession.markLanguageCachePurged].
 */
data class LanguagePreference(
    /** The saved catalogue code (`"default"` = the system language). */
    val language: String = DEFAULT_CODE,
    /** Whether the agent language is public to scripts (`llGetAgentLanguage`). */
    val languageIsPublic: Boolean = true,
    /** Set when the resolved language changes; the shell clears it after purging (EXT-8308). */
    val purgeCacheOnNextStartup: Boolean = false,
) {
    /** Serializes this preference to the shell's per-account file format. */
    fun serialize(): String = buildString {
        appendLine("# linkpoint-language-preference v1")
        appendLine("language=$language")
        appendLine("language_is_public=$languageIsPublic")
        appendLine("purge_cache_on_next_startup=$purgeCacheOnNextStartup")
    }

    companion object {
        /** The stored code for "follow the system language" (Aurora's convention). */
        const val DEFAULT_CODE: String = "default"

        /** A fresh store: system language, public, no purge pending. */
        val DEFAULT: LanguagePreference get() = LanguagePreference()

        /**
         * Parses the per-account file format. Tolerant by design: blank
         * lines, `#` comments and unknown keys are ignored. An unknown
         * `language` code is kept verbatim — the resolver fails it to
         * English, and keeping it preserves the choice for when a
         * catalogue for it arrives (Aurora: adding a file adds the
         * language). An unparseable `language_is_public` / purge value
         * fails safe to the default (public / no purge).
         */
        fun parse(text: String?): LanguagePreference {
            var language: String? = null
            var languageIsPublic = true
            var purgeCacheOnNextStartup = false
            for (rawLine in (text ?: "").lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "language" -> language = value.ifEmpty { null }
                    "language_is_public" -> languageIsPublic = when (value.lowercase()) {
                        "true", "1" -> true
                        "false", "0" -> false
                        else -> true
                    }
                    "purge_cache_on_next_startup" -> purgeCacheOnNextStartup = when (value.lowercase()) {
                        "true", "1" -> true
                        "false", "0" -> false
                        else -> false
                    }
                }
            }
            return LanguagePreference(
                language = language ?: DEFAULT_CODE,
                languageIsPublic = languageIsPublic,
                purgeCacheOnNextStartup = purgeCacheOnNextStartup,
            )
        }
    }
}
