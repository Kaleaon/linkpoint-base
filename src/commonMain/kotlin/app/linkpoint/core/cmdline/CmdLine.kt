package app.linkpoint.core.cmdline

/**
 * CmdLine (U-65, design §14) — the CORE half: the chat bar as a command
 * line, ported as a concept from Firestorm 7.2.5's `chatbar_as_cmdline`
 * (copyright 2010 Modular Systems, a Phoenix-viewer inheritance;
 * `indra/newview/chatbar_as_cmdline.cpp`, default branch, read
 * 2026-12-01 from `FirestormViewer/phoenix-firestorm`). No Firestorm
 * code is lifted — the word table and dispatch are Linkpoint's own.
 *
 * The entry point is the shell's chat bar: after gesture expansion and
 * trim (Firestorm's order — the shell owns those steps; core trims
 * defensively), `cmd_line_chat` runs, returning false = consumed (the
 * line is never sent) and true = send as chat. Linkpoint's equivalent
 * is `ViewerSession.sendChatLine` / `runChatCommand`.
 *
 * Every command word is a user-configurable string setting (Firestorm
 * stores one setting per word; Linkpoint keeps the same map in
 * [CmdLineSettings]). The shipped defaults below are Firestorm 7.2.5's
 * `settings.xml` values. Results report as local chat lines (Firestorm:
 * `FSCommon::report_cmdline_result`; Linkpoint: the session's `system`
 * line — D65.13).
 *
 * v1 words (the landing order's teleport/camera/AO/bandwidth first):
 * `gtp` teleport to position, `gth` teleport to height, `flr` teleport
 * to ground, `tph` teleport home, `mapto` teleport to a region by name,
 * `dd` draw distance, `key2name` UUID → name, `offertp` offer a
 * teleport, `calc` evaluate an expression, `cpcampos` / `pstcampos`
 * camera copy/paste as `pos|focus|roll`, `rolld` dice (default 1d6),
 * `bw` bandwidth (clamped 50–3000), `cao` AO on/off, `clrchat` clear
 * the transcript, `tp2cam` teleport to camera, `tp2` teleport to a
 * person by partial name, `/touch` touch an object by UUID, `/siton`,
 * `/standup`.
 *
 * NOT in v1 (D65.14, each recorded with its reason): `rezplat` (no
 * object-rez verb exists in core), `/media` + `/music` (no
 * parcel-media set verb exists in core), `/zoffset*` (no avatar
 * z-offset verb exists in core), `trkpos` (no map-tracking surface
 * exists in core), the take/package family (bulk inventory work), and
 * camera bookmarks (they ride U-61's presets — `FSCmdLineCamBookmark`
 * has no shipped default in 7.2.5, so bookmarks are unreachable from
 * the chat bar there unless the user sets the word by hand; D65.9).
 * A line whose first word is none of the v1 words is not a command and
 * is sent as chat. Commands only intercept channel-0 lines (D65.15) —
 * a command typed on another channel is sent as chat.
 */
/**
 * The result of running one chat-bar line as a CmdLine command
 * (U-65): [Consumed] carries the local report line (the line is never
 * sent as chat), [NotACommand] means the line is ordinary chat,
 * [Disabled] means CmdLine is off and the line is sent as chat.
 */
sealed class CmdLineResult {
    data class Consumed(val report: String) : CmdLineResult()
    object NotACommand : CmdLineResult()
    object Disabled : CmdLineResult()
}

object CmdLine {
    /** Command ids in dispatch order (first word-match wins on a word collision). */
    enum class Command(val defaultWord: String) {
        TELEPORT_POSITION("gtp"),
        TELEPORT_HEIGHT("gth"),
        TELEPORT_GROUND("flr"),
        TELEPORT_HOME("tph"),
        TELEPORT_REGION("mapto"),
        DRAW_DISTANCE("dd"),
        UUID_TO_NAME("key2name"),
        OFFER_TELEPORT("offertp"),
        CALC("calc"),
        CAMERA_COPY("cpcampos"),
        CAMERA_PASTE("pstcampos"),
        DICE("rolld"),
        BANDWIDTH("bw"),
        ANIMATION_OVERRIDE("cao"),
        CLEAR_CHAT("clrchat"),
        TELEPORT_TO_CAMERA("tp2cam"),
        TELEPORT_TO_PERSON("tp2"),
        TOUCH("/touch"),
        SIT_ON("/siton"),
        STAND_UP("/standup"),
    }

    /** The first word of a trimmed line ("" for a blank line). */
    fun firstWord(line: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed.split(' ', '\t').first()
    }

    /** Everything after the first word, trimmed. */
    fun argsAfter(line: String): String {
        val trimmed = line.trim()
        val first = firstWord(trimmed)
        return trimmed.removePrefix(first).trim()
    }

    /** Parses "x y [z]" (z optional) — the `gtp` argument shape. */
    fun parsePosition(args: String): Triple<Float, Float, Float>? {
        val parts = args.split(' ', '\t').filter { it.isNotEmpty() }
        if (parts.size !in 2..3) return null
        val x = parts[0].toFloatOrNull() ?: return null
        val y = parts[1].toFloatOrNull() ?: return null
        val z = if (parts.size == 3) parts[2].toFloatOrNull() ?: return null else null
        return Triple(x, y, z ?: Float.NaN)
    }

    /** Parses "[dice] [faces]" — `rolld` defaults to 1d6. Dice 1..100, faces 2..1000. */
    fun parseDice(args: String): Pair<Int, Int>? {
        val parts = args.split(' ', '\t').filter { it.isNotEmpty() }
        if (parts.size > 2) return null
        val dice = if (parts.isEmpty()) 1 else parts[0].toIntOrNull() ?: return null
        val faces = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 6
        if (dice !in 1..100 || faces !in 2..1000) return null
        return dice to faces
    }

    /**
     * Evaluates an arithmetic expression: numbers, `+ - * /`, parentheses,
     * unary minus. Null on any error (bad syntax, division by zero,
     * empty). Firestorm's `calc` uses a full expression evaluator
     * (Cryogenic Blitz); this is the small core equivalent — functions,
     * variables and `%` are not supported, and that limit is recorded.
     */
    fun evaluateCalc(expression: String): Double? {
        val parser = CalcParser(expression)
        val value = parser.parseExpression() ?: return null
        if (!parser.atEnd()) return null
        return value
    }

    private class CalcParser(private val text: String) {
        private var pos = 0
        fun atEnd(): Boolean {
            skipWs()
            return pos >= text.length
        }

        private fun skipWs() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun parseExpression(): Double? {
            var value = parseTerm() ?: return null
            while (true) {
                skipWs()
                when {
                    pos < text.length && text[pos] == '+' -> { pos++; value += parseTerm() ?: return null }
                    pos < text.length && text[pos] == '-' -> { pos++; value -= parseTerm() ?: return null }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double? {
            var value = parseFactor() ?: return null
            while (true) {
                skipWs()
                when {
                    pos < text.length && text[pos] == '*' -> { pos++; value *= parseFactor() ?: return null }
                    pos < text.length && text[pos] == '/' -> {
                        pos++
                        val divisor = parseFactor() ?: return null
                        if (divisor == 0.0) return null
                        value /= divisor
                    }
                    else -> return value
                }
            }
        }

        private fun parseFactor(): Double? {
            skipWs()
            if (pos >= text.length) return null
            return when (val c = text[pos]) {
                '(' -> {
                    pos++
                    val value = parseExpression() ?: return null
                    skipWs()
                    if (pos >= text.length || text[pos] != ')') return null
                    pos++
                    value
                }
                '-' -> { pos++; parseFactor()?.let { -it } }
                '+' -> { pos++; parseFactor() }
                else -> {
                    if (!c.isDigit() && c != '.') return null
                    val start = pos
                    while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) pos++
                    text.substring(start, pos).toDoubleOrNull()
                }
            }
        }
    }

    /** Formats a calc result: integral values print without a fraction. */
    fun formatNumber(value: Double): String {
        if (value == kotlin.math.floor(value) && kotlin.math.abs(value) < 1e15) return value.toLong().toString()
        val text = value.toString()
        return text
    }

    /**
     * A camera copy/paste spec: `x,y,z|x,y,z|roll` (Firestorm's
     * `pos|focus|roll`). Roll is always 0 in Linkpoint's camera model
     * (U-61's [CameraState] has no roll — its `lookAt` never rolls),
     * so `cpcampos` reports 0 and `pstcampos` ignores the roll
     * component; both are recorded, not silently dropped.
     */
    data class CameraSpec(
        val position: Triple<Float, Float, Float>,
        val focus: Triple<Float, Float, Float>,
        val roll: Float,
    )

    fun parseCameraSpec(spec: String): CameraSpec? {
        val parts = spec.split('|')
        if (parts.size != 3) return null
        fun vec(s: String): Triple<Float, Float, Float>? {
            val p = s.split(',').map { it.trim() }
            if (p.size != 3) return null
            return Triple(p[0].toFloatOrNull() ?: return null, p[1].toFloatOrNull() ?: return null, p[2].toFloatOrNull() ?: return null)
        }
        return CameraSpec(
            position = vec(parts[0]) ?: return null,
            focus = vec(parts[1]) ?: return null,
            roll = parts[2].trim().toFloatOrNull() ?: return null,
        )
    }

    fun formatCameraSpec(position: Triple<Float, Float, Float>, focus: Triple<Float, Float, Float>, roll: Float = 0f): String {
        fun fmt(v: Triple<Float, Float, Float>) = "${formatFloat(v.first)},${formatFloat(v.second)},${formatFloat(v.third)}"
        return "${fmt(position)}|${fmt(focus)}|${formatFloat(roll)}"
    }

    private fun formatFloat(v: Float): String {
        val s = v.toString()
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }
}

/**
 * CmdLine settings (the per-word configuration). Split (D65.1, the
 * U-63/U-64 precedent): core owns the FORMAT, the shell owns the FILE.
 * The line format is `# linkpoint-cmdline v1` + `enabled=` + one
 * `word.<command-id>=<word>` per command. Parsing is tolerant:
 * unknown keys are ignored, a missing word falls back to its Firestorm
 * default, an empty word disables that command (the word can never
 * match — the command is unreachable, same as Firestorm's empty
 * `FSCmdLineCamBookmark`).
 */
data class CmdLineSettings(
    val enabled: Boolean = true,
    val words: Map<String, String> = CmdLine.Command.entries.associate { it.name to it.defaultWord },
) {
    /** The word for a command ("" when the command is disabled by configuration). */
    fun word(command: CmdLine.Command): String = words[command.name] ?: command.defaultWord

    /** The command a word invokes, or null when no command uses that word. */
    fun commandForWord(word: String): CmdLine.Command? =
        CmdLine.Command.entries.firstOrNull { word(it) == word }

    fun serialize(): String = buildString {
        appendLine("# linkpoint-cmdline v1")
        appendLine("enabled=$enabled")
        for (command in CmdLine.Command.entries) {
            appendLine("word.${command.name}=${word(command)}")
        }
    }

    companion object {
        val DEFAULT = CmdLineSettings()

        fun parse(text: String): CmdLineSettings {
            var enabled = true
            val words = CmdLine.Command.entries.associate { it.name to it.defaultWord }.toMutableMap()
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when {
                    key == "enabled" -> enabled = value.lowercase() == "true" || value == "1"
                    key.startsWith("word.") -> {
                        val id = key.removePrefix("word.")
                        if (id in words) words[id] = value
                    }
                }
            }
            return CmdLineSettings(enabled, words)
        }
    }
}
