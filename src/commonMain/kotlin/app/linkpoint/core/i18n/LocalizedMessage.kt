package app.linkpoint.core.i18n

/**
 * A structured user-facing message: a canonical [StringKeys] identifier
 * plus named `{variable}` substitution arguments.
 *
 * Core subsystems that do not hold a [app.linkpoint.core.ViewerSession]
 * emit [LocalizedMessage] descriptors so the session or platform shell
 * can render plain-language copy in the active language via
 * [StringsTable.text], while keeping raw protocol or HTTP details in
 * separate diagnostic properties.
 */
data class LocalizedMessage(
    val key: String,
    val args: Map<String, String> = emptyMap(),
) {
    /** Resolves this message in [language] through [StringsTable.text]. */
    fun resolve(language: String = "en"): String = StringsTable.text(key, language, args)

    companion object {
        fun of(key: String, vararg args: Pair<String, String>): LocalizedMessage =
            LocalizedMessage(key, if (args.isEmpty()) emptyMap() else args.toMap())
    }
}
