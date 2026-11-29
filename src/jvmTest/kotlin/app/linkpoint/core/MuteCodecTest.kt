package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteFlags
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-15 mute + Xfer codecs: field orders are message_template.msg's,
 * cross-checked against LibreMetaverse's AgentManager senders and
 * OpenSim's MuteListModule / LLClientView. Builders are read back field
 * by field; replies are built in template order and parsed.
 */
class MuteCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val target = Uuid(505L, 606L)

    @Test fun muteListRequestCarriesZeroCrc() {
        val out = Messages.muteListRequest(agent, session)
        assertEquals(Msg.MuteListRequest, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(0L, r.u32())
        assertEquals(0, r.remaining)
    }

    @Test fun updateMuteListEntryCarriesTypeAsS32AndFlags() {
        val entry = MuteEntry(MuteType.RESIDENT, target, "Chatty Resident", MuteFlags.TEXT_CHAT or MuteFlags.VOICE_CHAT)
        val out = Messages.updateMuteListEntry(agent, session, entry)
        assertEquals(Msg.UpdateMuteListEntry, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(target, r.uuid())
        assertEquals("Chatty Resident", r.str1())
        assertEquals(1, r.s32()) // MuteType is an S32 on the wire, not a U8
        assertEquals(3L, r.u32())
        assertEquals(0, r.remaining)
    }

    @Test fun updateMuteListEntryByNameHasZeroType() {
        val entry = MuteEntry(MuteType.BY_NAME, Uuid.ZERO, "Some Name", MuteFlags.ALL)
        val out = Messages.updateMuteListEntry(agent, session, entry)
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.uuid(); r.str1()
        assertEquals(0, r.s32())
        assertEquals(15L, r.u32())
    }

    @Test fun removeMuteListEntryCarriesIdAndName() {
        val out = Messages.removeMuteListEntry(agent, session, target, "Chatty Resident")
        assertEquals(Msg.RemoveMuteListEntry, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(target, r.uuid())
        assertEquals("Chatty Resident", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun muteListUpdateParsesFilename() {
        val body = WireWriter().uuid(agent).str1("mutes$agent").toByteArray()
        val m = Messages.parse(Msg.MuteListUpdate, body) as Incoming.MuteListUpdate
        assertEquals(agent, m.agentId)
        assertEquals("mutes$agent", m.filename)
    }

    @Test fun useCachedMuteListParsesAgent() {
        val body = WireWriter().uuid(agent).toByteArray()
        val m = Messages.parse(Msg.UseCachedMuteList, body) as Incoming.UseCachedMuteList
        assertEquals(agent, m.agentId)
    }

    @Test fun genericMessageParsesOpenSimsEmptyMuteList() {
        // The exact shape OpenSim's LLClientView.SendEmpytMuteList builds:
        // zero transaction, method "emptymutelist", one empty parameter.
        val body = WireWriter().uuid(agent).uuid(session).uuid(Uuid.ZERO)
            .str1("emptymutelist").uuid(Uuid.ZERO)
            .u8(1).bin1(ByteArray(0))
            .toByteArray()
        val m = Messages.parse(Msg.GenericMessage, body) as Incoming.GenericMessage
        assertEquals(Uuid.ZERO, m.transactionId)
        assertEquals("emptymutelist", m.method)
        assertEquals(1, m.parameters.size)
        assertEquals(0, m.parameters[0].size)
    }

    @Test fun requestXferCarriesLibreMetaversesMuteValues() {
        val out = Messages.requestXfer(0x1122334455667788UL, "mutes$agent")
        assertEquals(Msg.RequestXfer, out.id)
        val r = WireReader(out.body)
        assertEquals(0x1122334455667788L, r.u64())
        assertEquals("mutes$agent", r.str1())
        assertEquals(4, r.u8()) // FilePath: cache, as the mute-list download sends
        assertTrue(r.bool()) // DeleteOnCompletion
        assertFalse(r.bool()) // UseBigPackets
        assertEquals(Uuid.ZERO, r.uuid()) // VFileID: the file is named, not an asset
        assertEquals(0xFFFF, r.u16()) // VFileType: -1 = AssetType.Unknown
        assertEquals(0, r.remaining)
    }

    @Test fun confirmXferPacketCarriesIdAndNumber() {
        val out = Messages.confirmXferPacket(99UL, 7)
        assertEquals(Msg.ConfirmXferPacket, out.id)
        assertFalse(out.reliable)
        val r = WireReader(out.body)
        assertEquals(99L, r.u64())
        assertEquals(7L, r.u32())
        assertEquals(0, r.remaining)
    }

    @Test fun sendXferPacketParsesRawPacketField() {
        val data = byteArrayOf(10, 20, 30)
        val body = WireWriter().u64(42L).u32(0x80000005L).bin2(data).toByteArray()
        val m = Messages.parse(Msg.SendXferPacket, body) as Incoming.XferPacket
        assertEquals(42UL, m.id)
        assertEquals(0x80000005L, m.packet) // the last-packet bit survives parsing
        assertArrayEquals(data, m.data)
    }

    @Test fun abortXferParsesIdAndResult() {
        val body = WireWriter().u64(42L).s32(3).toByteArray()
        val m = Messages.parse(Msg.AbortXfer, body) as Incoming.XferAborted
        assertEquals(42UL, m.id)
        assertEquals(3, m.result)
    }
}
