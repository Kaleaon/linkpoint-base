package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.io.ByteArrayBuilder
import app.linkpoint.core.io.ByteCursor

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
    val SendXferPacket = high(18)
    val ConfirmXferPacket = high(19)
    val AvatarAnimation = high(20)
    val ParcelProperties = high(23)
    val SoundTrigger = high(29)

    /** An animesh object's running animations (ObjectAnimation, High 30, Trusted, Unencoded, sim → viewer — U-58): the signaled animations with their sequence ids, a strict subset of AvatarAnimation (no source/event blocks). */
    val ObjectAnimation = high(30)

    /** Per-face material overrides (GenericStreamingMessage, High 31): Method U16 + Data Variable 2; method 0x4175 carries the overrides. */
    val GenericStreamingMessage = high(31)

    /** Game controller state for scripts (GameControlData, High 33, NotTrusted, Zerocoded, unreliable — U-55). Send-only: no parse arm. */
    val GameControlData = high(33)

    /** The deprecated predecessor (GameControlInput, High 32): the template says "remove once all simulators support GameControlData". Never sent — kept so the wire table is complete. */
    val GameControlInput = high(32)
    val ObjectAdd = medium(1)
    val MultipleObjectUpdate = medium(2)
    val RequestMultipleObjects = medium(3)

    /** Ask for one object's extended properties (RequestObjectPropertiesFamily, Medium 5, zerocoded). */
    val RequestObjectPropertiesFamily = medium(5)
    val CoarseLocationUpdate = medium(6)
    val CrossedRegion = medium(7)

    /** One object's extended properties (ObjectPropertiesFamily, Medium 10, zerocoded). */
    val ObjectPropertiesFamily = medium(10)
    val AttachedSound = medium(13)
    val AttachedSoundGainChange = medium(14)
    val PreloadSound = medium(15)
    val UseCircuitCode = low(3)
    val DirFindQuery = low(31)
    val DirPlacesQuery = low(33)
    val DirPlacesReply = low(35)
    val DirPeopleReply = low(36)
    val DirEventsReply = low(37)
    val GroupNoticesListRequest = low(58)
    val GroupNoticesListReply = low(59)
    val GroupNoticeRequest = low(60)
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

    /** Delete objects by local id (ObjectDelete, Low 89): AgentData (Force BOOL) + one ObjectData block per id. */
    val ObjectDelete = low(89)
    val ObjectShape = low(98)

    /** Set an object's extra parameters (ObjectExtraParams, Low 99): one ObjectData block per object. */
    val ObjectExtraParams = low(99)
    val ObjectSelect = low(110)
    val ObjectDeselect = low(111)

    /** Attach an in-world object to our avatar (ObjectAttach, Low 112): AgentData (AttachmentPoint U8) + ObjectData (ObjectLocalID U32, Rotation LLQuaternion, 12 bytes packed). */
    val ObjectAttach = low(112)

    /** Detach an attachment, marking its inventory item not worn (ObjectDetach, Low 113). */
    val ObjectDetach = low(113)

    /** Drop an attachment onto the ground (ObjectDrop, Low 114). */
    val ObjectDrop = low(114)
    val ObjectLink = low(115)
    val ObjectDelink = low(116)
    val ObjectGrab = low(117)
    val ObjectGrabUpdate = low(118)
    val ObjectDeGrab = low(119)
    val ScriptAnswerYes = low(132)
    val ChatFromSimulator = low(139)
    val RegionHandshake = low(148)
    val RequestXfer = low(156)
    val AbortXfer = low(157)
    val RegionHandshakeReply = low(149)
    val AvatarAppearance = low(158)
    val RequestPayPrice = low(161)
    val PayPriceReply = low(162)
    val KickUser = low(163)
    val AvatarPropertiesRequest = low(169)
    val AvatarPropertiesReply = low(171)
    val AvatarInterestsReply = low(172)
    val AvatarGroupsReply = low(173)
    val AvatarNotesReply = low(176)
    val AvatarNotesUpdate = low(177)
    val AvatarPicksReply = low(178)
    val PickInfoReply = low(184)
    val AvatarClassifiedReply = low(42)
    val ClassifiedInfoRequest = low(43)
    val ClassifiedInfoReply = low(44)
    val ScriptQuestion = low(188)
    val ScriptDialog = low(190)
    val ScriptDialogReply = low(191)
    val LoadURL = low(194)
    val ParcelPropertiesUpdate = low(198)
    private const val ESTATE_COVENANT_REQUEST_LOW = 203
    private const val ESTATE_COVENANT_REPLY_LOW = 204
    private const val PARCEL_DEED_TO_GROUP_LOW = 207
    private const val PARCEL_RELEASE_LOW = 212

    val EstateCovenantRequest = low(ESTATE_COVENANT_REQUEST_LOW)
    val EstateCovenantReply = low(ESTATE_COVENANT_REPLY_LOW)
    val ParcelBuyPass = low(206)
    val ParcelDeedToGroup = low(PARCEL_DEED_TO_GROUP_LOW)
    val ParcelReclaim = low(208)
    val ParcelDivide = low(211)
    val ParcelRelease = low(PARCEL_RELEASE_LOW)
    val ParcelBuy = low(213)
    val UUIDNameRequest = low(235)
    val UUIDNameReply = low(236)
    val CompleteAgentMovement = low(249)
    val AgentMovementComplete = low(250)
    val LogoutRequest = low(252)
    val LogoutReply = low(253)
    val ImprovedInstantMessage = low(254)
    val RetrieveInstantMessages = low(255)
    val GenericMessage = low(261)
    val MuteListRequest = low(262)
    val UpdateMuteListEntry = low(263)
    val RemoveMuteListEntry = low(264)
    val UpdateInventoryItem = low(266)
    val UpdateCreateInventoryItem = low(267)
    val MoveInventoryItem = low(268)
    val CopyInventoryItem = low(269)
    val RemoveInventoryItem = low(270)
    val CreateInventoryFolder = low(273)
    val UpdateInventoryFolder = low(274)
    val MoveInventoryFolder = low(275)
    val RemoveInventoryFolder = low(276)
    val BulkUpdateInventory = low(281)
    val RemoveInventoryObjects = low(284)
    val MoveTaskInventory = low(288)
    val RequestTaskInventory = low(289)
    val ReplyTaskInventory = low(290)
    val DeRezObject = low(291)
    val AcceptFriendship = low(297)
    val DeclineFriendship = low(298)
    val TerminateFriendship = low(300)
    val CreateInventoryItem = low(305)
    val RegionHandleRequest = low(309)
    val MoneyTransferRequest = low(311)
    val MoneyBalanceRequest = low(313)
    val MoneyBalanceReply = low(314)
    val MuteListUpdate = low(318)
    val UseCachedMuteList = low(319)
    val GrantUserRights = low(320)
    val ChangeUserRights = low(321)
    val OnlineNotification = low(322)
    val OfflineNotification = low(323)

    /** Simulator → dataserver only (UpdateAttachment, Low 331): never sent by a viewer. */
    val UpdateAttachment = low(331)

    /** Simulator → dataserver only (RemoveAttachment, Low 332): never sent by a viewer. */
    val RemoveAttachment = low(332)
    val CreateGroupRequest = low(339)
    val CreateGroupReply = low(340)
    val UpdateGroupInfo = low(341)
    val GroupRoleChanges = low(342)
    val JoinGroupRequest = low(343)
    val JoinGroupReply = low(344)
    val EjectGroupMemberRequest = low(345)
    val EjectGroupMemberReply = low(346)
    val LeaveGroupRequest = low(347)
    val LeaveGroupReply = low(348)
    val InviteGroupRequest = low(349)
    val InviteGroupResponse = low(350)
    val GroupProfileRequest = low(351)
    val GroupProfileReply = low(352)
    val GroupMembersRequest = low(366)
    val GroupMembersReply = low(367)
    val ActivateGroup = low(368)
    val SetGroupAcceptNotices = low(370)
    val GroupRoleDataRequest = low(371)
    val GroupRoleDataReply = low(372)
    val GroupTitlesRequest = low(375)
    val GroupTitlesReply = low(376)
    val GroupTitleUpdate = low(377)
    val AgentWearablesUpdate = low(382)
    val GroupDataUpdate = low(388)
    val AgentGroupDataUpdate = low(389)
    val AgentIsNowWearing = low(383)

    /** Rez one inventory object as an attachment (RezSingleAttachmentFromInv, Low 395). */
    val RezSingleAttachmentFromInv = low(395)

    /** Rez up to four inventory objects as attachments in one compound message (RezMultipleAttachmentsFromInv, Low 396). */
    val RezMultipleAttachmentsFromInv = low(396)

    /** Detach an attachment back into inventory by item id (DetachAttachmentIntoInv, Low 397). */
    val DetachAttachmentIntoInv = low(397)

    /** "Make New Outfit": copy worn attachments into a new folder (CreateNewOutfitAttachments, Low 398). */
    val CreateNewOutfitAttachments = low(398)
    val MapNameRequest = low(408)
    val MapBlockReply = low(409)
    val ParcelMediaCommandMessage = low(419)
    val ParcelMediaUpdate = low(420)
    val LinkInventoryItem = low(426)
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

    fun encode(
        sequence: Int,
        flags: Int,
        messageId: Int,
        body: ByteArray,
        appendedAcks: List<Int> = emptyList(),
    ): ByteArray {
        val ackCount = appendedAcks.size
        val msgNumSize = messageNumberSize(messageId)
        val ackBytes = if (ackCount > 0) ackCount * 4 + 1 else 0
        val out = ByteArray(HEADER + msgNumSize + body.size + ackBytes)
        var f = flags and PacketFlags.ZEROCODE.inv() and PacketFlags.ACK.inv()
        if (ackCount > 0) f = f or PacketFlags.ACK
        out[0] = f.toByte()
        out[1] = (sequence ushr 24).toByte()
        out[2] = (sequence ushr 16).toByte()
        out[3] = (sequence ushr 8).toByte()
        out[4] = sequence.toByte()
        out[5] = 0 // no extra header
        var pos = writeMessageNumber(out, HEADER, messageId)
        body.copyInto(out, pos)
        pos += body.size
        if (ackCount > 0) {
            for (i in 0 until ackCount) {
                val a = appendedAcks[i]
                out[pos++] = (a ushr 24).toByte()
                out[pos++] = (a ushr 16).toByte()
                out[pos++] = (a ushr 8).toByte()
                out[pos++] = a.toByte()
            }
            out[pos] = ackCount.toByte()
        }
        return out
    }

    /** Encode with zero-coding (runs of zero bytes collapsed), as the simulator does for large messages. */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun encodeZeroCoded(
        sequence: Int,
        flags: Int,
        messageId: Int,
        body: ByteArray,
    ): ByteArray {
        val msgNumSize = messageNumberSize(messageId)
        val m0: Int
        val m1: Int
        val m2: Int
        val m3: Int
        when {
            (messageId ushr 8) == 0xFFFFFF -> {
                m0 = 0xFF
                m1 = 0xFF
                m2 = 0xFF
                m3 = messageId and 0xFF
            }
            (messageId ushr 16) == 0xFFFF -> {
                m0 = 0xFF
                m1 = 0xFF
                m2 = (messageId ushr 8) and 0xFF
                m3 = messageId and 0xFF
            }
            (messageId ushr 8) == 0xFF -> {
                m0 = 0xFF
                m1 = messageId and 0xFF
                m2 = 0
                m3 = 0
            }
            else -> {
                m0 = messageId and 0xFF
                m1 = 0
                m2 = 0
                m3 = 0
            }
        }

        // Pass 1: compute exact zero-coded length across [messageNumber] + body.
        var encodedLen = 0
        var zeroRun = 0
        for (i in 0 until msgNumSize) {
            val b =
                when (i) {
                    0 -> m0
                    1 -> m1
                    2 -> m2
                    else -> m3
                }
            if (b == 0) {
                zeroRun++
                if (zeroRun == 255) {
                    encodedLen += 2
                    zeroRun = 0
                }
            } else {
                if (zeroRun > 0) {
                    encodedLen += 2
                    zeroRun = 0
                }
                encodedLen++
            }
        }
        for (i in body.indices) {
            if (body[i].toInt() == 0) {
                zeroRun++
                if (zeroRun == 255) {
                    encodedLen += 2
                    zeroRun = 0
                }
            } else {
                if (zeroRun > 0) {
                    encodedLen += 2
                    zeroRun = 0
                }
                encodedLen++
            }
        }
        if (zeroRun > 0) encodedLen += 2

        // Pass 2: allocate once and write header + zero-coded payload directly.
        val out = ByteArray(HEADER + encodedLen)
        out[0] = ((flags or PacketFlags.ZEROCODE) and PacketFlags.ACK.inv()).toByte()
        out[1] = (sequence ushr 24).toByte()
        out[2] = (sequence ushr 16).toByte()
        out[3] = (sequence ushr 8).toByte()
        out[4] = sequence.toByte()
        out[5] = 0
        var pos = HEADER
        zeroRun = 0
        for (i in 0 until msgNumSize) {
            val b =
                when (i) {
                    0 -> m0
                    1 -> m1
                    2 -> m2
                    else -> m3
                }
            if (b == 0) {
                zeroRun++
                if (zeroRun == 255) {
                    out[pos++] = 0
                    out[pos++] = 255.toByte()
                    zeroRun = 0
                }
            } else {
                if (zeroRun > 0) {
                    out[pos++] = 0
                    out[pos++] = zeroRun.toByte()
                    zeroRun = 0
                }
                out[pos++] = b.toByte()
            }
        }
        for (i in body.indices) {
            val b = body[i]
            if (b.toInt() == 0) {
                zeroRun++
                if (zeroRun == 255) {
                    out[pos++] = 0
                    out[pos++] = 255.toByte()
                    zeroRun = 0
                }
            } else {
                if (zeroRun > 0) {
                    out[pos++] = 0
                    out[pos++] = zeroRun.toByte()
                    zeroRun = 0
                }
                out[pos++] = b
            }
        }
        if (zeroRun > 0) {
            out[pos++] = 0
            out[pos] = zeroRun.toByte()
        }
        return out
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun decode(
        data: ByteArray,
        length: Int = data.size,
    ): Packet {
        require(length >= HEADER + 1) { "Packet too short" }
        val flags = data[0].toInt() and 0xFF
        val seq =
            ((data[1].toInt() and 0xFF) shl 24) or ((data[2].toInt() and 0xFF) shl 16) or
                ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        val extra = data[5].toInt() and 0xFF
        var end = length
        val acks: List<Int> =
            if (flags and PacketFlags.ACK != 0) {
                val count = data[end - 1].toInt() and 0xFF
                end -= 1
                require(end - count * 4 >= HEADER + extra) { "Bad appended ack count" }
                val list =
                    if (count == 0) {
                        emptyList()
                    } else {
                        ArrayList<Int>(count).also { out ->
                            for (i in 0 until count) {
                                val at = end - (count - i) * 4
                                out.add(
                                    ((data[at].toInt() and 0xFF) shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
                                        ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF),
                                )
                            }
                        }
                    }
                end -= count * 4
                list
            } else {
                emptyList()
            }
        val start = HEADER + extra
        require(start < end) { "Packet has no message" }
        if (flags and PacketFlags.ZEROCODE == 0) {
            val used = messageNumberLength(data, start, end)
            val id = readMessageNumberAt(data, start, used)
            return Packet(flags, seq, id, data.copyOfRange(start + used, end), acks)
        }

        // Zero-coded: pass 1 computes total decoded size and captures the first 4 decoded bytes.
        var decodedLen = 0
        var b0 = 0
        var b1 = 0
        var b2 = 0
        var b3 = 0
        var i = start
        while (i < end) {
            val v = data[i++].toInt() and 0xFF
            if (v == 0) {
                val n = if (i < end) data[i++].toInt() and 0xFF else 1
                decodedLen += n
            } else {
                when (decodedLen) {
                    0 -> b0 = v
                    1 -> b1 = v
                    2 -> b2 = v
                    3 -> b3 = v
                }
                decodedLen++
            }
        }
        require(decodedLen >= 1) { "Truncated message number" }
        val used: Int
        val id: Int
        if (b0 != 0xFF) {
            used = 1
            id = b0
        } else {
            require(decodedLen >= 2) { "Truncated message number" }
            if (b1 != 0xFF) {
                used = 2
                id = 0xFF00 or b1
            } else {
                require(decodedLen >= 4) { "Truncated message number" }
                used = 4
                id =
                    if (b2 == 0xFF) {
                        (0xFFFFFF00L or b3.toLong()).toInt()
                    } else {
                        (0xFFFF0000L or ((b2 shl 8) or b3).toLong()).toInt()
                    }
            }
        }
        // Pass 2: allocate only the message body (zero-initialized) and write decoded non-zero bytes.
        val body = ByteArray(decodedLen - used)
        var decodedPos = 0
        i = start
        while (i < end) {
            val b = data[i++]
            if (b.toInt() == 0) {
                val n = if (i < end) data[i++].toInt() and 0xFF else 1
                decodedPos += n
            } else {
                if (decodedPos >= used) body[decodedPos - used] = b
                decodedPos++
            }
        }
        return Packet(flags, seq, id, body, acks)
    }

    private fun messageNumberSize(id: Int): Int =
        when {
            (id ushr 8) == 0xFFFFFF -> 4
            (id ushr 16) == 0xFFFF -> 4
            (id ushr 8) == 0xFF -> 2
            else -> 1
        }

    private fun writeMessageNumber(
        dst: ByteArray,
        offset: Int,
        id: Int,
    ): Int =
        when {
            (id ushr 8) == 0xFFFFFF -> {
                dst[offset] = 0xFF.toByte()
                dst[offset + 1] = 0xFF.toByte()
                dst[offset + 2] = 0xFF.toByte()
                dst[offset + 3] = (id and 0xFF).toByte()
                offset + 4
            }
            (id ushr 16) == 0xFFFF -> {
                dst[offset] = 0xFF.toByte()
                dst[offset + 1] = 0xFF.toByte()
                dst[offset + 2] = ((id ushr 8) and 0xFF).toByte()
                dst[offset + 3] = (id and 0xFF).toByte()
                offset + 4
            }
            (id ushr 8) == 0xFF -> {
                dst[offset] = 0xFF.toByte()
                dst[offset + 1] = (id and 0xFF).toByte()
                offset + 2
            }
            else -> {
                dst[offset] = (id and 0xFF).toByte()
                offset + 1
            }
        }

    private fun messageNumberLength(
        data: ByteArray,
        offset: Int,
        end: Int,
    ): Int {
        require(offset < end) { "Truncated message number" }
        val b0 = data[offset].toInt() and 0xFF
        return if (b0 != 0xFF) {
            1
        } else {
            require(offset + 1 < end) { "Truncated message number" }
            val b1 = data[offset + 1].toInt() and 0xFF
            if (b1 != 0xFF) {
                2
            } else {
                require(offset + 3 < end) { "Truncated message number" }
                4
            }
        }
    }

    private fun readMessageNumberAt(
        data: ByteArray,
        offset: Int,
        used: Int,
    ): Int =
        when (used) {
            1 -> data[offset].toInt() and 0xFF
            2 -> 0xFF00 or (data[offset + 1].toInt() and 0xFF)
            else -> {
                val b2 = data[offset + 2].toInt() and 0xFF
                val b3 = data[offset + 3].toInt() and 0xFF
                if (b2 == 0xFF) {
                    (0xFFFFFF00L or b3.toLong()).toInt()
                } else {
                    (0xFFFF0000L or ((b2 shl 8) or b3).toLong()).toInt()
                }
            }
        }

    fun zeroDecode(
        src: ByteArray,
        from: Int,
        to: Int,
    ): ByteArray {
        var decodedLen = 0
        var i = from
        while (i < to) {
            if (src[i++].toInt() == 0) {
                // A zero is followed by a repeat count; a missing count means one zero.
                val n = if (i < to) src[i++].toInt() and 0xFF else 1
                decodedLen += n
            } else {
                decodedLen++
            }
        }
        val out = ByteArray(decodedLen)
        var pos = 0
        i = from
        while (i < to) {
            val b = src[i++]
            if (b.toInt() == 0) {
                val n = if (i < to) src[i++].toInt() and 0xFF else 1
                pos += n
            } else {
                out[pos++] = b
            }
        }
        return out
    }

    fun zeroEncode(src: ByteArray): ByteArray {
        var encodedLen = 0
        var i = 0
        while (i < src.size) {
            if (src[i].toInt() == 0) {
                var run = 0
                while (i < src.size && src[i].toInt() == 0 && run < 255) {
                    run++
                    i++
                }
                encodedLen += 2
            } else {
                encodedLen++
                i++
            }
        }
        val out = ByteArray(encodedLen)
        var pos = 0
        i = 0
        while (i < src.size) {
            val b = src[i]
            if (b.toInt() == 0) {
                var run = 0
                while (i < src.size && src[i].toInt() == 0 && run < 255) {
                    run++
                    i++
                }
                out[pos++] = 0
                out[pos++] = run.toByte()
            } else {
                out[pos++] = b
                i++
            }
        }
        return out
    }
}

/** Little-endian field writer for message bodies. */
class WireWriter {
    private val out = ByteArrayBuilder()

    fun u8(v: Int) = apply { out.writeByte(v and 0xFF) }

    fun bool(v: Boolean) = u8(if (v) 1 else 0)

    fun u16(v: Int) =
        apply {
            out.writeByte(v and 0xFF)
            out.writeByte((v ushr 8) and 0xFF)
        }

    /** A signed 16-bit field, little-endian (GameControlData axis values). */
    fun s16(v: Int) = u16(v and 0xFFFF)

    fun u32(v: Long) = apply { for (s in 0..24 step 8) out.writeByte(((v ushr s) and 0xFF).toInt()) }

    fun s32(v: Int) = u32(v.toLong() and 0xFFFFFFFFL)

    fun u64(v: Long) = apply { for (s in 0..56 step 8) out.writeByte(((v ushr s) and 0xFF).toInt()) }

    fun f32(v: Float) = s32(v.toBits())

    /** An F64 field (LLVector3d components): little-endian, like every scalar here — LibreMetaverse's Vector3d.FromBytes reads the same order. */
    fun f64(v: Double) = u64(v.toBits())

    fun vec3d(
        x: Double,
        y: Double,
        z: Double,
    ) = apply {
        f64(x)
        f64(y)
        f64(z)
    }

    fun uuid(v: Uuid) =
        apply {
            // UUIDs travel as 16 raw bytes, most significant first.
            for (s in 56 downTo 0 step 8) out.writeByte(((v.mostSignificantBits ushr s) and 0xFF).toInt())
            for (s in 56 downTo 0 step 8) out.writeByte(((v.leastSignificantBits ushr s) and 0xFF).toInt())
        }

    fun vec3(
        x: Float,
        y: Float,
        z: Float,
    ) = apply {
        f32(x)
        f32(y)
        f32(z)
    }

    /** A packed quaternion: x, y, z only; w is implied. A template LLQuaternion field is 12 bytes on the wire —
     * the message system packs it (viewer lltemplatemessagebuilder.cpp addQuat: packToVector3, sizeof(LLVector3);
     * libomv PacketSourceGenerator: LLQuaternion => 12, Quaternion(bytes, i, true), i += 12). F268.1 claimed
     * four floats and was WITHDRAWN (F269.1): the 3-float form was correct all along. */
    fun quat(
        x: Float,
        y: Float,
        z: Float,
    ) = vec3(x, y, z)

    fun bytes(b: ByteArray) = apply { out.writeBytes(b) }

    /** Variable field with a 1-byte length. Text is NUL-terminated, as the simulator expects. */
    fun str1(s: String) =
        apply {
            val b =
                s.encodeToByteArray() + 0
            require(b.size <= 255) { "Text too long" }
            u8(b.size)
            out.writeBytes(b)
        }

    fun str2(s: String) =
        apply {
            val b =
                s.encodeToByteArray() + 0
            require(b.size <= 65535) { "Text too long" }
            u16(b.size)
            out.writeBytes(b)
        }

    fun bin1(b: ByteArray) =
        apply {
            require(b.size <= 255)
            u8(b.size)
            out.writeBytes(b)
        }

    fun bin2(b: ByteArray) =
        apply {
            require(b.size <= 65535)
            u16(b.size)
            out.writeBytes(b)
        }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Little-endian field reader for message bodies. Throws [IllegalArgumentException] on truncated data. */
class WireReader(
    bytes: ByteArray,
) {
    // Seam #6: the common cursor replaces the LE ByteBuffer (docs/BYTEBUFFER-SEAM-DESIGN.md).
    private val cur = ByteCursor(bytes, truncatedMessage = "Truncated message")
    val remaining: Int get() = cur.remaining
    val position: Int get() = cur.pos

    private inline fun <T> guard(
        n: Int,
        f: () -> T,
    ): T {
        require(cur.remaining >= n) { "Truncated message" }
        return f()
    }

    fun u8() = guard(1) { cur.u8() }

    fun bool() = u8() != 0

    fun u16() = guard(2) { cur.u16LE() }

    fun s16() = guard(2) { cur.s16LE() }

    fun u32() = guard(4) { cur.u32LE() }

    fun s32() = guard(4) { cur.s32LE() }

    fun u64() = guard(8) { cur.u64LE() }

    fun f32() = guard(4) { cur.f32LE() }

    fun f64() = guard(8) { Double.fromBits(cur.u64LE()) }

    fun vec3d(): DoubleArray = doubleArrayOf(f64(), f64(), f64())

    fun uuid(): Uuid =
        guard(16) {
            var msb = 0L
            var lsb = 0L
            repeat(8) { msb = (msb shl 8) or cur.u8().toLong() }
            repeat(8) { lsb = (lsb shl 8) or cur.u8().toLong() }
            Uuid(msb, lsb)
        }

    fun vec3(): FloatArray = floatArrayOf(f32(), f32(), f32())

    fun bytes(n: Int): ByteArray = guard(n) { cur.bytes(n) }

    fun skip(n: Int) {
        cur.skip(n)
    }

    fun sliceStart(n: Int): Int = cur.sliceStart(n)

    fun str1(): String {
        val len = u8()
        val start = cur.sliceStart(len)
        return text(cur.data, start, start + len)
    }

    fun str2(): String {
        val len = u16()
        val start = cur.sliceStart(len)
        return text(cur.data, start, start + len)
    }

    fun bin1(): ByteArray = bytes(u8())

    fun bin2(): ByteArray = bytes(u16())

    /** IPADDR fields are 4 bytes in network order. */
    fun ipv4(): String = bytes(4).joinToString(".") { (it.toInt() and 0xFF).toString() }

    /** IPPORT fields are 2 bytes in network order. */
    fun port(): Int = guard(2) { (cur.u8() shl 8) or cur.u8() }

    private fun text(
        b: ByteArray,
        start: Int,
        end: Int,
    ): String {
        var e = end
        while (e > start && b[e - 1].toInt() == 0) e--
        return b.decodeToString(start, e)
    }
}

/**
 * The 32 AGENT_CONTROL_* bits, verbatim from the official viewer's
 * indra_constants.h:290–357 (@ cf586871, post-26.5-release). The base used
 * to carry only 9 of them — and its tenth, ALWAYS_RUN = 0x80000L, was not a
 * viewer flag at all: bit 19 is AGENT_CONTROL_NUDGE_AT_POS, and there is no
 * ALWAYS_RUN anywhere in the viewer (F295.1). "Always run" is a client-side
 * setting; run on the wire is just FAST_AT, driven by the game-control
 * 0.9/0.7 stick-magnitude hysteresis (U-55). ALWAYS_RUN is deleted here,
 * not deprecated: every fast AgentUpdate the base sent before this carried a
 * spurious nudge impulse bit alongside FAST_AT.
 */
object AgentControl {
    const val AT_POS = 0x1L
    const val AT_NEG = 0x2L
    const val LEFT_POS = 0x4L
    const val LEFT_NEG = 0x8L
    const val UP_POS = 0x10L
    const val UP_NEG = 0x20L
    const val PITCH_POS = 0x40L
    const val PITCH_NEG = 0x80L
    const val YAW_POS = 0x100L
    const val YAW_NEG = 0x200L
    const val FAST_AT = 0x400L
    const val FAST_LEFT = 0x800L
    const val FAST_UP = 0x1000L
    const val FLY = 0x2000L
    const val STOP = 0x4000L
    const val FINISH_ANIM = 0x8000L
    const val STAND_UP = 0x10000L
    const val SIT_ON_GROUND = 0x20000L
    const val MOUSELOOK = 0x40000L
    const val NUDGE_AT_POS = 0x80000L
    const val NUDGE_AT_NEG = 0x100000L
    const val NUDGE_LEFT_POS = 0x200000L
    const val NUDGE_LEFT_NEG = 0x400000L
    const val NUDGE_UP_POS = 0x800000L
    const val NUDGE_UP_NEG = 0x1000000L
    const val TURN_LEFT = 0x2000000L
    const val TURN_RIGHT = 0x4000000L
    const val AWAY = 0x8000000L
    const val LBUTTON_DOWN = 0x10000000L
    const val LBUTTON_UP = 0x20000000L
    const val ML_LBUTTON_DOWN = 0x40000000L
    const val ML_LBUTTON_UP = 0x80000000L
}
