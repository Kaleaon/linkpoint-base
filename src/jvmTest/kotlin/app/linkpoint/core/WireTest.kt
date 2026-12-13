package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class WireTest {
    @Test fun messageNumbersRoundTrip() {
        for (id in listOf(Msg.StartPingCheck, Msg.CoarseLocationUpdate, Msg.ChatFromSimulator, Msg.MapBlockReply, Msg.PacketAck)) {
            val p = PacketCodec.decode(PacketCodec.encode(7, PacketFlags.RELIABLE, id, byteArrayOf(1, 2, 3)))
            assertEquals(id, p.messageId); assertEquals(7, p.sequence); assertTrue(p.reliable)
            assertArrayEquals(byteArrayOf(1, 2, 3), p.body)
        }
    }

    @Test fun wireBytesMatchTemplate() {
        // UseCircuitCode is Low 3: FF FF 00 03 after the 6-byte header.
        val b = PacketCodec.encode(1, 0, Msg.UseCircuitCode, ByteArray(0))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 0, -1, -1, 0, 3), b)
        // PacketAck is Fixed 0xFFFFFFFB.
        val a = PacketCodec.encode(1, 0, Msg.PacketAck, ByteArray(0))
        assertArrayEquals(byteArrayOf(-1, -1, -1, -5), a.copyOfRange(6, 10))
    }

    @Test fun zeroCodingRoundTrips() {
        val body = ByteArray(300) { if (it % 50 < 40) 0 else (it % 7 + 1).toByte() }
        val enc = PacketCodec.encodeZeroCoded(9, 0, Msg.ChatFromSimulator, body)
        assertTrue(enc.size < body.size)
        val p = PacketCodec.decode(enc)
        assertEquals(Msg.ChatFromSimulator, p.messageId)
        assertArrayEquals(body, p.body)
    }

    @Test fun appendedAcksAreStripped() {
        val b = PacketCodec.encode(2, 0, Msg.StartPingCheck, byteArrayOf(5, 0, 0, 0, 0), listOf(10, 11))
        val p = PacketCodec.decode(b)
        assertEquals(listOf(10, 11), p.acks)
        assertEquals(5, p.body.size)
    }

    @Test fun uuidAndStringFields() {
        val id = Uuid.random()
        val w = WireWriter().uuid(id).str1("Hello").str2("wörld").u32(0xFFFFFFFFL).f32(1.5f).u64(-2L)
        val r = WireReader(w.toByteArray())
        assertEquals(id, r.uuid()); assertEquals("Hello", r.str1()); assertEquals("wörld", r.str2())
        assertEquals(0xFFFFFFFFL, r.u32()); assertEquals(1.5f, r.f32(), 0f); assertEquals(-2L, r.u64())
    }

    @Test fun chatFromSimulatorParses() {
        val src = Uuid.random()
        val body = WireWriter().str1("Bob Resident").uuid(src).uuid(src).u8(1).u8(1).u8(1).vec3(1f, 2f, 3f).str2("hi there").toByteArray()
        val m = Messages.parse(Msg.ChatFromSimulator, body) as Incoming.ChatFromSimulator
        assertEquals("Bob Resident", m.fromName); assertEquals("hi there", m.message); assertEquals(src, m.sourceId)
    }

    @Test fun truncatedMessageIsUnhandledNotCrash() {
        assertTrue(Messages.parse(Msg.ChatFromSimulator, byteArrayOf(5, 1)) is Incoming.Unhandled)
    }

    @Test fun imSessionIdIsSymmetric() {
        val a = Uuid.random(); val b = Uuid.random()
        assertEquals(Messages.imSessionId(a, b), Messages.imSessionId(b, a))
    }

    @Test fun emptyAndNonEmptyAppendedAcks() {
        val noAck = PacketCodec.decode(PacketCodec.encode(1, PacketFlags.RELIABLE, Msg.StartPingCheck, byteArrayOf(7)))
        assertTrue(noAck.acks.isEmpty())
        assertEquals(0, noAck.flags and PacketFlags.ACK)
        assertArrayEquals(byteArrayOf(7), noAck.body)

        // Explicit ACK flag with zero count byte still decodes to empty acks.
        val zeroAckPacket = byteArrayOf(
            PacketFlags.ACK.toByte(), 0, 0, 0, 3, 0,
            Msg.StartPingCheck.toByte(), 9,
            0, // ack count = 0
        )
        val zeroAck = PacketCodec.decode(zeroAckPacket)
        assertTrue(zeroAck.acks.isEmpty())
        assertEquals(Msg.StartPingCheck, zeroAck.messageId)
        assertArrayEquals(byteArrayOf(9), zeroAck.body)

        val acks = listOf(0, 1, 10, 11, Int.MAX_VALUE, -1)
        val withAcks = PacketCodec.decode(PacketCodec.encode(4, 0, Msg.ChatFromSimulator, byteArrayOf(1, 2, 3), acks))
        assertEquals(acks, withAcks.acks)
        assertTrue(withAcks.flags and PacketFlags.ACK != 0)
        assertArrayEquals(byteArrayOf(1, 2, 3), withAcks.body)
    }

    @Test fun zeroCodedBoundaryRuns() {
        // Runs exceeding 255 zeros (split into 255 + remainder).
        for (zeroLen in listOf(0, 1, 254, 255, 256, 520)) {
            val body = ByteArray(zeroLen + 2)
            body[body.lastIndex - 1] = 0x42
            body[body.lastIndex] = 0x00
            val enc = PacketCodec.encodeZeroCoded(12, PacketFlags.RELIABLE, Msg.ChatFromSimulator, body)
            val dec = PacketCodec.decode(enc)
            assertEquals(Msg.ChatFromSimulator, dec.messageId)
            assertArrayEquals("zeroLen=$zeroLen", body, dec.body)
        }

        // Low message number ending in 0x00 (Low 256 = 0xFFFF0100) merges zero run across message-number/body boundary.
        val low256 = (0xFFFF0000L or 256L).toInt()
        for (leadingZeros in listOf(0, 1, 254, 255, 256)) {
            val body = ByteArray(leadingZeros + 1)
            body[leadingZeros] = 0x7F
            val enc = PacketCodec.encodeZeroCoded(5, 0, low256, body)
            val rawPayload = byteArrayOf(-1, -1, 1, 0) + body
            assertArrayEquals("leadingZeros=$leadingZeros", PacketCodec.zeroEncode(rawPayload), enc.copyOfRange(6, enc.size))
            val dec = PacketCodec.decode(enc)
            assertEquals(low256, dec.messageId)
            assertArrayEquals(body, dec.body)
        }

        // Trailing bare 0x00 byte in zeroDecode expands to a single zero; 0x00 0x00 expands to zero bytes.
        assertArrayEquals(byteArrayOf(1, 0), PacketCodec.zeroDecode(byteArrayOf(1, 0), 0, 2))
        assertArrayEquals(byteArrayOf(1, 2), PacketCodec.zeroDecode(byteArrayOf(1, 0, 0, 2), 0, 4))
    }

    @Test fun truncatedHeadersAndBadAckCountsThrow() {
        fun assertBad(bytes: ByteArray, expectedMsg: String) {
            try {
                PacketCodec.decode(bytes)
                fail("Expected IllegalArgumentException($expectedMsg)")
            } catch (e: IllegalArgumentException) {
                assertEquals(expectedMsg, e.message)
            }
        }
        assertBad(ByteArray(6), "Packet too short")
        // ACK flag set with count=5 but only 1 byte after header.
        assertBad(byteArrayOf(PacketFlags.ACK.toByte(), 0, 0, 0, 1, 0, 5), "Bad appended ack count")
        // Extra header consumes entire remainder.
        assertBad(byteArrayOf(0, 0, 0, 0, 1, 4, 1, 2, 3, 4), "Packet has no message")
        // Truncated message numbers (raw).
        assertBad(byteArrayOf(0, 0, 0, 0, 1, 0, -1), "Truncated message number")
        assertBad(byteArrayOf(0, 0, 0, 0, 1, 0, -1, -1), "Truncated message number")
        assertBad(byteArrayOf(0, 0, 0, 0, 1, 0, -1, -1, 0), "Truncated message number")
        // Truncated message numbers (zero-coded).
        assertBad(byteArrayOf(PacketFlags.ZEROCODE.toByte(), 0, 0, 0, 1, 0, 0, 0), "Truncated message number")
        assertBad(byteArrayOf(PacketFlags.ZEROCODE.toByte(), 0, 0, 0, 1, 0, -1, -1, 0, 1), "Truncated message number")
    }

    @Test fun wireReaderSkipAndSliceStart() {
        val w = WireWriter().u8(11).bytes(byteArrayOf(1, 2, 3, 4)).u16(0x1234).str1("abc").toByteArray()
        val r = WireReader(w)
        assertEquals(11, r.u8())
        val start = r.sliceStart(4)
        assertEquals(1, start)
        assertEquals(5, r.position)
        r.skip(2)
        assertEquals("abc", r.str1())
        assertEquals(0, r.remaining)
        try {
            r.skip(1)
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("Truncated message", e.message)
        }
    }

    @Test fun circuitDuplicateSuppressionWrapsPast2048AndHandlesZero() = runBlocking {
        val inbound = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val fakeSocket = object : UdpSocket {
            override val localPort: Int = 55000
            override val remoteHost: String = "127.0.0.1"
            override val remotePort: Int = 9000
            override fun connect(host: String, port: Int) {}
            override fun send(bytes: ByteArray): Boolean { sent.add(bytes.copyOf()); return true }
            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                val pkt = inbound.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return null
                pkt.copyInto(buffer, endIndex = pkt.size)
                return ReceivedDatagram(pkt.size, remoteHost, remotePort)
            }
            override fun close() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), fakeSocket, resendIntervalMs = 60_000, ackIntervalMs = 30)
        val received = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            circuit.messages.collect { msg ->
                val seq = WireReader(msg.body).s32()
                received.trySend(seq)
            }
        }
        circuit.start()
        try {
            fun sendReliable(seq: Int) {
                inbound.put(PacketCodec.encode(seq, PacketFlags.RELIABLE, Msg.ChatFromSimulator, WireWriter().s32(seq).toByteArray()))
            }

            // Fill all 2048 slots starting at sequence 0 (exercises 0-key handling in the primitive hash table).
            var nextSeq = 0
            while (nextSeq < 2048) {
                val batchEnd = minOf(2048, nextSeq + 256)
                for (s in nextSeq until batchEnd) sendReliable(s)
                withTimeout(5_000) {
                    for (s in nextSeq until batchEnd) assertEquals(s, received.receive())
                }
                nextSeq = batchEnd
            }

            // Resends of 0 and 100 are duplicates and must be suppressed; send 2048 to flush & confirm.
            sendReliable(0)
            sendReliable(100)
            sendReliable(2048) // evicts 0 from the 2048-entry window
            sendReliable(2049) // evicts 1 from the 2048-entry window
            withTimeout(5_000) {
                assertEquals(2048, received.receive())
                assertEquals(2049, received.receive())
            }

            // Now 0 and 1 have been evicted so they are accepted again, while 2 and 2049 remain suppressed.
            sendReliable(2)
            sendReliable(2049)
            sendReliable(0)
            sendReliable(1)
            withTimeout(5_000) {
                assertEquals(0, received.receive())
                assertEquals(1, received.receive())
            }

            // Wait for at least one PacketAck flush and verify it decodes cleanly.
            withTimeout(5_000) {
                while (sent.isEmpty()) kotlinx.coroutines.delay(10)
            }
            val ackPkt = PacketCodec.decode(sent.first())
            assertEquals(Msg.PacketAck, ackPkt.messageId)
            val ackCount = WireReader(ackPkt.body).u8()
            assertTrue("Expected non-empty PacketAck batch", ackCount in 1..255)
        } finally {
            circuit.close()
            collector.cancel()
            scope.cancel()
        }
    }
}
