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

    private fun replyBody() = WireWriter().u32(0).uuid(objectId).uuid(owner).uuid(group)
        .u32(0x11111111L).u32(0x22222222L).u32(0x33333333L).u32(0x44444444L).u32(0x55555555L)
        .s32(250).u8(2).s32(1000).u32(13).uuid(lastOwner)
        .str1("Grief Sign").str1("A sign worth hiding").toByteArray()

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
        r.uuid(); r.uuid()
        assertEquals(7L, r.u32())
        assertEquals(objectId, r.uuid())
    }

    @Test fun replyDecodesFieldForField() {
        val m = Messages.parse(Msg.ObjectPropertiesFamily, replyBody()) as Incoming.ObjectPropertiesFamily
        assertEquals(0L, m.requestFlags)
        assertEquals(objectId, m.objectId)
        assertEquals(owner, m.ownerId)
        assertEquals(group, m.groupId)
        assertEquals(0x11111111L, m.baseMask)
        assertEquals(0x22222222L, m.ownerMask)
        assertEquals(0x33333333L, m.groupMask)
        assertEquals(0x44444444L, m.everyoneMask)
        assertEquals(0x55555555L, m.nextOwnerMask)
        assertEquals(250, m.ownershipCost)
        assertEquals(2, m.saleType)
        assertEquals(1000, m.salePrice)
        assertEquals(13L, m.category)
        assertEquals(lastOwner, m.lastOwnerId)
        assertEquals("Grief Sign", m.name)
        assertEquals("A sign worth hiding", m.description)
    }

    @Test fun replyDecodesFromAZerocodedPacket() {
        // The simulator zerocodes the reply on the wire; the
        // circuit undoes that before Messages.parse sees the body.
        val packet = PacketCodec.encodeZeroCoded(9, PacketFlags.RELIABLE, Msg.ObjectPropertiesFamily, replyBody())
        val decoded = PacketCodec.decode(packet)
        assertEquals(Msg.ObjectPropertiesFamily, decoded.messageId)
        val m = Messages.parse(decoded.messageId, decoded.body) as Incoming.ObjectPropertiesFamily
        assertEquals(objectId, m.objectId)
        assertEquals("Grief Sign", m.name)
        assertEquals("A sign worth hiding", m.description)
    }
}
