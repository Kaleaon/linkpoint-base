package app.linkpoint.core.net

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A scripted [UdpSocket] for commonTest (WORK-QUEUE item 2, step 1).
 * It proves the contract shape — connect exposes the resolved peer and
 * a local port, send/receive/timeout/close behave as the interface
 * promises — without touching a real socket. Live-socket tests cannot
 * run in the sandbox (standing rule); they run on an unrestricted
 * machine. The JVM actual is exercised by the jvmTest session suite
 * once Circuit takes the injected socket (step 2).
 */
class FakeUdpSocket : UdpSocket {

    override var localPort: Int = -1
        private set
    override var remoteHost: String = ""
        private set
    override var remotePort: Int = -1
        private set

    var closed: Boolean = false
        private set

    /** When true, the next [send] fails and records nothing. */
    var failNextSend: Boolean = false

    /** Bytes handed to [send], in order. */
    val sent = ArrayList<ByteArray>()

    private val queued = ArrayDeque<Triple<ByteArray, String, Int>>()

    /** Queue a datagram for the next [receive]: bytes + sender. */
    fun enqueueDatagram(bytes: ByteArray, senderHost: String, senderPort: Int) {
        queued.addLast(Triple(bytes, senderHost, senderPort))
    }

    override fun connect(host: String, port: Int) {
        check(!closed) { "connect on a closed socket" }
        // The fake resolves literally: tests connect with IP literals,
        // so resolved == typed. The resolved-peer subtlety (design
        // point 1) is a property of the platform actuals, not the fake.
        remoteHost = host
        remotePort = port
        localPort = 54321
    }

    override fun send(bytes: ByteArray): Boolean {
        if (closed) return false
        if (failNextSend) {
            failNextSend = false
            return false
        }
        sent.add(bytes.copyOf())
        return true
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        if (closed) return null
        val next = queued.removeFirstOrNull() ?: return null
        val (bytes, senderHost, senderPort) = next
        bytes.copyInto(buffer, endIndex = minOf(bytes.size, buffer.size))
        return ReceivedDatagram(minOf(bytes.size, buffer.size), senderHost, senderPort)
    }

    override fun close() {
        closed = true
    }
}

/**
 * Contract tests for [UdpSocket], driven through [FakeUdpSocket].
 * Every behaviour asserted here is a promise the JVM, POSIX and
 * WinSock actuals must all keep (docs/UDP-SEAM-DESIGN.md).
 */
class UdpSocketContractTest {

    @Test
    fun unconnectedSocketReportsEmptyPeer() {
        val socket = FakeUdpSocket()
        assertEquals(-1, socket.localPort)
        assertEquals("", socket.remoteHost)
        assertEquals(-1, socket.remotePort)
        assertFalse(socket.closed)
    }

    @Test
    fun connectExposesResolvedPeerAndLocalPort() {
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        assertEquals("127.0.0.1", socket.remoteHost)
        assertEquals(9000, socket.remotePort)
        assertTrue(socket.localPort > 0, "local port assigned after connect")
    }

    @Test
    fun sendRecordsBytesAndReturnsTrue() {
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        val bytes = byteArrayOf(1, 2, 3, 4)
        assertTrue(socket.send(bytes))
        assertEquals(1, socket.sent.size)
        assertContentEquals(bytes, socket.sent[0])
    }

    @Test
    fun sendReturnsFalseWhenScriptedToFail() {
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        socket.failNextSend = true
        assertFalse(socket.send(byteArrayOf(9)))
        assertTrue(socket.sent.isEmpty(), "failed send records nothing")
        // The failure is one-shot: the next send succeeds.
        assertTrue(socket.send(byteArrayOf(9)))
        assertEquals(1, socket.sent.size)
    }

    @Test
    fun receiveReturnsQueuedDatagramWithSender() {
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        val payload = byteArrayOf(10, 20, 30)
        socket.enqueueDatagram(payload, "127.0.0.1", 9000)
        val buffer = ByteArray(2048)
        val datagram = socket.receive(buffer)
        assertTrue(datagram != null)
        assertEquals(3, datagram.length)
        assertEquals("127.0.0.1", datagram.senderHost)
        assertEquals(9000, datagram.senderPort)
        assertContentEquals(payload, buffer.copyOfRange(0, datagram.length))
    }

    @Test
    fun receiveReturnsNullWhenNothingQueued() {
        // Timeout semantics: no datagram waiting -> null, loop continues.
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        assertNull(socket.receive(ByteArray(2048)))
    }

    @Test
    fun receivedDatagramCarriesSenderForSourceFilter() {
        // Circuit's source filter needs exactly these two fields; a
        // datagram from any other sender must be distinguishable.
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        socket.enqueueDatagram(byteArrayOf(1), "203.0.113.7", 9000)
        val datagram = socket.receive(ByteArray(2048))
        assertTrue(datagram != null)
        assertFalse(datagram.senderHost == socket.remoteHost)
        assertEquals("203.0.113.7", datagram.senderHost)
    }

    @Test
    fun closedSocketRefusesSendAndReceive() {
        val socket = FakeUdpSocket()
        socket.connect("127.0.0.1", 9000)
        socket.close()
        assertTrue(socket.closed)
        assertFalse(socket.send(byteArrayOf(1)))
        assertNull(socket.receive(ByteArray(2048)))
    }
}
