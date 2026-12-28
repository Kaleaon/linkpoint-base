package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.mute.MuteEntry

internal object MuteMessageCodec {
    private const val U32_MASK = 0xFFFFFFFFL

    fun muteListRequest(
        agentId: Uuid,
        sessionId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.MuteListRequest,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .u32(0)
                .toByteArray(),
            true,
        )

    fun updateMuteListEntry(
        agentId: Uuid,
        sessionId: Uuid,
        entry: MuteEntry,
    ): Outgoing =
        Outgoing(
            Msg.UpdateMuteListEntry,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .uuid(entry.id)
                .str1(entry.name)
                .s32(entry.type.code)
                .u32(entry.flags.toLong() and U32_MASK)
                .toByteArray(),
            true,
        )

    fun removeMuteListEntry(
        agentId: Uuid,
        sessionId: Uuid,
        id: Uuid,
        name: String,
    ): Outgoing =
        Outgoing(
            Msg.RemoveMuteListEntry,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .uuid(id)
                .str1(name)
                .toByteArray(),
            true,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.MuteListUpdate -> Incoming.MuteListUpdate(r.uuid(), r.str1())
            Msg.UseCachedMuteList -> Incoming.UseCachedMuteList(r.uuid())
            else -> null
        }
}
