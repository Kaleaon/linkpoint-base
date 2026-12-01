package app.linkpoint.core.macro

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import kotlinx.coroutines.delay

/**
 * The macro engine (U-59) — the evaluator half of the DSL. The parser
 * lives in [MacroParser]; this file owns settings, the enforcement
 * gate, the action interface, and execution (D59.2–D59.8).
 */

/**
 * The macro settings (D59.6): core owns the shape + defaults, the
 * shell owns the per-account file (the D56.5 pattern). Per-account
 * preference — NOT cleared on connect/disconnect.
 */
data class MacroSettings(
    /** The automation script's file name (a macro script, not Lua — so not `automation.lua`). */
    val automationScriptName: String = "automation.macro",
    /** The chat-bar / console command prefix (Cool VL's `/lua`, kept for familiarity). */
    val commandPrefix: String = "/lua",
    /**
     * Whether an in-world object may drive the viewer via
     * `llOwnerSay("<prefix> ...")`. OFF by default (D59.3): another
     * resident's object must not be able to drive the user's viewer
     * without an explicit opt-in.
     */
    val acceptLslCommands: Boolean = false,
    /** The LSL command prefix — the "password", as in Cool VL. */
    val lslCommandPrefix: String = "/lua",
    /** The watchdog step budget per run (D59.4). */
    val maxStepsPerRun: Int = 1000,
) {
    /** Serializes to the shell's per-account file format (D56.5 pattern). */
    fun serialize(): String = buildString {
        appendLine("# linkpoint-macro-settings v1")
        appendLine("automation_script=$automationScriptName")
        appendLine("command_prefix=$commandPrefix")
        appendLine("accept_lsl_commands=$acceptLslCommands")
        appendLine("lsl_command_prefix=$lslCommandPrefix")
        appendLine("max_steps_per_run=$maxStepsPerRun")
    }

    companion object {
        val DEFAULT = MacroSettings()

        /**
         * Parses the per-account file format. Tolerant by design:
         * blank lines, `#` comments and unknown keys are ignored; a
         * missing or unparseable value fails safe to its default —
         * `accept_lsl_commands` fails safe to false (the channel stays
         * OFF on a corrupt file), `max_steps_per_run` is clamped to
         * 1..100000.
         */
        fun parse(text: String): MacroSettings {
            var script = DEFAULT.automationScriptName
            var prefix = DEFAULT.commandPrefix
            var acceptLsl = false
            var lslPrefix = DEFAULT.lslCommandPrefix
            var maxSteps = DEFAULT.maxStepsPerRun
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "automation_script" -> if (value.isNotEmpty()) script = value
                    "command_prefix" -> if (value.isNotEmpty()) prefix = value
                    "accept_lsl_commands" -> acceptLsl = value.lowercase() == "true" || value == "1"
                    "lsl_command_prefix" -> if (value.isNotEmpty()) lslPrefix = value
                    "max_steps_per_run" -> value.toIntOrNull()?.let { maxSteps = it.coerceIn(1, 100_000) }
                }
            }
            return MacroSettings(script, prefix, acceptLsl, lslPrefix, maxSteps)
        }
    }
}

/** The answer of the enforcement gate for one viewer action. */
sealed interface EnforcementDecision {
    object Allow : EnforcementDecision
    data class Deny(val reason: String) : EnforcementDecision
}

/**
 * The RLVa enforcement gate (D59.2, U-42 duty): the engine checks
 * every viewer action here BEFORE calling it — the same enforcement
 * point a future U-42 gate plugs into. Action names are the DSL
 * command words (`say`, `whisper`, `shout`, `im`, `teleport`,
 * `home`, `sit`, `stand`, `moveitem`). `print`/`wait`/`stop` are not
 * viewer actions and are never checked.
 */
interface MacroEnforcement {
    fun check(action: String): EnforcementDecision
}

/** No RLVa code exists in any tree today (§15 R-07 NOT APPLICABLE) — the gate is the hook, not a fake enforcement. */
object AllowAllMacroEnforcement : MacroEnforcement {
    override fun check(action: String): EnforcementDecision = EnforcementDecision.Allow
}

/**
 * What a macro can do to the world. The session implements this by
 * delegating to its own action surface; test fakes record the calls.
 * `sleep` is injectable so tests never really wait (default `delay`).
 * `log` receives `print` lines and engine diagnostics — the engine
 * also records them in [MacroRunResult.log], so a no-op is fine.
 */
interface MacroActions {
    suspend fun say(text: String, chatType: Int)
    suspend fun im(toId: Uuid, text: String)
    suspend fun teleport(region: String, x: Float, y: Float, z: Float)
    suspend fun teleportHome()
    suspend fun sit()
    suspend fun stand()
    suspend fun moveItem(itemId: Uuid, folderId: Uuid, newName: String)
    suspend fun sleep(ms: Long) { delay(ms) }
    fun log(text: String)
}

/**
 * The DSL engine (D59.8). One engine per session: it owns the
 * registered callbacks, parses + executes scripts, fires callbacks
 * for inbound chat/IM, and forgets everything on [clear] (logout).
 * The engine is deliberately small and engine-agnostic in shape — a
 * future full-Lua actual implements the same surface ([MacroEngine]
 * is the interface a Lua actual would satisfy; this class is the DSL
 * implementation of it).
 */
class MacroEngine {
    private val callbacks = mutableListOf<MacroCallback>()

    /** The currently registered callbacks, in registration order. */
    val registeredCallbacks: List<MacroCallback> get() = callbacks.toList()

    /** Parses [text] from [source]; on failure nothing is registered and nothing runs. */
    fun parse(text: String, source: MacroSource): MacroParseResult = MacroParser.parse(text, source)

    /**
     * Parses [text] and runs it to completion (D59.8). A parse failure
     * returns FAILED with the first error. An LSL-sourced run is
     * refused outright while the channel is OFF (D59.3).
     */
    suspend fun executeText(
        text: String,
        source: MacroSource,
        actions: MacroActions,
        settings: MacroSettings,
        enforcement: MacroEnforcement = AllowAllMacroEnforcement,
    ): MacroRunResult {
        if (source == MacroSource.LSL && !settings.acceptLslCommands) {
            return MacroRunResult(
                MacroOutcome.FAILED, 0, emptyList(),
                MacroError.Denied("lsl", "LSL commands are not accepted (acceptLslCommands is off)"),
            )
        }
        return when (val parsed = MacroParser.parse(text, source)) {
            is MacroParseResult.Failed -> MacroRunResult(
                MacroOutcome.FAILED, 0, emptyList(), parsed.errors.first(),
            )
            is MacroParseResult.Parsed -> execute(parsed.script, source, actions, settings, enforcement)
        }
    }

    /**
     * Runs an already-parsed [script]: registers its callbacks first
     * (unsafe sources may not register any — D59.3), then runs its
     * commands in order until one fails, the budget runs out, or a
     * `stop` halts the run.
     */
    suspend fun execute(
        script: MacroScript,
        source: MacroSource,
        actions: MacroActions,
        settings: MacroSettings,
        enforcement: MacroEnforcement = AllowAllMacroEnforcement,
    ): MacroRunResult {
        val log = mutableListOf<String>()
        fun record(text: String) {
            log += text
            actions.log(text)
        }
        if (!source.trusted && script.callbacks.isNotEmpty()) {
            return MacroRunResult(
                MacroOutcome.FAILED, 0, log,
                MacroError.Denied("callback-registration", "untrusted source cannot register callbacks"),
            )
        }
        callbacks += script.callbacks
        var steps = 0
        for (command in script.commands) {
            steps++
            if (steps > settings.maxStepsPerRun) {
                return MacroRunResult(MacroOutcome.FAILED, settings.maxStepsPerRun, log, MacroError.BudgetExceeded)
            }
            when (command) {
                is MacroCommand.Print -> record(command.text)
                is MacroCommand.Wait -> actions.sleep((command.seconds * 1000f).toLong())
                MacroCommand.Stop -> return MacroRunResult(MacroOutcome.STOPPED, steps, log)
                else -> {
                    val error = runViewerCommand(command, source, actions, settings, enforcement)
                    if (error != null) return MacroRunResult(MacroOutcome.FAILED, steps, log, error)
                }
            }
        }
        return MacroRunResult(MacroOutcome.COMPLETED, steps, log)
    }

    /**
     * Fires the matching callbacks for one inbound [entry] (D59.7).
     * Outbound, SYSTEM, and history rows never fire — a macro must
     * not trigger itself, and history rows (U-54) are not new
     * arrivals. Each firing is its own mini-run with a fresh budget;
     * a failing callback is logged, never propagated (it must not
     * break the message pump).
     */
    suspend fun fire(
        entry: ChatEntry,
        actions: MacroActions,
        settings: MacroSettings,
        enforcement: MacroEnforcement = AllowAllMacroEnforcement,
    ) {
        if (entry.outgoing || entry.history || entry.kind == ChatKind.SYSTEM) return
        val kind = when (entry.kind) {
            ChatKind.LOCAL, ChatKind.OBJECT_IM -> MacroCallbackKind.CHAT
            ChatKind.IM -> MacroCallbackKind.IM
            ChatKind.SYSTEM -> return
        }
        for (cb in callbacks.toList()) {
            if (cb.kind != kind) continue
            if (cb.fromId != null && cb.fromId != entry.fromId) continue
            val result = execute(
                MacroScript(listOf(cb.command), emptyList()),
                cb.source, actions, settings, enforcement,
            )
            if (result.outcome == MacroOutcome.FAILED) {
                actions.log("macro callback failed (${result.error})")
            }
        }
    }

    /** Forgets all registered callbacks (logout). Runs are not cancelled here — the session scope owns them. */
    fun clear() {
        callbacks.clear()
    }

    /**
     * Runs one viewer command through the trust check (D59.3), the
     * enforcement gate (D59.2), and the action. Returns the error, or
     * null when the command ran clean.
     */
    private suspend fun runViewerCommand(
        command: MacroCommand,
        source: MacroSource,
        actions: MacroActions,
        settings: MacroSettings,
        enforcement: MacroEnforcement,
    ): MacroError? {
        val actionName = when (command) {
            is MacroCommand.Say -> when (command.chatType) { 0 -> "whisper"; 2 -> "shout"; else -> "say" }
            is MacroCommand.Im -> "im"
            is MacroCommand.Teleport -> "teleport"
            MacroCommand.Home -> "home"
            MacroCommand.Sit -> "sit"
            MacroCommand.Stand -> "stand"
            is MacroCommand.MoveItem -> "moveitem"
            else -> return null // Print / Wait / Stop never reach here.
        }
        if (!source.trusted && command !is MacroCommand.Say) {
            return MacroError.Denied(actionName, "untrusted source may only print and chat (D59.3)")
        }
        when (val decision = enforcement.check(actionName)) {
            is EnforcementDecision.Deny -> return MacroError.Denied(actionName, decision.reason)
            EnforcementDecision.Allow -> Unit
        }
        return try {
            when (command) {
                is MacroCommand.Say -> actions.say(command.text, command.chatType)
                is MacroCommand.Im -> actions.im(command.toId, command.text)
                is MacroCommand.Teleport -> actions.teleport(command.region, command.x, command.y, command.z)
                MacroCommand.Home -> actions.teleportHome()
                MacroCommand.Sit -> actions.sit()
                MacroCommand.Stand -> actions.stand()
                is MacroCommand.MoveItem -> actions.moveItem(command.itemId, command.folderId, command.newName)
                else -> Unit
            }
            null
        } catch (e: Exception) {
            MacroError.ActionFailed(actionName, e.message ?: e.toString())
        }
    }
}
