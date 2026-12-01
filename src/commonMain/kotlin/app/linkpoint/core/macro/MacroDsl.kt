package app.linkpoint.core.macro

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.ChatEntry

/**
 * User-driven macros (U-59) — the Kotlin-native macro DSL.
 *
 * The concept ports Cool VL's in-viewer Lua scripting and automation
 * (manual last update 2026-11-24, Lua v5.5): an automation script at
 * startup, a `/lua` chat-bar prefix, a console, event callbacks, a
 * watchdog, and trusted vs unsafe command sources — with RLVa
 * restrictions still applying. Cool VL is GPL: the CONCEPT is ported,
 * no code is lifted. Linden's Luau is server-side in-world scripting,
 * not viewer automation, so it does not shape this design (F331.3).
 *
 * Why a DSL, not Lua (D59.1): Lua is C and cannot live in KMP common
 * code. A full-Lua expect/actual engine would leave common code with
 * an untestable interface and per-platform C builds that do not exist
 * — a stub. This DSL is pure Kotlin common code: parser, evaluator,
 * watchdog, callbacks — testable everywhere. Scripts are NOT portable
 * to/from Cool VL Lua; the macro API ([MacroEngine], [MacroActions],
 * [MacroSettings]) is engine-agnostic, so a future full-Lua actual
 * can implement the same interface when a platform Lua build exists.
 */

/** Where a macro text came from. Trusted sources run the full catalogue; unsafe sources run the restricted subset (D59.3). */
enum class MacroSource {
    /** The automation script file (shell loads it, hands the text over). */
    LOCAL_FILE,
    /** The `/lua` console. */
    CONSOLE,
    /** The user's own `/lua` chat-bar line. */
    CHAT_LINE,
    /** A shell UI button / menu item. */
    UI_CALLBACK,
    /** An in-world object via `llOwnerSay("/lua ...")` — OFF by default, opt-in only. */
    LSL,
    /** A D-Bus message (Linux only in Cool VL) — no transport exists in core yet. */
    DBUS;

    /** Trusted sources may run every command and register callbacks. */
    val trusted: Boolean
        get() = this == LOCAL_FILE || this == CONSOLE || this == CHAT_LINE || this == UI_CALLBACK
}

/** One macro command (D59.5). */
sealed interface MacroCommand {
    /** Local chat: [chatType] 0 whisper, 1 say, 2 shout; channel 0. */
    data class Say(val text: String, val chatType: Int) : MacroCommand
    /** Instant message to [toId]. */
    data class Im(val toId: Uuid, val text: String) : MacroCommand
    /** Teleport to [region] at [x]/[y]/[z] (defaults 128/128/30). */
    data class Teleport(val region: String, val x: Float = 128f, val y: Float = 128f, val z: Float = 30f) : MacroCommand
    /** Teleport home. */
    object Home : MacroCommand
    /** Sit on the ground. */
    object Sit : MacroCommand
    /** Stand up. */
    object Stand : MacroCommand
    /** Move [itemId] into [folderId], optionally renaming to [newName]. */
    data class MoveItem(val itemId: Uuid, val folderId: Uuid, val newName: String = "") : MacroCommand
    /** Suspend the run for [seconds] (> 0). Costs 1 step, not its seconds (D59.4). */
    data class Wait(val seconds: Float) : MacroCommand
    /** Append [text] to the run log. Never a viewer action, never gated. */
    data class Print(val text: String) : MacroCommand
    /** Halt the run (outcome Stopped). */
    object Stop : MacroCommand
}

/** Which inbound traffic a callback listens to (D59.7 — chat and IM only in v1). */
enum class MacroCallbackKind { CHAT, IM }

/**
 * A one-line callback registered by an `on ...` line: when an inbound
 * [ChatEntry] of [kind] arrives (optionally only [fromId]), run
 * [command] as its own mini-run with a fresh step budget. [source] is
 * the trust of the script that registered it.
 */
data class MacroCallback(
    val kind: MacroCallbackKind,
    val fromId: Uuid?,
    val command: MacroCommand,
    val source: MacroSource,
)

/** A parsed macro script: sequential [commands] plus hoisted [callbacks]. */
data class MacroScript(
    val commands: List<MacroCommand>,
    val callbacks: List<MacroCallback>,
)

/** Everything that can go wrong with a macro, in run order. */
sealed interface MacroError {
    /** A line that does not parse ([line] is 1-based). */
    data class ParseError(val line: Int, val message: String) : MacroError
    /** A line whose command word is unknown. */
    data class UnknownCommand(val line: Int, val command: String) : MacroError
    /** The step budget ran out (D59.4). */
    object BudgetExceeded : MacroError
    /** [action] was refused — unsafe source, LSL channel off, or the RLVa gate. */
    data class Denied(val action: String, val reason: String) : MacroError
    /** [action] threw while running ([cause] is the exception message). */
    data class ActionFailed(val action: String, val cause: String) : MacroError
}

enum class MacroOutcome { COMPLETED, STOPPED, FAILED }

/** The result of one macro run: outcome, steps spent, the run log, and the first error (if any). */
data class MacroRunResult(
    val outcome: MacroOutcome,
    val stepsUsed: Int,
    val log: List<String>,
    val error: MacroError? = null,
)

/** The result of parsing macro text: either a script, or every error found. */
sealed interface MacroParseResult {
    data class Parsed(val script: MacroScript) : MacroParseResult
    data class Failed(val errors: List<MacroError>) : MacroParseResult
}

private data class Token(val text: String, val quoted: Boolean)

/**
 * The v1 grammar parser (D59.5): one command per line, `#` comments,
 * blank lines ignored, double-quoted strings with `\"` and `\\`
 * escapes, bare tokens for UUIDs / numbers / spaceless region names.
 * Collects every error rather than stopping at the first.
 */
object MacroParser {
    /**
     * Parses [text] from [source] (the source stamps every registered
     * callback — a callback's trust is the trust of the script that
     * registered it). Collects every error rather than stopping at
     * the first.
     */
    fun parse(text: String, source: MacroSource = MacroSource.CONSOLE): MacroParseResult {
        val commands = mutableListOf<MacroCommand>()
        val callbacks = mutableListOf<MacroCallback>()
        val errors = mutableListOf<MacroError>()
        for ((index, rawLine) in text.lines().withIndex()) {
            val lineNo = index + 1
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = tokenize(line, lineNo, errors) ?: continue
            if (tokens.isEmpty()) continue
            val head = tokens[0].text.lowercase()
            if (head == "on") {
                parseCallback(tokens, lineNo, errors, source)?.let { callbacks += it }
                continue
            }
            parseCommand(tokens, lineNo, errors)?.let { commands += it }
        }
        return if (errors.isEmpty()) MacroParseResult.Parsed(MacroScript(commands, callbacks))
        else MacroParseResult.Failed(errors)
    }

    /** Parses one command from [tokens]; `on` is rejected — callbacks do not nest. */
    private fun parseCommand(tokens: List<Token>, lineNo: Int, errors: MutableList<MacroError>): MacroCommand? {
        val head = tokens[0].text.lowercase()
        fun arity(n: IntRange, usage: String): Boolean {
            if (tokens.size - 1 !in n) {
                errors += MacroError.ParseError(lineNo, "wrong number of arguments for '$head': $usage")
                return false
            }
            return true
        }
        fun uuidAt(i: Int, what: String): Uuid? {
            val raw = tokens[i].text
            return try {
                Uuid.fromString(raw)
            } catch (e: IllegalArgumentException) {
                errors += MacroError.ParseError(lineNo, "bad $what UUID '$raw'")
                null
            }
        }
        fun floatAt(i: Int, what: String): Float? {
            val raw = tokens[i].text
            val v = raw.toFloatOrNull()
            if (v == null) errors += MacroError.ParseError(lineNo, "bad $what number '$raw'")
            return v
        }
        return when (head) {
            "say", "whisper", "shout" -> {
                if (!arity(1..1, "say \"text\"")) return null
                val type = when (head) { "whisper" -> 0; "shout" -> 2; else -> 1 }
                MacroCommand.Say(tokens[1].text, type)
            }
            "im" -> {
                if (!arity(2..2, "im <uuid> \"text\"")) return null
                val to = uuidAt(1, "recipient") ?: return null
                MacroCommand.Im(to, tokens[2].text)
            }
            "teleport" -> {
                if (!arity(1..4, "teleport <region> [x y z]")) return null
                val region = tokens[1].text
                if (tokens.size == 1 + 1) return MacroCommand.Teleport(region)
                if (tokens.size != 1 + 4) {
                    errors += MacroError.ParseError(lineNo, "teleport takes a region plus either no coordinates or all three")
                    return null
                }
                val x = floatAt(2, "x") ?: return null
                val y = floatAt(3, "y") ?: return null
                val z = floatAt(4, "z") ?: return null
                MacroCommand.Teleport(region, x, y, z)
            }
            "home" -> if (arity(0..0, "home")) MacroCommand.Home else null
            "sit" -> if (arity(0..0, "sit")) MacroCommand.Sit else null
            "stand" -> if (arity(0..0, "stand")) MacroCommand.Stand else null
            "moveitem" -> {
                if (!arity(2..3, "moveitem <item-uuid> <folder-uuid> [\"name\"]")) return null
                val item = uuidAt(1, "item") ?: return null
                val folder = uuidAt(2, "folder") ?: return null
                MacroCommand.MoveItem(item, folder, if (tokens.size > 3) tokens[3].text else "")
            }
            "wait" -> {
                if (!arity(1..1, "wait <seconds>")) return null
                val s = floatAt(1, "seconds") ?: return null
                if (s <= 0f) {
                    errors += MacroError.ParseError(lineNo, "wait takes seconds > 0, got $s")
                    return null
                }
                MacroCommand.Wait(s)
            }
            "print" -> if (arity(1..1, "print \"text\"")) MacroCommand.Print(tokens[1].text) else null
            "stop" -> if (arity(0..0, "stop")) MacroCommand.Stop else null
            "on" -> {
                errors += MacroError.ParseError(lineNo, "callbacks cannot nest: 'on' inside 'on'")
                null
            }
            else -> {
                errors += MacroError.UnknownCommand(lineNo, head)
                null
            }
        }
    }

    private fun parseCallback(tokens: List<Token>, lineNo: Int, errors: MutableList<MacroError>, source: MacroSource): MacroCallback? {
        // on chat [from <uuid>] <command...>  /  on im [from <uuid>] <command...>
        if (tokens.size < 3) {
            errors += MacroError.ParseError(lineNo, "on takes a kind and a command: on chat [from <uuid>] <command>")
            return null
        }
        val kind = when (tokens[1].text.lowercase()) {
            "chat" -> MacroCallbackKind.CHAT
            "im" -> MacroCallbackKind.IM
            else -> {
                errors += MacroError.ParseError(lineNo, "unknown callback kind '${tokens[1].text}' (chat or im)")
                return null
            }
        }
        var at = 2
        var from: Uuid? = null
        if (tokens.size > at + 1 && tokens[at].text.lowercase() == "from") {
            from = try {
                Uuid.fromString(tokens[at + 1].text)
            } catch (e: IllegalArgumentException) {
                errors += MacroError.ParseError(lineNo, "bad from UUID '${tokens[at + 1].text}'")
                return null
            }
            at += 2
        }
        if (tokens.size <= at) {
            errors += MacroError.ParseError(lineNo, "on takes a command after the kind/filter")
            return null
        }
        val command = parseCommand(tokens.subList(at, tokens.size), lineNo, errors) ?: return null
        return MacroCallback(kind, from, command, source)
    }

    /** Splits one line into tokens; returns null (errors appended) on an unterminated quote. */
    private fun tokenize(line: String, lineNo: Int, errors: MutableList<MacroError>): List<Token>? {
        val out = mutableListOf<Token>()
        var i = 0
        while (i < line.length) {
            while (i < line.length && line[i].isWhitespace()) i++
            if (i >= line.length) break
            if (line[i] == '"') {
                val sb = StringBuilder()
                i++
                var closed = false
                while (i < line.length) {
                    val c = line[i]
                    if (c == '\\' && i + 1 < line.length && (line[i + 1] == '"' || line[i + 1] == '\\')) {
                        sb.append(line[i + 1])
                        i += 2
                    } else if (c == '"') {
                        closed = true
                        i++
                        break
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                if (!closed) {
                    errors += MacroError.ParseError(lineNo, "unterminated quoted string")
                    return null
                }
                out += Token(sb.toString(), quoted = true)
            } else {
                val start = i
                while (i < line.length && !line[i].isWhitespace()) i++
                out += Token(line.substring(start, i), quoted = false)
            }
        }
        return out
    }
}
