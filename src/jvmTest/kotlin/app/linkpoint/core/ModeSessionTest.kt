package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mode.ViewerMode
import app.linkpoint.core.mode.ViewerModeState
import app.linkpoint.core.model.ConnectionState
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-56 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): the active mode's draw distance flows through the
 * `agentUpdate` far value (Simplified 64 m, Extended 128 m); a mode flip
 * re-sends an AgentUpdate with the new far at once; the first-run flag
 * clears on the first successful login while the mode survives; the
 * login response's `first_login` is surfaced separately from install
 * first-run; the per-account file round-trips through the session verbs.
 */
class ModeSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)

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
        val deadline = System.currentTimeMillis() + 30_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(seq: Int, id: Int, body: ByteArray) =
        PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    /** The seed answers caps; everything else is an empty 200. No history, game-control or other caps are offered. */
    private fun capHttp(): FakeHttp = FakeHttp { url, body ->
        when (url) {
            "http://seed" -> HttpResponse(
                200,
                Llsd.toXml(mapOf("EventQueueGet" to "http://eq")).encodeToByteArray(),
            )
            else -> HttpResponse(200, ByteArray(0))
        }
    }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket, seed: String, seq: Int, firstLogin: Boolean? = null): Int {
        var s = seq
        socket.enqueue(
            packet(++s, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        socket.enqueue(
            packet(++s, Msg.UseCachedMuteList, WireWriter().uuid(agent).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = seed,
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = null, mfaHash = null, firstLogin = firstLogin, raw = emptyMap(),
            ),
        )
        return s
    }

    private data class AgentUpdateSeen(val far: Float, val controlFlags: Long)

    private fun decodeSent(socket: ScriptedSocket): List<AgentUpdateSeen> {
        val updates = mutableListOf<AgentUpdateSeen>()
        for (raw in socket.sent) {
            val p = try {
                PacketCodec.decode(raw)
            } catch (e: Exception) {
                continue
            }
            if (p.messageId != Msg.AgentUpdate) continue
            val r = WireReader(p.body)
            r.uuid(); r.uuid()
            r.vec3() // body rotation
            r.vec3() // head rotation
            r.u8() // state
            r.vec3() // camera centre
            r.vec3(); r.vec3(); r.vec3() // camera axes
            val far = r.f32()
            val flags = r.u32()
            updates += AgentUpdateSeen(far, flags)
        }
        return updates
    }

    private fun runSession(firstLogin: Boolean? = null, beforeConnect: (ViewerSession) -> Unit = {}, block: (ViewerSession, ScriptedSocket) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val http = capHttp()
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        beforeConnect(session)
        connect(session, socket, "http://seed", 0, firstLogin)
        await("connected") { session.state.value == ConnectionState.CONNECTED }
        try {
            block(session, socket)
        } finally {
            scope.cancel()
        }
    }

    @Test fun freshInstallSendsSimplifiedFarAndFlipRestoresExtendedFar() = runSession {
        session, socket ->
        // Fresh install: Simplified, first run pending — the loop's first
        // AgentUpdate already carries the 64 m far.
        await("simplified far sent") { decodeSent(socket).any { it.far == 64f } }
        assertEquals(ViewerMode.Simplified, session.viewerMode.value.mode)
        // First successful login cleared the first-run flag; the mode stayed.
        assertFalse(session.viewerMode.value.firstRun)

        socket.sent.clear()
        session.setViewerMode(ViewerMode.Extended)
        await("extended far sent") { decodeSent(socket).any { it.far == 128f } }
        assertEquals(ViewerMode.Extended, session.viewerMode.value.mode)
        assertFalse(session.viewerMode.value.firstRun)

        socket.sent.clear()
        session.setViewerMode(ViewerMode.Simplified)
        await("simplified far sent again") { decodeSent(socket).any { it.far == 64f } }
    }

    @Test fun loadedExtendedModeSurvivesLoginAndFirstRunClears() = runSession(
        beforeConnect = { session ->
            // Load the stored preference BEFORE login, as the shell does.
            session.loadViewerMode("mode=extended\nfirst_run=true\n")
            assertEquals(ViewerMode.Extended, session.viewerMode.value.mode)
            assertTrue(session.viewerMode.value.firstRun)
        },
    ) { session, socket ->
        await("extended far sent") { decodeSent(socket).any { it.far == 128f } }
        // First successful login cleared the first-run flag; the mode survived it.
        assertFalse(session.viewerMode.value.firstRun)
        assertEquals(ViewerMode.Extended, session.viewerMode.value.mode)
    }

    @Test fun loginFirstLoginIsSurfacedSeparatelyFromFirstRun() = runSession(firstLogin = true) {
        session, _ ->
        assertEquals(true, session.loginFirstLogin.value)
        // Install first-run cleared on login; the grid's first_login flag
        // is a different fact and does not touch the mode.
        assertFalse(session.viewerMode.value.firstRun)
        assertEquals(ViewerMode.Simplified, session.viewerMode.value.mode)
    }

    @Test fun loginWithoutFirstLoginFlagSurfacesNull() = runSession(firstLogin = null) {
        session, _ ->
        assertNull(session.loginFirstLogin.value)
        assertFalse(session.viewerMode.value.firstRun)
    }

    @Test fun modeTextRoundTripsThroughTheSessionVerbs() = runSession {
        session, _ ->
        // Fresh-install load AFTER login re-applies the fresh state
        // (Simplified, first run pending) — the verb does not know the
        // login already happened; connect-time clearing already ran.
        session.loadViewerMode(null)
        assertEquals(ViewerMode.Simplified, session.viewerMode.value.mode)
        assertTrue(session.viewerMode.value.firstRun)
        val text = session.viewerModeText()
        assertTrue(text.contains("mode=simplified"))
        assertTrue(text.contains("first_run=true"))
        session.loadViewerMode(text)
        assertEquals(ViewerModeState(ViewerMode.Simplified, true), session.viewerMode.value)
        // A corrupt stored file fails open to Extended (D56.2).
        session.loadViewerMode("mode=bogus\nfirst_run=nope\n")
        assertEquals(ViewerMode.Extended, session.viewerMode.value.mode)
        assertTrue(session.viewerMode.value.firstRun)
    }
}
