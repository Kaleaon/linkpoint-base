package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.mock.FaceSpec
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.render.AvatarComplexityGatherer
import app.linkpoint.core.render.ComplexityProviders
import app.linkpoint.core.scene.AppearanceTextureEntry
import app.linkpoint.core.scene.AppearanceTextures
import app.linkpoint.core.scene.AttachmentStore
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.RigBinding
import app.linkpoint.core.scene.SculptInfo
import app.linkpoint.core.scene.SimObject
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression, unit, and benchmark tests for:
 * - AttachmentStore O(1) lookup indices and no-op removeObject for non-attachments
 * - Narrowed ObjectUpdate complexity trigger (ignoring ordinary world linkset child prims)
 * - Debounced background complexity recomputation with max-wait cap and disconnect cancellation
 * - Single-pass SceneIndex in AvatarComplexityGatherer and region-entry burst throughput
 */
class ComplexityDebounceAndIndexTest {
    private val selfAgent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val invRoot = Uuid(300L, 3L)
    private val texA = Uuid(77L, 88L)
    private val meshA = Uuid(99L, 100L)

    private fun appearanceTe(): ByteArray {
        val ids = MutableList(45) { Uuid.ZERO }
        for (index in listOf(8, 9, 10, 11, 19, 20, 40, 41, 42, 43, 44)) ids[index] = Uuid(index.toLong(), 1L)
        ids[18] = Uuid(18L, 1L)
        return AppearanceTextureEntry.pack(AppearanceTextures.fromFaceList(ids))
    }

    private fun testHttp(): FakeHttp {
        val caps =
            mapOf<String, Any?>(
                "FetchInventoryDescendents2" to "http://test/fetch",
            )
        return FakeHttp { url, _ ->
            when (url) {
                "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                "http://test/fetch" ->
                    HttpResponse(
                        200,
                        Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray(),
                    )
                else -> HttpResponse(200, ByteArray(0))
            }
        }
    }

    private suspend fun connectReady(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        connect(
            session,
            socket,
            selfAgent,
            sessionId,
            ConnectOptions(
                seedCapability = "http://test/seed",
                inventoryRootId = invRoot,
                inventorySkeleton = listOf(InventoryFolder(invRoot, null, "My Inventory", 8, 1)),
            ),
        )
        await(
            "capabilities settled",
            pollMs = 5L,
        ) { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    @Test
    fun attachmentStoreIndicesAndNonAttachmentRemoveObjectNoOp() {
        val agentA = Uuid(1L, 1L)
        val agentB = Uuid(2L, 2L)
        val objA = Uuid(10L, 1L)
        val objB = Uuid(10L, 2L)
        val objC = Uuid(10L, 3L)
        val store = AttachmentStore { agentA }

        store.applyAppearance(agentA, listOf(objA to 6, objB to 32))
        store.applyObject(
            SimObject(localId = 101L, fullId = objA, parentId = 1L, state = 6, sculpt = SculptInfo(meshA, 5)),
            agentA,
        )
        store.applyObject(SimObject(localId = 102L, fullId = objB, parentId = 1L, state = 32), agentA)
        store.applyObject(SimObject(localId = 201L, fullId = objC, parentId = 2L, state = 2), agentB)

        assertEquals(objA, store.attachmentByObjectId(objA)?.objectId)
        assertEquals(101L, store.attachmentByObjectId(objA)?.objectLocalId)
        assertEquals(objA, store.attachmentByLocalId(101L)?.objectId)
        assertEquals(objB, store.attachmentByLocalId(102L)?.objectId)
        assertEquals(objC, store.attachmentByLocalId(201L)?.objectId)
        assertNull(store.attachmentByLocalId(9999L))
        assertNull(store.attachmentByObjectId(Uuid(999L, 999L)))

        // Removing a non-attachment localId must not mutate or rebuild _attachments.
        val snapshotBefore = store.attachments.value
        for (nonAttachmentId in 5000L..5100L) {
            store.removeObject(nonAttachmentId)
        }
        assertSame(
            "removeObject on non-attachment IDs must not rebuild _attachments",
            snapshotBefore,
            store.attachments.value,
        )
        assertEquals(objA, store.attachmentByLocalId(101L)?.objectId)
        assertEquals(objB, store.attachmentByLocalId(102L)?.objectId)
        assertEquals(objC, store.attachmentByLocalId(201L)?.objectId)

        // setRig and markRigResolved keep indices synchronized.
        val rig = RigBinding(listOf("mPelvis"), intArrayOf(0), listOf(FloatArray(16)), null, FloatArray(16), null)
        assertTrue(store.setRig(objA, rig))
        assertSame(rig, store.attachmentByObjectId(objA)?.rig)
        assertSame(rig, store.attachmentByLocalId(101L)?.rig)
        assertTrue(store.markRigResolved(objB))
        assertTrue(store.attachmentByObjectId(objB)?.rigResolved == true)
        assertTrue(store.attachmentByLocalId(102L)?.rigResolved == true)
        assertFalse(store.setRig(Uuid(888L, 888L), rig))
        assertFalse(store.markRigResolved(Uuid(888L, 888L)))

        // Removing an actual attachment updates both maps and indices.
        store.removeObject(101L)
        assertNull(store.attachmentByLocalId(101L))
        assertNull(store.attachmentByObjectId(objA))
        assertNotNull(store.attachmentByLocalId(102L))

        // Removing an agent clears its entries from indices too.
        store.removeAgent(agentB)
        assertNull(store.attachmentByLocalId(201L))
        assertNull(store.attachmentByObjectId(objC))
        assertNotNull(store.attachmentByLocalId(102L))

        store.clear()
        assertNull(store.attachmentByLocalId(102L))
        assertNull(store.attachmentByObjectId(objB))
    }

    @Test
    fun worldLinksetChildPrimsDoNotScheduleComplexityRecompute() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket(pollSleepMs = 1L)
            val session =
                newSession(
                    scope,
                    socket,
                    testHttp(),
                    SessionOptions(complexityDebounceMs = 40L, complexityMaxWaitMs = 150L),
                )
            try {
                connectReady(session, socket)
                var seq = 2
                // Send 20 ordinary world linksets (root + 4 children each = 100 prims).
                for (linkset in 0 until 20) {
                    val rootLocal = 1000L + linkset * 10L
                    socket.enqueue(
                        packet(
                            seq++,
                            Msg.ObjectUpdate,
                            ObjectPackets.full(
                                ObjectSpec(
                                    localId = rootLocal,
                                    fullId = Uuid(1000L, rootLocal),
                                    position = Vec3(10f, 10f, 25f),
                                ),
                            ),
                        ),
                    )
                    for (child in 1..4) {
                        val childLocal = rootLocal + child
                        socket.enqueue(
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = childLocal,
                                        fullId = Uuid(1000L, childLocal),
                                        parent = rootLocal,
                                        position = Vec3(0f, 0f, child.toFloat()),
                                    ),
                                ),
                            ),
                        )
                    }
                }
                await("all world linkset prims landed", pollMs = 5L) { session.scene.size == 100 }
                // Wait well past the debounce window to confirm nothing was scheduled.
                delay(160L)
                assertEquals(0L, session.complexityRecomputeCount)
                assertTrue(session.avatarComplexity.value.isEmpty())
                assertTrue(session.controlAvatarComplexity.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun burstOfAttachmentAndAppearancePacketsCoalescesAndMatchesSyncRecompute() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket(pollSleepMs = 1L)
            val session =
                newSession(
                    scope,
                    socket,
                    testHttp(),
                    SessionOptions(complexityDebounceMs = 120L, complexityMaxWaitMs = 500L),
                )
            try {
                connectReady(session, socket)
                val te = Wire.textureEntry(FaceSpec(textureId = texA))
                var seq = 2
                val agents = (1..5).map { Uuid(500L, it.toLong()) }
                val animeshId = Uuid(600L, 1L)
                val worldAnimeshId = Uuid(600L, 2L)

                // Enqueue rapid burst: 5 avatars, 5 appearances, 25 attachment roots + children, 2 animeshes.
                for ((idx, agent) in agents.withIndex()) {
                    val avLocal = 10L + idx
                    socket.enqueue(
                        packet(
                            seq++,
                            Msg.ObjectUpdate,
                            ObjectPackets.full(
                                ObjectSpec(
                                    localId = avLocal,
                                    fullId = agent,
                                    pcode = PCode.AVATAR,
                                    position =
                                        Vec3(
                                            128f + idx,
                                            128f,
                                            25f,
                                        ),
                                ),
                            ),
                        ),
                    )
                    val worn = ArrayList<Pair<Uuid, Int>>()
                    for (a in 0 until 5) {
                        val attLocal = 100L + idx * 20L + a * 2L
                        val attId = Uuid(700L + idx, a.toLong())
                        val point = if (a == 4) 31 else (1 + a) // 4 world + 1 HUD
                        worn += attId to point
                        socket.enqueue(
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = attLocal,
                                        fullId = attId,
                                        parent = avLocal,
                                        state = point,
                                        position = Vec3.ZERO,
                                        textureEntry = te,
                                    ),
                                ),
                            ),
                        )
                        socket.enqueue(
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = attLocal + 1L,
                                        fullId = Uuid(800L + idx, a.toLong()),
                                        parent = attLocal,
                                        position = Vec3.ZERO,
                                        textureEntry = te,
                                    ),
                                ),
                            ),
                        )
                    }
                    val appBody =
                        Messages
                            .avatarAppearance(
                                agent,
                                false,
                                appearanceTe(),
                                listOf(0, 0),
                                1,
                                0,
                                null,
                                worn,
                            ).body
                    socket.enqueue(packet(seq++, Msg.AvatarAppearance, appBody))
                }
                // Attached animesh on first avatar + in-world animesh.
                socket.enqueue(
                    packet(
                        seq++,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 900L,
                                fullId = animeshId,
                                parent = 10L,
                                state = 6,
                                position = Vec3.ZERO,
                                textureEntry = te,
                                extendedMeshFlags = 1L,
                            ),
                        ),
                    ),
                )
                socket.enqueue(
                    packet(
                        seq++,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 901L,
                                fullId = Uuid(601L, 1L),
                                parent = 900L,
                                position = Vec3.ZERO,
                                textureEntry = te,
                            ),
                        ),
                    ),
                )
                socket.enqueue(
                    packet(
                        seq++,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 910L,
                                fullId = worldAnimeshId,
                                position = Vec3.ZERO,
                                textureEntry = te,
                                extendedMeshFlags = 1L,
                            ),
                        ),
                    ),
                )
                socket.enqueue(
                    packet(
                        seq++,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 911L,
                                fullId = Uuid(601L, 2L),
                                parent = 910L,
                                position = Vec3.ZERO,
                                textureEntry = te,
                            ),
                        ),
                    ),
                )

                // Wait for all 59 scene objects and 5 appearances to land.
                await("all burst objects landed", pollMs = 5L) {
                    session.scene.size == 59 &&
                        session.animesh.isAnimesh(worldAnimeshId)
                }
                await("debounced complexity published", pollMs = 5L) {
                    session.complexityRecomputeCount >= 1L &&
                        agents.all { session.avatarComplexity.value.containsKey(it) } &&
                        session.controlAvatarComplexity.value.containsKey(animeshId) &&
                        session.controlAvatarComplexity.value.containsKey(worldAnimeshId)
                }
                // Wait one more quiet window so any trailing coalesced pass settles.
                delay(180L)
                val asyncCount = session.complexityRecomputeCount
                assertTrue(
                    "burst of 64 triggering packets should coalesce into <= 4 recomputations, got $asyncCount",
                    asyncCount in 1L..4L,
                )

                val asyncAvatarMap = session.avatarComplexity.value
                val asyncControlMap = session.controlAvatarComplexity.value

                // Direct synchronous recompute must match the background worker output identically.
                session.recomputeAvatarComplexity()
                assertEquals(asyncAvatarMap, session.avatarComplexity.value)
                assertEquals(asyncControlMap, session.controlAvatarComplexity.value)
                assertEquals(asyncCount + 1L, session.complexityRecomputeCount)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun continuousStreamPublishesWithinMaxWaitCap() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket(pollSleepMs = 1L)
            val session =
                newSession(
                    scope,
                    socket,
                    testHttp(),
                    SessionOptions(complexityDebounceMs = 150L, complexityMaxWaitMs = 260L),
                )
            try {
                connectReady(session, socket)
                var seq = 2
                socket.enqueue(
                    packet(
                        seq++,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 1,
                                fullId = selfAgent,
                                pcode = PCode.AVATAR,
                                position = Vec3(128f, 128f, 25f),
                            ),
                        ),
                    ),
                )
                await("self avatar landed", pollMs = 5L) { session.scene.get(1) != null }

                // Stream attachment updates every 40ms for 440ms (faster than 150ms debounce).
                val emitter =
                    launch {
                        for (i in 1..11) {
                            delay(40L)
                            socket.enqueue(
                                packet(
                                    seq++,
                                    Msg.ObjectUpdate,
                                    ObjectPackets.full(
                                        ObjectSpec(
                                            localId = 100L + i,
                                            fullId = Uuid(900L, i.toLong()),
                                            parent = 1L,
                                            state = 6,
                                            position = Vec3.ZERO,
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                // Because maxWaitMs = 260ms, at least one recomputation must fire while streaming.
                await("max-wait cap triggered recompute during continuous stream", timeoutMs = 2_000L, pollMs = 5L) {
                    session.complexityRecomputeCount >= 1L
                }
                emitter.join()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun disconnectCancelsPendingComplexityWorker() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket(pollSleepMs = 1L)
            val session =
                newSession(
                    scope,
                    socket,
                    testHttp(),
                    SessionOptions(complexityDebounceMs = 400L, complexityMaxWaitMs = 1_000L),
                )
            try {
                connectReady(session, socket)
                socket.enqueue(
                    packet(
                        2,
                        Msg.ObjectUpdate,
                        ObjectPackets.full(
                            ObjectSpec(
                                localId = 1,
                                fullId = selfAgent,
                                pcode = PCode.AVATAR,
                                position = Vec3(128f, 128f, 25f),
                            ),
                        ),
                    ),
                )
                await("avatar landed", pollMs = 5L) { session.scene.get(1) != null }
                assertEquals(0L, session.complexityRecomputeCount)

                // Reply immediately to LogoutRequest so logout() finishes fast.
                socket.enqueue(
                    packet(
                        3,
                        Msg.LogoutReply,
                        WireWriter()
                            .uuid(selfAgent)
                            .uuid(sessionId)
                            .u8(0)
                            .toByteArray(),
                    ),
                )
                session.logout()

                // Wait past the 400ms debounce window: cancelled worker must not run.
                delay(500L)
                assertEquals(0L, session.complexityRecomputeCount)
                assertTrue(session.avatarComplexity.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun regionEntryBenchmark2000Objects20Avatars10AttachmentsEach() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket(pollSleepMs = 1L)
            val session =
                newSession(
                    scope,
                    socket,
                    testHttp(),
                    SessionOptions(complexityDebounceMs = 150L, complexityMaxWaitMs = 1_000L),
                )
            try {
                connectReady(session, socket)
                val te = Wire.textureEntry(FaceSpec(textureId = texA))
                val packets = ArrayList<ByteArray>(2500)
                var seq = 2
                var nextLocalId = 1L

                // 1) 2,000 world objects: 400 multi-prim linksets (1 root + 4 child prims each).
                for (linkset in 0 until 400) {
                    val rootLocal = nextLocalId++
                    packets +=
                        packet(
                            seq++,
                            Msg.ObjectUpdate,
                            ObjectPackets.full(
                                ObjectSpec(
                                    localId = rootLocal,
                                    fullId = Uuid(10_000L, rootLocal),
                                    position = Vec3(64f, 64f, 25f),
                                ),
                            ),
                        )
                    for (c in 0 until 4) {
                        val childLocal = nextLocalId++
                        packets +=
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = childLocal,
                                        fullId = Uuid(10_000L, childLocal),
                                        parent = rootLocal,
                                        position = Vec3.ZERO,
                                    ),
                                ),
                            )
                    }
                }

                // 2) 20 avatars, each with 10 attachments (each attachment has 1 child prim) + AvatarAppearance.
                val avatarIds = ArrayList<Uuid>(20)
                for (a in 0 until 20) {
                    val avId = Uuid(20_000L, (a + 1).toLong())
                    avatarIds += avId
                    val avLocal = nextLocalId++
                    packets +=
                        packet(
                            seq++,
                            Msg.ObjectUpdate,
                            ObjectPackets.full(
                                ObjectSpec(
                                    localId = avLocal,
                                    fullId = avId,
                                    pcode = PCode.AVATAR,
                                    position = Vec3(128f, 128f, 25f),
                                ),
                            ),
                        )
                    val worn = ArrayList<Pair<Uuid, Int>>(10)
                    for (att in 0 until 10) {
                        val attLocal = nextLocalId++
                        val attId = Uuid(30_000L + a, att.toLong())
                        val point = 1 + att
                        worn += attId to point
                        packets +=
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = attLocal,
                                        fullId = attId,
                                        parent = avLocal,
                                        state = point,
                                        position = Vec3.ZERO,
                                        textureEntry = te,
                                    ),
                                ),
                            )
                        val childLocal = nextLocalId++
                        packets +=
                            packet(
                                seq++,
                                Msg.ObjectUpdate,
                                ObjectPackets.full(
                                    ObjectSpec(
                                        localId = childLocal,
                                        fullId = Uuid(40_000L + a, att.toLong()),
                                        parent = attLocal,
                                        position = Vec3.ZERO,
                                        textureEntry = te,
                                    ),
                                ),
                            )
                    }
                    val appBody =
                        Messages
                            .avatarAppearance(
                                avId,
                                false,
                                appearanceTe(),
                                listOf(0, 0),
                                1,
                                0,
                                null,
                                worn,
                            ).body
                    packets += packet(seq++, Msg.AvatarAppearance, appBody)
                }

                val expectedSceneObjects = 2000 + 20 + 20 * 10 * 2 // 2,420 objects
                val startNs = System.nanoTime()
                for ((idx, p) in packets.withIndex()) {
                    socket.enqueue(p)
                    if ((idx + 1) % 50 == 0) delay(10L)
                }

                await(
                    "all 2,420 region-entry objects and 20 appearances ingested without drops",
                    timeoutMs = 15_000L,
                    pollMs = 5L,
                ) {
                    session.scene.size == expectedSceneObjects &&
                        avatarIds.all { session.appearances.appearance(it) != null }
                }
                val ingestMs = (System.nanoTime() - startNs) / 1_000_000.0
                val avgPerPacketMs = ingestMs / packets.size
                // Confirm Circuit dropped zero packets and onMessage did not stall on complexity gathering.
                assertEquals(expectedSceneObjects, session.scene.size)
                assertTrue(
                    "Average packet dispatch latency should stay well under 1 ms (was ${"%.3f".format(
                        avgPerPacketMs,
                    )} ms, total ${"%.1f".format(ingestMs)} ms)",
                    avgPerPacketMs < 1.0,
                )

                // Wait for debounced background recomputation to finish.
                await("background complexity settled for all 20 avatars", pollMs = 5L) {
                    session.complexityRecomputeCount >= 1L &&
                        avatarIds.all { session.avatarComplexity.value.containsKey(it) }
                }
                delay(200L)
                val recomputeCount = session.complexityRecomputeCount
                assertTrue(
                    "Region entry burst should coalesce into a small bounded number " +
                        "of recomputations, got $recomputeCount",
                    recomputeCount <= 10L,
                )

                // Verify single-pass SceneIndex parity and speed against standalone per-avatar gather.
                val gatherer = AvatarComplexityGatherer(session.scene, session.appearances, session.attachments)
                val providers = ComplexityProviders()

                val singlePassStartNs = System.nanoTime()
                val index = gatherer.snapshotIndex()
                val singlePassResults = gatherer.gatherAll(avatarIds, providers, index)
                val singlePassNs = System.nanoTime() - singlePassStartNs

                val standaloneStartNs = System.nanoTime()
                val standaloneResults = avatarIds.associateWith { gatherer.gather(it, providers) }
                val standaloneNs = System.nanoTime() - standaloneStartNs

                assertEquals(standaloneResults, singlePassResults)
                // Every avatar has 11 baked slots + skirt (2200) + 10 world attachments * (20 + 256 + 20 = 296) = 5160.
                for (avId in avatarIds) {
                    assertEquals(5160L, session.avatarComplexity.value[avId])
                    assertEquals(5160L, singlePassResults[avId]?.total)
                }
                assertTrue(
                    "Single-pass SceneIndex (${singlePassNs / 1_000_000.0} ms) should be faster than per-avatar snapshots (${standaloneNs / 1_000_000.0} ms)",
                    singlePassNs < standaloneNs,
                )
            } finally {
                scope.cancel()
            }
        }
}
