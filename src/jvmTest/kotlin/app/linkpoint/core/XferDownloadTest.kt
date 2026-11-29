package app.linkpoint.core

import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.XferDownloader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-15's transport: the Xfer download state machine, driven packet by
 * packet the way OpenSim's XferModule sends (in-order, next packet as
 * confirms arrive, last packet flagged with the 0x80000000 bit).
 */
class XferDownloadTest {

    private val sent = ArrayList<Outgoing>()
    private var nextId = 0x1000UL
    private val downloader = XferDownloader(send = { sent.add(it) }, newId = { nextId })

    private fun packet(id: ULong, num: Long, data: ByteArray) = Incoming.XferPacket(id, num, data)

    /** Packet 0's payload: the total size as a U32 LE, then the first chunk. */
    private fun firstChunk(file: ByteArray, chunkSize: Int): ByteArray {
        val head = ByteArray(4) { (file.size ushr (8 * it)).toByte() }
        return head + file.copyOfRange(0, minOf(chunkSize, file.size))
    }

    private fun confirms(): List<Int> = sent.filter { it.id == Msg.ConfirmXferPacket }.map {
        val r = WireReader(it.body); r.u64(); r.u32().toInt()
    }

    @Test fun downloadSendsRequestXferWithTheFilename() {
        var done: ByteArray? = null
        var completed = false
        downloader.download("mutesagent") { done = it; completed = true }
        assertEquals(1, sent.size)
        assertEquals(Msg.RequestXfer, sent[0].id)
        val r = WireReader(sent[0].body)
        assertEquals(0x1000L, r.u64())
        assertEquals("mutesagent", r.str1())
        assertTrue(!completed)
        assertNull(done)
    }

    @Test fun twoPacketDownloadAssemblesAndConfirmsEach() {
        val file = ByteArray(2500) { (it % 251).toByte() }
        var done: ByteArray? = null
        downloader.download("f") { done = it }
        downloader.onPacket(packet(nextId, 0L, firstChunk(file, 1024)))
        assertNull(done)
        assertEquals(listOf(0), confirms())
        downloader.onPacket(packet(nextId, 1L or 0x80000000L, file.copyOfRange(1024, 2500)))
        assertEquals(listOf(0, 1), confirms())
        assertArrayEquals(file, done)
    }

    @Test fun singlePacketDownloadTrimsToTheDeclaredSize() {
        val file = "1 some entry\n".encodeToByteArray()
        var done: ByteArray? = null
        downloader.download("f") { done = it }
        downloader.onPacket(packet(nextId, 0x80000000L, firstChunk(file, file.size)))
        assertArrayEquals(file, done)
        assertEquals(listOf(0), confirms())
    }

    @Test fun duplicatePacketIsReconfirmedNotReappended() {
        val file = ByteArray(1500) { (it % 253).toByte() }
        var done: ByteArray? = null
        downloader.download("f") { done = it }
        val p0 = firstChunk(file, 1024)
        downloader.onPacket(packet(nextId, 0L, p0))
        downloader.onPacket(packet(nextId, 0L, p0)) // a resend of packet 0
        downloader.onPacket(packet(nextId, 1L or 0x80000000L, file.copyOfRange(1024, 1500)))
        assertEquals(listOf(0, 0, 1), confirms())
        assertArrayEquals(file, done)
    }

    @Test fun outOfOrderFirstPacketIsIgnored() {
        val file = "abc".encodeToByteArray()
        var done: ByteArray? = null
        var completed = false
        downloader.download("f") { done = it; completed = true }
        downloader.onPacket(packet(nextId, 3L, byteArrayOf(9, 9, 9)))
        assertTrue(!completed)
        assertTrue(confirms().isEmpty())
        downloader.onPacket(packet(nextId, 0x80000000L, firstChunk(file, file.size)))
        assertArrayEquals(file, done)
    }

    @Test fun abortCompletesWithNull() {
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        downloader.download("f") { done = it; completed = true }
        downloader.onAbort(nextId)
        assertTrue(completed)
        assertNull(done)
        // A late packet for the dead transfer is ignored.
        downloader.onPacket(packet(nextId, 0x80000000L, firstChunk("abc".encodeToByteArray(), 3)))
        assertEquals(1, sent.size) // only the RequestXfer; no confirm followed
    }

    @Test fun unknownTransferPacketIsIgnored() {
        downloader.onPacket(packet(0x9999UL, 0x80000000L, firstChunk("abc".encodeToByteArray(), 3)))
        assertTrue(sent.isEmpty())
    }

    @Test fun shortFirstPacketFailsTheTransfer() {
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        downloader.download("f") { done = it; completed = true }
        downloader.onPacket(packet(nextId, 0L, byteArrayOf(1, 2))) // no room for the size prefix
        assertTrue(completed)
        assertNull(done)
    }
}
