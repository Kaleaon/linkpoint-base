package app.linkpoint.core.net

import app.linkpoint.base.Uuid

internal object XferMessageCodec {
    private const val XFER_CACHE_PATH = 4
    private const val UNKNOWN_VFILE_TYPE = 0xFFFF
    private const val U32_MASK = 0xFFFFFFFFL

    fun requestXfer(
        id: ULong,
        filename: String,
    ): Outgoing =
        Outgoing(
            Msg.RequestXfer,
            WireWriter()
                .u64(id.toLong())
                .str1(filename)
                .u8(XFER_CACHE_PATH)
                .bool(true)
                .bool(false)
                .uuid(Uuid.ZERO)
                .u16(UNKNOWN_VFILE_TYPE)
                .toByteArray(),
            true,
        )

    fun confirmXferPacket(
        id: ULong,
        packet: Int,
    ): Outgoing =
        Outgoing(
            Msg.ConfirmXferPacket,
            WireWriter().u64(id.toLong()).u32(packet.toLong() and U32_MASK).toByteArray(),
            false,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.SendXferPacket -> {
                val xferId = r.u64().toULong()
                val packet = r.u32()
                Incoming.XferPacket(xferId, packet, r.bin2())
            }
            Msg.AbortXfer -> Incoming.XferAborted(r.u64().toULong(), r.s32())
            else -> null
        }
}
