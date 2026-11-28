package app.linkpoint.core.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A raw received message, before it is decoded into an [Incoming]. */
class Received(val id: Int, val body: ByteArray)

/**
 * One UDP circuit to a simulator: sequence numbers, reliable delivery (acks and resends), ping
 * replies and duplicate suppression. Decoding of the messages themselves is left to the caller.
 *
 * The socket is injected (seam #2): [Circuit.to] builds it via [createUdpSocket] + connect, so
 * the transport stays swappable per platform while all reliability logic lives here. [remote] is
 * the resolved peer endpoint, kept for the source filter's peer identity and for callers that
 * compare circuits by endpoint (ViewerSession's child-circuit dedup).
 */
class Circuit(
    private val scope: CoroutineScope,
    val remote: InetSocketAddress,
    private val socket: UdpSocket,
    private val resendIntervalMs: Long = 1_000,
    private val maxResends: Int = 5,
    private val ackIntervalMs: Long = 200,
) {
    private val sequence = AtomicInteger(0)
    private class Pending(var bytes: ByteArray, var sentAt: Long, var tries: Int, val id: Int)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val toAck = java.util.Collections.synchronizedList(ArrayList<Int>())
    private val seen = LinkedHashSet<Int>()
    private val jobs = ArrayList<Job>()
    @Volatile private var closed = false
    @Volatile var lastReceivedAt: Long = System.currentTimeMillis(); private set

    private val _messages = MutableSharedFlow<Received>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<Received> = _messages

    /** Reliable messages that never got an ack after all resends (their message numbers). */
    private val _lost = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val lost: SharedFlow<Int> = _lost

    val localPort: Int get() = socket.localPort

    fun start() {
        jobs += scope.launch(Dispatchers.IO) { receiveLoop() }
        jobs += scope.launch(Dispatchers.IO) { maintenanceLoop() }
    }

    fun send(msg: Outgoing) {
        if (closed) return
        val seq = sequence.incrementAndGet()
        val flags = if (msg.reliable) PacketFlags.RELIABLE else 0
        val bytes = PacketCodec.encode(seq, flags, msg.id, msg.body)
        if (msg.reliable) pending[seq] = Pending(bytes, System.currentTimeMillis(), 0, msg.id)
        transmit(bytes)
    }

    private fun transmit(bytes: ByteArray) {
        // Send failure is ignored here; the resend logic covers reliable messages.
        socket.send(bytes)
    }

    private fun receiveLoop() {
        val buf = ByteArray(2048)
        while (!closed) {
            // Null on timeout or error — the loop continues unless closed.
            val r = socket.receive(buf) ?: continue
            // Only accept datagrams from the simulator this circuit talks to, compared
            // against the *resolved* peer the socket is connected to (never the typed
            // host string — a hostname resolves to an IP literal on the wire).
            if (r.senderHost != socket.remoteHost || r.senderPort != socket.remotePort) continue
            lastReceivedAt = System.currentTimeMillis()
            val packet = try { PacketCodec.decode(buf, r.length) } catch (_: IllegalArgumentException) { continue }
            handle(packet)
        }
    }

    private fun handle(p: Packet) {
        for (a in p.acks) pending.remove(a)
        if (p.reliable) {
            toAck.add(p.sequence)
            // Duplicate suppression: a resent packet is acked again but delivered once.
            val fresh = synchronized(seen) {
                val added = seen.add(p.sequence)
                if (seen.size > 2048) seen.remove(seen.first())
                added
            }
            if (!fresh) return
        }
        when (p.messageId) {
            Msg.PacketAck -> {
                val r = WireReader(p.body)
                try { repeat(r.u8()) { pending.remove(r.u32().toInt()) } } catch (_: IllegalArgumentException) { /* truncated ack list */ }
            }
            Msg.StartPingCheck -> if (p.body.isNotEmpty()) send(Messages.completePingCheck(p.body[0].toInt() and 0xFF))
            else -> _messages.tryEmit(Received(p.messageId, p.body))
        }
    }

    private suspend fun maintenanceLoop() {
        var sinceResend = 0L
        while (scope.isActive && !closed) {
            delay(ackIntervalMs)
            flushAcks()
            sinceResend += ackIntervalMs
            if (sinceResend >= resendIntervalMs / 2) { sinceResend = 0; resend() }
        }
    }

    private fun flushAcks() {
        val batch: List<Int> = synchronized(toAck) { val c = ArrayList(toAck); toAck.clear(); c }
        for (chunk in batch.chunked(255)) send(Messages.packetAck(chunk))
    }

    private fun resend() {
        val now = System.currentTimeMillis()
        for ((seq, p) in pending) {
            if (now - p.sentAt < resendIntervalMs) continue
            if (p.tries >= maxResends) { pending.remove(seq); _lost.tryEmit(p.id); continue }
            p.tries++; p.sentAt = now
            p.bytes[0] = (p.bytes[0].toInt() or PacketFlags.RESENT).toByte()
            transmit(p.bytes)
        }
    }

    fun close() {
        closed = true
        jobs.forEach { it.cancel() }
        socket.close()
    }

    companion object {
        /**
         * Build a circuit to [host]:[port]. Resolves the host once and connects the socket
         * to the resolved literal, so the socket's peer and [remote] can never disagree
         * (and the send path never resolves again).
         */
        fun to(
            scope: CoroutineScope,
            host: String,
            port: Int,
            resendIntervalMs: Long = 1_000,
            maxResends: Int = 5,
            ackIntervalMs: Long = 200,
        ): Circuit {
            val address = InetAddress.getByName(host)
            val socket = createUdpSocket()
            socket.connect(address.hostAddress, port)
            return Circuit(scope, InetSocketAddress(address, port), socket, resendIntervalMs, maxResends, ackIntervalMs)
        }
    }
}
