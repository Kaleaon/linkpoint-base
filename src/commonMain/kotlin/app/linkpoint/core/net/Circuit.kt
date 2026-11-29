package app.linkpoint.core.net
import kotlin.concurrent.Volatile

import app.linkpoint.core.concurrent.SynchronizedMap
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
// Dispatchers.IO is an internal member on Native — the public
// spelling is this extension property (it compiles on JVM too;
// HTTP seam steps 5–7, 2026-11-28).
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock

/** A raw received message, before it is decoded into an [Incoming]. */
class Received(val id: Int, val body: ByteArray)

/** A resolved peer endpoint: the host literal the socket connected to, and its port. */
data class Endpoint(val host: String, val port: Int)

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
    val remote: Endpoint,
    private val socket: UdpSocket,
    private val resendIntervalMs: Long = 1_000,
    private val maxResends: Int = 5,
    private val ackIntervalMs: Long = 200,
) {
    private val sequence = atomic(0)
    private class Pending(var bytes: ByteArray, var sentAt: Long, var tries: Int, val id: Int)
    private val pending = SynchronizedMap<Int, Pending>()
    private val toAck = ArrayList<Int>()
    private val toAckLock = SynchronizedObject()
    private val seen = LinkedHashSet<Int>()
    private val seenLock = SynchronizedObject()
    private val jobs = ArrayList<Job>()
    @Volatile private var closed = false
    @Volatile var lastReceivedAt: Long = Clock.System.now().toEpochMilliseconds(); private set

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
        if (msg.reliable) pending[seq] = Pending(bytes, Clock.System.now().toEpochMilliseconds(), 0, msg.id)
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
            lastReceivedAt = Clock.System.now().toEpochMilliseconds()
            val packet = try { PacketCodec.decode(buf, r.length) } catch (_: IllegalArgumentException) { continue }
            handle(packet)
        }
    }

    private fun handle(p: Packet) {
        for (a in p.acks) pending.remove(a)
        if (p.reliable) {
            synchronized(toAckLock) { toAck.add(p.sequence) }
            // Duplicate suppression: a resent packet is acked again but delivered once.
            val fresh = synchronized(seenLock) {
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
        val batch: List<Int> = synchronized(toAckLock) { val c = ArrayList(toAck); toAck.clear(); c }
        for (chunk in batch.chunked(255)) send(Messages.packetAck(chunk))
    }

    private fun resend() {
        val now = Clock.System.now().toEpochMilliseconds()
        for ((seq, p) in pending.entriesSnapshot()) {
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
         * Build a circuit to [host]:[port]. The platform socket resolves the host once, at
         * connect, and [remote] is taken from the socket's resolved peer, so the socket's
         * peer and [remote] can never disagree (and the send path never resolves again).
         * A failed connect closes the socket again before the failure propagates.
         */
        fun to(
            scope: CoroutineScope,
            host: String,
            port: Int,
            resendIntervalMs: Long = 1_000,
            maxResends: Int = 5,
            ackIntervalMs: Long = 200,
        ): Circuit {
            val socket = createUdpSocket()
            try {
                socket.connect(host, port)
            } catch (e: Throwable) {
                socket.close()
                throw e
            }
            return Circuit(scope, Endpoint(socket.remoteHost, socket.remotePort), socket, resendIntervalMs, maxResends, ackIntervalMs)
        }
    }
}
