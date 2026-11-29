package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.DirSearchStatus
import app.linkpoint.core.directory.EventCategory
import app.linkpoint.core.directory.ParcelCategory
import app.linkpoint.core.names.DirFindFlags
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-25 directory codecs: DirPlacesQuery (Low 33), DirPlacesReply
 * (Low 35) and DirEventsReply (Low 37) field orders are
 * message_template.msg's, cross-checked against the official
 * viewer's current template copy (scripts/messages — it and
 * LibreMetaverse agree that DirPlacesReply's QueryData is a
 * Variable block while DirEventsReply's is Single; a stale Linden
 * copy saying Variable for events would misalign every field after
 * the query id), the viewer's llpaneldirplaces / llpaneldirevents /
 * llpaneldirbrowser handlers, LibreMetaverse's DirectoryManager
 * (StartDirPlacesSearch / StartEventsSearch / the reply handlers)
 * and OpenSim's LLClientView senders (which emit one StatusData
 * block per hit). Builders are read back field by field; one reply
 * is pinned as hand-assembled golden bytes.
 */
class DirectoryCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val query = Uuid(505L, 606L)
    private val parcelA = Uuid(707L, 808L)
    private val parcelB = Uuid(909L, 1010L)
    private val owner = Uuid(1111L, 1212L)

    @Test fun dirFindFlagsCarryTheFullViewerSet() {
        // llqueryflags.h DFQ_* == LibreMetaverse DirFindFlags, bit for bit.
        assertEquals(1, DirFindFlags.PEOPLE)
        assertEquals(2, DirFindFlags.ONLINE)
        assertEquals(8, DirFindFlags.EVENTS)
        assertEquals(16, DirFindFlags.GROUPS)
        assertEquals(32, DirFindFlags.DATE_EVENTS)
        assertEquals(64, DirFindFlags.AGENT_OWNED)
        assertEquals(128, DirFindFlags.FOR_SALE)
        assertEquals(256, DirFindFlags.GROUP_OWNED)
        assertEquals(1024, DirFindFlags.DWELL_SORT)
        assertEquals(2048, DirFindFlags.PG_SIMS_ONLY)
        assertEquals(4096, DirFindFlags.PICTURES_ONLY)
        assertEquals(8192, DirFindFlags.PG_EVENTS_ONLY)
        assertEquals(16384, DirFindFlags.MATURE_SIMS_ONLY)
        assertEquals(32768, DirFindFlags.SORT_ASC)
        assertEquals(65536, DirFindFlags.PRICES_SORT)
        assertEquals(131072, DirFindFlags.PER_METER_SORT)
        assertEquals(262144, DirFindFlags.AREA_SORT)
        assertEquals(524288, DirFindFlags.NAME_SORT)
        assertEquals(1048576, DirFindFlags.LIMIT_BY_PRICE)
        assertEquals(2097152, DirFindFlags.LIMIT_BY_AREA)
        assertEquals(4194304, DirFindFlags.FILTER_MATURE)
        assertEquals(8388608, DirFindFlags.PG_ONLY)
        assertEquals(16777216, DirFindFlags.INCLUDE_PG)
        assertEquals(33554432, DirFindFlags.INCLUDE_MATURE)
        assertEquals(67108864, DirFindFlags.INCLUDE_ADULT)
        assertEquals(134217728, DirFindFlags.ADULT_ONLY)
        assertEquals(
            DirFindFlags.INCLUDE_PG or DirFindFlags.INCLUDE_MATURE or DirFindFlags.INCLUDE_ADULT,
            DirFindFlags.INCLUDE_ALL_MATURITIES,
        )
    }

    @Test fun categoryAndStatusConstantsMatchTheReferences() {
        // ParcelCategory (LibreMetaverse's ParcelEnums, the viewer's LLParcel categories).
        assertEquals(0, ParcelCategory.NONE)
        assertEquals(1, ParcelCategory.LINDEN)
        assertEquals(10, ParcelCategory.RESIDENTIAL)
        assertEquals(13, ParcelCategory.OTHER)
        assertEquals(-1, ParcelCategory.ANY)
        // EventCategory (LibreMetaverse's EventCategories).
        assertEquals(0, EventCategory.ALL)
        assertEquals(18, EventCategory.DISCUSSION)
        assertEquals(20, EventCategory.LIVE_MUSIC)
        assertEquals(29, EventCategory.MISCELLANEOUS)
        // STATUS_SEARCH_* (llqueryflags.h).
        assertEquals(1, DirSearchStatus.BANNED_WORD)
        assertEquals(2, DirSearchStatus.SHORT_STRING)
        assertEquals(4, DirSearchStatus.FOUND_NONE)
        assertEquals(8, DirSearchStatus.SEARCH_DISABLED)
        assertEquals(16, DirSearchStatus.PLACES_ESTATE_EMPTY)
        assertEquals(32, DirSearchStatus.EVENTS_NO_CATEGORY)
        assertEquals(64, DirSearchStatus.EVENTS_NO_QUERY)
    }

    @Test fun dirPlacesQueryCarriesTemplateFieldOrder() {
        val flags = DirFindFlags.DWELL_SORT or DirFindFlags.INCLUDE_ALL_MATURITIES
        val out = Messages.dirPlacesQuery(agent, session, query, "park", flags, ParcelCategory.ANY, "", 100)
        assertEquals(Msg.DirPlacesQuery, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(query, r.uuid()) // QueryData.QueryID
        assertEquals("park", r.str1()) // QueryText
        assertEquals(flags.toLong(), r.u32()) // QueryFlags
        assertEquals(0xFF, r.u8()) // Category S8: Any = -1 on the wire
        assertEquals("", r.str1()) // SimName: always empty, as the viewer sends
        assertEquals(100, r.s32()) // QueryStart
        assertEquals(0, r.remaining)
    }

    @Test fun dirPlacesQueryCarriesAnExplicitCategory() {
        val out = Messages.dirPlacesQuery(agent, session, query, "", DirFindFlags.INCLUDE_PG, ParcelCategory.LINDEN, "", 0)
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.uuid(); r.str1(); r.u32()
        assertEquals(1, r.u8()) // Category: Linden
        assertEquals("", r.str1())
        assertEquals(0, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test fun eventsQueryTextPacksDayCategoryAndText() {
        // The events form of DirFindQuery packs "<day>|<category>|<text>"
        // (the viewer's LLPanelDirEvents, LibreMetaverse's StartEventsSearch).
        val out = Messages.dirFindQuery(
            agent, session, query, "u|0|music",
            DirFindFlags.DATE_EVENTS or DirFindFlags.INCLUDE_ALL_MATURITIES, 0,
        )
        val body = out.body
        // 48 bytes of UUIDs (agent, session, query id), then the
        // length-prefixed packed text (the length counts the NUL
        // terminator: 9 characters + 1), then flags and start.
        assertEquals(10, body[48].toInt())
        assertEquals("u|0|music", body.copyOfRange(49, 58).decodeToString())
        val r = WireReader(body)
        r.uuid(); r.uuid(); r.uuid()
        assertEquals("u|0|music", r.str1())
        assertEquals((DirFindFlags.DATE_EVENTS or DirFindFlags.INCLUDE_ALL_MATURITIES).toLong(), r.u32())
        assertEquals(0, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test fun dirPlacesReplyParsesTemplateShape() {
        // Template order: AgentData{AgentID}, QueryData Variable
        // { QueryID }, QueryReplies { ParcelID, Name, ForSale,
        // Auction, Dwell }, StatusData Variable { Status }.
        val body = WireWriter().uuid(agent).u8(1).uuid(query).u8(2)
            .uuid(parcelA).str1("Central Park").bool(false).bool(false).f32(123.5f)
            .uuid(parcelB).str1("For Sale Lot").bool(true).bool(true).f32(0.25f)
            .u8(1).s32(DirSearchStatus.FOUND_NONE)
            .toByteArray()
        val m = Messages.parse(Msg.DirPlacesReply, body) as Incoming.PlacesSearchResults
        assertEquals(query, m.queryId)
        assertEquals(DirSearchStatus.FOUND_NONE, m.status)
        assertEquals(2, m.hits.size)
        val a = m.hits[0]
        assertEquals(parcelA, a.parcelId); assertEquals("Central Park", a.name)
        assertEquals(false, a.forSale); assertEquals(false, a.auction); assertEquals(123.5f, a.dwell)
        val b = m.hits[1]
        assertEquals(parcelB, b.parcelId); assertEquals(true, b.forSale); assertEquals(true, b.auction)
        assertEquals(0.25f, b.dwell)
    }

    @Test fun dirPlacesReplyReadsFirstQueryIdAndFirstStatus() {
        // OpenSim's sender emits one StatusData block per hit; the
        // viewer reads block 0. Extra QueryData blocks (never sent
        // by a known grid) are skipped the same way.
        val body = WireWriter().uuid(agent).u8(2).uuid(query).uuid(parcelA).u8(1)
            .uuid(parcelA).str1("Only").bool(false).bool(false).f32(1f)
            .u8(2).s32(DirSearchStatus.BANNED_WORD).s32(DirSearchStatus.BANNED_WORD)
            .toByteArray()
        val m = Messages.parse(Msg.DirPlacesReply, body) as Incoming.PlacesSearchResults
        assertEquals(query, m.queryId)
        assertEquals(1, m.hits.size)
        assertEquals(DirSearchStatus.BANNED_WORD, m.status)
    }

    @Test fun dirPlacesReplyGoldenBytes() {
        // Hand-assembled from the template, byte for byte:
        // agent 0102…0708/1112…1718, one QueryData block carrying
        // query 2122…2728/3132…3738, one hit — parcel
        // 4142…4748/5152…5758, name "Park", for sale, not auction,
        // dwell 12.5 (F32 0x41480000 little-endian) — and one
        // StatusData block, status 4 (FOUND_NONE).
        val body = byteArrayOf(
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18,
            0x01,
            0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38,
            0x01,
            0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
            0x05, 0x50, 0x61, 0x72, 0x6B, 0x00,
            0x01, 0x00,
            0x00, 0x00, 0x48, 0x41,
            0x01,
            0x04, 0x00, 0x00, 0x00,
        )
        val m = Messages.parse(Msg.DirPlacesReply, body) as Incoming.PlacesSearchResults
        assertEquals(Uuid(0x2122232425262728L, 0x3132333435363738L), m.queryId)
        assertEquals(1, m.hits.size)
        val hit = m.hits[0]
        assertEquals(Uuid(0x4142434445464748L, 0x5152535455565758L), hit.parcelId)
        assertEquals("Park", hit.name)
        assertEquals(true, hit.forSale)
        assertEquals(false, hit.auction)
        assertEquals(12.5f, hit.dwell)
        assertEquals(4, m.status)
    }

    @Test fun dirPlacesReplyWithNoQueryDataBlockIsDropped() {
        val body = WireWriter().uuid(agent).u8(0).toByteArray()
        assertTrue(Messages.parse(Msg.DirPlacesReply, body) is Incoming.Unhandled)
    }

    @Test fun dirEventsReplyParsesTemplateShape() {
        // Template order: AgentData{AgentID}, QueryData Single
        // { QueryID } — no count byte — QueryReplies { OwnerID,
        // Name, EventID, Date, UnixTime, EventFlags }, StatusData
        // Variable { Status }. EventID 0x80000001 proves the U32
        // widens unsigned: signed, it would read back negative.
        val body = WireWriter().uuid(agent).uuid(query).u8(2)
            .uuid(owner).str1("Live Music Night").u32(0x80000001L).str1("11/29 6:00 PM").u32(1760000000L).s32(1)
            .uuid(owner).str1("Old Event").u32(42L).str1("11/20 1:00 PM").u32(1759000000L).s32(0)
            .u8(1).s32(0)
            .toByteArray()
        val m = Messages.parse(Msg.DirEventsReply, body) as Incoming.EventsSearchResults
        assertEquals(query, m.queryId)
        assertEquals(0, m.status)
        assertEquals(2, m.hits.size)
        val a = m.hits[0]
        assertEquals(owner, a.ownerId); assertEquals("Live Music Night", a.name)
        assertEquals(2147483649L, a.eventId)
        assertEquals("11/29 6:00 PM", a.date)
        assertEquals(1760000000L, a.unixTime)
        assertEquals(1, a.flags) // DirEventFlags.MATURE
        val b = m.hits[1]
        assertEquals(42L, b.eventId); assertEquals(0, b.flags)
    }

    @Test fun dirEventsReplyWithNoHitsParsesEmpty() {
        // An events query nobody matches still answers: zero
        // QueryReplies blocks, and a FOUND_NONE status.
        val body = WireWriter().uuid(agent).uuid(query).u8(0).u8(1).s32(DirSearchStatus.FOUND_NONE).toByteArray()
        val m = Messages.parse(Msg.DirEventsReply, body) as Incoming.EventsSearchResults
        assertEquals(query, m.queryId)
        assertTrue(m.hits.isEmpty())
        assertEquals(DirSearchStatus.FOUND_NONE, m.status)
    }

    @Test fun dirRepliesWithoutStatusDataParseWithZeroStatus() {
        // A packet that ends after the replies (truncated StatusData)
        // still yields its hits with status 0.
        val places = WireWriter().uuid(agent).u8(1).uuid(query).u8(0).toByteArray()
        val pm = Messages.parse(Msg.DirPlacesReply, places) as Incoming.PlacesSearchResults
        assertEquals(0, pm.status)
        val events = WireWriter().uuid(agent).uuid(query).u8(0).toByteArray()
        val em = Messages.parse(Msg.DirEventsReply, events) as Incoming.EventsSearchResults
        assertEquals(0, em.status)
    }
}
