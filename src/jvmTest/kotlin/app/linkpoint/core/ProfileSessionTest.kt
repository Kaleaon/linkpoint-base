package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.profile.ProfileFlags
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-26 end to end over a scripted socket: the UDP profile fetch
 * assembles properties + interests + groups into the profile
 * store, picks / pick detail / classifieds / notes ride their
 * GenericMessage and packet paths, notes updates go out as
 * AvatarNotesUpdate, the AgentProfile capability is preferred
 * where offered (picks and notes ride the same GET), and a failed
 * capability answer falls back to the UDP family.
 */
class ProfileSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val target = Uuid(55L, 66L)
    private val image = Uuid(77L, 88L)
    private val flImage = Uuid(99L, 111L)
    private val partner = Uuid(222L, 333L)
    private val groupId = Uuid(1000L, 2000L)
    private val pickId = Uuid(3000L, 4000L)
    private val classifiedId = Uuid(5000L, 6000L)
    private val parcel = Uuid(7000L, 8000L)

    /** A scripted [UdpSocket]: datagrams are queued by the test, sends are recorded. */
    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)
        override fun connect(host: String, port: Int) = Unit
        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }
        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next = queue.poll() ?: run {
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

    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(seq: Int, id: Int, body: ByteArray) =
        PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun sentPackets(socket: ScriptedSocket, id: Int) =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket, seed: String = "") {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = seed,
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = null, mfaHash = null, raw = emptyMap(),
            ),
        )
    }

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket, http: FakeHttp): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private fun udpSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession =
        newSession(scope, socket, FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })

    private fun propertiesReply(): ByteArray {
        val body = WireWriter().uuid(agent).uuid(target)
            .uuid(image).uuid(flImage).uuid(partner)
            .str2("Second life about").str1("First life about").str1("3/14/2007").str1("")
            .bin1(byteArrayOf(0)).u32(ProfileFlags.ALLOW_PUBLISH or ProfileFlags.ONLINE)
            .toByteArray()
        return PacketCodec.encodeZeroCoded(31, PacketFlags.RELIABLE, Msg.AvatarPropertiesReply, body)
    }

    private fun interestsReply(): ByteArray {
        val body = WireWriter().uuid(agent).uuid(target)
            .u32(0x2A).str1("Building").u32(0x11).str1("LSL").str1("English")
            .toByteArray()
        return PacketCodec.encodeZeroCoded(32, PacketFlags.RELIABLE, Msg.AvatarInterestsReply, body)
    }

    private fun groupsReply(): ByteArray {
        val body = WireWriter().uuid(agent).uuid(target).u8(1)
            .u64(7L).bool(true).str1("Founder").uuid(groupId).str1("Builders").uuid(Uuid.ZERO)
            .bool(true)
            .toByteArray()
        return PacketCodec.encodeZeroCoded(33, PacketFlags.RELIABLE, Msg.AvatarGroupsReply, body)
    }

    @Test fun udpProfileFetchAssemblesAllSections() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = udpSession(scope, socket)
        connect(session, socket)
        socket.sent.clear()
        val ask = scope.async { session.requestProfile(target) }
        await("properties request sent") { sentPackets(socket, Msg.AvatarPropertiesRequest).isNotEmpty() }
        val rr = WireReader(sentPackets(socket, Msg.AvatarPropertiesRequest)[0].body)
        rr.uuid(); rr.uuid()
        assertEquals(target, rr.uuid())
        socket.enqueue(propertiesReply()); socket.enqueue(interestsReply()); socket.enqueue(groupsReply())
        val profile = withTimeout(10_000) { ask.await() }!!
        assertEquals("Second life about", profile.about)
        assertEquals("First life about", profile.flAbout)
        assertEquals(image, profile.imageId)
        assertEquals(flImage, profile.flImageId)
        assertEquals(partner, profile.partnerId)
        assertEquals("3/14/2007", profile.bornOn)
        assertEquals(ProfileFlags.ALLOW_PUBLISH or ProfileFlags.ONLINE, profile.flags)
        assertEquals(0, profile.captionIndex)
        val stored = session.profileStore.profileOf(target)!!
        assertEquals("Building", stored.interests!!.wantToText)
        assertEquals(0x2AL, stored.interests!!.wantToMask)
        assertEquals(1, stored.groups!!.size)
        assertEquals(groupId, stored.groups!![0].groupId)
        assertEquals("Founder", stored.groups!![0].groupTitle)
        assertNull(stored.picks)
    }

    @Test fun picksListAndDetailRoundTrip() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = udpSession(scope, socket)
        connect(session, socket)
        socket.sent.clear()
        val ask = scope.async { session.requestPicks(target) }
        await("picks request sent") { sentPackets(socket, Msg.GenericMessage).isNotEmpty() }
        val generic = Messages.parse(Msg.GenericMessage, sentPackets(socket, Msg.GenericMessage)[0].body) as Incoming.GenericMessage
        assertEquals("avatarpicksrequest", generic.method)
        assertEquals(target.toString(), generic.parameters[0].decodeToString().trimEnd('\u0000'))
        assertEquals(target.toString().length + 1, generic.parameters[0].size)
        val listBody = WireWriter().uuid(agent).uuid(target).u8(1).uuid(pickId).str1("Home").toByteArray()
        socket.enqueue(packet(41, Msg.AvatarPicksReply, listBody))
        val picks = withTimeout(10_000) { ask.await() }!!
        assertEquals(listOf(pickId), picks.map { it.id })
        assertEquals("Home", picks[0].name)
        assertEquals(picks, session.profileStore.profileOf(target)!!.picks)

        socket.sent.clear()
        val detail = scope.async { session.requestPickDetail(target, pickId) }
        await("pick info request sent") { sentPackets(socket, Msg.GenericMessage).isNotEmpty() }
        val generic2 = Messages.parse(Msg.GenericMessage, sentPackets(socket, Msg.GenericMessage)[0].body) as Incoming.GenericMessage
        assertEquals("pickinforequest", generic2.method)
        assertEquals(target.toString(), generic2.parameters[0].decodeToString().trimEnd('\u0000'))
        assertEquals(pickId.toString(), generic2.parameters[1].decodeToString().trimEnd('\u0000'))
        val detailBody = WireWriter().uuid(agent)
            .uuid(pickId).uuid(target).bool(true).uuid(parcel).str1("Home").str2("Where I live")
            .uuid(Uuid.ZERO).str1("Linkpoint Tester").str1("Home Base").str1("Linkpoint Test")
            .vec3d(256000.5, 255999.25, 42.75).s32(3).bool(true)
            .toByteArray()
        socket.enqueue(packet(42, Msg.PickInfoReply, detailBody))
        val info = withTimeout(10_000) { detail.await() }!!
        assertEquals(target, info.creatorId)
        assertTrue(info.topPick)
        assertEquals(parcel, info.parcelId)
        assertEquals("Where I live", info.desc)
        assertEquals(256000.5, info.posGlobal.x, 0.0)
        assertEquals(255999.25, info.posGlobal.y, 0.0)
        assertEquals(42.75, info.posGlobal.z, 0.0)
        assertEquals(3, info.sortOrder)
    }

    @Test fun classifiedsListAndDetailRoundTrip() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = udpSession(scope, socket)
        connect(session, socket)
        socket.sent.clear()
        val ask = scope.async { session.requestClassifieds(target) }
        await("classifieds request sent") { sentPackets(socket, Msg.GenericMessage).isNotEmpty() }
        val generic = Messages.parse(Msg.GenericMessage, sentPackets(socket, Msg.GenericMessage)[0].body) as Incoming.GenericMessage
        assertEquals("avatarclassifiedsrequest", generic.method)
        val listBody = WireWriter().uuid(agent).uuid(target).u8(1).uuid(classifiedId).str1("Shop rental").toByteArray()
        socket.enqueue(packet(51, Msg.AvatarClassifiedReply, listBody))
        val list = withTimeout(10_000) { ask.await() }!!
        assertEquals(listOf(classifiedId), list.map { it.id })
        assertEquals(list, session.profileStore.profileOf(target)!!.classifieds)

        socket.sent.clear()
        val detail = scope.async { session.requestClassifiedDetail(classifiedId) }
        await("classified info request sent") { sentPackets(socket, Msg.ClassifiedInfoRequest).isNotEmpty() }
        val detailBody = WireWriter().uuid(agent)
            .uuid(classifiedId).uuid(target).u32(1700000000L).u32(1700604800L).u32(9L)
            .str1("Shop rental").str2("A fine shop").uuid(parcel).u32(1L).uuid(Uuid.ZERO)
            .str1("Linkpoint Test").vec3d(256128.0, 256128.0, 30.0).str1("Main Parcel")
            .u8(2).s32(50)
            .toByteArray()
        socket.enqueue(packet(52, Msg.ClassifiedInfoReply, detailBody))
        val info = withTimeout(10_000) { detail.await() }!!
        assertEquals("Shop rental", info.name)
        assertEquals(9L, info.category)
        assertEquals(1700000000L, info.creationDate)
        assertEquals(256128.0, info.posGlobal.x, 0.0)
        assertEquals("Main Parcel", info.parcelName)
        assertEquals(2, info.classifiedFlags)
        assertEquals(50, info.priceForListing)
    }

    @Test fun notesReadAndWrite() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = udpSession(scope, socket)
        connect(session, socket)
        socket.sent.clear()
        val ask = scope.async { session.requestNotes(target) }
        await("notes request sent") { sentPackets(socket, Msg.GenericMessage).isNotEmpty() }
        val generic = Messages.parse(Msg.GenericMessage, sentPackets(socket, Msg.GenericMessage)[0].body) as Incoming.GenericMessage
        assertEquals("avatarnotesrequest", generic.method)
        val body = WireWriter().uuid(agent).uuid(target).str2("Met at the workshop.").toByteArray()
        socket.enqueue(packet(61, Msg.AvatarNotesReply, body))
        assertEquals("Met at the workshop.", withTimeout(10_000) { ask.await() })
        assertEquals("Met at the workshop.", session.profileStore.profileOf(target)!!.notes)

        socket.sent.clear()
        session.updateNotes(target, "Updated note.")
        await("notes update sent") { sentPackets(socket, Msg.AvatarNotesUpdate).isNotEmpty() }
        val update = Messages.parse(Msg.AvatarNotesUpdate, sentPackets(socket, Msg.AvatarNotesUpdate)[0].body) as Incoming.AvatarNotes
        assertEquals(target, update.targetId)
        assertEquals("Updated note.", update.notes)
        assertEquals("Updated note.", session.profileStore.profileOf(target)!!.notes)
    }

    private val profileXml = """
        <llsd><map>
        <key>id</key><uuid>00000000-0000-0037-0000-000000000042</uuid>
        <key>sl_image_id</key><uuid>00000000-0000-004d-0000-000000000058</uuid>
        <key>fl_image_id</key><uuid>00000000-0000-0063-0000-00000000006f</uuid>
        <key>partner_id</key><uuid>00000000-0000-00de-0000-00000000014d</uuid>
        <key>sl_about_text</key><string>Cap about</string>
        <key>fl_about_text</key><string>Cap first life</string>
        <key>member_since</key><date>2007-03-14T00:00:00Z</date>
        <key>notes</key><string>Cap notes</string>
        <key>online</key><boolean>true</boolean>
        <key>allow_publish</key><boolean>true</boolean>
        <key>identified</key><boolean>false</boolean>
        <key>transacted</key><boolean>false</boolean>
        <key>charter_member</key><integer>1</integer>
        <key>groups</key><array><map>
          <key>id</key><uuid>00000000-0000-03e8-0000-0000000007d0</uuid><key>name</key><string>Builders</string><key>image_id</key><uuid>00000000-0000-0000-0000-000000000000</uuid>
        </map></array>
        <key>picks</key><array><map>
          <key>id</key><uuid>00000000-0000-0bb8-0000-000000000fa0</uuid><key>name</key><string>Home</string>
        </map></array>
        </map></llsd>
    """.trimIndent()

    // The fixture ids above are the string forms of target/image/
    // flImage/partner/groupId/pickId (small-long UUIDs).
    private fun capHttp(profileStatus: Int, profileBody: ByteArray): FakeHttp = FakeHttp { url, _ ->
        when {
            url == "http://seed" -> HttpResponse(
                200,
                Llsd.toXml(mapOf("EventQueueGet" to "http://eq", "AgentProfile" to "http://profile")).encodeToByteArray(),
            )
            url == "http://eq" -> {
                Thread.sleep(25)
                HttpResponse(499, ByteArray(0))
            }
            url.startsWith("http://profile/") -> HttpResponse(profileStatus, profileBody)
            else -> HttpResponse(404, ByteArray(0))
        }
    }

    @Test fun capabilityProfileIsPreferredAndServesPicksAndNotes() = runBlocking {
        val socket = ScriptedSocket()
        val http = capHttp(200, profileXml.encodeToByteArray())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = newSession(scope, socket, http)
        connect(session, socket, seed = "http://seed")
        await("caps arrived") { session.capabilities.value["AgentProfile"] == "http://profile" }
        socket.sent.clear()
        val profile = withTimeout(10_000) { session.requestProfile(target) }!!
        assertEquals("Cap about", profile.about)
        assertEquals("Cap first life", profile.flAbout)
        assertEquals("2007-03-14", profile.bornOn)
        assertEquals(partner, profile.partnerId)
        assertEquals(1, profile.captionIndex)
        assertEquals(ProfileFlags.ONLINE or ProfileFlags.ALLOW_PUBLISH, profile.flags)
        // No UDP profile traffic on a capability grid.
        assertTrue(sentPackets(socket, Msg.AvatarPropertiesRequest).isEmpty())
        assertTrue(sentPackets(socket, Msg.GenericMessage).isEmpty())
        // Picks and notes ride the same GET: served from the store.
        assertEquals(listOf(pickId), session.requestPicks(target)!!.map { it.id })
        assertEquals("Cap notes", session.requestNotes(target))
        assertEquals(1, http.requests.count { it.first.startsWith("http://profile/") })
        assertEquals(1, session.profileStore.profileOf(target)!!.groups!!.size)
    }

    @Test fun capabilityFailureFallsBackToUdp() = runBlocking {
        val socket = ScriptedSocket()
        val http = capHttp(500, ByteArray(0))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = newSession(scope, socket, http)
        connect(session, socket, seed = "http://seed")
        await("caps arrived") { session.capabilities.value["AgentProfile"] == "http://profile" }
        socket.sent.clear()
        val ask = scope.async { session.requestProfile(target) }
        await("properties request sent") { sentPackets(socket, Msg.AvatarPropertiesRequest).isNotEmpty() }
        socket.enqueue(propertiesReply()); socket.enqueue(interestsReply()); socket.enqueue(groupsReply())
        val profile = withTimeout(10_000) { ask.await() }!!
        assertEquals("Second life about", profile.about)
        assertNotNull(session.profileStore.profileOf(target)!!.interests)
    }

    @Test fun interestsRideThePropertiesFetch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = udpSession(scope, socket)
        connect(session, socket)
        socket.sent.clear()
        val ask = scope.async { session.requestInterests(target) }
        await("properties request sent") { sentPackets(socket, Msg.AvatarPropertiesRequest).isNotEmpty() }
        socket.enqueue(propertiesReply()); socket.enqueue(interestsReply()); socket.enqueue(groupsReply())
        val interests = withTimeout(10_000) { ask.await() }!!
        assertEquals("Building", interests.wantToText)
        assertEquals("LSL", interests.skillsText)
        assertEquals("English", interests.languagesText)
        assertFalse(sentPackets(socket, Msg.GenericMessage).isNotEmpty())
    }
}
