@file:Suppress("ktlint:standard:max-line-length", "LargeClass", "LongMethod")

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.i18n.StringsTable
import app.linkpoint.core.im.ScriptPermission
import app.linkpoint.core.im.toRawBytes
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.GroupNoticeAttachment
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-24 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): offers of every kind arrive, land in
 * `ViewerSession.offers`, and are answered with the exact reply each
 * reference implementation sends — inventory accept/decline,
 * group-invitation accept/decline (IM and offline-capability
 * forms), script dialog replies, script permission grant/denial,
 * the lure decline, and the group-notice attachment answer.
 */
class OfferSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val root = Uuid(1000L, 1L)
    private val textures = Uuid(1000L, 2L)
    private val notecards = Uuid(1000L, 3L)
    private val offerer = Uuid(2000L, 1L)
    private val group = Uuid(3000L, 1L)
    private val item = Uuid(4000L, 1L)
    private val task = Uuid(5000L, 1L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)

        override fun connect(
            host: String,
            port: Int,
        ) = Unit

        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }

        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next =
                queue.poll() ?: run {
                    Thread.sleep(2)
                    return null
                }
            next.copyInto(buffer, endIndex = minOf(next.size, buffer.size))
            return ReceivedDatagram(minOf(next.size, buffer.size), remoteHost, remotePort)
        }

        override fun close() {
            closed = true
        }
    }

    private fun await(
        what: String,
        cond: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(
        seq: Int,
        id: Int,
        body: ByteArray,
    ) = PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private val callingCards = Uuid(1000L, 4L)

    private fun skeleton() =
        listOf(
            InventoryFolder(root, null, "My Inventory", 8, 1),
            InventoryFolder(textures, root, "Textures", 0, 1),
            InventoryFolder(notecards, root, "Notecards", 6, 1),
            InventoryFolder(callingCards, root, "Calling Cards", 2, 1),
        )

    private fun emptyFetchXml(): ByteArray = Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray()

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
        extraCaps: Map<String, Any?> =
            mapOf(
                "AcceptFriendship" to "http://test/accept-friend",
                "DeclineFriendship" to "http://test/decline-friend",
            ),
        capHandler: ((String, String) -> HttpResponse)? = null,
    ): Pair<ViewerSession, FakeHttp> {
        val caps =
            mapOf<String, Any?>(
                "FetchInventoryDescendents2" to "http://test/fetch",
                "AcceptGroupInvite" to "http://test/accept-group",
                "DeclineGroupInvite" to "http://test/decline-group",
            ) + extraCaps
        val http =
            FakeHttp { url, body ->
                when (url) {
                    "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                    "http://test/fetch" -> HttpResponse(200, emptyFetchXml())
                    "http://test/accept-group", "http://test/decline-group",
                    "http://test/accept-friend", "http://test/decline-friend",
                    ->
                        capHandler?.invoke(url, body)
                            ?: HttpResponse(200, Llsd.toXml(mapOf("success" to true)).encodeToByteArray())
                    else -> HttpResponse(200, ByteArray(0))
                }
            }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit }) to http
    }

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        socket.enqueue(
            packet(
                1,
                Msg.AgentMovementComplete,
                WireWriter()
                    .uuid(agent)
                    .uuid(sessionId)
                    .vec3(128f, 128f, 30f)
                    .vec3(0f, 1f, 0f)
                    .u64(0L)
                    .toByteArray(),
            ),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = "http://test/seed",
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = root.toString(),
                mfaHash = null,
                raw = emptyMap(),
                inventorySkeleton = skeleton(),
            ),
        )
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    /** An inbound ImprovedInstantMessage body in the parse layout. */
    private fun imBody(
        from: Uuid,
        dialog: Int,
        transaction: Uuid,
        name: String,
        text: String,
        bucket: ByteArray = ByteArray(0),
        offline: Int = 0,
        fromGroup: Boolean = false,
    ): ByteArray =
        WireWriter()
            .uuid(from)
            .uuid(sessionId)
            .bool(fromGroup)
            .uuid(agent)
            .u32(0)
            .uuid(Uuid.ZERO)
            .vec3(0f, 0f, 0f)
            .u8(offline)
            .u8(dialog)
            .uuid(transaction)
            .u32(0)
            .str1(name)
            .str2(text)
            .bin2(bucket)
            .toByteArray()

    private data class SentIm(
        val toAgent: Uuid,
        val dialog: Int,
        val transaction: Uuid,
        val fromName: String,
        val text: String,
        val bucket: ByteArray,
    )

    /** Every ImprovedInstantMessage the session has sent, decoded. */
    private fun sentIms(socket: ScriptedSocket): List<SentIm> =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == Msg.ImprovedInstantMessage }.map { p ->
            val r = WireReader(p.body)
            r.uuid()
            r.uuid()
            r.bool()
            val to = r.uuid()
            r.u32()
            r.uuid()
            r.vec3()
            r.u8()
            val dialog = r.u8()
            val transaction = r.uuid()
            r.u32()
            val fromName = r.str1()
            val text = r.str2()
            val bucket = r.bin2()
            SentIm(to, dialog, transaction, fromName, text, bucket)
        }

    private fun sentPackets(
        socket: ScriptedSocket,
        id: Int,
    ) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    // ---- inventory offers -------------------------------------------------

    @Test fun agentInventoryOfferAcceptFilesIntoTypeFolderAndDeclineIsEmpty() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, http) = newSession(scope, socket)
            connect(session, socket)
            val transaction = Uuid(6000L, 1L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 4, transaction, "Giver Resident", "a texture", byteArrayOf(0) + item.toRawBytes()),
                ),
            )
            await("inventory offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .size == 1
            }
            val offer =
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .single()
            assertEquals(item, offer.objectId)
            assertEquals(0, offer.assetType)
            assertFalse(offer.fromTask)

            session.acceptOffer(offer)
            await("accept reply sent") { sentIms(socket).isNotEmpty() }
            val accept = sentIms(socket).single()
            assertEquals(offerer, accept.toAgent)
            assertEquals(5, accept.dialog)
            assertEquals(transaction, accept.transaction)
            assertTrue("accept bucket is the Textures folder id", accept.bucket.contentEquals(textures.toRawBytes()))
            // Accepting fetched the destination folder so the item joins the model.
            await("destination folder fetched") {
                http.requests.any {
                    it.first == "http://test/fetch" &&
                        it.second.contains(textures.toString())
                }
            }
            assertTrue(session.offers.value.isEmpty())

            val transaction2 = Uuid(6000L, 2L)
            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 4, transaction2, "Giver Resident", "another", byteArrayOf(0) + item.toRawBytes()),
                ),
            )
            await("second offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .size == 1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .single(),
            )
            await("decline reply sent") { sentIms(socket).size == 2 }
            val decline = sentIms(socket)[1]
            assertEquals(6, decline.dialog)
            assertEquals(transaction2, decline.transaction)
            assertEquals(0, decline.bucket.size)
            scope.cancel()
        }

    @Test fun taskInventoryOfferUsesTaskDialogs() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val transaction = Uuid(6000L, 3L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(task, 9, transaction, "Vendor Object", "a notecard", byteArrayOf(6)),
                ),
            )
            await("task offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .size == 1
            }
            val offer =
                session.offers.value
                    .filterIsInstance<PendingOffer.Inventory>()
                    .single()
            assertTrue(offer.fromTask)
            assertEquals(null, offer.objectId)

            session.acceptOffer(offer)
            await("accept reply sent") { sentIms(socket).isNotEmpty() }
            val accept = sentIms(socket).single()
            assertEquals(10, accept.dialog)
            assertEquals(task, accept.toAgent)
            assertTrue("accept bucket is the Notecards folder id", accept.bucket.contentEquals(notecards.toRawBytes()))
            scope.cancel()
        }

    @Test fun malformedAgentOfferIsDroppedWhole() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 4, Uuid(6000L, 4L), "Giver Resident", "broken", byteArrayOf(1, 2, 3)),
                ),
            )
            // Give the dispatch a beat, then assert nothing surfaced.
            Thread.sleep(300)
            assertTrue(session.offers.value.isEmpty())
            assertTrue(session.chat.value.none { it.text.contains("offered you an item") })
            scope.cancel()
        }

    // ---- group invitations --------------------------------------------------

    @Test fun groupInviteOnlineAnswersByIm() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val transaction = Uuid(6000L, 5L)
            val role = Uuid(6000L, 6L)
            val bucket = byteArrayOf(0, 0, 0, 50) + role.toRawBytes()

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(group, 3, transaction, "inviter.resident", "Join us", bucket, fromGroup = true),
                ),
            )
            await("group invite surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .size == 1
            }
            val invite =
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .single()
            assertEquals(50, invite.fee)
            assertEquals(role, invite.roleId)
            assertEquals(transaction, invite.transactionId)
            assertFalse(invite.offline)

            session.acceptOffer(invite)
            await("accept reply sent") { sentIms(socket).isNotEmpty() }
            val accept = sentIms(socket).single()
            assertEquals(group, accept.toAgent)
            assertEquals(35, accept.dialog)
            assertEquals(transaction, accept.transaction)
            // The viewer's literal placeholder name and text.
            assertEquals("name", accept.fromName)
            assertEquals("message", accept.text)

            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(group, 3, transaction, "inviter.resident", "Join us", bucket, fromGroup = true),
                ),
            )
            await("second invite surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .size == 1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .single(),
            )
            await("decline reply sent") { sentIms(socket).size == 2 }
            assertEquals(36, sentIms(socket)[1].dialog)
            scope.cancel()
        }

    @Test fun groupInviteOfflineAnswersByCapability() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, http) = newSession(scope, socket)
            connect(session, socket)
            val bucket = byteArrayOf(0, 0, 0, 0) + Uuid(6000L, 7L).toRawBytes()

            // Stored while offline: no transaction id, the Offline byte set.
            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(group, 3, Uuid.ZERO, "inviter.resident", "Join us", bucket, offline = 1, fromGroup = true),
                ),
            )
            await("offline invite surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .size == 1
            }
            val invite =
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .single()
            assertEquals(null, invite.transactionId)
            assertTrue(invite.offline)

            session.acceptOffer(invite)
            await("accept cap posted") { http.requests.any { it.first == "http://test/accept-group" } }
            val posted = http.requests.first { it.first == "http://test/accept-group" }
            assertTrue("cap body names the group", posted.second.contains(group.toString()))
            assertTrue("no IM answer for an offline invite", sentIms(socket).isEmpty())

            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(group, 3, Uuid.ZERO, "inviter.resident", "Join us", bucket, offline = 1, fromGroup = true),
                ),
            )
            await("second offline invite surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .size ==
                    1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.GroupInvite>()
                    .single(),
            )
            await("decline cap posted") { http.requests.any { it.first == "http://test/decline-group" } }
            scope.cancel()
        }

    // ---- friendship offers ---------------------------------------------------

    @Test fun friendOfferOnlineAnswersByUdp() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, http) = newSession(scope, socket)
            connect(session, socket)
            val txAccept = Uuid(6100L, 1L)
            val txDecline = Uuid(6100L, 2L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 38, txAccept, "Online Friend", "Be my friend?"),
                ),
            )
            await("online friend offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .size == 1
            }
            val first =
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .single()
            assertEquals(txAccept, first.id)
            assertEquals(txAccept, first.transactionId)
            assertFalse(first.offline)

            session.acceptOffer(first)
            await("UDP AcceptFriendship sent") { sentPackets(socket, Msg.AcceptFriendship).size == 1 }
            val acceptReader = WireReader(sentPackets(socket, Msg.AcceptFriendship).single().body)
            assertEquals(agent, acceptReader.uuid())
            assertEquals(sessionId, acceptReader.uuid())
            assertEquals(txAccept, acceptReader.uuid())
            assertTrue(session.offers.value.isEmpty())
            assertTrue(http.requests.none { it.first == "http://test/accept-friend" })

            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 38, txDecline, "Online Friend", "Be my friend?"),
                ),
            )
            await("second online friend offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .size == 1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .single(),
            )
            await("UDP DeclineFriendship sent") { sentPackets(socket, Msg.DeclineFriendship).size == 1 }
            val declineReader = WireReader(sentPackets(socket, Msg.DeclineFriendship).single().body)
            assertEquals(agent, declineReader.uuid())
            assertEquals(sessionId, declineReader.uuid())
            assertEquals(txDecline, declineReader.uuid())
            assertTrue(http.requests.none { it.first == "http://test/decline-friend" })
            scope.cancel()
        }

    @Test fun multipleOfflineFriendOffersAnswerByCapabilityAndStayIsolated() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, http) = newSession(scope, socket)
            connect(session, socket)
            val senderOne = Uuid(6200L, 1L)
            val senderTwo = Uuid(6200L, 2L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(senderOne, 38, Uuid.ZERO, "Alice Offline", "Add me", offline = 1),
                ),
            )
            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(senderTwo, 38, Uuid.ZERO, "Bob Offline", "Add me too", offline = 1),
                ),
            )
            await("both offline friend offers surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .size == 2
            }
            val offers = session.offers.value.filterIsInstance<PendingOffer.Friend>()
            val alice = offers.first { it.fromId == senderOne }
            val bob = offers.first { it.fromId == senderTwo }
            assertEquals(senderOne, alice.id)
            assertEquals(senderTwo, bob.id)
            assertEquals(null, alice.transactionId)
            assertEquals(null, bob.transactionId)
            assertTrue(alice.offline)
            assertTrue(bob.offline)

            // Accepting Alice calls AcceptFriendship cap with her agent ID and calling cards folder,
            // sends no UDP packet, and leaves Bob's offline offer intact.
            session.acceptOffer(alice)
            await("accept-friend cap posted") { http.requests.any { it.first == "http://test/accept-friend" } }
            val acceptReq = http.requests.first { it.first == "http://test/accept-friend" }
            assertTrue("accept body names sender", acceptReq.second.contains(senderOne.toString()))
            assertTrue("accept body names calling cards folder", acceptReq.second.contains(callingCards.toString()))
            assertTrue("no UDP AcceptFriendship for offline offer", sentPackets(socket, Msg.AcceptFriendship).isEmpty())
            assertEquals(listOf(bob), session.offers.value.filterIsInstance<PendingOffer.Friend>())

            // Declining Bob calls DeclineFriendship cap with his agent ID and sends no UDP packet.
            session.declineOffer(bob)
            await("decline-friend cap posted") { http.requests.any { it.first == "http://test/decline-friend" } }
            val declineReq = http.requests.first { it.first == "http://test/decline-friend" }
            assertTrue("decline body names sender", declineReq.second.contains(senderTwo.toString()))
            assertTrue(
                "no UDP DeclineFriendship for offline offer",
                sentPackets(socket, Msg.DeclineFriendship).isEmpty(),
            )
            assertTrue(
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .isEmpty(),
            )
            scope.cancel()
        }

    @Test fun offlineFriendOfferMissingCapabilityEmitsErrorNotice() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) =
                newSession(
                    scope,
                    socket,
                    extraCaps = mapOf("AcceptFriendship" to "http://test/accept-friend"),
                )
            val notices = CopyOnWriteArrayList<ViewerNotice>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.notices.collect { notices += it } }
            connect(session, socket)
            val senderOne = Uuid(6300L, 1L)
            val senderTwo = Uuid(6300L, 2L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(senderOne, 38, Uuid.ZERO, "NoCap One", "Hi", offline = 1),
                ),
            )
            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(senderTwo, 38, Uuid.ZERO, "NoCap Two", "Hi", offline = 1),
                ),
            )
            await("two offline offers surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .size == 2
            }
            val first =
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .first { it.fromId == senderOne }
            session.declineOffer(first)

            await("no-cap notice emitted") { notices.filterIsInstance<ViewerNotice.Error>().isNotEmpty() }
            assertEquals(
                StringsTable.text(StringKeys.FRIEND_OFFER_NO_CAP, "en"),
                notices.filterIsInstance<ViewerNotice.Error>().first().text,
            )
            assertTrue(sentPackets(socket, Msg.DeclineFriendship).isEmpty())
            assertEquals(
                listOf(senderTwo),
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .map { it.fromId },
            )
            scope.cancel()
        }

    @Test fun offlineFriendOfferRefusedOrFailedEmitsErrorNotice() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) =
                newSession(scope, socket) { url, _ ->
                    when (url) {
                        "http://test/accept-friend" ->
                            HttpResponse(200, Llsd.toXml(mapOf("success" to false)).encodeToByteArray())
                        "http://test/decline-friend" -> error("network down")
                        else -> HttpResponse(200, ByteArray(0))
                    }
                }
            val notices = CopyOnWriteArrayList<ViewerNotice>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.notices.collect { notices += it } }
            connect(session, socket)
            val senderOne = Uuid(6300L, 3L)
            val senderTwo = Uuid(6300L, 4L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(senderOne, 38, Uuid.ZERO, "Refused", "Hi", offline = 1),
                ),
            )
            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(senderTwo, 38, Uuid.ZERO, "Failed", "Hi", offline = 1),
                ),
            )
            await("two offline offers surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .size == 2
            }
            val first =
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .first { it.fromId == senderOne }
            val second =
                session.offers.value
                    .filterIsInstance<PendingOffer.Friend>()
                    .first { it.fromId == senderTwo }

            session.acceptOffer(first)
            await("refused notice emitted") { notices.filterIsInstance<ViewerNotice.Error>().size == 1 }
            assertEquals(
                StringsTable.text(StringKeys.FRIEND_OFFER_REFUSED, "en", mapOf("status" to "200")),
                notices.filterIsInstance<ViewerNotice.Error>()[0].text,
            )

            session.declineOffer(second)
            await("failed notice emitted") { notices.filterIsInstance<ViewerNotice.Error>().size == 2 }
            assertEquals(
                StringsTable.text(StringKeys.FRIEND_OFFER_FAILED, "en", mapOf("reason" to "network down")),
                notices.filterIsInstance<ViewerNotice.Error>()[1].text,
            )
            scope.cancel()
        }

    // ---- script dialogs and questions -----------------------------------------

    @Test fun scriptDialogAnswersWithChosenButtonAndDismissalIsSilent() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val objectId = Uuid(7000L, 1L)
            val owner = Uuid(7000L, 2L)

            val body =
                WireWriter()
                    .uuid(objectId)
                    .str1("Script")
                    .str1("Owner")
                    .str1("Door")
                    .str2("Open?")
                    .s32(-4242)
                    .uuid(Uuid.ZERO)
                    .u8(2)
                    .str1("Yes")
                    .str1("No")
                    .u8(1)
                    .uuid(owner)
                    .toByteArray()
            socket.enqueue(packet(2, Msg.ScriptDialog, body))
            await("script dialog surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptDialog>()
                    .size == 1
            }
            val dialog =
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptDialog>()
                    .single()
            assertEquals(listOf("Yes", "No"), dialog.buttons)
            assertEquals(owner, dialog.ownerId)

            session.respondToScriptDialog(dialog, 1)
            await("dialog reply sent") { sentPackets(socket, Msg.ScriptDialogReply).isNotEmpty() }
            val r = WireReader(sentPackets(socket, Msg.ScriptDialogReply).single().body)
            r.uuid()
            r.uuid()
            assertEquals(objectId, r.uuid())
            assertEquals(-4242, r.s32())
            assertEquals(1, r.s32())
            assertEquals("No", r.str1())
            assertTrue(session.offers.value.isEmpty())

            socket.enqueue(packet(3, Msg.ScriptDialog, body))
            await("second dialog surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptDialog>()
                    .size == 1
            }
            val repliesBefore = sentPackets(socket, Msg.ScriptDialogReply).size
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptDialog>()
                    .single(),
            )
            Thread.sleep(200)
            assertEquals(
                "dismissing a dialog sends no reply",
                repliesBefore,
                sentPackets(socket, Msg.ScriptDialogReply).size,
            )
            assertTrue(session.offers.value.isEmpty())
            scope.cancel()
        }

    @Test fun scriptQuestionGrantSendsRequestedAndDenySendsNone() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val questions = ScriptPermission.TRIGGER_ANIMATION or ScriptPermission.TELEPORT

            fun questionPacket(seq: Int) =
                packet(
                    seq,
                    Msg.ScriptQuestion,
                    WireWriter()
                        .uuid(
                            task,
                        ).uuid(item)
                        .str1("Elevator")
                        .str1("Some Owner")
                        .s32(questions)
                        .uuid(Uuid.ZERO)
                        .toByteArray(),
                )

            socket.enqueue(questionPacket(2))
            await("script question surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptPermissions>()
                    .size ==
                    1
            }
            session.acceptOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptPermissions>()
                    .single(),
            )
            await("answer sent") { sentPackets(socket, Msg.ScriptAnswerYes).isNotEmpty() }
            var r = WireReader(sentPackets(socket, Msg.ScriptAnswerYes).single().body)
            r.uuid()
            r.uuid()
            assertEquals(task, r.uuid())
            assertEquals(item, r.uuid())
            assertEquals(questions, r.s32())

            socket.enqueue(questionPacket(3))
            await("second question surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptPermissions>()
                    .size ==
                    1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.ScriptPermissions>()
                    .single(),
            )
            await("denial sent") { sentPackets(socket, Msg.ScriptAnswerYes).size == 2 }
            r = WireReader(sentPackets(socket, Msg.ScriptAnswerYes)[1].body)
            r.uuid()
            r.uuid()
            r.uuid()
            r.uuid()
            assertEquals(0, r.s32())
            scope.cancel()
        }

    // ---- load-URL offers --------------------------------------------------------

    @Test fun loadUrlOffersSurfaceAndDismissWithoutWireTraffic() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val objectId = Uuid(8000L, 1L)

            val body =
                WireWriter()
                    .str1("Sign")
                    .uuid(objectId)
                    .uuid(offerer)
                    .bool(false)
                    .str1("Visit us")
                    .str1("https://example.com")
                    .toByteArray()
            socket.enqueue(packet(2, Msg.LoadURL, body))
            await("load-url offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .size == 1
            }
            val offer =
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .single()
            assertEquals("https://example.com", offer.url)
            assertEquals(objectId, offer.objectId)

            val imsBefore = sentIms(socket).size
            session.acceptOffer(offer)
            Thread.sleep(200)
            assertEquals("accepting a load-url offer sends no IM", imsBefore, sentIms(socket).size)
            assertTrue(session.offers.value.isEmpty())

            // The system form: IM dialog 28, URL NUL-terminated in the bucket.
            socket.enqueue(
                packet(
                    3,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        28,
                        Uuid(8000L, 2L),
                        "System",
                        "A page",
                        "https://example.org\u0000".encodeToByteArray(),
                    ),
                ),
            )
            await("goto-url offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .size == 1
            }
            assertEquals(
                "https://example.org",
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .single()
                    .url,
            )
            scope.cancel()
        }

    @Test fun invalidLoadUrlAndImDialog28OffersAreRejected() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val objectId = Uuid(8000L, 10L)

            fun loadUrlPacket(
                seq: Int,
                url: String,
            ) = packet(
                seq,
                Msg.LoadURL,
                WireWriter()
                    .str1("Sign")
                    .uuid(objectId)
                    .uuid(offerer)
                    .bool(false)
                    .str1("Visit")
                    .str1(url)
                    .toByteArray(),
            )

            val benignControlUrl = "http://example.com/control"
            val inertLoadUrl = "file:///tmp/inert-loadurl-marker"
            val inertIm28Url = "unsafe-scheme://inert-im28-marker"
            val sentinelUrl = "https://example.com/sentinel"

            socket.enqueue(loadUrlPacket(2, benignControlUrl))
            socket.enqueue(loadUrlPacket(3, inertLoadUrl))
            socket.enqueue(loadUrlPacket(4, "javascript:alert(1)"))
            socket.enqueue(loadUrlPacket(5, "https://user:pass@example.com/creds"))
            socket.enqueue(loadUrlPacket(6, "https://example.com/ctrl\nline"))
            socket.enqueue(loadUrlPacket(7, "example.com/schemeless"))
            socket.enqueue(
                packet(
                    8,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        28,
                        Uuid(8000L, 11L),
                        "System",
                        "Bad IM 28 scheme",
                        "$inertIm28Url\u0000".encodeToByteArray(),
                    ),
                ),
            )
            socket.enqueue(
                packet(
                    9,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        28,
                        Uuid(8000L, 12L),
                        "System",
                        "Bad IM 28 creds",
                        "https://u:p@example.org\u0000".encodeToByteArray(),
                    ),
                ),
            )
            socket.enqueue(
                packet(
                    10,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        28,
                        Uuid(8000L, 13L),
                        "System",
                        "Bad IM 28 embedded nul",
                        "https://example.org/\u0000x\u0000".encodeToByteArray(),
                    ),
                ),
            )
            socket.enqueue(
                packet(
                    11,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        28,
                        Uuid(8000L, 14L),
                        "System",
                        "Valid IM 28",
                        "HTTPS://example.org/valid".encodeToByteArray(),
                    ),
                ),
            )
            socket.enqueue(loadUrlPacket(12, sentinelUrl))

            await("sentinel load-url offer surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .any { it.url == sentinelUrl }
            }

            val surfacedUrls =
                session.offers.value
                    .filterIsInstance<PendingOffer.LoadUrl>()
                    .map { it.url }
            assertEquals(listOf(benignControlUrl, "HTTPS://example.org/valid", sentinelUrl), surfacedUrls)
            assertFalse(surfacedUrls.contains(inertLoadUrl))
            assertFalse(surfacedUrls.contains(inertIm28Url))
            assertTrue(session.chat.value.none { it.text.contains("Bad IM 28") })
            assertTrue(session.chat.value.any { it.text.contains("Valid IM 28") })
            scope.cancel()
        }

    // ---- the lure decline and the notice attachment -------------------------------

    @Test fun lureDeclineSendsDenyTeleport() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val lureId = Uuid(9000L, 1L)

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(offerer, 22, lureId, "Friend Resident", "join me", ByteArray(0)),
                ),
            )
            await("lure surfaced") {
                session.offers.value
                    .filterIsInstance<PendingOffer.Lure>()
                    .size == 1
            }
            session.declineOffer(
                session.offers.value
                    .filterIsInstance<PendingOffer.Lure>()
                    .single(),
            )
            await("decline sent") { sentIms(socket).isNotEmpty() }
            val decline = sentIms(socket).single()
            assertEquals(24, decline.dialog)
            assertEquals(offerer, decline.toAgent)
            assertEquals(lureId, decline.transaction)
            scope.cancel()
        }

    @Test fun groupNoticeAttachmentAnswersLikeAnOffer() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            val notice =
                GroupNotice(
                    Uuid(9000L, 2L),
                    group,
                    "Member Resident",
                    "Gift",
                    "A texture for you",
                    0,
                    GroupNoticeAttachment(0, "Gift Texture"),
                )

            session.respondToGroupNoticeAttachment(notice, accept = true)
            await("accept sent") { sentIms(socket).isNotEmpty() }
            val accept = sentIms(socket).single()
            assertEquals(33, accept.dialog)
            assertEquals(group, accept.toAgent)
            assertEquals(notice.id, accept.transaction)
            assertTrue(accept.bucket.contentEquals(textures.toRawBytes()))

            session.respondToGroupNoticeAttachment(notice, accept = false)
            await("decline sent") { sentIms(socket).size == 2 }
            val decline = sentIms(socket)[1]
            assertEquals(34, decline.dialog)
            assertEquals(0, decline.bucket.size)
            scope.cancel()
        }

    // ---- mute gating --------------------------------------------------------------

    @Test fun mutedSendersOffersStayHidden() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val (session, _) = newSession(scope, socket)
            connect(session, socket)
            session.muteStore.replaceAll(
                listOf(
                    MuteEntry(MuteType.RESIDENT, offerer, "Giver Resident", 0),
                    MuteEntry(MuteType.OBJECT, task, "Elevator", 0),
                ),
            )

            socket.enqueue(
                packet(
                    2,
                    Msg.ImprovedInstantMessage,
                    imBody(
                        offerer,
                        4,
                        Uuid(6000L, 9L),
                        "Giver Resident",
                        "a texture",
                        byteArrayOf(0) + item.toRawBytes(),
                    ),
                ),
            )
            socket.enqueue(
                packet(
                    3,
                    Msg.ScriptQuestion,
                    WireWriter()
                        .uuid(task)
                        .uuid(item)
                        .str1("Elevator")
                        .str1("Some Owner")
                        .s32(16)
                        .uuid(Uuid.ZERO)
                        .toByteArray(),
                ),
            )
            Thread.sleep(300)
            assertTrue(session.offers.value.isEmpty())
            scope.cancel()
        }
}
