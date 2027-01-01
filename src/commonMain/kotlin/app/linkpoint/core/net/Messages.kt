// Public KMP / Obj-C / C ABI compatibility facade: all protocol logic lives in internal *MessageCodec objects.
@file:Suppress("LargeClass", "LongParameterList", "TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.scene.Quat

object Messages {
    private val NULL_UUID = Uuid.ZERO
    private const val VEC3_SIZE = 3

    @Suppress("MagicNumber")
    val DEFAULT_THROTTLE = listOf(150_000f, 170_000f, 34_000f, 34_000f, 446_000f, 446_000f, 220_000f)

    fun useCircuitCode(
        code: Int,
        sessionId: Uuid,
        agentId: Uuid,
    ) = AgentMessageCodec.useCircuitCode(code, sessionId, agentId)

    fun completeAgentMovement(
        agentId: Uuid,
        sessionId: Uuid,
        code: Int,
    ) = AgentMessageCodec.completeAgentMovement(agentId, sessionId, code)

    fun regionHandshakeReply(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.regionHandshakeReply(agentId, sessionId)

    fun agentThrottle(
        agentId: Uuid,
        sessionId: Uuid,
        code: Int,
        bps: List<Float> = DEFAULT_THROTTLE,
    ): Outgoing = AgentMessageCodec.agentThrottle(agentId, sessionId, code, bps)

    fun wrapAngle(a: Float): Float = AgentMessageCodec.wrapAngle(a)

    fun agentUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        cameraX: Float = 0f,
        cameraY: Float = 0f,
        cameraZ: Float = 0f,
        farMeters: Float = 128f,
        controlFlags: Long = 0,
        bodyYaw: Float = 0f,
    ): Outgoing =
        AgentMessageCodec.agentUpdate(
            agentId,
            sessionId,
            cameraX,
            cameraY,
            cameraZ,
            farMeters,
            controlFlags,
            bodyYaw,
        )

    fun gameControlData(
        agentId: Uuid,
        sessionId: Uuid,
        packet: Int,
        mode: Int,
        axes: List<Int>,
        buttons: Long,
        modeAxes: List<Int>,
        modeButtons: Long,
    ): Outgoing =
        AgentMessageCodec.gameControlData(
            agentId,
            sessionId,
            packet,
            mode,
            axes,
            buttons,
            modeAxes,
            modeButtons,
        )

    fun agentRequestSit(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        offsetZ: Float = 0f,
    ): Outgoing = AgentMessageCodec.agentRequestSit(agentId, sessionId, targetId, offsetX, offsetY, offsetZ)

    fun chatFromViewer(
        agentId: Uuid,
        sessionId: Uuid,
        text: String,
        chatType: Int,
        channel: Int,
    ) = AgentMessageCodec.chatFromViewer(agentId, sessionId, text, chatType, channel)

    fun instantMessage(
        agentId: Uuid,
        sessionId: Uuid,
        fromName: String,
        toId: Uuid,
        text: String,
        dialog: Int = 0,
        sessionIdForIm: Uuid = imSessionId(agentId, toId),
        fromGroup: Boolean = false,
        binaryBucket: ByteArray = ByteArray(0),
    ) = AgentMessageCodec.instantMessage(
        agentId,
        sessionId,
        fromName,
        toId,
        text,
        dialog,
        sessionIdForIm,
        fromGroup,
        binaryBucket,
    )

    fun retrieveInstantMessages(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.retrieveInstantMessages(agentId, sessionId)

    fun imSessionId(
        a: Uuid,
        b: Uuid,
    ) = Uuid(a.mostSignificantBits xor b.mostSignificantBits, a.leastSignificantBits xor b.leastSignificantBits)

    fun requestMultipleObjects(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing = ObjectPropertiesMessageCodec.requestMultipleObjects(agentId, sessionId, localIds)

    fun requestObjectPropertiesFamily(
        agentId: Uuid,
        sessionId: Uuid,
        requestFlags: Long,
        objectId: Uuid,
    ) = ObjectPropertiesMessageCodec.requestObjectPropertiesFamily(agentId, sessionId, requestFlags, objectId)

    fun avatarPropertiesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ) = ProfileMessageCodec.avatarPropertiesRequest(agentId, sessionId, avatarId)

    fun avatarPicksRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ) = ProfileMessageCodec.avatarPicksRequest(agentId, sessionId, avatarId)

    fun pickInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        creatorId: Uuid,
        pickId: Uuid,
    ) = ProfileMessageCodec.pickInfoRequest(agentId, sessionId, creatorId, pickId)

    fun avatarClassifiedsRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ) = ProfileMessageCodec.avatarClassifiedsRequest(agentId, sessionId, avatarId)

    fun avatarNotesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ) = ProfileMessageCodec.avatarNotesRequest(agentId, sessionId, avatarId)

    fun classifiedInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        classifiedId: Uuid,
    ) = ProfileMessageCodec.classifiedInfoRequest(agentId, sessionId, classifiedId)

    fun avatarNotesUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        notes: String,
    ) = ProfileMessageCodec.avatarNotesUpdate(agentId, sessionId, targetId, notes)

    fun startLure(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        message: String,
    ) = AgentMessageCodec.startLure(agentId, sessionId, targetId, message)

    fun teleportLureRequest(
        agentId: Uuid,
        sessionId: Uuid,
        lureId: Uuid,
        flags: Long = 0,
    ) = AgentMessageCodec.teleportLureRequest(agentId, sessionId, lureId, flags)

    fun acceptFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
        callingCardFolder: Uuid,
    ) = AgentMessageCodec.acceptFriendship(agentId, sessionId, transactionId, callingCardFolder)

    fun declineFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
    ) = AgentMessageCodec.declineFriendship(agentId, sessionId, transactionId)

    fun scriptDialogReply(
        agentId: Uuid,
        sessionId: Uuid,
        objectId: Uuid,
        chatChannel: Int,
        buttonIndex: Int,
        buttonLabel: String,
    ) = AgentMessageCodec.scriptDialogReply(agentId, sessionId, objectId, chatChannel, buttonIndex, buttonLabel)

    fun scriptAnswerYes(
        agentId: Uuid,
        sessionId: Uuid,
        taskId: Uuid,
        itemId: Uuid,
        questions: Int,
    ) = AgentMessageCodec.scriptAnswerYes(agentId, sessionId, taskId, itemId, questions)

    fun terminateFriendship(
        agentId: Uuid,
        sessionId: Uuid,
        otherId: Uuid,
    ) = AgentMessageCodec.terminateFriendship(agentId, sessionId, otherId)

    fun grantUserRights(
        agentId: Uuid,
        sessionId: Uuid,
        friendId: Uuid,
        rights: Int,
    ) = AgentMessageCodec.grantUserRights(agentId, sessionId, friendId, rights)

    @Suppress("MagicNumber")
    fun objectAdd(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid = Uuid.ZERO,
        pcode: Int = 9,
        material: Int = 3,
        addFlags: Long = 0,
        pathCurve: Int = 16,
        profileCurve: Int = 0,
        pathBegin: Int = 0,
        pathEnd: Int = 100,
        pathScaleX: Int = 100,
        pathScaleY: Int = 100,
        pathShearX: Int = 0,
        pathShearY: Int = 0,
        pathTwist: Int = 0,
        pathTwistBegin: Int = 0,
        pathRadiusOffset: Int = 0,
        pathTaperX: Int = 0,
        pathTaperY: Int = 0,
        pathRevolutions: Int = 67,
        pathSkew: Int = 0,
        profileBegin: Int = 0,
        profileEnd: Int = 100,
        profileHollow: Int = 0,
        bypassRaycast: Int = 1,
        rayStartX: Float = 0f,
        rayStartY: Float = 0f,
        rayStartZ: Float = 0f,
        rayEndX: Float,
        rayEndY: Float,
        rayEndZ: Float,
        rayTargetId: Uuid = Uuid.ZERO,
        rayEndIsIntersection: Int = 0,
        scaleX: Float = 0.5f,
        scaleY: Float = 0.5f,
        scaleZ: Float = 0.5f,
        rotationX: Float = 0f,
        rotationY: Float = 0f,
        rotationZ: Float = 0f,
        state: Int = 0,
    ) = AttachmentGrabMessageCodec.objectAdd(
        agentId,
        sessionId,
        groupId,
        pcode,
        material,
        addFlags,
        pathCurve,
        profileCurve,
        pathBegin,
        pathEnd,
        pathScaleX,
        pathScaleY,
        pathShearX,
        pathShearY,
        pathTwist,
        pathTwistBegin,
        pathRadiusOffset,
        pathTaperX,
        pathTaperY,
        pathRevolutions,
        pathSkew,
        profileBegin,
        profileEnd,
        profileHollow,
        bypassRaycast,
        rayStartX,
        rayStartY,
        rayStartZ,
        rayEndX,
        rayEndY,
        rayEndZ,
        rayTargetId,
        rayEndIsIntersection,
        scaleX,
        scaleY,
        scaleZ,
        rotationX,
        rotationY,
        rotationZ,
        state,
    )

    fun objectExtraParams(
        agentId: Uuid,
        sessionId: Uuid,
        objectLocalId: Long,
        paramType: Int,
        paramInUse: Boolean,
        paramData: ByteArray,
    ) = AttachmentGrabMessageCodec.objectExtraParams(
        agentId,
        sessionId,
        objectLocalId,
        paramType,
        paramInUse,
        paramData,
    )

    fun objectDelete(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
        force: Boolean = false,
    ): Outgoing = AttachmentGrabMessageCodec.objectDelete(agentId, sessionId, localIds, force)

    fun objectAttach(
        agentId: Uuid,
        sessionId: Uuid,
        point: Int,
        localIds: List<Long>,
        rotation: Quat = Quat.IDENTITY,
    ): Outgoing = AttachmentGrabMessageCodec.objectAttach(agentId, sessionId, point, localIds, rotation)

    fun objectDetach(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing = AttachmentGrabMessageCodec.objectDetach(agentId, sessionId, localIds)

    fun objectDrop(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing = AttachmentGrabMessageCodec.objectDrop(agentId, sessionId, localIds)

    /** One SurfaceInfo entry for the ObjectGrab family. */
    data class GrabSurfaceInfo(
        val uvCoord: FloatArray,
        val stCoord: FloatArray,
        val faceIndex: Int,
        val position: FloatArray,
        val normal: FloatArray,
        val binormal: FloatArray,
    ) {
        init {
            require(
                uvCoord.size == VEC3_SIZE &&
                    stCoord.size == VEC3_SIZE &&
                    position.size == VEC3_SIZE &&
                    normal.size == VEC3_SIZE &&
                    binormal.size == VEC3_SIZE,
            ) { "grab surface vectors are LLVector3 (3 floats each)" }
        }

        companion object {
            val ZERO =
                GrabSurfaceInfo(
                    floatArrayOf(0f, 0f, 0f),
                    floatArrayOf(0f, 0f, 0f),
                    0,
                    floatArrayOf(0f, 0f, 0f),
                    floatArrayOf(0f, 0f, 0f),
                    floatArrayOf(0f, 0f, 0f),
                )
        }
    }

    fun objectGrab(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        grabOffset: FloatArray = floatArrayOf(0f, 0f, 0f),
        surface: GrabSurfaceInfo? = null,
    ): Outgoing = AttachmentGrabMessageCodec.objectGrab(agentId, sessionId, localId, grabOffset, surface)

    fun objectGrabUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        objectId: Uuid,
        grabOffsetInitial: FloatArray,
        grabPosition: FloatArray,
        timeSinceLastMs: Long,
        surface: GrabSurfaceInfo? = null,
    ): Outgoing =
        AttachmentGrabMessageCodec.objectGrabUpdate(
            agentId,
            sessionId,
            objectId,
            grabOffsetInitial,
            grabPosition,
            timeSinceLastMs,
            surface,
        )

    fun objectDeGrab(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        surface: GrabSurfaceInfo? = null,
    ) = AttachmentGrabMessageCodec.objectDeGrab(agentId, sessionId, localId, surface)

    fun teleportLandmark(
        agentId: Uuid,
        sessionId: Uuid,
        landmarkId: Uuid,
    ) = AgentMessageCodec.teleportLandmark(agentId, sessionId, landmarkId)

    /** One item for a RezMultipleAttachmentsFromInv compound message. */
    data class RezAttachment(
        val itemId: Uuid,
        val ownerId: Uuid,
        val point: Int,
        val itemFlags: Long = 0,
        val groupMask: Long = 0,
        val everyoneMask: Long = 0,
        val nextOwnerMask: Long = 0,
        val name: String = "",
        val description: String = "",
    )

    fun rezSingleAttachmentFromInv(
        agentId: Uuid,
        sessionId: Uuid,
        item: RezAttachment,
    ) = AttachmentGrabMessageCodec.rezSingleAttachmentFromInv(agentId, sessionId, item)

    fun rezMultipleAttachmentsFromInv(
        agentId: Uuid,
        sessionId: Uuid,
        compoundId: Uuid,
        totalObjects: Int,
        firstDetachAll: Boolean,
        items: List<RezAttachment>,
    ): Outgoing =
        AttachmentGrabMessageCodec.rezMultipleAttachmentsFromInv(
            agentId,
            sessionId,
            compoundId,
            totalObjects,
            firstDetachAll,
            items,
        )

    fun detachAttachmentIntoInv(
        agentId: Uuid,
        itemId: Uuid,
    ) = AttachmentGrabMessageCodec.detachAttachmentIntoInv(agentId, itemId)

    fun createNewOutfitAttachments(
        agentId: Uuid,
        sessionId: Uuid,
        newFolderId: Uuid,
        items: List<Pair<Uuid, Uuid>>,
    ): Outgoing = AttachmentGrabMessageCodec.createNewOutfitAttachments(agentId, sessionId, newFolderId, items)

    fun uuidNameRequest(ids: List<Uuid>): Outgoing = AgentMessageCodec.uuidNameRequest(ids)

    fun dirFindQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        queryStart: Int,
    ) = AgentMessageCodec.dirFindQuery(agentId, sessionId, queryId, text, flags, queryStart)

    fun dirPlacesQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        category: Int,
        simName: String,
        queryStart: Int,
    ) = AgentMessageCodec.dirPlacesQuery(agentId, sessionId, queryId, text, flags, category, simName, queryStart)

    fun dirClassifiedQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        text: String,
        flags: Int,
        category: Int,
        queryStart: Int,
    ) = AgentMessageCodec.dirClassifiedQuery(agentId, sessionId, queryId, text, flags, category, queryStart)

    fun dirLandQuery(
        agentId: Uuid,
        sessionId: Uuid,
        queryId: Uuid,
        flags: Int,
        searchType: Int,
        price: Int,
        area: Int,
        queryStart: Int,
    ) = AgentMessageCodec.dirLandQuery(agentId, sessionId, queryId, flags, searchType, price, area, queryStart)

    fun parcelInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        parcelId: Uuid,
    ) = AgentMessageCodec.parcelInfoRequest(agentId, sessionId, parcelId)

    fun eventInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        eventId: Long,
    ) = AgentMessageCodec.eventInfoRequest(agentId, sessionId, eventId)

    fun parcelBuy(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        isGroupOwned: Boolean,
        removeContribution: Boolean,
        localId: Int,
        final: Boolean = true,
        price: Int,
        area: Int,
    ) = ParcelMessageCodec.parcelBuy(
        agentId = agentId,
        sessionId = sessionId,
        groupId = groupId,
        isGroupOwned = isGroupOwned,
        removeContribution = removeContribution,
        localId = localId,
        final = final,
        price = price,
        area = area,
    )

    fun parcelBuyPass(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Int,
    ) = ParcelMessageCodec.parcelBuyPass(agentId, sessionId, localId)

    fun parcelDeedToGroup(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        localId: Int,
    ) = ParcelMessageCodec.parcelDeedToGroup(agentId, sessionId, groupId, localId)

    fun parcelRelease(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Int,
    ) = ParcelMessageCodec.parcelRelease(agentId, sessionId, localId)

    fun estateCovenantRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = ParcelMessageCodec.estateCovenantRequest(agentId, sessionId)

    fun moneyBalanceRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.moneyBalanceRequest(agentId, sessionId)

    fun moneyTransferRequest(
        agentId: Uuid,
        sessionId: Uuid,
        destId: Uuid,
        amount: Int,
        transactionType: Int,
        flags: Int,
        description: String,
    ) = AgentMessageCodec.moneyTransferRequest(
        agentId,
        sessionId,
        destId,
        amount,
        transactionType,
        flags,
        description,
    )

    fun requestPayPrice(objectId: Uuid) = AgentMessageCodec.requestPayPrice(objectId)

    fun objectBuy(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        saleType: Int,
        salePrice: Int,
        categoryId: Uuid,
        groupId: Uuid = Uuid.ZERO,
    ) = AgentMessageCodec.objectBuy(
        agentId,
        sessionId,
        localId,
        saleType,
        salePrice,
        categoryId,
        groupId,
    )

    fun mapNameRequest(
        agentId: Uuid,
        sessionId: Uuid,
        name: String,
    ) = AgentMessageCodec.mapNameRequest(agentId, sessionId, name)

    fun teleportLocationRequest(
        agentId: Uuid,
        sessionId: Uuid,
        regionHandle: Long,
        x: Float,
        y: Float,
        z: Float,
    ) = AgentMessageCodec.teleportLocationRequest(agentId, sessionId, regionHandle, x, y, z)

    fun teleportHome(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.teleportHome(agentId, sessionId)

    fun teleportCancel(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.teleportCancel(agentId, sessionId)

    fun logoutRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = AgentMessageCodec.logoutRequest(agentId, sessionId)

    fun agentAnimation(
        agentId: Uuid,
        sessionId: Uuid,
        toggles: List<Pair<Uuid, Boolean>>,
    ): Outgoing = AgentMessageCodec.agentAnimation(agentId, sessionId, toggles)

    fun activateGestures(
        agentId: Uuid,
        sessionId: Uuid,
        gestures: List<Pair<Uuid, Uuid>>,
        flags: Long = 0L,
    ): Outgoing = AgentMessageCodec.activateGestures(agentId, sessionId, gestures, flags)

    fun deactivateGestures(
        agentId: Uuid,
        sessionId: Uuid,
        itemIds: List<Uuid>,
        flags: Long = 0L,
    ): Outgoing = AgentMessageCodec.deactivateGestures(agentId, sessionId, itemIds, flags)

    fun soundTrigger(
        soundId: Uuid,
        ownerId: Uuid,
        objectId: Uuid,
        parentId: Uuid,
        regionHandle: Long,
        position: FloatArray,
        gain: Float = 1f,
    ): Outgoing =
        AgentMessageCodec.soundTrigger(
            soundId,
            ownerId,
            objectId,
            parentId,
            regionHandle,
            position,
            gain,
        )

    fun avatarAppearance(
        agentId: Uuid,
        isTrial: Boolean,
        textureEntry: ByteArray,
        visualParams: List<Int>,
        appearanceVersion: Int,
        cofVersion: Int,
        hover: FloatArray?,
        attachments: List<Pair<Uuid, Int>>,
    ): Outgoing =
        AgentMessageCodec.avatarAppearance(
            agentId,
            isTrial,
            textureEntry,
            visualParams,
            appearanceVersion,
            cofVersion,
            hover,
            attachments,
        )

    fun agentIsNowWearing(
        agentId: Uuid,
        sessionId: Uuid,
        wearables: List<Pair<Uuid, Int>>,
    ): Outgoing = AgentMessageCodec.agentIsNowWearing(agentId, sessionId, wearables)

    fun genericMessage(
        agentId: Uuid,
        sessionId: Uuid,
        transactionId: Uuid,
        method: String,
        invoice: Uuid,
        parameters: List<ByteArray>,
    ): Outgoing = AgentMessageCodec.genericMessage(agentId, sessionId, transactionId, method, invoice, parameters)

    fun avatarTexturesRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ): Outgoing = AgentMessageCodec.avatarTexturesRequest(agentId, sessionId)

    fun groupNoticesListRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ) = GroupMessageCodec.groupNoticesListRequest(agentId, sessionId, groupId)

    fun groupNoticeRequest(
        agentId: Uuid,
        sessionId: Uuid,
        noticeId: Uuid,
    ) = GroupMessageCodec.groupNoticeRequest(agentId, sessionId, noticeId)

    fun groupProfileRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ) = GroupMessageCodec.groupProfileRequest(agentId, sessionId, groupId)

    fun groupMembersRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ) = GroupMessageCodec.groupMembersRequest(agentId, sessionId, groupId, requestId)

    fun groupRoleDataRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ) = GroupMessageCodec.groupRoleDataRequest(agentId, sessionId, groupId, requestId)

    fun groupTitlesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        requestId: Uuid,
    ) = GroupMessageCodec.groupTitlesRequest(agentId, sessionId, groupId, requestId)

    fun createGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        name: String,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid,
        membershipFee: Int,
        openEnrollment: Boolean,
        allowPublish: Boolean,
        maturePublish: Boolean,
    ) = GroupMessageCodec.createGroupRequest(
        agentId,
        sessionId,
        name,
        charter,
        showInList,
        insigniaId,
        membershipFee,
        openEnrollment,
        allowPublish,
        maturePublish,
    )

    fun updateGroupInfo(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid,
        membershipFee: Int,
        openEnrollment: Boolean,
        allowPublish: Boolean,
        maturePublish: Boolean,
    ) = GroupMessageCodec.updateGroupInfo(
        agentId,
        sessionId,
        groupId,
        charter,
        showInList,
        insigniaId,
        membershipFee,
        openEnrollment,
        allowPublish,
        maturePublish,
    )

    fun groupRoleChanges(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        changes: List<GroupRoleChange>,
    ): Outgoing = GroupMessageCodec.groupRoleChanges(agentId, sessionId, groupId, changes)

    fun joinGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ) = GroupMessageCodec.joinGroupRequest(agentId, sessionId, groupId)

    fun ejectGroupMemberRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        ejecteeIds: List<Uuid>,
    ): Outgoing = GroupMessageCodec.ejectGroupMemberRequest(agentId, sessionId, groupId, ejecteeIds)

    fun leaveGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ) = GroupMessageCodec.leaveGroupRequest(agentId, sessionId, groupId)

    fun inviteGroupRequest(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        invites: List<Pair<Uuid, Uuid>>,
    ): Outgoing = GroupMessageCodec.inviteGroupRequest(agentId, sessionId, groupId, invites)

    fun activateGroup(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
    ) = GroupMessageCodec.activateGroup(agentId, sessionId, groupId)

    fun groupTitleUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        titleRoleId: Uuid,
    ) = GroupMessageCodec.groupTitleUpdate(agentId, sessionId, groupId, titleRoleId)

    fun setGroupAcceptNotices(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        acceptNotices: Boolean,
        listInProfile: Boolean,
    ) = GroupMessageCodec.setGroupAcceptNotices(agentId, sessionId, groupId, acceptNotices, listInProfile)

    fun muteListRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ) = MuteMessageCodec.muteListRequest(agentId, sessionId)

    fun updateMuteListEntry(
        agentId: Uuid,
        sessionId: Uuid,
        entry: MuteEntry,
    ) = MuteMessageCodec.updateMuteListEntry(agentId, sessionId, entry)

    fun removeMuteListEntry(
        agentId: Uuid,
        sessionId: Uuid,
        id: Uuid,
        name: String,
    ) = MuteMessageCodec.removeMuteListEntry(agentId, sessionId, id, name)

    fun uuidCrc(u: Uuid): Long = InventoryMessageCodec.uuidCrc(u)

    fun itemCrc(item: InventoryItem): Long = InventoryMessageCodec.itemCrc(item)

    fun updateInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        items: List<InventoryItem>,
        transactionId: Uuid = NULL_UUID,
    ): Outgoing = InventoryMessageCodec.updateInventoryItem(agentId, sessionId, items, transactionId)

    fun moveInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        moves: List<InvItemMove>,
    ): Outgoing = InventoryMessageCodec.moveInventoryItem(agentId, sessionId, moves)

    fun copyInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        oldAgentId: Uuid,
        oldItemId: Uuid,
        newFolderId: Uuid,
        newName: String = "",
    ) = InventoryMessageCodec.copyInventoryItem(agentId, sessionId, oldAgentId, oldItemId, newFolderId, newName)

    fun removeInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        itemIds: List<Uuid>,
    ): Outgoing = InventoryMessageCodec.removeInventoryItem(agentId, sessionId, itemIds)

    fun createInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        parentId: Uuid,
        type: Int,
        name: String,
    ) = InventoryMessageCodec.createInventoryFolder(agentId, sessionId, folderId, parentId, type, name)

    fun updateInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folders: List<InvFolderRecord>,
    ): Outgoing = InventoryMessageCodec.updateInventoryFolder(agentId, sessionId, folders)

    fun moveInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        moves: List<Pair<Uuid, Uuid>>,
    ): Outgoing = InventoryMessageCodec.moveInventoryFolder(agentId, sessionId, moves)

    fun removeInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folderIds: List<Uuid>,
    ): Outgoing = InventoryMessageCodec.removeInventoryFolder(agentId, sessionId, folderIds)

    fun removeInventoryObjects(
        agentId: Uuid,
        sessionId: Uuid,
        folderIds: List<Uuid>,
        itemIds: List<Uuid>,
    ): Outgoing = InventoryMessageCodec.removeInventoryObjects(agentId, sessionId, folderIds, itemIds)

    fun purgeInventoryDescendents(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
    ): Outgoing = InventoryMessageCodec.purgeInventoryDescendents(agentId, sessionId, folderId)

    fun requestTaskInventory(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
    ): Outgoing = InventoryMessageCodec.requestTaskInventory(agentId, sessionId, localId)

    fun moveTaskInventory(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        folderId: Uuid,
        itemId: Uuid,
    ): Outgoing = InventoryMessageCodec.moveTaskInventory(agentId, sessionId, localId, folderId, itemId)

    fun inventoryOfferBucket(
        assetType: Int,
        itemId: Uuid,
    ): ByteArray = InventoryMessageCodec.inventoryOfferBucket(assetType, itemId)

    fun createInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        transactionId: Uuid,
        nextOwnerMask: Int,
        type: Int,
        invType: Int,
        wearableType: Int,
        name: String,
        description: String,
    ) = InventoryMessageCodec.createInventoryItem(
        agentId,
        sessionId,
        folderId,
        transactionId,
        nextOwnerMask,
        type,
        invType,
        wearableType,
        name,
        description,
    )

    fun linkInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        transactionId: Uuid,
        oldItemId: Uuid,
        type: Int,
        invType: Int,
        name: String,
        description: String,
    ) = InventoryMessageCodec.linkInventoryItem(
        agentId,
        sessionId,
        folderId,
        transactionId,
        oldItemId,
        type,
        invType,
        name,
        description,
    )

    fun requestXfer(
        id: ULong,
        filename: String,
    ) = XferMessageCodec.requestXfer(id, filename)

    fun confirmXferPacket(
        id: ULong,
        packet: Int,
    ) = XferMessageCodec.confirmXferPacket(id, packet)

    fun completePingCheck(pingId: Int) = AgentMessageCodec.completePingCheck(pingId)

    fun packetAck(sequences: List<Int>): Outgoing = AgentMessageCodec.packetAck(sequences)

    /** Decode a received message. Returns [Incoming.Unhandled] for malformed or unknown messages. */
    fun parse(
        id: Int,
        body: ByteArray,
    ): Incoming =
        try {
            parseOrThrow(id, body)
        } catch (_: IllegalArgumentException) {
            Incoming.Unhandled(id)
        }

    private fun parseOrThrow(
        id: Int,
        body: ByteArray,
    ): Incoming {
        val r = WireReader(body)
        return CoreMessageCodec.parseOrNull(id, r)
            ?: ProfileMessageCodec.parseOrNull(id, r)
            ?: GroupMessageCodec.parseOrNull(id, r)
            ?: ObjectPropertiesMessageCodec.parseOrNull(id, r)
            ?: InventoryMessageCodec.parseOrNull(id, r)
            ?: MuteMessageCodec.parseOrNull(id, r)
            ?: XferMessageCodec.parseOrNull(id, r)
            ?: Incoming.Unhandled(id)
    }
}
