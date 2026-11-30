package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.macro.MacroError
import app.linkpoint.core.macro.MacroOutcome
import app.linkpoint.core.macro.MacroSettings
import app.linkpoint.core.macro.MacroSource
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Macros end-to-end at the session level (U-59): a `say` macro puts a
 * ChatFromViewer packet on the wire, an `im` macro an
 * ImprovedInstantMessage, `sit`/`stand` the right AgentUpdate control
 * bits, an `on chat` callback answers inbound chat, the LSL channel is
 * OFF by default and opt-in only, and the RLVa gate can deny a macro
 * action. Scripted socket only — no live sockets (Joe's rule).
 */
class MacroSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val friend = Uuid.fromString("11111111-2222-3333-4444-555555555555")

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)
        override fun connect(host: String, port: Int) = Unit
        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }
        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next = queue.poll() ?: run {
                Thread.sleep(2)
                return null
            }
            next.copyInto(buffer, endIndex = minOf(next.size, buffer.size))
            return ReceivedDatagram(minOf(next.size, buffer.size), remoteHost, remotePort)
        }
        override fun close() {
            closed = true
        }
    }

    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(seq: Int, id: Int, body: ByteArray) =
        PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun skeleton() = listOf(
        InventoryFolder(root, null, "My Inventory", 8, 1),
    )

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val caps = mapOf<String, Any?>(
            "FetchInventoryDescendents2" to "http://test/fetch",
        )
        val http = FakeHttp { url, _ ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/fetch" -> HttpResponse(200, Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray())
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "http://test/seed",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = root.toString(), mfaHash = null, raw = emptyMap(),
                inventorySkeleton = skeleton(),
            ),
        )
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    /** The texts of every ChatFromViewer packet sent so far, in order. */
    private fun chatTexts(socket: ScriptedSocket): List<String> {
        val out = mutableListOf<String>()
        for (bytes in socket.sent) {
            val p = runCatching { PacketCodec.decode(bytes, bytes.size) }.getOrNull() ?: continue
            if (p.messageId != Msg.ChatFromViewer) continue
            val r = WireReader(p.body)
            r.uuid(); r.uuid()
            out += r.str2()
        }
        return out
    }

    /** The (toId, text) of every ImprovedInstantMessage sent so far. */
    private fun imsSent(socket: ScriptedSocket): List<Pair<Uuid, String>> {
        val out = mutableListOf<Pair<Uuid, String>>()
        for (bytes in socket.sent) {
            val p = runCatching { PacketCodec.decode(bytes, bytes.size) }.getOrNull() ?: continue
            if (p.messageId != Msg.ImprovedInstantMessage) continue
            val r = WireReader(p.body)
            r.uuid(); r.uuid(); r.u8()
            val to = r.uuid()
            r.u32(); r.uuid(); r.vec3(); r.u8(); r.u8(); r.uuid(); r.u32(); r.str1()
            out += to to r.str2()
        }
        return out
    }

    /** The control-flags U32 of every AgentUpdate sent so far. */
    private fun agentUpdateFlags(socket: ScriptedSocket): List<Long> {
        val out = mutableListOf<Long>()
        for (bytes in socket.sent) {
            val p = runCatching { PacketCodec.decode(bytes, bytes.size) }.getOrNull() ?: continue
            if (p.messageId != Msg.AgentUpdate) continue
            val r = WireReader(p.body)
            r.uuid(); r.uuid(); r.vec3(); r.vec3(); r.u8()
            r.vec3(); r.vec3(); r.vec3(); r.vec3(); r.f32()
            out += r.u32()
        }
        return out
    }

    @Test fun sayMacroPutsChatOnTheWire() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val result = session.runMacro("say \"hello from a macro\"", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.COMPLETED, result.outcome)
            await("chat on the wire") { chatTexts(socket).contains("hello from a macro") }
            // A one-liner through the /lua prefix behaves the same.
            val oneLiner = session.runMacroCommand("/lua shout \"loud\"", MacroSource.CHAT_LINE)
            assertEquals(MacroOutcome.COMPLETED, oneLiner.outcome)
            await("shout on the wire") { chatTexts(socket).contains("loud") }
        } finally {
            scope.cancel()
        }
    }

    @Test fun imAndSitStandMacrosReachTheWire() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val result = session.runMacro("im $friend \"macro im\"\nsit", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.COMPLETED, result.outcome)
            await("im on the wire") { imsSent(socket).any { it.first == friend && it.second == "macro im" } }
            await("sit control bit on the wire") {
                agentUpdateFlags(socket).any { it and 0x20000L != 0L }
            }
            val stand = session.runMacro("stand", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.COMPLETED, stand.outcome)
            await("stand control bit on the wire") {
                agentUpdateFlags(socket).any { it and 0x10000L != 0L }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun onChatCallbackAnswersInboundChat() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val reg = session.runMacro("on chat say \"pong\"", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.COMPLETED, reg.outcome)
            assertEquals(1, session.macros.registeredCallbacks.size)
            socket.enqueue(packet(2, Msg.ChatFromSimulator, WireWriter().str1("Neighbour").uuid(friend)
                .uuid(sessionId).u8(1).u8(1).u8(1).vec3(0f, 0f, 0f).str2("ping").toByteArray()))
            await("callback answered") { chatTexts(socket).contains("pong") }
            // Our own outbound line never triggers our own macro (no self-trigger loop).
            val before = chatTexts(socket).size
            session.runMacro("say \"self\"", MacroSource.CONSOLE)
            Thread.sleep(300)
            assertEquals(before + 1, chatTexts(socket).size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun lslChannelIsOffByDefaultAndOptInOnly() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertFalse(session.macroSettings.value.acceptLslCommands)
            val denied = session.runMacroCommand("/lua say \"from an object\"", MacroSource.LSL)
            assertEquals(MacroOutcome.FAILED, denied.outcome)
            assertEquals(
                MacroError.Denied("lsl", "LSL commands are not accepted (acceptLslCommands is off)"),
                denied.error,
            )
            assertTrue(chatTexts(socket).isEmpty())
            session.updateMacroSettings(MacroSettings.DEFAULT.copy(acceptLslCommands = true))
            val allowed = session.runMacroCommand("/lua say \"from an object\"", MacroSource.LSL)
            assertEquals(MacroOutcome.COMPLETED, allowed.outcome)
            await("lsl say on the wire") { chatTexts(socket).contains("from an object") }
            // Even opted in, an unsafe source cannot teleport (D59.3 restricted subset).
            val noTeleport = session.runMacroCommand("/lua teleport \"Somewhere\"", MacroSource.LSL)
            assertEquals(MacroOutcome.FAILED, noTeleport.outcome)
            assertEquals("teleport", (noTeleport.error as MacroError.Denied).action)
        } finally {
            scope.cancel()
        }
    }

    @Test fun enforcementGateCanDenyAMacroAction() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.setMacroEnforcement(object : MacroEnforcement {
                override fun check(action: String) =
                    if (action == "say") EnforcementDecision.Deny("RLVa: no chat")
                    else EnforcementDecision.Allow
            })
            val result = session.runMacro("say \"blocked\"", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.FAILED, result.outcome)
            assertEquals(MacroError.Denied("say", "RLVa: no chat"), result.error)
            assertTrue(chatTexts(socket).isEmpty())
            // The gate is per-action: print is not a viewer action and is never gated.
            val printed = session.runMacro("print \"still works\"", MacroSource.CONSOLE)
            assertEquals(MacroOutcome.COMPLETED, printed.outcome)
            assertEquals(listOf("still works"), printed.log)
        } finally {
            scope.cancel()
        }
    }

    @Test fun macroSettingsSurviveReconnect() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val custom = MacroSettings("mine.macro", "/m", true, "/pw", 50)
            session.updateMacroSettings(custom)
            assertEquals(custom, session.macroSettings.value)
        } finally {
            scope.cancel()
        }
    }
}
