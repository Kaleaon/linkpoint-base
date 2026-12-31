package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-51 object-properties codecs: RequestObjectPropertiesFamily
 * (Medium 5) and ObjectPropertiesFamily (Medium 10) field orders
 * are message_template.msg's (master template @ 9e1954e),
 * cross-checked against LibreMetaverse's ObjectManager
 * (RequestObjectPropertiesFamily sends RequestFlags 0; the reply
 * handler reads the same field order and surfaces RequestFlags as
 * a ReportType). The builder is read back field by field; the
 * reply is decoded plain and from a zerocoded packet (the form the
 * simulator puts on the wire).
 */
class ObjectPropertiesCodecTest {
    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val objectId = Uuid(55L, 66L)
    private val owner = Uuid(77L, 88L)
    private val group = Uuid(99L, 111L)
    private val lastOwner = Uuid(121L, 131L)

    private fun replyBody(requestFlags: Long = 0) =
        WireWriter()
            .u32(requestFlags)
            .uuid(objectId)
            .uuid(owner)
            .uuid(group)
            .u32(0x11111111L)
            .u32(0x22222222L)
            .u32(0x33333333L)
            .u32(0x44444444L)
            .u32(0x55555555L)
            .s32(250)
            .u8(2)
            .s32(1000)
            .u32(13)
            .uuid(lastOwner)
            .str1("Grief Sign")
            .str1("A sign worth hiding")
            .toByteArray()

    @Test fun requestBuilderFieldOrderIsTheTemplates() {
        val out = Messages.requestObjectPropertiesFamily(agent, session, 0, objectId)
        assertEquals(Msg.RequestObjectPropertiesFamily, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(0L, r.u32()) // RequestFlags: plain request
        assertEquals(objectId, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun requestFlagsRideThrough() {
        val out = Messages.requestObjectPropertiesFamily(agent, session, 7, objectId)
        val r = WireReader(out.body)
        r.uuid()
        r.uuid()
        assertEquals(7L, r.u32())
        assertEquals(objectId, r.uuid())
    }

    @Test fun replyDecodesFieldForField() {
        val m = Messages.parse(Msg.ObjectPropertiesFamily, replyBody()) as Incoming.ObjectPropertiesFamily
        val props = m.properties
        assertEquals(0L, props.requestFlags)
        assertEquals(objectId, props.fullId)
        assertEquals(owner, props.ownerId)
        assertEquals(group, props.groupId)
        assertEquals(0x11111111L, props.baseMask)
        assertEquals(0x22222222L, props.ownerMask)
        assertEquals(0x33333333L, props.groupMask)
        assertEquals(0x44444444L, props.everyoneMask)
        assertEquals(0x55555555L, props.nextOwnerMask)
        assertEquals(250, props.ownershipCost)
        assertEquals(2, props.saleType)
        assertEquals(1000, props.salePrice)
        assertEquals(13L, props.category)
        assertEquals(lastOwner, props.lastOwnerId)
        assertEquals("Grief Sign", props.name)
        assertEquals("A sign worth hiding", props.description)
    }

    @Test fun replyPreservesNonZeroRequestFlagsFromFirstWireField() {
        val m =
            Messages.parse(
                Msg.ObjectPropertiesFamily,
                replyBody(requestFlags = 7L),
            ) as Incoming.ObjectPropertiesFamily
        assertEquals(7L, m.properties.requestFlags)
        assertEquals(objectId, m.properties.fullId)
    }

    @Test fun replyDecodesFromAZerocodedPacket() {
        // The simulator zerocodes the reply on the wire; the
        // circuit undoes that before Messages.parse sees the body.
        val packet = PacketCodec.encodeZeroCoded(9, PacketFlags.RELIABLE, Msg.ObjectPropertiesFamily, replyBody())
        val decoded = PacketCodec.decode(packet)
        assertEquals(Msg.ObjectPropertiesFamily, decoded.messageId)
        val m = Messages.parse(decoded.messageId, decoded.body) as Incoming.ObjectPropertiesFamily
        assertEquals(objectId, m.properties.fullId)
        assertEquals("Grief Sign", m.properties.name)
        assertEquals("A sign worth hiding", m.properties.description)
    }
}
