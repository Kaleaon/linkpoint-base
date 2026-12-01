package app.linkpoint.core.macro

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Kotlin-native macro DSL (U-59, design §14): the v1 grammar, the
 * watchdog, the trust model, the enforcement gate, and the callback
 * firing — all in common code, no sockets. The session-level wire
 * proof lives in the JVM MacroSessionTest.
 */
class MacroDslTest {

    private val friend = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val item = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val folder = Uuid.fromString("33333333-4444-5555-6666-777777777777")

    private class FakeActions : MacroActions {
        val calls = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        val logs = mutableListOf<String>()
        var failOn: String? = null
        private fun check(name: String) {
            if (failOn == name) throw IllegalStateException("boom in $name")
        }
        override suspend fun say(text: String, chatType: Int) {
            check("say"); calls += "say[$chatType] $text"
        }
        override suspend fun im(toId: Uuid, text: String) {
            check("im"); calls += "im[$toId] $text"
        }
        override suspend fun teleport(region: String, x: Float, y: Float, z: Float) {
            check("teleport"); calls += "teleport $region $x $y $z"
        }
        override suspend fun teleportHome() { check("home"); calls += "home" }
        override suspend fun sit() { check("sit"); calls += "sit" }
        override suspend fun stand() { check("stand"); calls += "stand" }
        override suspend fun moveItem(itemId: Uuid, folderId: Uuid, newName: String) {
            check("moveitem"); calls += "moveitem[$itemId->$folderId:$newName]"
        }
        override suspend fun sleep(ms: Long) { sleeps += ms }
        override fun log(text: String) { logs += text }
    }

    private class DenySay : MacroEnforcement {
        override fun check(action: String) =
            if (action == "say") EnforcementDecision.Deny("RLVa: no chat")
            else EnforcementDecision.Allow
    }

    private fun parsed(text: String, source: MacroSource = MacroSource.CONSOLE): MacroScript {
        val result = MacroParser.parse(text, source)
        assertIs<MacroParseResult.Parsed>(result, "expected parse success, got $result")
        return result.script
    }

    @Test
    fun parsesEveryCommand() {
        val script = parsed(
            """
            say "hello"
            whisper "quiet"
            shout "loud"
            im $friend "hi there"
            teleport "Some Region"
            teleport Other 1 2 3
            home
            sit
            stand
            moveitem $item $folder
            moveitem $item $folder "renamed"
            wait 2.5
            print "done"
            stop
            """.trimIndent(),
        )
        assertEquals(14, script.commands.size)
        assertEquals(MacroCommand.Say("hello", 1), script.commands[0])
        assertEquals(MacroCommand.Say("quiet", 0), script.commands[1])
        assertEquals(MacroCommand.Say("loud", 2), script.commands[2])
        assertEquals(MacroCommand.Im(friend, "hi there"), script.commands[3])
        assertEquals(MacroCommand.Teleport("Some Region"), script.commands[4])
        assertEquals(MacroCommand.Teleport("Other", 1f, 2f, 3f), script.commands[5])
        assertEquals(MacroCommand.Home, script.commands[6])
        assertEquals(MacroCommand.Sit, script.commands[7])
        assertEquals(MacroCommand.Stand, script.commands[8])
        assertEquals(MacroCommand.MoveItem(item, folder, ""), script.commands[9])
        assertEquals(MacroCommand.MoveItem(item, folder, "renamed"), script.commands[10])
        assertEquals(MacroCommand.Wait(2.5f), script.commands[11])
        assertEquals(MacroCommand.Print("done"), script.commands[12])
        assertEquals(MacroCommand.Stop, script.commands[13])
        assertTrue(script.callbacks.isEmpty())
    }

    @Test
    fun commentsAndBlankLinesAreIgnored() {
        val script = parsed("# hello\n\n   \n#another\nsay \"x\"\n")
        assertEquals(listOf(MacroCommand.Say("x", 1)), script.commands)
    }

    @Test
    fun quotedStringsSupportEscapes() {
        val script = parsed("say \"a \\\"b\\\" \\\\ c\"")
        assertEquals(MacroCommand.Say("a \"b\" \\ c", 1), script.commands[0])
    }

    @Test
    fun bareTokensWorkForSingleWords() {
        val script = parsed("say hello\nteleport Region\n")
        assertEquals(MacroCommand.Say("hello", 1), script.commands[0])
        assertEquals(MacroCommand.Teleport("Region"), script.commands[1])
    }

    @Test
    fun collectsEveryErrorWithLineNumbers() {
        val result = MacroParser.parse("say \"ok\"\nnope\nim not-a-uuid \"x\"\nwait 0\nsay \"unterminated\nteleport R 1 2\n")
        assertIs<MacroParseResult.Failed>(result)
        assertEquals(5, result.errors.size)
        assertIs<MacroError.UnknownCommand>(result.errors[0])
        assertEquals(2, (result.errors[0] as MacroError.UnknownCommand).line)
        assertEquals(3, (result.errors[1] as MacroError.ParseError).line)
        assertEquals(4, (result.errors[2] as MacroError.ParseError).line)
        assertEquals(5, (result.errors[3] as MacroError.ParseError).line)
        assertEquals(6, (result.errors[4] as MacroError.ParseError).line)
    }

    @Test
    fun parsesCallbacksWithOptionalFromFilter() {
        val script = parsed(
            """
            on chat say "pong"
            on im from $friend say "got your im"
            on chat from $friend whisper "only you"
            """.trimIndent(),
        )
        assertTrue(script.commands.isEmpty())
        assertEquals(3, script.callbacks.size)
        assertEquals(MacroCallback(MacroCallbackKind.CHAT, null, MacroCommand.Say("pong", 1), MacroSource.CONSOLE), script.callbacks[0])
        assertEquals(MacroCallback(MacroCallbackKind.IM, friend, MacroCommand.Say("got your im", 1), MacroSource.CONSOLE), script.callbacks[1])
        assertEquals(MacroCallback(MacroCallbackKind.CHAT, friend, MacroCommand.Say("only you", 0), MacroSource.CONSOLE), script.callbacks[2])
    }

    @Test
    fun callbackSourceIsStampedFromTheParseSource() {
        val script = parsed("on chat say \"pong\"", MacroSource.LOCAL_FILE)
        assertEquals(MacroSource.LOCAL_FILE, script.callbacks[0].source)
    }

    @Test
    fun nestedOnAndUnknownKindAreParseErrors() {
        val result = MacroParser.parse("on chat on chat say \"x\"\non teleport say \"x\"\n")
        assertIs<MacroParseResult.Failed>(result)
        assertEquals(2, result.errors.size)
    }

    @Test
    fun executesCommandsInOrder() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val result = engine.executeText(
            """
            print "start"
            say "hello"
            whisper "quiet"
            im $friend "hi"
            teleport "Some Region" 10 20 30
            home
            sit
            stand
            moveitem $item $folder "renamed"
            wait 1.5
            """.trimIndent(),
            MacroSource.CONSOLE, actions, MacroSettings.DEFAULT,
        )
        assertEquals(MacroOutcome.COMPLETED, result.outcome)
        assertEquals(10, result.stepsUsed)
        assertEquals(listOf("start"), result.log)
        assertEquals(
            listOf(
                "say[1] hello", "say[0] quiet", "im[$friend] hi",
                "teleport Some Region 10.0 20.0 30.0", "home", "sit", "stand",
                "moveitem[$item->$folder:renamed]",
            ),
            actions.calls,
        )
        assertEquals(listOf(1500L), actions.sleeps)
        assertNull(result.error)
    }

    @Test
    fun stopHaltsTheRun() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val result = engine.executeText("say \"one\"\nstop\nsay \"two\"", MacroSource.CONSOLE, actions, MacroSettings.DEFAULT)
        assertEquals(MacroOutcome.STOPPED, result.outcome)
        assertEquals(2, result.stepsUsed)
        assertEquals(listOf("say[1] one"), actions.calls)
    }

    @Test
    fun budgetExhaustionStopsTheRun() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val settings = MacroSettings.DEFAULT.copy(maxStepsPerRun = 3)
        val result = engine.executeText(
            "print \"a\"\nprint \"b\"\nprint \"c\"\nprint \"d\"\nprint \"e\"",
            MacroSource.CONSOLE, actions, settings,
        )
        assertEquals(MacroOutcome.FAILED, result.outcome)
        assertEquals(MacroError.BudgetExceeded, result.error)
        assertEquals(3, result.stepsUsed)
        assertEquals(listOf("a", "b", "c"), result.log)
    }

    @Test
    fun lslChannelIsOffByDefault() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val result = engine.executeText("say \"hi\"", MacroSource.LSL, actions, MacroSettings.DEFAULT)
        assertEquals(MacroOutcome.FAILED, result.outcome)
        assertEquals(MacroError.Denied("lsl", "LSL commands are not accepted (acceptLslCommands is off)"), result.error)
        assertTrue(actions.calls.isEmpty())
    }

    @Test
    fun unsafeSourceMayOnlyPrintAndChat() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val settings = MacroSettings.DEFAULT.copy(acceptLslCommands = true)
        val ok = engine.executeText("print \"p\"\nsay \"hi\"\nwhisper \"q\"", MacroSource.LSL, actions, settings)
        assertEquals(MacroOutcome.COMPLETED, ok.outcome)
        assertEquals(listOf("say[1] hi", "say[0] q"), actions.calls)
        val denied = engine.executeText("teleport \"Somewhere\"", MacroSource.LSL, actions, settings)
        assertEquals(MacroOutcome.FAILED, denied.outcome)
        assertIs<MacroError.Denied>(denied.error)
        assertEquals("teleport", (denied.error as MacroError.Denied).action)
    }

    @Test
    fun unsafeSourceCannotRegisterCallbacks() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val settings = MacroSettings.DEFAULT.copy(acceptLslCommands = true)
        val result = engine.executeText("on chat say \"pong\"", MacroSource.LSL, actions, settings)
        assertEquals(MacroOutcome.FAILED, result.outcome)
        assertIs<MacroError.Denied>(result.error)
        assertTrue(engine.registeredCallbacks.isEmpty())
    }

    @Test
    fun enforcementGateDeniesAndStopsTheRun() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val result = engine.executeText(
            "print \"before\"\nsay \"blocked\"\nprint \"after\"",
            MacroSource.CONSOLE, actions, MacroSettings.DEFAULT, DenySay(),
        )
        assertEquals(MacroOutcome.FAILED, result.outcome)
        assertEquals(MacroError.Denied("say", "RLVa: no chat"), result.error)
        assertEquals(listOf("before"), result.log)
        assertTrue(actions.calls.isEmpty())
    }

    @Test
    fun actionFailureIsReportedNotThrown() = runTest {
        val actions = FakeActions().also { it.failOn = "say" }
        val engine = MacroEngine()
        val result = engine.executeText("say \"boom\"", MacroSource.CONSOLE, actions, MacroSettings.DEFAULT)
        assertEquals(MacroOutcome.FAILED, result.outcome)
        assertEquals(MacroError.ActionFailed("say", "boom in say"), result.error)
    }

    @Test
    fun callbacksFireOnMatchingInboundChatOnly() = runTest {
        val actions = FakeActions()
        val engine = MacroEngine()
        val settings = MacroSettings.DEFAULT
        val reg = engine.executeText(
            "on chat say \"pong\"\non im from $friend say \"got it\"\non chat from $friend whisper \"only you\"",
            MacroSource.CONSOLE, actions, settings,
        )
        assertEquals(MacroOutcome.COMPLETED, reg.outcome)
        assertEquals(3, engine.registeredCallbacks.size)

        val stranger = Uuid.fromString("44444444-5555-6666-7777-888888888888")
        fun entry(kind: ChatKind, from: Uuid?, outgoing: Boolean = false, history: Boolean = false) =
            ChatEntry(1, kind, from, "Someone", "hello", 1, null, outgoing, 0L, offline = false, history = history)

        engine.fire(entry(ChatKind.LOCAL, stranger), actions, settings)
        assertEquals(listOf("say[1] pong"), actions.calls)
        engine.fire(entry(ChatKind.LOCAL, friend), actions, settings)
        assertEquals(listOf("say[1] pong", "say[1] pong", "say[0] only you"), actions.calls)
        engine.fire(entry(ChatKind.IM, friend), actions, settings)
        assertEquals(listOf("say[1] pong", "say[1] pong", "say[0] only you", "say[1] got it"), actions.calls)
        // Outgoing, SYSTEM, and history rows never fire.
        engine.fire(entry(ChatKind.LOCAL, stranger, outgoing = true), actions, settings)
        engine.fire(entry(ChatKind.SYSTEM, stranger), actions, settings)
        engine.fire(entry(ChatKind.LOCAL, stranger, history = true), actions, settings)
        assertEquals(4, actions.calls.size)
        engine.clear()
        assertTrue(engine.registeredCallbacks.isEmpty())
    }

    @Test
    fun settingsDefaultsAndFileRoundTrip() {
        val defaults = MacroSettings.DEFAULT
        assertEquals("automation.macro", defaults.automationScriptName)
        assertEquals("/lua", defaults.commandPrefix)
        assertFalse(defaults.acceptLslCommands)
        assertEquals("/lua", defaults.lslCommandPrefix)
        assertEquals(1000, defaults.maxStepsPerRun)

        val custom = MacroSettings("mine.macro", "/m", true, "/pw", 50)
        val reparsed = MacroSettings.parse(custom.serialize())
        assertEquals(custom, reparsed)
    }

    @Test
    fun settingsParseFailsSafe() {
        val parsed = MacroSettings.parse(
            """
            # linkpoint-macro-settings v1
            automation_script=
            command_prefix=/x
            accept_lsl_commands=maybe
            lsl_command_prefix=
            max_steps_per_run=banana
            unknown_key=zzz
            """.trimIndent(),
        )
        assertEquals("automation.macro", parsed.automationScriptName)
        assertEquals("/x", parsed.commandPrefix)
        assertFalse(parsed.acceptLslCommands)
        assertEquals("/lua", parsed.lslCommandPrefix)
        assertEquals(1000, parsed.maxStepsPerRun)
        assertEquals(1, MacroSettings.parse("max_steps_per_run=0").maxStepsPerRun)
        assertEquals(100_000, MacroSettings.parse("max_steps_per_run=999999999").maxStepsPerRun)
    }
}
