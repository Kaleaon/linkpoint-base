package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.Buddy
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Packet
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertTrue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared JVM test harness for [ViewerSession] tests: scripted UDP socket,
 * polling wait helper, packet codecs, and session/connect wiring.
 */
internal class ScriptedSocket(
    private val pollSleepMs: Long = 2L,
    override val localPort: Int = 54321,
) : UdpSocket {
    override val remoteHost = "127.0.0.1"
    override val remotePort = 9000
    val sent = CopyOnWriteArrayList<ByteArray>()
    private val queue = ConcurrentLinkedQueue<ByteArray>()

    @Volatile
    private var closed = false

    fun enqueue(bytes: ByteArray) = queue.add(bytes)

    override fun connect(
        host: String,
        port: Int,
    ) = Unit

    override fun send(bytes: ByteArray): Boolean {
        if (closed) return false
        sent.add(bytes.copyOf())
        return true
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        if (closed) return null
        val next = queue.poll()
        return if (next == null) {
            Thread.sleep(pollSleepMs)
            null
        } else {
            val length = minOf(next.size, buffer.size)
            next.copyInto(buffer, endIndex = length)
            ReceivedDatagram(length, remoteHost, remotePort)
        }
    }

    override fun close() {
        closed = true
    }
}

internal fun await(
    what: String,
    timeoutMs: Long = 10_000L,
    pollMs: Long = 10L,
    cond: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
        Thread.sleep(pollMs)
    }
}

internal fun packet(
    seq: Int,
    id: Int,
    body: ByteArray,
): ByteArray = PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

internal fun sentPackets(
    socket: ScriptedSocket,
    id: Int,
): List<Packet> = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

internal fun useCachedMuteListPacket(agent: Uuid): (Int) -> ByteArray =
    { seq -> packet(seq, Msg.UseCachedMuteList, WireWriter().uuid(agent).toByteArray()) }

internal data class SessionOptions(
    val clock: () -> Long = { System.currentTimeMillis() },
    val complexityDebounceMs: Long = 250L,
    val complexityMaxWaitMs: Long = 1_000L,
)

internal class SessionHarness<H : Http>(
    val session: ViewerSession,
    val socket: ScriptedSocket,
    val http: H,
)

internal fun newSession(
    scope: CoroutineScope,
    socket: ScriptedSocket,
    http: Http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
    options: SessionOptions = SessionOptions(),
): ViewerSession {
    val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
    return ViewerSession(
        http = http,
        scope = scope,
        circuitFactory = { _, _, _ -> circuit },
        clock = options.clock,
        complexityDebounceMs = options.complexityDebounceMs,
        complexityMaxWaitMs = options.complexityMaxWaitMs,
    )
}

internal data class ConnectOptions(
    val seedCapability: String = "",
    val inventoryRootId: Uuid? = null,
    val inventorySkeleton: List<InventoryFolder> = emptyList(),
    val buddies: List<Buddy> = emptyList(),
    val firstLogin: Boolean? = null,
    val preConnectPackets: List<(Int) -> ByteArray> = emptyList(),
)

internal suspend fun connect(
    session: ViewerSession,
    socket: ScriptedSocket,
    agent: Uuid,
    sessionId: Uuid,
    options: ConnectOptions = ConnectOptions(),
): Int {
    var seq = 0
    socket.enqueue(
        packet(
            ++seq,
            Msg.AgentMovementComplete,
            WireWriter()
                .uuid(agent)
                .uuid(sessionId)
                .vec3(128f, 128f, 30f)
                .vec3(0f, 1f, 0f)
                .u64(0L)
                .toByteArray(),
        ),
    )
    for (buildPacket in options.preConnectPackets) {
        socket.enqueue(buildPacket(++seq))
    }
    session.connect(
        LoginResult(
            agentId = agent.toString(),
            sessionId = sessionId.toString(),
            secureSessionId = sessionId.toString(),
            circuitCode = 4242,
            simIp = "127.0.0.1",
            simPort = 9000,
            seedCapability = options.seedCapability,
            firstName = "Linkpoint",
            lastName = "Tester",
            regionX = 0,
            regionY = 0,
            message = "",
            buddies = options.buddies,
            inventoryRootId = options.inventoryRootId?.toString(),
            mfaHash = null,
            firstLogin = options.firstLogin,
            raw = emptyMap(),
            inventorySkeleton = options.inventorySkeleton,
        ),
    )
    return seq
}
