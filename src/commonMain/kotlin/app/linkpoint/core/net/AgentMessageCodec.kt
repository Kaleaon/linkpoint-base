@file:Suppress("LongParameterList", "TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import kotlin.math.PI
import kotlin.math.sin

internal object AgentMessageCodec {
    private const val U32_MASK = 0xFFFFFFFFL
    private const val BYTE_MASK = 0xFF
    private const val MAX_U8_COUNT = 255
    private const val MAX_LURE_MESSAGE_LENGTH = 254
    private const val VEC3_SIZE = 3

    private fun agentData(
        agentId: Uuid,
        sessionId: Uuid,
    ) = WireWriter().uuid(agentId).uuid(sessionId)

    fun wrapAngle(a: Float): Float {
        val twoPi = (2.0 * PI).toFloat()
        var x = a % twoPi
        if (x > PI) {
            x -= twoPi
        } else if (x < -PI) {
            x += twoPi
        }
        return x
    }

    fun useCircuitCode(
        code: Int,
        sessionId: Uuid,
        agentId: Uuid,
    ) = Outgoing(
        Msg.UseCircuitCode,
        WireWriter()
            .u32(code.toLong() and U32_MASK)
            .uuid(sessionId)
            .uuid(agentId)
            .toByteArray(),
        true,
    )

    fun completeAgentMovement(
        agentId: Uuid,
        sessionId: Uuid,
        code: Int,
    ) = Outgoing(
        Msg.CompleteAgentMovement,
        agentData(agentId, sessionId).u32(code.toLong() and U32_MASK).toByteArray(),
        true,
    )

    fun regionHandshakeReply(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.RegionHandshakeReply, agentData(agentId, sessionId).u32(0).toByteArray(), true)

    fun agentThrottle(
        agentId: Uuid,
        sessionId: Uuid,
        code: Int,
        bps: List<Float>,
    ): Outgoing {
        val t = WireWriter().apply { bps.forEach { f32(it) } }.toByteArray()
        return Outgoing(
            Msg.AgentThrottle,
            agentData(agentId, sessionId)
                .u32(code.toLong() and U32_MASK)
                .u32(0)
                .bin1(t)
                .toByteArray(),
            true,
        )
    }

    fun agentUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        cameraX: Float,
        cameraY: Float,
        cameraZ: Float,
        farMeters: Float,
        controlFlags: Long,
        bodyYaw: Float,
    ): Outgoing {
        val w =
            agentData(agentId, sessionId)
                .quat(0f, 0f, sin(wrapAngle(bodyYaw) / 2f))
                .quat(0f, 0f, 0f)
                .u8(0)
                .vec3(cameraX, cameraY, cameraZ)
                .vec3(1f, 0f, 0f)
                .vec3(0f, 1f, 0f)
                .vec3(0f, 0f, 1f)
                .f32(farMeters)
                .u32(controlFlags)
                .u8(0)
        return Outgoing(Msg.AgentUpdate, w.toByteArray(), false)
    }

    fun gameControlData(
        agentId: Uuid,
        sessionId: Uuid,
        packet: Int,
        mode: Int,
        axes: List<Int>,
        buttons: Long,
        modeAxes: List<Int>,
        modeButtons: Long,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(packet and BYTE_MASK).u8(mode and BYTE_MASK)
        var n = axes.size
        while (n > 0 && axes[n - 1] == 0) n--
        w.u8(n)
        for (i in 0 until n) w.s16(axes[i])
        if (buttons != 0L) w.u8(1).u32(buttons) else w.u8(0)
        var m = modeAxes.size
        while (m > 0 && modeAxes[m - 1] == 0) m--
        w.u8(m)
        for (i in 0 until m) w.s16(modeAxes[i])
        if (modeButtons != 0L) w.u8(1).u32(modeButtons) else w.u8(0)
        return Outgoing(Msg.GameControlData, w.toByteArray(), false)
    }

    fun agentRequestSit(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        offsetX: Float,
        offsetY: Float,
        offsetZ: Float,
    ): Outgoing =
        Outgoing(
            Msg.AgentRequestSit,
            agentData(agentId, sessionId).uuid(targetId).vec3(offsetX, offsetY, offsetZ).toByteArray(),
            true,
        )

    fun chatFromViewer(
        agentId: Uuid,
        sessionId: Uuid,
        text: String,
        chatType: Int,
        channel: Int,
    ) = Outgoing(
        Msg.ChatFromViewer,
        agentData(agentId, sessionId)
            .str2(text)
            .u8(chatType)
            .s32(channel)
            .toByteArray(),
        true,
    )

    fun instantMessage(
        agentId: Uuid,
        sessionId: Uuid,
        fromName: String,
        toId: Uuid,
        text: String,
        dialog: Int,
        sessionIdForIm: Uuid,
        fromGroup: Boolean,
        binaryBucket: ByteArray,
    ) = Outgoing(
        Msg.ImprovedInstantMessage,
        agentData(agentId, sessionId)
            .bool(fromGroup)
            .uuid(toId)
            .u32(0)
            .uuid(Uuid.ZERO)
            .vec3(0f, 0f, 0f)
            .u8(0)
            .u8(dialog)
            .uuid(sessionIdForIm)
            .u32(0)
            .str1(fromName)
            .str2(text)
            .bin2(binaryBucket)
            .u32(0)
            .toByteArray(),
        true,
    )

    fun retrieveInstantMessages(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.RetrieveInstantMessages, agentData(agentId, sessionId).toByteArray(), true)

    fun startLure(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        message: String,
    ) = Outgoing(
        Msg.StartLure,
        agentData(agentId, sessionId)
            .u8(0)
            .str1(message.take(MAX_LURE_MESSAGE_LENGTH))
            .u8(1)
            .uuid(targetId)
            .toByteArray(),
        true,
    )

    fun teleportLureRequest(
        agentId: Uuid,
        sessionId: Uuid,
        lureId: Uuid,
        flags: Long,
    ) = Outgoing(Msg.TeleportLureRequest, agentData(agentId, sessionId).uuid(lureId).u32(flags).toByteArray(), true)

    fun acceptFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
        callingCardFolder: Uuid,
    ) = Outgoing(
        Msg.AcceptFriendship,
        agentData(agentId, sessionId)
            .uuid(transactionId)
            .u8(1)
            .uuid(callingCardFolder)
            .toByteArray(),
        true,
    )

    fun declineFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
    ) = Outgoing(Msg.DeclineFriendship, agentData(agentId, sessionId).uuid(transactionId).toByteArray(), true)

    fun scriptDialogReply(
        agentId: Uuid,
        sessionId: Uuid,
        objectId: Uuid,
        chatChannel: Int,
        buttonIndex: Int,
        buttonLabel: String,
    ) = Outgoing(
        Msg.ScriptDialogReply,
        agentData(agentId, sessionId)
            .uuid(objectId)
            .s32(chatChannel)
            .s32(buttonIndex)
            .str1(buttonLabel)
            .toByteArray(),
        true,
    )

    fun scriptAnswerYes(
        agentId: Uuid,
        sessionId: Uuid,
        taskId: Uuid,
        itemId: Uuid,
        questions: Int,
    ) = Outgoing(
        Msg.ScriptAnswerYes,
        agentData(agentId, sessionId)
            .uuid(taskId)
            .uuid(itemId)
            .s32(questions)
            .toByteArray(),
        true,
    )

    fun terminateFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        otherId: Uuid,
    ) = Outgoing(Msg.TerminateFriendship, agentData(agentId, sessionId).uuid(otherId).toByteArray(), true)

    fun grantUserRights(
        agentId: Uuid,
        sessionId: Uuid,
        friendId: Uuid,
        rights: Int,
    ) = Outgoing(
        Msg.GrantUserRights,
        agentData(agentId, sessionId)
            .u8(1)
            .uuid(friendId)
            .s32(rights)
            .toByteArray(),
        true,
    )

    fun teleportLandmark(
        agentId: Uuid,
        sessionId: Uuid,
        landmarkId: Uuid,
    ) = Outgoing(Msg.TeleportLandmarkRequest, agentData(agentId, sessionId).uuid(landmarkId).toByteArray(), true)

    fun uuidNameRequest(ids: List<Uuid>): Outgoing {
        require(ids.size in 1..MAX_U8_COUNT) { "1..255 ids per request" }
        val w = WireWriter().u8(ids.size)
        ids.forEach { w.uuid(it) }
        return Outgoing(Msg.UUIDNameRequest, w.toByteArray(), true)
    }

    fun dirFindQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        queryStart: Int,
    ) = Outgoing(
        Msg.DirFindQuery,
        agentData(agentId, sessionId)
            .uuid(queryId)
            .str1(text)
            .u32(flags.toLong() and U32_MASK)
            .s32(queryStart)
            .toByteArray(),
        true,
    )

    fun dirPlacesQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        category: Int,
        simName: String,
        queryStart: Int,
    ) = Outgoing(
        Msg.DirPlacesQuery,
        agentData(agentId, sessionId)
            .uuid(queryId)
            .str1(text)
            .u32(flags.toLong() and U32_MASK)
            .u8(category)
            .str1(simName)
            .s32(queryStart)
            .toByteArray(),
        true,
    )

    fun dirClassifiedQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        category: Int,
        queryStart: Int,
    ) = Outgoing(
        Msg.DirClassifiedQuery,
        agentData(agentId, sessionId)
            .uuid(queryId)
            .str1(text)
            .u32(flags.toLong() and U32_MASK)
            .u32(category.toLong() and U32_MASK)
            .s32(queryStart)
            .toByteArray(),
        true,
    )

    fun dirLandQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        flags: Int,
        searchType: Int,
        price: Int,
        area: Int,
        queryStart: Int,
    ) = Outgoing(
        Msg.DirLandQuery,
        agentData(agentId, sessionId)
            .uuid(queryId)
            .u32(flags.toLong() and U32_MASK)
            .u32(searchType.toLong() and U32_MASK)
            .s32(price)
            .s32(area)
            .s32(queryStart)
            .toByteArray(),
        true,
    )

    fun parcelInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        parcelId: Uuid,
    ) = Outgoing(
        Msg.ParcelInfoRequest,
        agentData(agentId, sessionId).uuid(parcelId).toByteArray(),
        true,
    )

    fun eventInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        eventId: Long,
    ) = Outgoing(
        Msg.EventInfoRequest,
        agentData(agentId, sessionId).u32(eventId and U32_MASK).toByteArray(),
        true,
    )

    fun moneyBalanceRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.MoneyBalanceRequest, agentData(agentId, sessionId).uuid(Uuid.ZERO).toByteArray(), true)

    fun moneyTransferRequest(
        agentId: Uuid,
        sessionId: Uuid,
        destId: Uuid,
        amount: Int,
        transactionType: Int,
        flags: Int,
        description: String,
    ) = Outgoing(
        Msg.MoneyTransferRequest,
        agentData(agentId, sessionId)
            .uuid(agentId)
            .uuid(destId)
            .u8(flags)
            .s32(amount)
            .u8(0)
            .u8(0)
            .s32(transactionType)
            .str1(description)
            .toByteArray(),
        true,
    )

    /**
     * Request a scripted object's pay prices (RequestPayPrice, Low 161):
     * ObjectData block carrying only ObjectID (message_template.msg).
     */
    fun requestPayPrice(objectId: Uuid) = Outgoing(Msg.RequestPayPrice, WireWriter().uuid(objectId).toByteArray(), true)

    /**
     * Buy an in-world object (ObjectBuy, Low 102):
     * AgentData (AgentID, SessionID, GroupID, CategoryID) +
     * ObjectData (count=1, ObjectLocalID U32, SaleType U8, SalePrice S32).
     */
    fun objectBuy(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        saleType: Int,
        salePrice: Int,
        categoryId: Uuid,
        groupId: Uuid = Uuid.ZERO,
    ) = Outgoing(
        Msg.ObjectBuy,
        agentData(agentId, sessionId)
            .uuid(groupId)
            .uuid(categoryId)
            .u8(1)
            .u32(localId)
            .u8(saleType and BYTE_MASK)
            .s32(salePrice)
            .toByteArray(),
        true,
    )

    fun mapNameRequest(
        agentId: Uuid,
        sessionId: Uuid,
        name: String,
    ) = Outgoing(
        Msg.MapNameRequest,
        agentData(agentId, sessionId)
            .u32(0)
            .u32(0)
            .bool(false)
            .str1(name)
            .toByteArray(),
        true,
    )

    fun teleportLocationRequest(
        agentId: Uuid,
        sessionId: Uuid,
        regionHandle: Long,
        x: Float,
        y: Float,
        z: Float,
    ) = Outgoing(
        Msg.TeleportLocationRequest,
        agentData(agentId, sessionId)
            .u64(regionHandle)
            .vec3(x, y, z)
            .vec3(0f, 1f, 0f)
            .toByteArray(),
        true,
    )

    fun teleportHome(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.TeleportLandmarkRequest, agentData(agentId, sessionId).uuid(Uuid.ZERO).toByteArray(), true)

    fun teleportCancel(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.TeleportCancel, agentData(agentId, sessionId).toByteArray(), true)

    fun logoutRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = Outgoing(Msg.LogoutRequest, agentData(agentId, sessionId).toByteArray(), true)

    fun agentAnimation(
        agentId: Uuid,
        sessionId: Uuid,
        toggles: List<Pair<Uuid, Boolean>>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(toggles.size)
        for ((animId, start) in toggles) w.uuid(animId).bool(start)
        w.u8(1).bin1(ByteArray(0))
        return Outgoing(Msg.AgentAnimation, w.toByteArray(), true)
    }

    fun activateGestures(
        agentId: Uuid,
        sessionId: Uuid,
        gestures: List<Pair<Uuid, Uuid>>,
        flags: Long = 0L,
    ): Outgoing {
        require(gestures.size <= MAX_U8_COUNT) { "gesture block is a U8 count" }
        val w = agentData(agentId, sessionId).u32(flags).u8(gestures.size)
        for ((itemId, assetId) in gestures) {
            w.uuid(itemId).uuid(assetId).u32(0L)
        }
        return Outgoing(Msg.ActivateGestures, w.toByteArray(), true)
    }

    fun deactivateGestures(
        agentId: Uuid,
        sessionId: Uuid,
        itemIds: List<Uuid>,
        flags: Long = 0L,
    ): Outgoing {
        require(itemIds.size <= MAX_U8_COUNT) { "gesture block is a U8 count" }
        val w = agentData(agentId, sessionId).u32(flags).u8(itemIds.size)
        for (itemId in itemIds) {
            w.uuid(itemId).u32(0L)
        }
        return Outgoing(Msg.DeactivateGestures, w.toByteArray(), true)
    }

    fun soundTrigger(
        soundId: Uuid,
        ownerId: Uuid,
        objectId: Uuid,
        parentId: Uuid,
        regionHandle: Long,
        position: FloatArray,
        gain: Float = 1f,
    ): Outgoing {
        require(position.size == VEC3_SIZE) { "position is an LLVector3" }
        val w =
            WireWriter()
                .uuid(soundId)
                .uuid(ownerId)
                .uuid(objectId)
                .uuid(parentId)
                .u64(regionHandle)
                .vec3(position[0], position[1], position[2])
                .f32(gain)
        return Outgoing(Msg.SoundTrigger, w.toByteArray(), false)
    }

    fun avatarAppearance(
        agentId: Uuid,
        isTrial: Boolean,
        textureEntry: ByteArray,
        visualParams: List<Int>,
        appearanceVersion: Int,
        cofVersion: Int,
        hover: FloatArray?,
        attachments: List<Pair<Uuid, Int>>,
    ): Outgoing {
        require(visualParams.size <= MAX_U8_COUNT) { "visual param block is a U8 count" }
        require(attachments.size <= MAX_U8_COUNT) { "attachment block is a U8 count" }
        val w = WireWriter().uuid(agentId).bool(isTrial).bin2(textureEntry)
        w.u8(visualParams.size)
        visualParams.forEach { w.u8(it) }
        w
            .u8(1)
            .u8(appearanceVersion)
            .s32(cofVersion)
            .u32(0)
        if (hover != null) {
            require(hover.size == VEC3_SIZE) { "hover is an LLVector3" }
            w.u8(1).vec3(hover[0], hover[1], hover[2])
        } else {
            w.u8(0)
        }
        w.u8(attachments.size)
        attachments.forEach { (id, point) -> w.uuid(id).u8(point) }
        return Outgoing(Msg.AvatarAppearance, w.toByteArray(), true)
    }

    fun agentIsNowWearing(
        agentId: Uuid,
        sessionId: Uuid,
        wearables: List<Pair<Uuid, Int>>,
    ): Outgoing {
        require(wearables.size <= MAX_U8_COUNT) { "wearable block is a U8 count" }
        val w = agentData(agentId, sessionId).u8(wearables.size)
        wearables.forEach { (itemId, type) -> w.uuid(itemId).u8(type) }
        return Outgoing(Msg.AgentIsNowWearing, w.toByteArray(), true)
    }

    fun genericMessage(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
        method: String,
        invoice: Uuid,
        parameters: List<ByteArray>,
    ): Outgoing {
        require(parameters.size <= MAX_U8_COUNT) { "param list is a U8 count" }
        val w =
            agentData(agentId, sessionId)
                .uuid(transactionId)
                .bin1(method.encodeToByteArray())
                .uuid(invoice)
                .u8(parameters.size)
        parameters.forEach { w.bin1(it) }
        return Outgoing(Msg.GenericMessage, w.toByteArray(), true)
    }

    fun avatarTexturesRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ): Outgoing =
        genericMessage(
            agentId,
            sessionId,
            Uuid.ZERO,
            "avatartexturesrequest",
            Uuid.ZERO,
            listOf(agentId.toString().encodeToByteArray()),
        )

    fun completePingCheck(pingId: Int) = Outgoing(Msg.CompletePingCheck, WireWriter().u8(pingId).toByteArray(), false)

    fun packetAck(sequences: List<Int>): Outgoing {
        require(sequences.size in 1..MAX_U8_COUNT)
        val w = WireWriter().u8(sequences.size)
        sequences.forEach { w.u32(it.toLong() and U32_MASK) }
        return Outgoing(Msg.PacketAck, w.toByteArray(), false)
    }
}
