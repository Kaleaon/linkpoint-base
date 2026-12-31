@file:Suppress("ktlint:standard:filename")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import app.linkpoint.core.io.ByteArrayBuilder

/**
 * The receiving half of the Xfer file transfer (RequestXfer Low 156,
 * SendXferPacket High 18, ConfirmXferPacket High 19, AbortXfer Low
 * 157): the simulator offers named files — the mute list is the first
 * consumer — and the viewer pulls one down packet by packet, confirming
 * each. The mechanics mirror LibreMetaverse's XferDownload handler:
 *
 * - Packets are expected strictly in order from 0. Packet 0's payload
 *   starts with the total size as a U32 little-endian; the rest of
 *   packet 0 and every later packet are file bytes, appended in order.
 *   (LibreMetaverse copies later packets at a computed 1000-byte
 *   stride; appending in-order is the same bytes for a 1000-byte
 *   sender and also correct for OpenSim's 1024-byte chunks, whose
 *   module sends the next packet only as confirms arrive.)
 * - Every accepted packet is confirmed with ConfirmXferPacket. A repeat
 *   of the packet just confirmed is re-confirmed without appending;
 *   anything further out of order re-confirms the last good packet.
 * - The transfer completes when a packet carries the 0x80000000 bit in
 *   its Packet field (the low bits, masked with 0x0FFFFFFF, are the
 *   packet number). An AbortXfer completes it with null instead.
 *
 * Transfers are keyed by their U64 id; ids come from a random Uuid's
 * bits, as LibreMetaverse generates them.
 */
class XferDownloader(
    private val send: (Outgoing) -> Unit,
    private val newId: () -> ULong = {
        val u = Uuid.random()
        (u.mostSignificantBits xor u.leastSignificantBits).toULong()
    },
    private val maxTransferBytes: Int = DEFAULT_MAX_TRANSFER_BYTES,
) {
    init {
        require(maxTransferBytes > 0) { "maxTransferBytes must be positive, got $maxTransferBytes" }
    }

    private class Transfer(
        val filename: String,
        val onComplete: (ByteArray?) -> Unit,
    ) {
        var expectedPacket = 0
        var declaredSize = -1L
        val data = ByteArrayBuilder()
    }

    private val transfers = SynchronizedMap<ULong, Transfer>()

    /** Start downloading [filename]; [onComplete] gets the file bytes, or null when the grid aborts. */
    fun download(
        filename: String,
        onComplete: (ByteArray?) -> Unit,
    ): ULong {
        val id = newId()
        transfers[id] = Transfer(filename, onComplete)
        send(Messages.requestXfer(id, filename))
        return id
    }

    /** Feed one SendXferPacket. Unknown ids (not ours, or already finished) are ignored. */
    fun onPacket(packet: Incoming.XferPacket) {
        val t = transfers[packet.id] ?: return
        val raw = packet.packet
        val num = (raw and PACKET_NUM_MASK).toInt()
        val isLast = raw and PACKET_LAST_FLAG != 0L
        when {
            num == t.expectedPacket -> handleExpectedPacket(packet.id, t, num, isLast, packet.data)
            // A resend of the packet we just took: confirm it again, append nothing.
            num == t.expectedPacket - 1 && t.expectedPacket > 0 ->
                send(Messages.confirmXferPacket(packet.id, num))
            // Anything else out of order: re-confirm the last good packet, as LibreMetaverse does.
            t.expectedPacket > 0 ->
                send(Messages.confirmXferPacket(packet.id, t.expectedPacket - 1))
            else -> Unit
        }
    }

    private fun handleExpectedPacket(
        id: ULong,
        t: Transfer,
        num: Int,
        isLast: Boolean,
        data: ByteArray,
    ) {
        val payloadOffset = if (num == 0) SIZE_HEADER_BYTES else 0
        if (num == 0) {
            val declared = if (data.size >= SIZE_HEADER_BYTES) readDeclaredSize(data) else -1L
            if (declared !in 0L..maxTransferBytes.toLong()) {
                abortTransfer(id, t)
                return
            }
            t.declaredSize = declared
        }
        val payloadLen = data.size - payloadOffset
        val newSize = t.data.size.toLong() + payloadLen.toLong()
        if (newSize > maxTransferBytes.toLong() || (!isLast && newSize > t.declaredSize)) {
            abortTransfer(id, t)
            return
        }
        if (payloadLen > 0) {
            t.data.writeBytes(data, payloadOffset, payloadLen)
        }
        t.expectedPacket++
        send(Messages.confirmXferPacket(id, num))
        if (isLast) {
            transfers.remove(id)
            val all = t.data.toByteArray()
            val declared = t.declaredSize
            t.onComplete(if (declared in 0L..all.size.toLong()) all.copyOf(declared.toInt()) else all)
        }
    }

    private fun abortTransfer(
        id: ULong,
        transfer: Transfer,
    ) {
        transfers.remove(id)
        transfer.onComplete(null)
    }

    private fun readDeclaredSize(data: ByteArray): Long =
        (data[0].toLong() and BYTE_MASK) or
            ((data[1].toLong() and BYTE_MASK) shl SHIFT_8) or
            ((data[2].toLong() and BYTE_MASK) shl SHIFT_16) or
            ((data[3].toLong() and BYTE_MASK) shl SHIFT_24)

    /** Feed one AbortXfer: the named transfer fails. */
    fun onAbort(id: ULong) {
        transfers.remove(id)?.onComplete(null)
    }

    /** Drop every pending transfer without completing it (the circuit is gone). */
    fun clear() {
        for ((id, _) in transfers.entriesSnapshot()) transfers.remove(id)
    }

    companion object {
        /** Safe default transfer size limit (16 MiB), matching [Http.DEFAULT_MAX_RESPONSE_BYTES]. */
        const val DEFAULT_MAX_TRANSFER_BYTES: Int = 16 * 1024 * 1024

        private const val PACKET_NUM_MASK: Long = 0x0FFFFFFFL
        private const val PACKET_LAST_FLAG: Long = 0x80000000L
        private const val SIZE_HEADER_BYTES: Int = 4
        private const val BYTE_MASK: Long = 0xFFL
        private const val SHIFT_8: Int = 8
        private const val SHIFT_16: Int = 16
        private const val SHIFT_24: Int = 24
    }
}
