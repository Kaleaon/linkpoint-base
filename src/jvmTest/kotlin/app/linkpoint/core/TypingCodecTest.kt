package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-18 typing codecs: typing rides the ImprovedInstantMessage
 * (Low 254) with dialog 41 (StartTyping) / 42 (StopTyping) — the
 * values LibreMetaverse's InstantMessageDialog pins, cross-checked
 * against OpenSim's InstantMessageModule, which forwards exactly
 * those two dialogs between viewers and never stores them offline.
 * The field order is message_template.msg's MessageBlock. Builders
 * are read back field by field; inbound packets are built in
 * template order and parsed.
 *
 * The message text is the literal "typing": the official viewer's
 * `LLIMModel::sendTypingState` (llimview.cpp) packs that string for
 * both dialogs (F247.1 — an earlier reading had it empty, on a KDoc's
 * claim that LibreMetaverse's send shape was the model; LibreMetaverse
 * has no typing send at all).
 */
class TypingCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val other = Uuid(505L, 606L)

    @Test fun typingDialogValuesMatchTheProtocol() {
        assertEquals(41, ImDialog.START_TYPING)
        assertEquals(42, ImDialog.STOP_TYPING)
        // The friendship offer is 38 alone — 41 is not a friendship code.
        assertEquals(38, ImDialog.FRIENDSHIP_OFFERED)
    }

    @Test fun startTypingBuildsATypingImToThePairSession() {
        val out = Messages.instantMessage(agent, session, "Linkpoint Tester", other, "typing", dialog = ImDialog.START_TYPING)
        assertEquals(Msg.ImprovedInstantMessage, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()) // AgentData
        assertFalse(r.bool()) // FromGroup
        assertEquals(other, r.uuid()) // ToAgentID
        r.u32() // ParentEstateID
        assertEquals(Uuid.ZERO, r.uuid()) // RegionID
        r.vec3() // Position
        assertEquals(0, r.u8()) // Offline: typing is never stored for offline delivery
        assertEquals(ImDialog.START_TYPING, r.u8()) // Dialog
        // The IM session id of a one-to-one conversation is the XOR pair id.
        assertEquals(Messages.imSessionId(agent, other), r.uuid())
        r.u32() // Timestamp
        assertEquals("Linkpoint Tester", r.str1())
        assertEquals("typing", r.str2()) // the viewer's literal text for both typing dialogs
        assertEquals(0, r.bin2().size) // empty binary bucket
        assertEquals(0, r.remaining - 4) // only the EstateBlock U32 remains
    }

    @Test fun stopTypingDiffersOnlyInTheDialogByte() {
        val start = Messages.instantMessage(agent, session, "A B", other, "typing", dialog = ImDialog.START_TYPING)
        val stop = Messages.instantMessage(agent, session, "A B", other, "typing", dialog = ImDialog.STOP_TYPING)
        assertEquals(start.body.size, stop.body.size)
        val diffs = start.body.indices.filter { start.body[it] != stop.body[it] }
        assertEquals(1, diffs.size)
        assertEquals(ImDialog.START_TYPING, start.body[diffs[0]].toInt() and 0xFF)
        assertEquals(ImDialog.STOP_TYPING, stop.body[diffs[0]].toInt() and 0xFF)
    }

    @Test fun sessionTypingIsAddressedToTheSession() {
        // The group/conference form (ViewerSession.sendSessionTyping):
        // ToAgentID and the IM session id are both the session id.
        val group = Uuid(707L, 808L)
        val out = Messages.instantMessage(
            agent, session, "A B", group, "typing", dialog = ImDialog.START_TYPING,
            sessionIdForIm = group, binaryBucket = ByteArray(0),
        )
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.bool()
        assertEquals(group, r.uuid()) // ToAgentID
        r.u32(); r.uuid(); r.vec3(); r.u8()
        assertEquals(ImDialog.START_TYPING, r.u8())
        assertEquals(group, r.uuid()) // IM session id
    }

    @Test fun inboundTypingParsesWithDialogAndSessionIntact() {
        // An inbound typing IM in template order: the sender is the
        // typer, the ID field is the conversation's session id.
        val pairSession = Messages.imSessionId(agent, other)
        val body = WireWriter()
            .uuid(other).uuid(session) // AgentData: sender, sender's session
            .bool(false).uuid(agent).u32(0).uuid(Uuid.ZERO).vec3(1f, 2f, 3f)
            .u8(0).u8(ImDialog.START_TYPING).uuid(pairSession).u32(1234)
            .str1("Other Resident").str2("").bin2(ByteArray(0))
            .u32(0)
            .toByteArray()
        val parsed = Messages.parse(Msg.ImprovedInstantMessage, body)
        assertTrue(parsed is Incoming.InstantMessage)
        val im = parsed as Incoming.InstantMessage
        assertEquals(other, im.fromAgentId)
        assertEquals(ImDialog.START_TYPING, im.dialog)
        assertEquals(pairSession, im.sessionId)
        assertEquals("", im.message)
        assertEquals(0, im.offline)
    }
}
