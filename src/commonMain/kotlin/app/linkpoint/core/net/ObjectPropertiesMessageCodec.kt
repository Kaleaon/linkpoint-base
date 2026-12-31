package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.ObjectProperties

internal object ObjectPropertiesMessageCodec {
    private const val MAX_REQUEST_OBJECTS = 255

    fun requestMultipleObjects(
        agentId: Uuid,
        sessionId: Uuid,
        localIds: List<Long>,
    ): Outgoing {
        require(localIds.size in 1..MAX_REQUEST_OBJECTS)
        val w = WireWriter().uuid(agentId).uuid(sessionId).u8(localIds.size)
        localIds.forEach { w.u8(0).u32(it) }
        return Outgoing(Msg.RequestMultipleObjects, w.toByteArray(), true)
    }

    fun requestObjectPropertiesFamily(
        agentId: Uuid,
        sessionId: Uuid,
        requestFlags: Long,
        objectId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.RequestObjectPropertiesFamily,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .u32(requestFlags)
                .uuid(objectId)
                .toByteArray(),
            true,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.ObjectPropertiesFamily -> {
                val requestFlags = r.u32()
                Incoming.ObjectPropertiesFamily(
                    properties =
                        ObjectProperties(
                            fullId = r.uuid(),
                            ownerId = r.uuid(),
                            groupId = r.uuid(),
                            baseMask = r.u32(),
                            ownerMask = r.u32(),
                            groupMask = r.u32(),
                            everyoneMask = r.u32(),
                            nextOwnerMask = r.u32(),
                            ownershipCost = r.s32(),
                            saleType = r.u8(),
                            salePrice = r.s32(),
                            category = r.u32(),
                            lastOwnerId = r.uuid(),
                            name = r.str1(),
                            description = r.str1(),
                            requestFlags = requestFlags,
                        ),
                )
            }
            else -> null
        }
}
