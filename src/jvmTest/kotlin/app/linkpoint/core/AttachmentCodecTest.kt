package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.scene.AttachmentPoint
import app.linkpoint.core.scene.Quat
import org.junit.Assert.*
import org.junit.Test

/**
 * Byte-exact encoding of the attachment builders (message_template.msg: ObjectAttach
 * Low 112, ObjectDetach Low 113, ObjectDrop Low 114, RezSingleAttachmentFromInv Low 395,
 * RezMultipleAttachmentsFromInv Low 396, DetachAttachmentIntoInv Low 397,
 * CreateNewOutfitAttachments Low 398 — all Zerocoded). The layout is pinned here so a
 * field-order slip fails in the unit suite, not on the grid. The template LLQuaternion
 * in ObjectAttach is 12 bytes packed (F269.1: the 4-float form was a withdrawn finding).
 */
class AttachmentCodecTest {
    private val agent = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val session = Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa")
    private val item = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val owner = Uuid.fromString("44444444-5555-6666-7777-888888888888")

    @Test fun objectAttachIsPointCountAndPackedRotations() {
        val out = Messages.objectAttach(agent, session, 6, listOf(1234L, 5678L))
        assertEquals(Msg.ObjectAttach, out.id)
        assertTrue(out.reliable)
        // AgentData 32 + point 1 + count 1 + 2 x (local id 4 + packed rotation 12).
        assertEquals(66, out.body.size)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(6, r.u8()) // Right Hand
        assertEquals(2, r.u8())
        assertEquals(1234L, r.u32()); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f)
        assertEquals(5678L, r.u32()); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f)
        assertEquals(0, r.remaining)
    }

    @Test fun objectAttachYawPacksWithWImplied() {
        // A 90-degree yaw packs as (0, 0, sin 45°) — w = cos 45° is implied, never written.
        val out = Messages.objectAttach(agent, session, 6, listOf(9L), Quat(0f, 0f, 0.70710678f, 0.70710678f))
        assertEquals(50, out.body.size) // 32 + 1 + 1 + 4 + 12
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.u8(); r.u8(); r.u32()
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0.70710678f, r.f32(), 1e-6f)
        assertEquals(0, r.remaining)
    }

    @Test fun objectAttachRequiresAtLeastOneObject() {
        assertThrows(IllegalArgumentException::class.java) { Messages.objectAttach(agent, session, 6, emptyList()) }
    }

    @Test fun objectDetachAndDropShareShape() {
        for ((id, out) in listOf(
            Msg.ObjectDetach to Messages.objectDetach(agent, session, listOf(42L)),
            Msg.ObjectDrop to Messages.objectDrop(agent, session, listOf(42L)),
        )) {
            assertEquals(id, out.id)
            assertTrue(out.reliable)
            assertEquals(37, out.body.size) // 32 + count 1 + local id 4
            val r = WireReader(out.body)
            assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
            assertEquals(1, r.u8()); assertEquals(42L, r.u32())
            assertEquals(0, r.remaining)
        }
        assertThrows(IllegalArgumentException::class.java) { Messages.objectDetach(agent, session, emptyList()) }
    }

    @Test fun rezSingleAttachmentCarriesMasksAndNames() {
        val out = Messages.rezSingleAttachmentFromInv(
            agent, session,
            Messages.RezAttachment(item, owner, 6, itemFlags = 0x10, groupMask = 0x4000, everyoneMask = 0x2000, nextOwnerMask = 0x1000, name = "Hat", description = "red"),
        )
        assertEquals(Msg.RezSingleAttachmentFromInv, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(item, r.uuid()); assertEquals(owner, r.uuid())
        assertEquals(6, r.u8())
        assertEquals(0x10L, r.u32()); assertEquals(0x4000L, r.u32()); assertEquals(0x2000L, r.u32()); assertEquals(0x1000L, r.u32())
        assertEquals("Hat", r.str1()); assertEquals("red", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun rezSingleDefaultPointIsZero() {
        val out = Messages.rezSingleAttachmentFromInv(agent, session, Messages.RezAttachment(item, owner, 0))
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.uuid(); r.uuid()
        assertEquals(0, r.u8())
        assertEquals(0L, r.u32()); assertEquals(0L, r.u32()); assertEquals(0L, r.u32()); assertEquals(0L, r.u32())
        assertEquals("", r.str1()); assertEquals("", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun rezMultipleCarriesHeaderAndTwoItems() {
        val compound = Uuid.fromString("55555555-6666-7777-8888-999999999999")
        val items = listOf(
            Messages.RezAttachment(item, owner, 6, name = "A"),
            Messages.RezAttachment(Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa"), owner, 2, name = "B"),
        )
        val out = Messages.rezMultipleAttachmentsFromInv(agent, session, compound, 2, true, items)
        assertEquals(Msg.RezMultipleAttachmentsFromInv, out.id)
        assertTrue(out.reliable)
        // AgentData 32 + compound 16 + total 1 + firstDetachAll 1 + count 1 + 2 x (16+16+1+16 + str1("A") 3 + str1("") 2).
        // str1 is a length byte + the bytes + a NUL terminator, so a one-char name costs 3.
        assertEquals(159, out.body.size)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(compound, r.uuid()); assertEquals(2, r.u8()); assertTrue(r.bool())
        assertEquals(2, r.u8())
        assertEquals(item, r.uuid()); assertEquals(owner, r.uuid()); assertEquals(6, r.u8())
        assertEquals(0L, r.u32()); assertEquals(0L, r.u32()); assertEquals(0L, r.u32()); assertEquals(0L, r.u32())
        assertEquals("A", r.str1()); assertEquals("", r.str1())
        assertEquals(Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa"), r.uuid())
        assertEquals(owner, r.uuid()); assertEquals(2, r.u8())
        r.u32(); r.u32(); r.u32(); r.u32()
        assertEquals("B", r.str1()); assertEquals("", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun rezMultipleRejectsEmptyAndOverFour() {
        val compound = Uuid.fromString("55555555-6666-7777-8888-999999999999")
        val one = Messages.RezAttachment(item, owner, 6)
        assertThrows(IllegalArgumentException::class.java) {
            Messages.rezMultipleAttachmentsFromInv(agent, session, compound, 0, false, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            Messages.rezMultipleAttachmentsFromInv(agent, session, compound, 5, false, List(5) { one })
        }
        assertThrows(IllegalArgumentException::class.java) {
            Messages.rezMultipleAttachmentsFromInv(agent, session, compound, 1, false, listOf(one, one))
        }
    }

    @Test fun detachAttachmentIntoInvIsAgentPlusItem() {
        val out = Messages.detachAttachmentIntoInv(agent, item)
        assertEquals(Msg.DetachAttachmentIntoInv, out.id)
        assertTrue(out.reliable)
        assertEquals(32, out.body.size)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(item, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun createNewOutfitAttachmentsCarriesOldPairs() {
        val folder = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
        val oldFolder = Uuid.fromString("88888888-9999-aaaa-bbbb-cccccccccccc")
        val out = Messages.createNewOutfitAttachments(agent, session, folder, listOf(item to oldFolder))
        assertEquals(Msg.CreateNewOutfitAttachments, out.id)
        assertTrue(out.reliable)
        assertEquals(81, out.body.size) // 32 + new folder 16 + count 1 + pair 32
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(folder, r.uuid()); assertEquals(1, r.u8())
        assertEquals(item, r.uuid()); assertEquals(oldFolder, r.uuid())
        assertEquals(0, r.remaining)
        assertThrows(IllegalArgumentException::class.java) {
            Messages.createNewOutfitAttachments(agent, session, folder, emptyList())
        }
    }

    @Test fun simulatorToDataserverIdsAreConstantsOnly() {
        // UpdateAttachment Low 331 and RemoveAttachment Low 332 are sim→dataserver traffic:
        // the ids exist so a stray packet is recognisable, never to be sent by the viewer.
        // Msg.low(n) encodes as 0xFFFF0000|n (Wire.kt), so the constants read negative as Int.
        fun low(n: Int) = (0xFFFF0000L or n.toLong()).toInt()
        assertEquals(low(331), Msg.UpdateAttachment)
        assertEquals(low(332), Msg.RemoveAttachment)
        assertEquals(low(112), Msg.ObjectAttach)
        assertEquals(low(113), Msg.ObjectDetach)
        assertEquals(low(114), Msg.ObjectDrop)
        assertEquals(low(395), Msg.RezSingleAttachmentFromInv)
        assertEquals(low(396), Msg.RezMultipleAttachmentsFromInv)
        assertEquals(low(397), Msg.DetachAttachmentIntoInv)
        assertEquals(low(398), Msg.CreateNewOutfitAttachments)
    }

    @Test fun attachmentPointTableMatchesLadAndLibomv() {
        // Spot checks across the table: the official viewer (avatar_lad.xml) and libomv
        // (AttachmentPoint enum) agree exactly on these ids, joints and groups.
        assertEquals("Right Hand", AttachmentPoint.fromId(6)!!.ladName)
        assertEquals("mWristRight", AttachmentPoint.fromId(6)!!.joint)
        assertEquals("Right Hand", AttachmentPoint.RightHand.ladName)
        assertEquals("mHead", AttachmentPoint.fromId(2)!!.joint) // Skull
        assertEquals("mChest", AttachmentPoint.fromId(1)!!.joint) // Chest
        assertEquals("mScreen", AttachmentPoint.fromId(31)!!.joint) // HUD Center 2
        assertTrue(AttachmentPoint.fromId(31)!!.isHud)
        assertTrue(AttachmentPoint.fromId(38)!!.isHud)
        assertFalse(AttachmentPoint.fromId(30)!!.isHud)
        assertFalse(AttachmentPoint.fromId(39)!!.isHud)
        assertEquals("Tail Tip", AttachmentPoint.fromId(44)!!.ladName)
        assertEquals("mTail6", AttachmentPoint.fromId(44)!!.joint)
        assertEquals("Right Hind Foot", AttachmentPoint.fromId(55)!!.ladName)
        assertEquals("mHindLimb4Right", AttachmentPoint.fromId(55)!!.joint)
        assertEquals("Default", AttachmentPoint.fromId(0)!!.ladName)
        assertNull(AttachmentPoint.fromId(0)!!.joint)
        assertNull(AttachmentPoint.fromId(56))
        assertNull(AttachmentPoint.fromId(99))
        assertEquals(56, AttachmentPoint.entries.size)
        assertEquals(8, AttachmentPoint.entries.count { it.isHud })
    }
}
