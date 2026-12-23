package app.linkpoint.core.net

import app.linkpoint.core.concurrent.SynchronizedMap
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Clock

// Note: kotlinx.coroutines.IO is imported explicitly because Dispatchers.IO is an internal
// member on Native (the public spelling is the extension property; it compiles on JVM too).

/** A raw received message, before it is decoded into an [Incoming]. */
class Received(
    val id: Int,
    val body: ByteArray,
)

/** A resolved peer endpoint: the host literal the socket connected to, and its port. */
data class Endpoint(
    val host: String,
    val port: Int,
)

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

    private class Pending(
        var bytes: ByteArray,
        var sentAt: Long,
        var tries: Int,
        val id: Int,
    )

    private val pending = SynchronizedMap<Int, Pending>()
    private var toAck = IntArray(64)
    private var toAckCount = 0
    private val toAckLock = SynchronizedObject()
    private val seen = SeenSequenceWindow()
    private val seenLock = SynchronizedObject()
    private val jobs = ArrayList<Job>()

    @Volatile private var closed = false

    @Volatile var lastReceivedAt: Long = Clock.System.now().toEpochMilliseconds()
        private set

    private val _messages =
        MutableSharedFlow<Received>(
            extraBufferCapacity = 512,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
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
        try {
            while (scope.isActive && !closed) {
                // Null on timeout or error — the loop continues unless closed.
                val r = socket.receive(buf) ?: continue
                // Only accept datagrams from the simulator this circuit talks to, compared
                // against the *resolved* peer the socket is connected to (never the typed
                // host string — a hostname resolves to an IP literal on the wire).
                if (r.senderHost != socket.remoteHost || r.senderPort != socket.remotePort) continue
                lastReceivedAt = Clock.System.now().toEpochMilliseconds()
                val packet =
                    try {
                        PacketCodec.decode(buf, r.length)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                handle(packet)
            }
        } finally {
            if (!closed) {
                closed = true
                socket.close()
            }
        }
    }

    private fun handle(p: Packet) {
        for (a in p.acks) pending.remove(a)
        if (p.reliable) {
            synchronized(toAckLock) {
                if (toAckCount == toAck.size) toAck = toAck.copyOf(toAck.size * 2)
                toAck[toAckCount++] = p.sequence
            }
            // Duplicate suppression: a resent packet is acked again but delivered once.
            val fresh = synchronized(seenLock) { seen.add(p.sequence) }
            if (!fresh) return
        }
        when (p.messageId) {
            Msg.PacketAck -> {
                val r = WireReader(p.body)
                try {
                    repeat(r.u8()) { pending.remove(r.u32().toInt()) }
                } catch (_: IllegalArgumentException) {
                    // truncated ack list
                }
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
            if (sinceResend >= resendIntervalMs / 2) {
                sinceResend = 0
                resend()
            }
        }
    }

    private fun flushAcks() {
        val batch: IntArray =
            synchronized(toAckLock) {
                if (toAckCount == 0) return
                val copy = toAck.copyOf(toAckCount)
                toAckCount = 0
                copy
            }
        var offset = 0
        while (offset < batch.size) {
            val chunkLen = minOf(255, batch.size - offset)
            send(packetAck(batch, offset, chunkLen))
            offset += chunkLen
        }
    }

    private fun packetAck(
        sequences: IntArray,
        offset: Int,
        count: Int,
    ): Outgoing {
        val body = ByteArray(1 + count * 4)
        body[0] = count.toByte()
        var pos = 1
        for (i in offset until offset + count) {
            val v = sequences[i]
            body[pos++] = (v and 0xFF).toByte()
            body[pos++] = ((v ushr 8) and 0xFF).toByte()
            body[pos++] = ((v ushr 16) and 0xFF).toByte()
            body[pos++] = ((v ushr 24) and 0xFF).toByte()
        }
        return Outgoing(Msg.PacketAck, body, false)
    }

    private fun resend() {
        val now = Clock.System.now().toEpochMilliseconds()
        for ((seq, p) in pending.entriesSnapshot()) {
            if (now - p.sentAt < resendIntervalMs) continue
            if (p.tries >= maxResends) {
                pending.remove(seq)
                _lost.tryEmit(p.id)
                continue
            }
            p.tries++
            p.sentAt = now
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
            return Circuit(
                scope,
                Endpoint(socket.remoteHost, socket.remotePort),
                socket,
                resendIntervalMs,
                maxResends,
                ackIntervalMs,
            )
        }
    }
}

/**
 * Fixed-capacity primitive sliding window of the last [WINDOW_SIZE] unique sequence numbers.
 * Uses an [IntArray] ring for FIFO eviction and a 4096-slot open-addressed linear-probing table
 * with a separate occupied bitset (supporting 0 and all 32-bit Ints without boxing or sentinels)
 * and backward-shift deletion so probe chains never accumulate tombstones.
 */
private class SeenSequenceWindow {
    private val ring = IntArray(WINDOW_SIZE)
    private var head = 0
    private var size = 0

    private val table = IntArray(TABLE_SIZE)
    private val occupied = LongArray(TABLE_SIZE / 64)

    fun add(seq: Int): Boolean {
        var i = slot(seq)
        while (isOccupied(i)) {
            if (table[i] == seq) return false
            i = (i + 1) and TABLE_MASK
        }
        table[i] = seq
        setOccupied(i)
        if (size == WINDOW_SIZE) {
            val oldest = ring[head]
            ring[head] = seq
            head = (head + 1) and WINDOW_MASK
            remove(oldest)
        } else {
            ring[(head + size) and WINDOW_MASK] = seq
            size++
        }
        return true
    }

    private fun remove(key: Int) {
        var i = slot(key)
        while (isOccupied(i)) {
            if (table[i] == key) {
                var gap = i
                var j = (gap + 1) and TABLE_MASK
                while (isOccupied(j)) {
                    val k = table[j]
                    val natural = slot(k)
                    if (((gap - natural) and TABLE_MASK) < ((j - natural) and TABLE_MASK)) {
                        table[gap] = k
                        gap = j
                    }
                    j = (j + 1) and TABLE_MASK
                }
                clearOccupied(gap)
                return
            }
            i = (i + 1) and TABLE_MASK
        }
    }

    private fun slot(seq: Int): Int = (seq * 0x9E3779B9.toInt()) ushr 20

    private fun isOccupied(idx: Int): Boolean = (occupied[idx ushr 6] and (1L shl (idx and 63))) != 0L

    private fun setOccupied(idx: Int) {
        occupied[idx ushr 6] = occupied[idx ushr 6] or (1L shl (idx and 63))
    }

    private fun clearOccupied(idx: Int) {
        occupied[idx ushr 6] = occupied[idx ushr 6] and (1L shl (idx and 63)).inv()
    }

    private companion object {
        const val WINDOW_SIZE = 2048
        const val WINDOW_MASK = WINDOW_SIZE - 1
        const val TABLE_SIZE = 4096
        const val TABLE_MASK = TABLE_SIZE - 1
    }
}
