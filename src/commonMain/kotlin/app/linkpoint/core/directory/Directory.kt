package app.linkpoint.core.directory

import app.linkpoint.base.Uuid
import app.linkpoint.core.names.PeopleHit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One hit of a places directory search (DirPlacesReply's QueryReplies
 * block, field for field). The reply carries no region or owner for a
 * hit: the parcel id is the identity, and anything further (location,
 * owner, description) is a separate parcel-info request the shell
 * makes when a hit is opened. [dwell] is the parcel's traffic figure,
 * the value places results sort by.
 */
data class PlaceHit(
    val parcelId: Uuid,
    val name: String,
    val forSale: Boolean,
    val auction: Boolean,
    val dwell: Float,
)

/**
 * One hit of an events directory search (DirEventsReply's
 * QueryReplies block, field for field). [date] is the grid's own
 * short date/time string for the event's start (the viewer displays
 * it verbatim); [unixTime] is the same start in seconds since the
 * epoch. [flags] is the event's maturity as a [DirEventFlags] value
 * — a single rating, not a bit set.
 */
data class EventHit(
    val ownerId: Uuid,
    val name: String,
    val eventId: Long,
    val date: String,
    val unixTime: Long,
    val flags: Int,
)

/**
 * One hit of a groups directory search (DirGroupsReply's QueryReplies block,
 * field for field): group id, group name, member count, and search order.
 */
data class GroupHit(
    val groupId: Uuid,
    val groupName: String,
    val members: Int,
    val searchOrder: Float,
)

/**
 * One hit of a classifieds directory search (DirClassifiedReply's QueryReplies
 * block, field for field): classified id, title, flags, timestamps, and price.
 */
data class ClassifiedHit(
    val classifiedId: Uuid,
    val name: String,
    val classifiedFlags: Int,
    val creationDate: Long,
    val expirationDate: Long,
    val priceForListing: Int,
)

/**
 * One hit of a land-for-sale directory search (DirLandReply's QueryReplies
 * block, field for field): parcel id, name, auction/for-sale flags, price, area.
 */
data class LandHit(
    val parcelId: Uuid,
    val name: String,
    val auction: Boolean,
    val forSale: Boolean,
    val salePrice: Int,
    val actualArea: Int,
)

/** Classified ad categories matching SL DirClassifiedQuery Category U32. */
object ClassifiedCategory {
    const val ANY = 0
    const val SHOPPING = 1
    const val LAND_RENTAL = 2
    const val PROPERTY_RENTAL = 3
    const val SPECIAL_ATTRACTION = 4
    const val NEW_PRODUCTS = 5
    const val EMPLOYMENT = 6
    const val WANTED = 7
    const val SERVICE = 8
    const val PERSONAL = 9
}

/** Classified query flags matching llclassifiedflags.h CLASSIFIED_QUERY_*. */
object ClassifiedQueryFlags {
    const val FILTER_MATURE = 1 shl 1
    const val INC_PG = 1 shl 2
    const val INC_MATURE = 1 shl 3
    const val AUTO_RENEW = 1 shl 5
    const val INC_ADULT = 1 shl 6
    const val INCLUDE_ALL_MATURITIES = INC_PG or INC_MATURE or INC_ADULT
}

/** Land sale search types matching llqueryflags.h ST_*. */
object LandSearchType {
    const val AUCTION = 1 shl 1
    const val NEWBIE = 1 shl 2
    const val MAINLAND = 1 shl 3
    const val ESTATE = 1 shl 4
    const val ALL = -1
}

/**
 * Full parcel metadata returned by ParcelInfoReply (Low 55) for directory
 * inspector resolution and teleportation.
 */
data class DirectoryParcelInfo(
    val parcelId: Uuid,
    val ownerId: Uuid,
    val name: String,
    val desc: String,
    val actualArea: Int,
    val billableArea: Int,
    val flags: Int,
    val globalX: Float,
    val globalY: Float,
    val globalZ: Float,
    val simName: String,
    val snapshotId: Uuid,
    val dwell: Float,
    val salePrice: Int = 0,
    val auctionId: Int = 0,
)

/**
 * Full event metadata returned by EventInfoReply (Low 180) for directory
 * inspector resolution and teleportation.
 */
data class DirectoryEventInfo(
    val eventId: Long,
    val creator: String,
    val name: String,
    val category: String,
    val desc: String,
    val date: String,
    val dateUtc: Long,
    val duration: Int,
    val cover: Int,
    val amount: Int,
    val simName: String,
    val globalX: Double,
    val globalY: Double,
    val globalZ: Double,
    val eventFlags: Int,
)

/** An event's maturity rating (DirEventsReply's EventFlags): the official viewer's EVENT_FLAG_* / LibreMetaverse's EventFlags. */
object DirEventFlags {
    const val PG = 0
    const val MATURE = 1
    const val ADULT = 2
}

/**
 * The parcel categories a places query can be restricted to
 * (DirPlacesQuery's Category S8): LLParcel's categories as
 * LibreMetaverse's ParcelCategory carries them. [ANY] is the
 * query-only value the viewer's places panel defaults to.
 */
object ParcelCategory {
    const val NONE = 0
    const val LINDEN = 1
    const val ADULT = 2
    const val ARTS = 3
    const val BUSINESS = 4
    const val EDUCATIONAL = 5
    const val GAMING = 6
    const val HANGOUT = 7
    const val NEWCOMER = 8
    const val PARK = 9
    const val RESIDENTIAL = 10
    const val SHOPPING = 11
    const val STAGE = 12
    const val OTHER = 13

    /** Query-only: parcels of every category. */
    const val ANY = -1
}

/**
 * The event categories an events query can be restricted to, packed
 * into the query text (LibreMetaverse's EventCategories; the ids are
 * the grid's event_category table, which the viewer's category combo
 * mirrors).
 */
object EventCategory {
    const val ALL = 0
    const val DISCUSSION = 18
    const val SPORTS = 19
    const val LIVE_MUSIC = 20
    const val COMMERCIAL = 22
    const val NIGHTLIFE = 23
    const val GAMES = 24
    const val PAGEANTS = 25
    const val EDUCATION = 26
    const val ARTS = 27
    const val CHARITY = 28
    const val MISCELLANEOUS = 29
}

/**
 * The Status bits a places or events reply can carry (the official
 * viewer's llqueryflags.h STATUS_SEARCH_*): the dataserver's notes
 * about the query itself, beside the hits. The two families share
 * the first four bits; the rest are family-specific and named so.
 * The viewer surfaces only [BANNED_WORD] (a "search word banned"
 * notice); the core carries the raw value and leaves presentation
 * to shells.
 */
object DirSearchStatus {
    const val BANNED_WORD = 1
    const val SHORT_STRING = 2
    const val FOUND_NONE = 4
    const val SEARCH_DISABLED = 8

    /** Places only: the estate part of the query came back empty. */
    const val PLACES_ESTATE_EMPTY = 16

    /** Events only: the query carried no recognisable day offset. */
    const val EVENTS_NO_DATE_OFFSET = 16

    /** Events only: the query carried no category. */
    const val EVENTS_NO_CATEGORY = 32

    /** Events only: the query text was empty where one was required. */
    const val EVENTS_NO_QUERY = 64
}

/**
 * One completed page of a directory search: the hits exactly as the
 * dataserver sent them (up to [DirectoryStore.PAGE_SIZE] + 1 — see
 * [hasMore]), the [status] the reply carried (0 for people replies,
 * which have no StatusData block), and the [queryStart] the page was
 * asked at, so a shell pages forward with `queryStart + PAGE_SIZE`.
 */
data class DirectoryPage<T>(
    val queryId: Uuid,
    val queryStart: Int,
    val hits: List<T>,
    val status: Int,
) {
    /**
     * True when the dataserver sent one hit past a full page — the
     * protocol's more-pages signal (the viewer's showNextButton
     * treats the (page + 1)-th row exactly this way, and OpenSim
     * slices its answers to at most 101 rows for it).
     */
    val hasMore: Boolean get() = hits.size > DirectoryStore.PAGE_SIZE
}

/**
 * The session's directory-search results (design §14 U-25): the
 * latest completed page per search kind, published by
 * [app.linkpoint.core.ViewerSession.searchPeople] /
 * `searchPlaces` / `searchEvents` as their answers land. It exists
 * beside [app.linkpoint.core.names.NameStore], not inside it: the
 * name store is an identity cache fed by many sources, while this
 * store is the search surface — one query, one page, replaced whole
 * by the next search of the same kind. People pages are published
 * here too so a shell renders every kind from one surface; the
 * people query machinery itself stays U-17's (the session's
 * query-id waits), and people hits keep seeding the name cache as
 * they always have.
 *
 * There is no capability form of directory search: the only
 * search-named capabilities are SearchStatRequest /
 * SearchStatTracking, which report result clicks for the web
 * search — they answer nothing. The DirFind UDP family is the only
 * query mechanism the protocol has (the modern viewer's remaining
 * search surface is a web page, not a protocol path), and of the
 * replies only DirLandReply has an event-queue form at all.
 */
class DirectoryStore {
    private val _peoplePage = MutableStateFlow<DirectoryPage<PeopleHit>?>(null)
    val peoplePage: StateFlow<DirectoryPage<PeopleHit>?> = _peoplePage

    private val _placesPage = MutableStateFlow<DirectoryPage<PlaceHit>?>(null)
    val placesPage: StateFlow<DirectoryPage<PlaceHit>?> = _placesPage

    private val _eventsPage = MutableStateFlow<DirectoryPage<EventHit>?>(null)
    val eventsPage: StateFlow<DirectoryPage<EventHit>?> = _eventsPage

    private val _groupsPage = MutableStateFlow<DirectoryPage<GroupHit>?>(null)
    val groupsPage: StateFlow<DirectoryPage<GroupHit>?> = _groupsPage

    private val _classifiedsPage = MutableStateFlow<DirectoryPage<ClassifiedHit>?>(null)
    val classifiedsPage: StateFlow<DirectoryPage<ClassifiedHit>?> = _classifiedsPage

    private val _landPage = MutableStateFlow<DirectoryPage<LandHit>?>(null)
    val landPage: StateFlow<DirectoryPage<LandHit>?> = _landPage

    fun recordPeople(page: DirectoryPage<PeopleHit>) {
        _peoplePage.value = page
    }

    fun recordPlaces(page: DirectoryPage<PlaceHit>) {
        _placesPage.value = page
    }

    fun recordEvents(page: DirectoryPage<EventHit>) {
        _eventsPage.value = page
    }

    fun recordGroups(page: DirectoryPage<GroupHit>) {
        _groupsPage.value = page
    }

    fun recordClassifieds(page: DirectoryPage<ClassifiedHit>) {
        _classifiedsPage.value = page
    }

    fun recordLand(page: DirectoryPage<LandHit>) {
        _landPage.value = page
    }

    fun clear() {
        _peoplePage.value = null
        _placesPage.value = null
        _eventsPage.value = null
        _groupsPage.value = null
        _classifiedsPage.value = null
        _landPage.value = null
    }

    companion object {
        /** Hits in a full page; a reply may carry one more as the more-pages signal. */
        const val PAGE_SIZE = 100
    }
}
