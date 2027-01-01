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

    private fun packet(
        id: ULong,
        num: Long,
        data: ByteArray,
    ) = Incoming.XferPacket(id, num, data)

    /** Packet 0's payload: the total size as a U32 LE, then the first chunk. */
    private fun firstChunk(
        file: ByteArray,
        chunkSize: Int,
    ): ByteArray {
        val head = ByteArray(4) { (file.size ushr (8 * it)).toByte() }
        return head + file.copyOfRange(0, minOf(chunkSize, file.size))
    }

    private fun confirms(): List<Int> =
        sent.filter { it.id == Msg.ConfirmXferPacket }.map {
            val r = WireReader(it.body)
            r.u64()
            r.u32().toInt()
        }

    @Test fun downloadSendsRequestXferWithTheFilename() {
        var done: ByteArray? = null
        var completed = false
        downloader.download("mutesagent") {
            done = it
            completed = true
        }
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
        downloader.download("f") {
            done = it
            completed = true
        }
        downloader.onPacket(packet(nextId, 3L, byteArrayOf(9, 9, 9)))
        assertTrue(!completed)
        assertTrue(confirms().isEmpty())
        downloader.onPacket(packet(nextId, 0x80000000L, firstChunk(file, file.size)))
        assertArrayEquals(file, done)
    }

    @Test fun abortCompletesWithNull() {
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        downloader.download("f") {
            done = it
            completed = true
        }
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
        downloader.download("f") {
            done = it
            completed = true
        }
        downloader.onPacket(packet(nextId, 0L, byteArrayOf(1, 2))) // no room for the size prefix
        assertTrue(completed)
        assertNull(done)
    }

    private fun packetWithDeclaredSize(
        declaredSize: Long,
        payload: ByteArray,
    ): ByteArray {
        val head = ByteArray(4) { ((declaredSize ushr (8 * it)) and 0xFFL).toByte() }
        return head + payload
    }

    @Test fun nonPositiveMaxTransferBytesIsRejected() {
        var threwZero = false
        try {
            XferDownloader(send = { sent.add(it) }, maxTransferBytes = 0)
        } catch (_: IllegalArgumentException) {
            threwZero = true
        }
        assertTrue(threwZero)

        var threwNegative = false
        try {
            XferDownloader(send = { sent.add(it) }, maxTransferBytes = -1)
        } catch (_: IllegalArgumentException) {
            threwNegative = true
        }
        assertTrue(threwNegative)
    }

    @Test fun oversizedDeclaredSizeAbortsWithoutConfirm() {
        val capped = XferDownloader(send = { sent.add(it) }, newId = { nextId }, maxTransferBytes = 64)
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        capped.download("big.txt") {
            done = it
            completed = true
        }

        capped.onPacket(packet(nextId, 0L, packetWithDeclaredSize(65L, ByteArray(16))))

        assertTrue(completed)
        assertNull(done)
        assertTrue(confirms().isEmpty())

        // Subsequent packets for the aborted transfer are ignored.
        capped.onPacket(packet(nextId, 1L or 0x80000000L, ByteArray(16)))
        assertTrue(confirms().isEmpty())
    }

    @Test fun unsignedHighDeclaredSizeAbortsWithoutConfirm() {
        for (highSize in listOf(0x80000000L, 0xFFFFFFFFL)) {
            sent.clear()
            var done: ByteArray? = byteArrayOf(1)
            var completed = false
            downloader.download("high.txt") {
                done = it
                completed = true
            }

            downloader.onPacket(packet(nextId, 0x80000000L, packetWithDeclaredSize(highSize, byteArrayOf(1, 2, 3))))

            assertTrue(completed)
            assertNull(done)
            assertTrue(confirms().isEmpty())
        }
    }

    @Test fun sequentialPacketsExceedingMaxTransferBytesAbortWithoutConfirm() {
        val capped = XferDownloader(send = { sent.add(it) }, newId = { nextId }, maxTransferBytes = 2048)
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        val xferId =
            capped.download("stream.txt") {
                done = it
                completed = true
            }

        capped.onPacket(packet(xferId, 0L, packetWithDeclaredSize(2048L, ByteArray(1024))))
        assertTrue(!completed)
        assertEquals(listOf(0), confirms())

        capped.onPacket(packet(xferId, 1L, ByteArray(1024)))
        assertTrue(!completed)
        assertEquals(listOf(0, 1), confirms())

        // Packet 2 pushes buffered bytes past maxTransferBytes (2048) with bit 31 clear.
        capped.onPacket(packet(xferId, 2L, ByteArray(1)))
        assertTrue(completed)
        assertNull(done)
        assertEquals(listOf(0, 1), confirms())

        // Further packets are ignored and never confirmed.
        capped.onPacket(packet(xferId, 3L or 0x80000000L, ByteArray(16)))
        assertEquals(listOf(0, 1), confirms())
    }

    @Test fun unboundedStreamWithSmallDeclaredSizeAbortsEarly() {
        var done: ByteArray? = byteArrayOf(1)
        var completed = false
        val xferId =
            downloader.download("mute.txt") {
                done = it
                completed = true
            }

        downloader.onPacket(packet(xferId, 0L, packetWithDeclaredSize(16L, ByteArray(1020))))
        val chunk = ByteArray(1024)
        for (i in 1 until 33001) {
            if (completed) break
            downloader.onPacket(packet(xferId, i.toLong(), chunk))
        }

        assertTrue(completed)
        assertNull(done)
        assertTrue(confirms().size < 33001)
    }

    @Test fun singlePacketFinalPaddingWithinCapIsTrimmedToDeclaredSize() {
        val capped = XferDownloader(send = { sent.add(it) }, newId = { nextId }, maxTransferBytes = 1024)
        val file = "hello padded xfer".encodeToByteArray()
        val padded = file + ByteArray(64) { 0x7F }
        var done: ByteArray? = null
        capped.download("padded.txt") { done = it }

        capped.onPacket(packet(nextId, 0x80000000L, packetWithDeclaredSize(file.size.toLong(), padded)))

        assertArrayEquals(file, done)
        assertEquals(listOf(0), confirms())
    }
}
