package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.ParcelFlags
import app.linkpoint.core.model.ParcelInfo
import app.linkpoint.core.money.LindeXUrls
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParcelTransactionsAndLindeXTest {
    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val group = Uuid(55L, 66L)
    private val owner = Uuid(77L, 88L)
    private val covenantId = Uuid(99L, 100L)

    @Test
    fun parcelBuyEncodesOfficialMessageTemplateLayout() {
        val out =
            Messages.parcelBuy(
                agentId = agent,
                sessionId = session,
                groupId = group,
                isGroupOwned = true,
                removeContribution = true,
                localId = 42,
                final = true,
                price = 2500,
                area = 512,
            )
        assertEquals(Msg.ParcelBuy, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(group, r.uuid())
        assertTrue(r.bool()) // IsGroupOwned
        assertTrue(r.bool()) // RemoveContribution
        assertEquals(42, r.s32()) // LocalID
        assertTrue(r.bool()) // Final
        assertEquals(2500, r.s32()) // Price
        assertEquals(512, r.s32()) // Area
        assertEquals(0, r.remaining)
    }

    @Test
    fun parcelBuyPassEncodesLow206PacketLayout() {
        val out = Messages.parcelBuyPass(agent, session, localId = 17)
        assertEquals(Msg.ParcelBuyPass, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(17, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test
    fun parcelDeedToGroupEncodesLow207PacketLayout() {
        val out = Messages.parcelDeedToGroup(agent, session, groupId = group, localId = 9)
        assertEquals(Msg.ParcelDeedToGroup, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(group, r.uuid())
        assertEquals(9, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test
    fun parcelReleaseEncodesLow212PacketLayout() {
        val out = Messages.parcelRelease(agent, session, localId = 13)
        assertEquals(Msg.ParcelRelease, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(13, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test
    fun estateCovenantRequestAndReplyRoundTrip() {
        val req = Messages.estateCovenantRequest(agent, session)
        assertEquals(Msg.EstateCovenantRequest, req.id)
        assertTrue(req.reliable)
        val reqReader = WireReader(req.body)
        assertEquals(agent, reqReader.uuid())
        assertEquals(session, reqReader.uuid())
        assertEquals(0, reqReader.remaining)

        val replyBody =
            WireWriter()
                .uuid(covenantId)
                .u32(1_735_689_600L)
                .str1("Mainland")
                .uuid(owner)
                .toByteArray()
        val decoded = Messages.parse(Msg.EstateCovenantReply, replyBody)
        assertEquals(
            Incoming.EstateCovenantReply(
                covenantId = covenantId,
                covenantTimestamp = 1_735_689_600L,
                estateName = "Mainland",
                estateOwnerId = owner,
            ),
            decoded,
        )
    }

    @Test
    fun parcelInfoParsesSaleAndPassFlagsCorrectly() {
        val passParcel =
            ParcelInfo(
                localId = 3,
                name = "Club Horizon",
                description = "Timed entry pass",
                areaSqm = 1024,
                ownerId = owner,
                maxPrims = 351,
                totalPrims = 120,
                musicUrl = "",
                mediaUrl = "",
                parcelFlags = ParcelFlags.FOR_SALE or ParcelFlags.USE_PASS_LIST,
                salePrice = 4500,
                authBuyerId = agent,
                passPrice = 50,
                passHours = 2.5f,
            )
        assertTrue(passParcel.isForSale)
        assertTrue(passParcel.usesPassList)
        assertTrue(passParcel.canBuyPass)
        assertEquals(4500, passParcel.salePrice)
        assertEquals(agent, passParcel.authBuyerId)
        assertEquals(50, passParcel.passPrice)
        assertEquals(2.5f, passParcel.passHours)

        val zeroPassPrice = passParcel.copy(passPrice = 0)
        assertTrue(zeroPassPrice.usesPassList)
        assertFalse(zeroPassPrice.canBuyPass)

        val noPassFlag = passParcel.copy(parcelFlags = ParcelFlags.FOR_SALE)
        assertFalse(noPassFlag.usesPassList)
        assertFalse(noPassFlag.canBuyPass)
    }

    @Test
    fun lindexUrlsResolveGridScopedPortalsAndRejectUnsafeUrls() {
        assertEquals(
            LindeXUrls.SECOND_LIFE_BUY_CURRENCY_URL,
            LindeXUrls.buyCurrencyUrl(gridLoginUrl = "https://login.agni.lindenlab.com/cgi-bin/login.cgi"),
        )
        assertEquals(
            LindeXUrls.SECOND_LIFE_TRANSACTION_HISTORY_URL,
            LindeXUrls.transactionHistoryUrl(gridLoginUrl = "https://login.aditi.lindenlab.com/cgi-bin/login.cgi"),
        )
        assertEquals(
            LindeXUrls.SECOND_LIFE_BUY_CURRENCY_URL,
            LindeXUrls.buyCurrencyUrl(gridKey = "agni"),
        )
        assertEquals(
            LindeXUrls.SECOND_LIFE_TRANSACTION_HISTORY_URL,
            LindeXUrls.transactionHistoryUrl(gridKey = "aditi"),
        )

        // OpenSim / custom grids must never fall back to secondlife.com
        assertNull(LindeXUrls.buyCurrencyUrl(gridLoginUrl = "https://login.osgrid.org/"))
        assertNull(LindeXUrls.transactionHistoryUrl(gridLoginUrl = "https://login.osgrid.org/", gridKey = "osgrid"))

        // Explicit HTTPS override is respected
        assertEquals(
            "https://grid.example.org/buy-currency",
            LindeXUrls.buyCurrencyUrl(
                gridLoginUrl = "https://login.osgrid.org/",
                configuredUrl = "https://grid.example.org/buy-currency",
            ),
        )
        assertEquals(
            "https://grid.example.org/account/history",
            LindeXUrls.transactionHistoryUrl(
                gridKey = "osgrid",
                configuredUrl = "https://grid.example.org/account/history",
            ),
        )

        // Reject insecure HTTP, embedded userinfo, or whitespace
        assertNull(LindeXUrls.buyCurrencyUrl(gridKey = "agni", configuredUrl = "http://secondlife.com/buy"))
        assertNull(LindeXUrls.buyCurrencyUrl(gridKey = "agni", configuredUrl = "https://user:pass@secondlife.com/buy"))
        assertNull(
            LindeXUrls.transactionHistoryUrl(gridKey = "agni", configuredUrl = "https://secondlife.com/my history"),
        )
    }
}
