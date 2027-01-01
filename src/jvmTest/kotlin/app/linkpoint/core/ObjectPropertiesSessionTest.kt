package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.AreaQuery
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.SculptInfo
import app.linkpoint.core.scene.SimObject
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-51 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): object-properties requests round-trip
 * through RequestObjectPropertiesFamily / ObjectPropertiesFamily
 * with the store filled and deduped, stale replies complete
 * nothing, a timed-out request is retriable on the next call, and
 * Area Search runs over a scripted scene asking properties only
 * for the objects that can match. The derender/blacklist verbs
 * are local state: the blacklist survives login, the derender set
 * does not.
 */
class ObjectPropertiesSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val boxId = Uuid(55L, 66L)
    private val childId = Uuid(77L, 88L)
    private val owner = Uuid(99L, 111L)
    private val meshId = Uuid(121L, 131L)

    private fun propertiesReply(
        seq: Int,
        objectId: Uuid,
        name: String,
        description: String,
    ) = packet(
        seq,
        Msg.ObjectPropertiesFamily,
        WireWriter()
            .u32(0)
            .uuid(objectId)
            .uuid(owner)
            .uuid(Uuid.ZERO)
            .u32(0x7FFFFFFFL)
            .u32(0x7FFFFFFFL)
            .u32(0)
            .u32(0)
            .u32(0)
            .s32(0)
            .u8(0)
            .s32(0)
            .u32(0)
            .uuid(Uuid.ZERO)
            .str1(name)
            .str1(description)
            .toByteArray(),
    )

    @Test fun requestRoundTripsIntoTheStore() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                var seq = 1

                val request = scope.async { session.requestObjectProperties(listOf(boxId)) }
                await("properties request sent") { sentPackets(socket, Msg.RequestObjectPropertiesFamily).isNotEmpty() }
                val sent = sentPackets(socket, Msg.RequestObjectPropertiesFamily)[0]
                val r = WireReader(sent.body)
                assertEquals(agent, r.uuid())
                assertEquals(sessionId, r.uuid())
                assertEquals(0L, r.u32()) // RequestFlags: plain request
                assertEquals(boxId, r.uuid())

                socket.enqueue(propertiesReply(++seq, boxId, "Wooden Box", "A plain box"))
                val got = request.await()
                assertEquals(1, got.size)
                assertEquals("Wooden Box", got.getValue(boxId).name)
                assertEquals("A plain box", got.getValue(boxId).description)
                assertEquals(owner, got.getValue(boxId).ownerId)
                assertEquals("Wooden Box", session.propertiesStore[boxId]?.name)
            } finally {
                scope.cancel()
            }
        }

    @Test fun secondRequestSendsNothing() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                var seq = 1

                val first = scope.async { session.requestObjectProperties(listOf(boxId)) }
                await("properties request sent") { sentPackets(socket, Msg.RequestObjectPropertiesFamily).isNotEmpty() }
                socket.enqueue(propertiesReply(++seq, boxId, "Wooden Box", "A plain box"))
                first.await()

                // Distinct sequences, not packets: the circuit resends
                // an unacked reliable packet every second, and this
                // scripted socket never acks — resends reuse the
                // sequence, so one sequence means one send.
                fun sentSeqs() = sentPackets(socket, Msg.RequestObjectPropertiesFamily).map { it.sequence }.toSet()
                assertEquals(1, sentSeqs().size)

                // The answer is in the store now: the second call is a
                // cache hit and sends nothing.
                val second = session.requestObjectProperties(listOf(boxId))
                assertEquals(1, second.size)
                assertEquals(1, sentSeqs().size)
            } finally {
                scope.cancel()
            }
        }

    @Test fun staleReplyCompletesNothing() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                var seq = 1

                val request = scope.async { session.requestObjectProperties(listOf(boxId)) }
                await("properties request sent") { sentPackets(socket, Msg.RequestObjectPropertiesFamily).isNotEmpty() }

                // A reply for some other object — a late answer to a
                // different search — is stored (it is a real answer
                // for that id) but completes nothing we are waiting for.
                socket.enqueue(propertiesReply(++seq, Uuid(4242L, 4343L), "Stale", ""))
                Thread.sleep(250)
                assertFalse(request.isCompleted)
                assertTrue(session.propertiesStore[Uuid(4242L, 4343L)]?.name == "Stale")

                socket.enqueue(propertiesReply(++seq, boxId, "Wooden Box", "A plain box"))
                val got = request.await()
                assertEquals("Wooden Box", got.getValue(boxId).name)
            } finally {
                scope.cancel()
            }
        }

    @Test fun timedOutRequestIsRetriable() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                var seq = 1

                // No reply ever comes: the call waits out its 15 s
                // budget and returns what it has (nothing), instead of
                // hanging — and the unanswered id is retriable, not
                // lost for the session. (Count distinct sequences, not
                // packets: the circuit resends an unacked reliable
                // packet every second, and this scripted socket never
                // acks — a resend reuses the sequence, a new send does
                // not.)
                val first = session.requestObjectProperties(listOf(boxId))
                assertTrue(first.isEmpty())
                val firstSeqs = sentPackets(socket, Msg.RequestObjectPropertiesFamily).map { it.sequence }.toSet()
                assertEquals(1, firstSeqs.size)

                val second = scope.async { session.requestObjectProperties(listOf(boxId)) }
                await("retried request sent") {
                    sentPackets(socket, Msg.RequestObjectPropertiesFamily).map { it.sequence }.toSet().size >= 2
                }
                socket.enqueue(propertiesReply(++seq, boxId, "Wooden Box", "A plain box"))
                val got = second.await()
                assertEquals("Wooden Box", got.getValue(boxId).name)
            } finally {
                scope.cancel()
            }
        }

    private suspend fun seedScene(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        // Our avatar at (128,128,30) — the self position — then a
        // box 10 m east of us and a child prim parented to it.
        socket.enqueue(
            packet(
                2,
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(localId = 1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f)),
                ),
            ),
        )
        socket.enqueue(
            packet(
                3,
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(localId = 2, fullId = boxId, position = Vec3(138f, 128f, 30f)),
                ),
            ),
        )
        socket.enqueue(
            packet(
                4,
                Msg.ObjectUpdate,
                ObjectPackets.full(
                    ObjectSpec(localId = 3, fullId = childId, parent = 2, position = Vec3(1f, 0f, 0f)),
                ),
            ),
        )
        await("scene seeded") { session.scene.size >= 3 }
    }

    @Test fun searchAreaAsksPropertiesOnlyForCandidates() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                var seq = 4
                seedScene(session, socket)

                val search = scope.async { session.searchArea(AreaQuery(name = "box")) }
                await("properties request sent") { sentPackets(socket, Msg.RequestObjectPropertiesFamily).isNotEmpty() }
                // Only the box is a candidate: the child is excluded by
                // the root-only default before any request, and the
                // avatar is never a candidate. (Distinct ids: the
                // circuit resends an unacked reliable packet, reusing
                // its sequence — see timedOutRequestIsRetriable.)
                val asked =
                    sentPackets(socket, Msg.RequestObjectPropertiesFamily)
                        .map {
                            WireReader(it.body).let { r ->
                                r.uuid()
                                r.uuid()
                                r.u32()
                                r.uuid()
                            }
                        }.distinct()
                assertEquals(listOf(boxId), asked)

                socket.enqueue(propertiesReply(++seq, boxId, "Wooden Box", "A plain box"))
                val hits = search.await()
                assertEquals(1, hits.size)
                assertEquals(boxId, hits[0].obj.fullId)
                assertEquals("Wooden Box", hits[0].properties?.name)
                assertEquals(10f, hits[0].distance!!, 1e-4f)
            } finally {
                scope.cancel()
            }
        }

    @Test fun blankSearchSendsNoPropertyRequests() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                seedScene(session, socket)

                // No property filter, so no burst of requests for the
                // whole region: the hits carry null properties and the
                // shell fetches names for the visible rows itself.
                val hits = session.searchArea(AreaQuery())
                assertEquals(listOf(boxId), hits.map { it.obj.fullId })
                assertTrue(hits.all { it.properties == null })
                assertTrue(sentPackets(socket, Msg.RequestObjectPropertiesFamily).isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test fun derenderClearsOnLoginButTheBlacklistSurvives() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                session.loadAssetBlacklist("# linkpoint-asset-blacklist v1\n$meshId\n")
                session.derender(boxId)
                assertTrue(session.isBlacklisted(meshId))
                assertTrue(session.isDerendered(boxId))

                connect(session, socket, agent, sessionId)
                // A fresh login starts with nothing derendered; the
                // permanent blacklist is the shell's per-account file,
                // loaded once, and survives.
                assertTrue(session.isBlacklisted(meshId))
                assertFalse(session.isDerendered(boxId))

                val sculpted = SimObject(localId = 2, fullId = boxId, sculpt = SculptInfo(meshId, 5))
                assertTrue(session.isHidden(sculpted)) // its mesh asset is blacklisted
                session.unblacklistAsset(meshId)
                assertFalse(session.isHidden(sculpted))
                session.derender(boxId)
                assertTrue(session.isHidden(sculpted)) // the instance itself is derendered
                session.underender(boxId)
                assertFalse(session.isHidden(sculpted))

                // The persisted form round-trips through the session.
                session.blacklistAsset(meshId)
                assertEquals("# linkpoint-asset-blacklist v1\n$meshId\n", session.assetBlacklistText())
                assertEquals(listOf(meshId), session.blacklistedAssets())
            } finally {
                scope.cancel()
            }
        }
}
