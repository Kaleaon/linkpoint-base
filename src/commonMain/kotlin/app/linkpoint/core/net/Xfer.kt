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
) {
    private class Transfer(val filename: String, val onComplete: (ByteArray?) -> Unit) {
        var expectedPacket = 0
        var declaredSize = -1
        val data = ByteArrayBuilder()
    }

    private val transfers = SynchronizedMap<ULong, Transfer>()

    /** Start downloading [filename]; [onComplete] gets the file bytes, or null when the grid aborts. */
    fun download(filename: String, onComplete: (ByteArray?) -> Unit): ULong {
        val id = newId()
        transfers[id] = Transfer(filename, onComplete)
        send(Messages.requestXfer(id, filename))
        return id
    }

    /** Feed one SendXferPacket. Unknown ids (not ours, or already finished) are ignored. */
    fun onPacket(packet: Incoming.XferPacket) {
        val t = transfers[packet.id] ?: return
        val raw = packet.packet
        val num = (raw and 0x0FFFFFFFL).toInt()
        val isLast = raw and 0x80000000L != 0L
        when {
            num == t.expectedPacket -> {
                if (num == 0) {
                    if (packet.data.size < 4) {
                        transfers.remove(packet.id)
                        t.onComplete(null)
                        return
                    }
                    t.declaredSize = (packet.data[0].toInt() and 0xFF) or
                        ((packet.data[1].toInt() and 0xFF) shl 8) or
                        ((packet.data[2].toInt() and 0xFF) shl 16) or
                        ((packet.data[3].toInt() and 0xFF) shl 24)
                    t.data.writeBytes(packet.data, 4, packet.data.size - 4)
                } else {
                    t.data.writeBytes(packet.data)
                }
                t.expectedPacket++
                send(Messages.confirmXferPacket(packet.id, num))
                if (isLast) {
                    transfers.remove(packet.id)
                    val all = t.data.toByteArray()
                    t.onComplete(if (t.declaredSize in 0..all.size) all.copyOf(t.declaredSize) else all)
                }
            }
            // A resend of the packet we just took: confirm it again, append nothing.
            num == t.expectedPacket - 1 && t.expectedPacket > 0 ->
                send(Messages.confirmXferPacket(packet.id, num))
            // Anything else out of order: re-confirm the last good packet, as LibreMetaverse does.
            t.expectedPacket > 0 ->
                send(Messages.confirmXferPacket(packet.id, t.expectedPacket - 1))
            else -> Unit
        }
    }

    /** Feed one AbortXfer: the named transfer fails. */
    fun onAbort(id: ULong) {
        transfers.remove(id)?.onComplete(null)
    }

    /** Drop every pending transfer without completing it (the circuit is gone). */
    fun clear() {
        for ((id, _) in transfers.entriesSnapshot()) transfers.remove(id)
    }
}
