@file:Suppress("LongParameterList")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid

internal object ParcelMessageCodec {
    private fun agentData(
        agentId: Uuid,
        sessionId: Uuid,
    ) = WireWriter().uuid(agentId).uuid(sessionId)

    /**
     * Purchase a parcel for personal or group ownership (`ParcelBuy`, Low 213, message_template.msg).
     */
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
    ): Outgoing {
        val w =
            agentData(agentId, sessionId)
                .uuid(groupId)
                .bool(isGroupOwned)
                .bool(removeContribution)
                .s32(localId)
                .bool(final)
                .s32(price)
                .s32(area)
        return Outgoing(Msg.ParcelBuy, w.toByteArray(), true)
    }

    /**
     * Purchase a temporary access pass for a restricted parcel (`ParcelBuyPass`, Low 206, message_template.msg).
     */
    fun parcelBuyPass(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Int,
    ): Outgoing {
        val w =
            agentData(agentId, sessionId)
                .s32(localId)
        return Outgoing(Msg.ParcelBuyPass, w.toByteArray(), true)
    }

    /**
     * Deed an owned parcel to a group (`ParcelDeedToGroup`, Low 207, message_template.msg).
     */
    fun parcelDeedToGroup(
        agentId: Uuid,
        sessionId: Uuid,
        groupId: Uuid,
        localId: Int,
    ): Outgoing {
        val w =
            agentData(agentId, sessionId)
                .uuid(groupId)
                .s32(localId)
        return Outgoing(Msg.ParcelDeedToGroup, w.toByteArray(), true)
    }

    /**
     * Abandon/release an owned parcel back to the estate (`ParcelRelease`, Low 212, message_template.msg).
     */
    fun parcelRelease(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Int,
    ): Outgoing {
        val w =
            agentData(agentId, sessionId)
                .s32(localId)
        return Outgoing(Msg.ParcelRelease, w.toByteArray(), true)
    }

    /**
     * Request the current region's estate covenant metadata (`EstateCovenantRequest`, Low 203).
     */
    fun estateCovenantRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ): Outgoing = Outgoing(Msg.EstateCovenantRequest, agentData(agentId, sessionId).toByteArray(), true)

    /**
     * Decode `EstateCovenantReply` (Low 204).
     */
    fun decodeEstateCovenantReply(r: WireReader): Incoming.EstateCovenantReply {
        val covenantId = r.uuid()
        val covenantTimestamp = r.u32()
        val estateName = r.str1()
        val estateOwnerId = r.uuid()
        return Incoming.EstateCovenantReply(
            covenantId = covenantId,
            covenantTimestamp = covenantTimestamp,
            estateName = estateName,
            estateOwnerId = estateOwnerId,
        )
    }
}
