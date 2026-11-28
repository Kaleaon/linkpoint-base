package app.linkpoint.core

import app.linkpoint.core.net.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-1: AvatarAppearance (Low 158, zerocoded) and AvatarAnimation (High 20,
 * unencoded) parse arms — wire shapes from message_template.msg (official
 * viewer develop, verified identical in Firestorm). Before these arms the
 * core dropped live-grid appearance traffic as Unhandled.
 */
class AvatarMessagesTest {

    private val agent = UUID(11, 22)
    private val attachment = UUID(33, 44)
    private val anim = UUID(55, 66)
    private val source = UUID(77, 88)

    private fun appearanceBody(): ByteArray {
        val w = WireWriter()
            .uuid(agent.toBase()).bool(true)
            .bin2(byteArrayOf(1, 2, 3, 4))
            .u8(3).u8(10).u8(128).u8(255)                       // VisualParam x3 (positional)
            .u8(1).u8(2).s32(1234).u32(0)                       // AppearanceData x1
            .u8(1).vec3(0.1f, 0.2f, 0.05f)                      // AppearanceHover x1
            .u8(1).uuid(attachment.toBase()).u8(38)             // AttachmentBlock x1 (HUD slot)
        return w.toByteArray()
    }

    @Test fun avatarAppearanceParsesEveryBlock() {
        val m = Messages.parse(Msg.AvatarAppearance, appearanceBody())
        assertTrue("expected AvatarAppearance, got $m", m is Incoming.AvatarAppearance)
        m as Incoming.AvatarAppearance
        assertEquals(agent, m.agentId)
        assertTrue(m.isTrial)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), m.textureEntry)
        assertEquals(listOf(10, 128, 255), m.visualParams)
        assertEquals(listOf(AppearanceDataBlock(2, 1234, 0L)), m.appearanceData)
        assertEquals(1, m.hoverHeights.size)
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.05f), m.hoverHeights[0], 0.0001f)
        assertEquals(listOf(attachment to 38), m.attachments)
    }

    @Test fun avatarAppearanceParsesEmptyVariableBlocks() {
        val body = WireWriter()
            .uuid(agent.toBase()).bool(false)
            .bin2(ByteArray(0))
            .u8(0).u8(0).u8(0).u8(0)
            .toByteArray()
        val m = Messages.parse(Msg.AvatarAppearance, body) as Incoming.AvatarAppearance
        assertEquals(agent, m.agentId)
        assertFalse(m.isTrial)
        assertTrue(m.visualParams.isEmpty())
        assertTrue(m.appearanceData.isEmpty())
        assertTrue(m.hoverHeights.isEmpty())
        assertTrue(m.attachments.isEmpty())
    }

    @Test fun avatarAppearanceSurvivesZerocoding() {
        // Low 158 is Zerocoded: the packet codec must hand parse() the decoded body.
        val enc = PacketCodec.encodeZeroCoded(9, PacketFlags.RELIABLE, Msg.AvatarAppearance, appearanceBody())
        val packet = PacketCodec.decode(enc)
        assertEquals(Msg.AvatarAppearance, packet.messageId)
        val m = Messages.parse(packet.messageId, packet.body) as Incoming.AvatarAppearance
        assertEquals(agent, m.agentId)
        assertEquals(listOf(10, 128, 255), m.visualParams)
    }

    @Test fun avatarAnimationParsesEveryBlock() {
        val body = WireWriter()
            .uuid(agent.toBase())
            .u8(2).uuid(anim.toBase()).s32(7).uuid(source.toBase()).s32(-3)   // AnimationList x2
            .u8(1).uuid(source.toBase())                                       // AnimationSourceList x1
            .u8(1).bin1(byteArrayOf(9, 9))                                     // PhysicalAvatarEventList x1 (raw)
            .toByteArray()
        val m = Messages.parse(Msg.AvatarAnimation, body)
        assertTrue("expected AvatarAnimation, got $m", m is Incoming.AvatarAnimation)
        m as Incoming.AvatarAnimation
        assertEquals(agent, m.agentId)
        assertEquals(listOf(AnimationRef(anim, 7), AnimationRef(source, -3)), m.animations)
        assertEquals(listOf(source), m.sourceObjects)
        assertEquals(1, m.physicalEvents.size)
        assertArrayEquals(byteArrayOf(9, 9), m.physicalEvents[0])
    }

    @Test fun avatarAnimationParsesEmptyLists() {
        val body = WireWriter().uuid(agent.toBase()).u8(0).u8(0).u8(0).toByteArray()
        val m = Messages.parse(Msg.AvatarAnimation, body) as Incoming.AvatarAnimation
        assertTrue(m.animations.isEmpty())
        assertTrue(m.sourceObjects.isEmpty())
        assertTrue(m.physicalEvents.isEmpty())
    }

    @Test fun avatarAnimationIsHigh20AndUnencodedOnTheWire() {
        // High 20 travels unencoded: a plain packet round-trips the id and body byte-for-byte.
        val body = WireWriter().uuid(agent.toBase()).u8(0).u8(0).u8(0).toByteArray()
        val packet = PacketCodec.decode(PacketCodec.encode(3, 0, Msg.AvatarAnimation, body))
        assertEquals(Msg.AvatarAnimation, packet.messageId)
        assertArrayEquals(body, packet.body)
        // And the message number itself is the single high-frequency byte 20.
        val raw = PacketCodec.encode(3, 0, Msg.AvatarAnimation, ByteArray(0))
        assertEquals(20, raw[6].toInt())
    }

    @Test fun truncatedAppearanceIsUnhandledNotCrash() {
        assertTrue(Messages.parse(Msg.AvatarAppearance, byteArrayOf(1, 2)) is Incoming.Unhandled)
        assertTrue(Messages.parse(Msg.AvatarAnimation, byteArrayOf(1)) is Incoming.Unhandled)
    }
}
