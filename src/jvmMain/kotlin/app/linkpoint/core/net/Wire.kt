package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.io.ByteArrayBuilder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Packet header flag bits of the Second Life UDP protocol. */
object PacketFlags {
    const val ZEROCODE = 0x80
    const val RELIABLE = 0x40
    const val RESENT = 0x20
    const val ACK = 0x10
}

/**
 * Wire message numbers, taken from the official message_template.msg. The frequency is part of the
 * number: High is 1 byte, Medium is 0xFF + 1 byte, Low is 0xFFFF + 2 bytes, Fixed is 0xFFFFFF + 1 byte.
 */
object Msg {
    private fun high(n: Int) = n
    private fun medium(n: Int) = 0xFF00 or n
    private fun low(n: Int) = (0xFFFF0000L or n.toLong()).toInt()
    private fun fixed(n: Int) = (0xFFFFFF00L or n.toLong()).toInt()

    val PacketAck = fixed(0xFB)
    val OpenCircuit = fixed(0xFC)
    val StartPingCheck = high(1)
    val CompletePingCheck = high(2)
    val AgentUpdate = high(4)
    val AgentAnimation = high(5)
    val AgentRequestSit = high(6)
    val AgentSit = high(7)
    val LayerData = high(11)
    val ObjectUpdate = high(12)
    val ObjectUpdateCompressed = high(13)
    val ObjectUpdateCached = high(14)
    val ImprovedTerseObjectUpdate = high(15)
    val KillObject = high(16)
    val AvatarAnimation = high(20)
    val ParcelProperties = high(23)
    val SoundTrigger = high(29)
    val ObjectAdd = medium(1)
    val MultipleObjectUpdate = medium(2)
    val RequestMultipleObjects = medium(3)
    val CoarseLocationUpdate = medium(6)
    val CrossedRegion = medium(7)
    val AttachedSound = medium(13)
    val AttachedSoundGainChange = medium(14)
    val PreloadSound = medium(15)
    val UseCircuitCode = low(3)
    val TeleportRequest = low(62)
    val TeleportLocationRequest = low(63)
    val TeleportLocal = low(64)
    val TeleportLandmarkRequest = low(65)
    val TeleportProgress = low(66)
    val TeleportFinish = low(69)
    val StartLure = low(70)
    val TeleportLureRequest = low(71)
    val TeleportCancel = low(72)
    val TeleportStart = low(73)
    val TeleportFailed = low(74)
    val ChatFromViewer = low(80)
    val AgentThrottle = low(81)
    val ObjectShape = low(98)
    val ObjectSelect = low(110)
    val ObjectDeselect = low(111)
    val ObjectLink = low(115)
    val ObjectDelink = low(116)
    val ObjectGrab = low(117)
    val ObjectGrabUpdate = low(118)
    val ObjectDeGrab = low(119)
    val ChatFromSimulator = low(139)
    val RegionHandshake = low(148)
    val RegionHandshakeReply = low(149)
    val AvatarAppearance = low(158)
    val RequestPayPrice = low(161)
    val PayPriceReply = low(162)
    val KickUser = low(163)
    val AvatarPropertiesRequest = low(169)
    val AvatarPropertiesReply = low(171)
    val ParcelPropertiesUpdate = low(198)
    val ParcelBuyPass = low(206)
    val ParcelReclaim = low(208)
    val ParcelDivide = low(211)
    val ParcelBuy = low(213)
    val UUIDNameRequest = low(235)
    val UUIDNameReply = low(236)
    val CompleteAgentMovement = low(249)
    val AgentMovementComplete = low(250)
    val LogoutRequest = low(252)
    val LogoutReply = low(253)
    val ImprovedInstantMessage = low(254)
    val GenericMessage = low(261)
    val DeRezObject = low(291)
    val AcceptFriendship = low(297)
    val DeclineFriendship = low(298)
    val TerminateFriendship = low(300)
    val RegionHandleRequest = low(309)
    val MoneyTransferRequest = low(311)
    val MoneyBalanceRequest = low(313)
    val MoneyBalanceReply = low(314)
    val GrantUserRights = low(320)
    val OnlineNotification = low(322)
    val OfflineNotification = low(323)
    val AgentWearablesUpdate = low(382)
    val AgentIsNowWearing = low(383)
    val MapNameRequest = low(408)
    val MapBlockReply = low(409)
    val ParcelMediaCommandMessage = low(419)
    val ParcelMediaUpdate = low(420)
}

/** A decoded packet: header fields, the message number and the (zero-decoded) message body. */
class Packet(
    val flags: Int,
    val sequence: Int,
    val messageId: Int,
    val body: ByteArray,
    val acks: List<Int>,
) {
    val reliable: Boolean get() = flags and PacketFlags.RELIABLE != 0
}

object PacketCodec {
    private const val HEADER = 6

    fun encode(sequence: Int, flags: Int, messageId: Int, body: ByteArray, appendedAcks: List<Int> = emptyList()): ByteArray {
        val out = ByteArrayBuilder(body.size + 16)
        var f = flags and PacketFlags.ZEROCODE.inv() and PacketFlags.ACK.inv()
        if (appendedAcks.isNotEmpty()) f = f or PacketFlags.ACK
        out.writeByte(f)
        out.writeByte(sequence ushr 24); out.writeByte(sequence ushr 16); out.writeByte(sequence ushr 8); out.writeByte(sequence)
        out.writeByte(0) // no extra header
        writeMessageNumber(out, messageId)
        out.writeBytes(body)
        if (appendedAcks.isNotEmpty()) {
            for (a in appendedAcks) { out.writeByte(a ushr 24); out.writeByte(a ushr 16); out.writeByte(a ushr 8); out.writeByte(a) }
            out.writeByte(appendedAcks.size)
        }
        return out.toByteArray()
    }

    /** Encode with zero-coding (runs of zero bytes collapsed), as the simulator does for large messages. */
    fun encodeZeroCoded(sequence: Int, flags: Int, messageId: Int, body: ByteArray): ByteArray {
        val num = ByteArrayBuilder().also { writeMessageNumber(it, messageId) }.toByteArray()
        val out = ByteArrayBuilder()
        out.writeByte((flags or PacketFlags.ZEROCODE) and PacketFlags.ACK.inv())
        out.writeByte(sequence ushr 24); out.writeByte(sequence ushr 16); out.writeByte(sequence ushr 8); out.writeByte(sequence)
        out.writeByte(0)
        out.writeBytes(zeroEncode(num + body))
        return out.toByteArray()
    }

    fun decode(data: ByteArray, length: Int = data.size): Packet {
        require(length >= HEADER + 1) { "Packet too short" }
        val flags = data[0].toInt() and 0xFF
        val seq = ((data[1].toInt() and 0xFF) shl 24) or ((data[2].toInt() and 0xFF) shl 16) or
            ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        val extra = data[5].toInt() and 0xFF
        var end = length
        val acks = ArrayList<Int>()
        if (flags and PacketFlags.ACK != 0) {
            val count = data[end - 1].toInt() and 0xFF
            end -= 1
            require(end - count * 4 >= HEADER + extra) { "Bad appended ack count" }
            for (i in 0 until count) {
                val at = end - (count - i) * 4
                acks.add(((data[at].toInt() and 0xFF) shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
                    ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF))
            }
            end -= count * 4
        }
        val start = HEADER + extra
        require(start < end) { "Packet has no message" }
        val payload = if (flags and PacketFlags.ZEROCODE != 0) zeroDecode(data, start, end) else data.copyOfRange(start, end)
        val (id, used) = readMessageNumber(payload)
        return Packet(flags, seq, id, payload.copyOfRange(used, payload.size), acks)
    }

    private fun writeMessageNumber(out: ByteArrayBuilder, id: Int) {
        when {
            (id ushr 8) == 0xFFFFFF -> { out.writeByte(0xFF); out.writeByte(0xFF); out.writeByte(0xFF); out.writeByte(id and 0xFF) }
            (id ushr 16) == 0xFFFF -> { out.writeByte(0xFF); out.writeByte(0xFF); out.writeByte((id ushr 8) and 0xFF); out.writeByte(id and 0xFF) }
            (id ushr 8) == 0xFF -> { out.writeByte(0xFF); out.writeByte(id and 0xFF) }
            else -> out.writeByte(id and 0xFF)
        }
    }

    private fun readMessageNumber(p: ByteArray): Pair<Int, Int> {
        fun b(i: Int): Int { require(i < p.size) { "Truncated message number" }; return p[i].toInt() and 0xFF }
        val b0 = b(0)
        if (b0 != 0xFF) return b0 to 1
        val b1 = b(1)
        if (b1 != 0xFF) return (0xFF00 or b1) to 2
        val b2 = b(2)
        val b3 = b(3)
        return if (b2 == 0xFF) ((0xFFFFFF00L or b3.toLong()).toInt() to 4)
        else ((0xFFFF0000L or ((b2 shl 8) or b3).toLong()).toInt() to 4)
    }

    fun zeroDecode(src: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArrayBuilder((to - from) * 2)
        var i = from
        while (i < to) {
            val b = src[i++]
            if (b.toInt() == 0) {
                // A zero is followed by a repeat count; a missing count means one zero.
                val n = if (i < to) src[i++].toInt() and 0xFF else 1
                repeat(n) { out.writeByte(0) }
            } else out.writeByte(b.toInt())
        }
        return out.toByteArray()
    }

    fun zeroEncode(src: ByteArray): ByteArray {
        val out = ByteArrayBuilder(src.size)
        var i = 0
        while (i < src.size) {
            if (src[i].toInt() == 0) {
                var run = 0
                while (i < src.size && src[i].toInt() == 0 && run < 255) { run++; i++ }
                out.writeByte(0); out.writeByte(run)
            } else out.writeByte(src[i++].toInt())
        }
        return out.toByteArray()
    }
}

/** Little-endian field writer for message bodies. */
class WireWriter {
    private val out = ByteArrayBuilder()
    fun u8(v: Int) = apply { out.writeByte(v and 0xFF) }
    fun bool(v: Boolean) = u8(if (v) 1 else 0)
    fun u16(v: Int) = apply { out.writeByte(v and 0xFF); out.writeByte((v ushr 8) and 0xFF) }
    fun u32(v: Long) = apply { for (s in 0..24 step 8) out.writeByte(((v ushr s) and 0xFF).toInt()) }
    fun s32(v: Int) = u32(v.toLong() and 0xFFFFFFFFL)
    fun u64(v: Long) = apply { for (s in 0..56 step 8) out.writeByte(((v ushr s) and 0xFF).toInt()) }
    fun f32(v: Float) = s32(java.lang.Float.floatToIntBits(v))
    fun uuid(v: Uuid) = apply {
        // UUIDs travel as 16 raw bytes, most significant first.
        for (s in 56 downTo 0 step 8) out.writeByte(((v.mostSignificantBits ushr s) and 0xFF).toInt())
        for (s in 56 downTo 0 step 8) out.writeByte(((v.leastSignificantBits ushr s) and 0xFF).toInt())
    }
    fun vec3(x: Float, y: Float, z: Float) = apply { f32(x); f32(y); f32(z) }
    /** A packed quaternion: x, y, z only; w is implied. */
    fun quat(x: Float, y: Float, z: Float) = vec3(x, y, z)
    fun bytes(b: ByteArray) = apply { out.writeBytes(b) }
    /** Variable field with a 1-byte length. Text is NUL-terminated, as the simulator expects. */
    fun str1(s: String) = apply { val b = s.toByteArray(Charsets.UTF_8) + 0; require(b.size <= 255) { "Text too long" }; u8(b.size); out.writeBytes(b) }
    fun str2(s: String) = apply { val b = s.toByteArray(Charsets.UTF_8) + 0; require(b.size <= 65535) { "Text too long" }; u16(b.size); out.writeBytes(b) }
    fun bin1(b: ByteArray) = apply { require(b.size <= 255); u8(b.size); out.writeBytes(b) }
    fun bin2(b: ByteArray) = apply { require(b.size <= 65535); u16(b.size); out.writeBytes(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Little-endian field reader for message bodies. Throws [IllegalArgumentException] on truncated data. */
class WireReader(bytes: ByteArray) {
    private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val remaining: Int get() = buf.remaining()

    private inline fun <T> guard(n: Int, f: () -> T): T {
        require(buf.remaining() >= n) { "Truncated message" }
        return f()
    }
    fun u8() = guard(1) { buf.get().toInt() and 0xFF }
    fun bool() = u8() != 0
    fun u16() = guard(2) { buf.short.toInt() and 0xFFFF }
    fun s16() = guard(2) { buf.short.toInt() }
    fun u32() = guard(4) { buf.int.toLong() and 0xFFFFFFFFL }
    fun s32() = guard(4) { buf.int }
    fun u64() = guard(8) { buf.long }
    fun f32() = guard(4) { buf.float }
    fun uuid(): Uuid = guard(16) {
        var msb = 0L; var lsb = 0L
        repeat(8) { msb = (msb shl 8) or (buf.get().toLong() and 0xFF) }
        repeat(8) { lsb = (lsb shl 8) or (buf.get().toLong() and 0xFF) }
        Uuid(msb, lsb)
    }
    fun vec3(): FloatArray = floatArrayOf(f32(), f32(), f32())
    fun bytes(n: Int): ByteArray = guard(n) { ByteArray(n).also { buf.get(it) } }
    fun str1(): String = text(bytes(u8()))
    fun str2(): String = text(bytes(u16()))
    fun bin1(): ByteArray = bytes(u8())
    fun bin2(): ByteArray = bytes(u16())
    /** IPADDR fields are 4 bytes in network order. */
    fun ipv4(): String = bytes(4).joinToString(".") { (it.toInt() and 0xFF).toString() }
    /** IPPORT fields are 2 bytes in network order. */
    fun port(): Int { val b = bytes(2); return ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF) }

    private fun text(b: ByteArray): String {
        var end = b.size
        while (end > 0 && b[end - 1].toInt() == 0) end--
        return String(b, 0, end, Charsets.UTF_8)
    }
}

/** Bits of AgentUpdate.ControlFlags. */
object AgentControl {
    const val AT_POS = 0x1L
    const val AT_NEG = 0x2L
    const val LEFT_POS = 0x4L
    const val LEFT_NEG = 0x8L
    const val UP_POS = 0x10L
    const val UP_NEG = 0x20L
    const val FAST_AT = 0x400L
    const val FLY = 0x2000L
    const val ALWAYS_RUN = 0x80000L
}
