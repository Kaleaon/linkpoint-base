@file:Suppress("LongParameterList", "TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.Quat

internal object AttachmentGrabMessageCodec {
    private const val VEC3_SIZE = 3
    private const val MAX_REZ_ATTACHMENTS_PER_PACKET = 4

    private fun agentData(
        agentId: Uuid,
        sessionId: Uuid,
    ) = WireWriter().uuid(agentId).uuid(sessionId)

    private fun WireWriter.surfaceInfo(surface: Messages.GrabSurfaceInfo?) =
        apply {
            if (surface == null) {
                u8(0)
            } else {
                u8(1)
                vec3(surface.uvCoord[0], surface.uvCoord[1], surface.uvCoord[2])
                vec3(surface.stCoord[0], surface.stCoord[1], surface.stCoord[2])
                s32(surface.faceIndex)
                vec3(surface.position[0], surface.position[1], surface.position[2])
                vec3(surface.normal[0], surface.normal[1], surface.normal[2])
                vec3(surface.binormal[0], surface.binormal[1], surface.binormal[2])
            }
        }

    private fun WireWriter.rezAttachmentBlock(item: Messages.RezAttachment) =
        uuid(item.itemId)
            .uuid(item.ownerId)
            .u8(item.point)
            .u32(item.itemFlags)
            .u32(item.groupMask)
            .u32(item.everyoneMask)
            .u32(item.nextOwnerMask)
            .str1(item.name)
            .str1(item.description)

    fun objectAdd(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        pcode: Int,
        material: Int,
        addFlags: Long,
        pathCurve: Int,
        profileCurve: Int,
        pathBegin: Int,
        pathEnd: Int,
        pathScaleX: Int,
        pathScaleY: Int,
        pathShearX: Int,
        pathShearY: Int,
        pathTwist: Int,
        pathTwistBegin: Int,
        pathRadiusOffset: Int,
        pathTaperX: Int,
        pathTaperY: Int,
        pathRevolutions: Int,
        pathSkew: Int,
        profileBegin: Int,
        profileEnd: Int,
        profileHollow: Int,
        bypassRaycast: Int,
        rayStartX: Float,
        rayStartY: Float,
        rayStartZ: Float,
        rayEndX: Float,
        rayEndY: Float,
        rayEndZ: Float,
        rayTargetId: Uuid,
        rayEndIsIntersection: Int,
        scaleX: Float,
        scaleY: Float,
        scaleZ: Float,
        rotationX: Float,
        rotationY: Float,
        rotationZ: Float,
        state: Int,
    ): Outgoing =
        Outgoing(
            Msg.ObjectAdd,
            agentData(agentId, sessionId)
                .uuid(groupId)
                .u8(pcode)
                .u8(material)
                .u32(addFlags)
                .u8(pathCurve)
                .u8(profileCurve)
                .u16(pathBegin)
                .u16(pathEnd)
                .u8(pathScaleX)
                .u8(pathScaleY)
                .u8(pathShearX)
                .u8(pathShearY)
                .u8(pathTwist)
                .u8(pathTwistBegin)
                .u8(pathRadiusOffset)
                .u8(pathTaperX)
                .u8(pathTaperY)
                .u8(pathRevolutions)
                .u8(pathSkew)
                .u16(profileBegin)
                .u16(profileEnd)
                .u16(profileHollow)
                .u8(bypassRaycast)
                .vec3(rayStartX, rayStartY, rayStartZ)
                .vec3(rayEndX, rayEndY, rayEndZ)
                .uuid(rayTargetId)
                .u8(rayEndIsIntersection)
                .vec3(scaleX, scaleY, scaleZ)
                .vec3(rotationX, rotationY, rotationZ)
                .u8(state)
                .toByteArray(),
            true,
        )

    fun objectExtraParams(
        agentId: Uuid,
        sessionId: Uuid,
        objectLocalId: Long,
        paramType: Int,
        paramInUse: Boolean,
        paramData: ByteArray,
    ): Outgoing =
        Outgoing(
            Msg.ObjectExtraParams,
            agentData(agentId, sessionId)
                .u8(1)
                .u32(objectLocalId)
                .u16(paramType)
                .bool(paramInUse)
                .u32(paramData.size.toLong())
                .bin1(paramData)
                .toByteArray(),
            true,
        )

    fun objectDelete(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
        force: Boolean,
    ): Outgoing {
        val w = agentData(agentId, sessionId).bool(force).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDelete, w.toByteArray(), true)
    }

    fun objectAttach(
        agentId: Uuid,
        sessionId: Uuid,
        point: Int,
        localIds: List<Long>,
        rotation: Quat,
    ): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to attach" }
        val w = agentData(agentId, sessionId).u8(point).u8(localIds.size)
        localIds.forEach { w.u32(it).quat(rotation.x, rotation.y, rotation.z) }
        return Outgoing(Msg.ObjectAttach, w.toByteArray(), true)
    }

    fun objectDetach(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to detach" }
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDetach, w.toByteArray(), true)
    }

    fun objectDrop(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing {
        require(localIds.isNotEmpty()) { "at least one object to drop" }
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u32(it) }
        return Outgoing(Msg.ObjectDrop, w.toByteArray(), true)
    }

    fun objectGrab(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        grabOffset: FloatArray,
        surface: Messages.GrabSurfaceInfo?,
    ): Outgoing {
        require(grabOffset.size == VEC3_SIZE) { "grabOffset is an LLVector3 (3 floats)" }
        return Outgoing(
            Msg.ObjectGrab,
            agentData(agentId, sessionId)
                .u32(localId)
                .vec3(grabOffset[0], grabOffset[1], grabOffset[2])
                .surfaceInfo(surface)
                .toByteArray(),
            true,
        )
    }

    fun objectGrabUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        objectId: Uuid,
        grabOffsetInitial: FloatArray,
        grabPosition: FloatArray,
        timeSinceLastMs: Long,
        surface: Messages.GrabSurfaceInfo?,
    ): Outgoing {
        require(grabOffsetInitial.size == VEC3_SIZE && grabPosition.size == VEC3_SIZE) {
            "grab vectors are LLVector3 (3 floats each)"
        }
        return Outgoing(
            Msg.ObjectGrabUpdate,
            agentData(agentId, sessionId)
                .uuid(objectId)
                .vec3(grabOffsetInitial[0], grabOffsetInitial[1], grabOffsetInitial[2])
                .vec3(grabPosition[0], grabPosition[1], grabPosition[2])
                .u32(timeSinceLastMs)
                .surfaceInfo(surface)
                .toByteArray(),
            true,
        )
    }

    fun objectDeGrab(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        surface: Messages.GrabSurfaceInfo?,
    ): Outgoing =
        Outgoing(
            Msg.ObjectDeGrab,
            agentData(agentId, sessionId).u32(localId).surfaceInfo(surface).toByteArray(),
            true,
        )

    fun rezSingleAttachmentFromInv(
        agentId: Uuid,
        sessionId: Uuid,
        item: Messages.RezAttachment,
    ): Outgoing =
        Outgoing(
            Msg.RezSingleAttachmentFromInv,
            agentData(agentId, sessionId).rezAttachmentBlock(item).toByteArray(),
            true,
        )

    fun rezMultipleAttachmentsFromInv(
        agentId: Uuid,
        sessionId: Uuid,
        compoundId: Uuid,
        totalObjects: Int,
        firstDetachAll: Boolean,
        items: List<Messages.RezAttachment>,
    ): Outgoing {
        require(items.size in 1..MAX_REZ_ATTACHMENTS_PER_PACKET) { "1..4 items per packet" }
        require(totalObjects >= items.size) { "totalObjects covers this packet" }
        val w =
            agentData(agentId, sessionId)
                .uuid(compoundId)
                .u8(totalObjects)
                .bool(firstDetachAll)
                .u8(items.size)
        items.forEach { w.rezAttachmentBlock(it) }
        return Outgoing(Msg.RezMultipleAttachmentsFromInv, w.toByteArray(), true)
    }

    fun detachAttachmentIntoInv(
        agentId: Uuid,
        itemId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.DetachAttachmentIntoInv,
            WireWriter().uuid(agentId).uuid(itemId).toByteArray(),
            true,
        )

    fun createNewOutfitAttachments(
        agentId: Uuid,
        sessionId: Uuid,
        newFolderId: Uuid,
        items: List<Pair<Uuid, Uuid>>,
    ): Outgoing {
        require(items.isNotEmpty()) { "at least one attachment to copy" }
        val w = agentData(agentId, sessionId).uuid(newFolderId).u8(items.size)
        items.forEach { (itemId, folderId) -> w.uuid(itemId).uuid(folderId) }
        return Outgoing(Msg.CreateNewOutfitAttachments, w.toByteArray(), true)
    }
}
