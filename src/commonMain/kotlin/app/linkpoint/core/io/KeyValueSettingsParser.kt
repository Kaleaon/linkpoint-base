package app.linkpoint.core.io

/**
 * Streaming parser for per-account `key=value` settings files.
 *
 * Trims each line, skips blank lines and `#` comments, and splits entries on
 * the first `=` without allocating intermediate collections.
 */
internal object KeyValueSettingsParser {
    inline fun forEachContentLine(text: String?, onLine: (String) -> Unit) {
        if (text == null) return
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            onLine(line)
        }
    }

    inline fun parseEntry(line: String, onEntry: (key: String, value: String) -> Unit) {
        val eq = line.indexOf('=')
        if (eq < 0) return
        onEntry(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
    }

    inline fun forEachEntry(text: String?, onEntry: (key: String, value: String) -> Unit) {
        forEachContentLine(text) { line ->
            parseEntry(line, onEntry)
        }
    }

    fun parseBooleanOrNull(value: String): Boolean? = when (value.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
}
