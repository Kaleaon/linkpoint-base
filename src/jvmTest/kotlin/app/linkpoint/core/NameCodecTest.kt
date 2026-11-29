package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.names.DirFindFlags
import app.linkpoint.core.names.DisplayNamesProtocol
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-17 name codecs: DirFindQuery (Low 31) and DirPeopleReply (Low 36)
 * field orders are message_template.msg's, cross-checked against
 * LibreMetaverse's DirectoryManager (StartPeopleSearch sends flags
 * People with a random QueryID; its reply handler maps AgentID /
 * FirstName / LastName / Online) and OpenSim's BasicSearchModule +
 * LLClientView.SendDirPeopleReply. The GetDisplayNames transforms are
 * LibreMetaverse's AgentDisplayName OSD keys as emitted by OpenSim's
 * BunchOfCaps handler. Builders are read back field by field; replies
 * are built in template order and parsed.
 */
class NameCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val query = Uuid(505L, 606L)
    private val hitA = Uuid(707L, 808L)
    private val hitB = Uuid(909L, 1010L)

    @Test fun dirFindFlagsMatchLibreMetaverse() {
        assertEquals(1, DirFindFlags.PEOPLE)
        assertEquals(2, DirFindFlags.ONLINE)
    }

    @Test fun dirFindQueryCarriesAgentSessionAndQueryData() {
        val out = Messages.dirFindQuery(agent, session, query, "Linkpoint Friend", DirFindFlags.PEOPLE, 0)
        assertEquals(Msg.DirFindQuery, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(query, r.uuid()) // QueryData.QueryID
        assertEquals("Linkpoint Friend", r.str1()) // QueryText
        assertEquals(1L, r.u32()) // QueryFlags = People
        assertEquals(0, r.s32()) // QueryStart
        assertEquals(0, r.remaining)
    }

    @Test fun dirFindQueryPagesByQueryStart() {
        val out = Messages.dirFindQuery(agent, session, query, "lin", DirFindFlags.PEOPLE, 100)
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.uuid(); r.str1(); r.u32()
        assertEquals(100, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test fun dirPeopleReplyParsesHitsFieldByField() {
        // Template order: AgentData{AgentID}, QueryData{QueryID}, then
        // QueryReplies { AgentID, FirstName, LastName, Group, Online, Reputation }.
        val body = WireWriter().uuid(agent).uuid(query).u8(2)
            .uuid(hitA).str1("Linkpoint").str1("Friend").str1("").bool(false).s32(0)
            .uuid(hitB).str1("Link").str1("Point").str1("Testers").bool(true).s32(7)
            .toByteArray()
        val m = Messages.parse(Msg.DirPeopleReply, body) as Incoming.PeopleSearchResults
        assertEquals(query, m.queryId)
        assertEquals(2, m.hits.size)
        val a = m.hits[0]
        assertEquals(hitA, a.id); assertEquals("Linkpoint", a.firstName); assertEquals("Friend", a.lastName)
        assertEquals("", a.group); assertEquals(false, a.online); assertEquals(0, a.reputation)
        assertEquals("Linkpoint Friend", a.fullName)
        val b = m.hits[1]
        assertEquals(hitB, b.id); assertEquals("Testers", b.group); assertEquals(true, b.online); assertEquals(7, b.reputation)
    }

    @Test fun dirPeopleReplyWithNoHitsParsesEmpty() {
        // OpenSim answers an unmatched query with zero QueryReplies blocks.
        val body = WireWriter().uuid(agent).uuid(query).u8(0).toByteArray()
        val m = Messages.parse(Msg.DirPeopleReply, body) as Incoming.PeopleSearchResults
        assertEquals(query, m.queryId)
        assertTrue(m.hits.isEmpty())
    }

    @Test fun displayNamesUrlRepeatsTheIdsParameter() {
        assertEquals(
            "http://cap.example/GetDisplayNames?ids=$hitA&ids=$hitB",
            DisplayNamesProtocol.url("http://cap.example/GetDisplayNames", listOf(hitA, hitB)),
        )
    }

    @Test fun displayNamesParsesTheOpenSimShape() {
        // OpenSim's BunchOfCaps.GetDisplayNames output for a known agent:
        // display name == legacy name, flagged default, with its
        // display_name_expires key no client reads.
        val xml = """
            <llsd><map><key>agents</key><array><map>
            <key>username</key><string>Linkpoint Friend</string>
            <key>display_name</key><string>Linkpoint Friend</string>
            <key>display_name_next_update</key><date>2026-12-06T00:00:00.000Z</date>
            <key>display_name_expires</key><date>2027-01-01T00:00:00.000Z</date>
            <key>legacy_first_name</key><string>Linkpoint</string>
            <key>legacy_last_name</key><string>Friend</string>
            <key>id</key><uuid>00000000-0000-0000-0000-000000000001</uuid>
            <key>is_display_name_default</key><boolean>true</boolean>
            </map></array></map></llsd>
        """.trimIndent()
        val parsed = DisplayNamesProtocol.parseResponse(Llsd.parseXml(xml))!!
        assertEquals(1, parsed.names.size)
        val n = parsed.names[0]
        assertEquals(Uuid(0L, 1L), n.id)
        assertEquals("Linkpoint", n.firstName); assertEquals("Friend", n.lastName)
        assertEquals("Linkpoint Friend", n.fullName)
        assertEquals("Linkpoint Friend", n.username)
        assertNull(n.displayName) // default display names are not stored
        assertTrue(parsed.badIds.isEmpty())
    }

    @Test fun displayNamesKeepsARealDisplayNameAndBadIds() {
        val xml = """
            <llsd><map>
            <key>agents</key><array><map>
            <key>username</key><string>some.one</string>
            <key>display_name</key><string>Somebody Nice</string>
            <key>legacy_first_name</key><string>Some</string>
            <key>legacy_last_name</key><string>One</string>
            <key>id</key><uuid>00000000-0000-0000-0000-000000000002</uuid>
            <key>is_display_name_default</key><boolean>false</boolean>
            </map></array>
            <key>bad_ids</key><array><uuid>00000000-0000-0000-0000-000000000003</uuid></array>
            </map></llsd>
        """.trimIndent()
        val parsed = DisplayNamesProtocol.parseResponse(Llsd.parseXml(xml))!!
        assertEquals(1, parsed.names.size)
        assertEquals("Somebody Nice", parsed.names[0].displayName)
        assertEquals("some.one", parsed.names[0].username)
        assertEquals(listOf(Uuid(0L, 3L)), parsed.badIds)
    }

    @Test fun displayNamesRejectsNonMapBodies() {
        assertNull(DisplayNamesProtocol.parseResponse(Llsd.parseXml("<llsd><array /></llsd>")))
        assertNull(DisplayNamesProtocol.parseResponse(null))
        // A map without the agents key is an empty answer, not an error
        // (LibreMetaverse reads missing keys as empty arrays).
        val parsed = DisplayNamesProtocol.parseResponse(Llsd.parseXml("<llsd><map /></llsd>"))!!
        assertTrue(parsed.names.isEmpty())
        assertTrue(parsed.badIds.isEmpty())
    }
}
