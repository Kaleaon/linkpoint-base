package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.render.RenderDecision
import app.linkpoint.core.render.RenderOthersMode
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.Vec3
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Animesh end-to-end at the session level (U-58): a flagged root in
 * an ObjectUpdate lands in the animesh store (and NOT in the
 * attachment store), an ObjectAnimation feeds the subject-generic
 * player for that object, the ONLY_SELF mode exempts it, and a rig
 * fetch that 404s settles the record without a binding.
 * Scripted socket only — no live sockets (Joe's rule).
 */
class AnimeshSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val objectId = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val childId = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val meshId = Uuid.fromString("44444444-5555-6666-7777-888888888888")
    private val animId = Uuid.fromString("55555555-6666-7777-8888-999999999999")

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

    private fun skeleton() = listOf(
        InventoryFolder(root, null, "My Inventory", 8, 1),
    )

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val caps = mapOf<String, Any?>(
            "FetchInventoryDescendents2" to "http://test/fetch",
            "GetMesh" to "http://test/mesh",
            "ViewerAsset" to "http://test/viewer-asset",
        )
        val http = FakeHttp { url, _ ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/fetch" -> HttpResponse(200, Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray())
                url.startsWith("http://test/mesh") -> HttpResponse(404, ByteArray(0))
                url.startsWith("http://test/viewer-asset") -> HttpResponse(200, minimalAnimBytes())
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "http://test/seed",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = root.toString(), mfaHash = null, raw = emptyMap(),
                inventorySkeleton = skeleton(),
            ),
        )
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    /** A minimal valid .anim: one joint, no keys, no constraints (from AnimationPlayerTest). */
    private fun minimalAnimBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun s32(v: Int) { for (s in 0..24 step 8) out.write((v ushr s) and 0xFF) }
        fun f32(v: Float) = s32(java.lang.Float.floatToIntBits(v))
        u16(1); u16(0)
        s32(0); f32(1f); out.write(0) // emote ""
        f32(0f); f32(1f); s32(1)
        f32(0f); f32(0f); s32(0)
        s32(1)
        out.write("mPelvis".toByteArray()); out.write(0)
        s32(0); s32(0); s32(0)
        s32(0)
        return out.toByteArray()
    }

    private fun seedAnimesh(socket: ScriptedSocket) {
        // Our own avatar, then a flagged mesh root parented to it, plus a child.
        socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId = 1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f)),
        )))
        socket.enqueue(packet(3, Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId = 7, fullId = objectId, parent = 1, state = 6,
                sculpt = meshId to 5, position = Vec3(0f, 0f, 0f), extendedMeshFlags = 1L),
        )))
        socket.enqueue(packet(4, Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId = 8, fullId = childId, parent = 7, position = Vec3(0f, 0f, 0.5f)),
        )))
    }

    @Test fun flaggedRootLandsInAnimeshStoreNotAttachments() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            seedAnimesh(socket)
            await("animesh detected") { session.animesh.isAnimesh(objectId) }
            // The child rides a later packet than the root: wait for it
            // to land before asserting on it.
            await("child in scene") { session.scene.get(8) != null }
            assertTrue(session.animesh.isAnimeshPart(session.scene.get(8)!!, session.scene))
            // An animesh part is not an attachment, even parented to us.
            assertTrue(session.attachments.attachments.value[agent].isNullOrEmpty())
            // The flag clearing removes the record.
            socket.enqueue(packet(5, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 7, fullId = objectId, parent = 1, state = 6,
                    sculpt = meshId to 5, position = Vec3(0f, 0f, 0f), extendedMeshFlags = 0L),
            )))
            await("animesh cleared") { !session.animesh.isAnimesh(objectId) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun objectAnimationFeedsThePlayerForTheObject() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            seedAnimesh(socket)
            await("animesh detected") { session.animesh.isAnimesh(objectId) }
            socket.enqueue(packet(5, Msg.ObjectAnimation, WireWriter()
                .uuid(objectId).u8(1).uuid(animId).s32(1).toByteArray()))
            await("animation playing for the object") { objectId in session.animationPlayer.subjects() }
            // The feed's load proof is the animation reaching Entry
            // (fetched + decoded): the minimal .anim's one joint has
            // no keys, and the sampler returns null for a keyless joint
            // (KeyframeMotion:207/221), so no pose is asserted here —
            // the pose content for a keyed anim is covered by the
            // AnimationPlayer tests, not by this feed test.
            await("animation loaded for the object") { animId in session.animationPlayer.playing(objectId) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun onlySelfModeExemptsTheAnimesh() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            seedAnimesh(socket)
            await("animesh detected") { session.animesh.isAnimesh(objectId) }
            // A non-self avatar under ONLY_SELF hides; the animesh does not.
            session.setRenderSettings(RenderSettings.DEFAULT.copy(othersMode = RenderOthersMode.ONLY_SELF))
            val other = Uuid(999L, 1L)
            assertEquals(RenderDecision.HIDDEN, session.renderDecisionFor(other, 2))
            assertEquals(RenderDecision.FULL, session.renderDecisionFor(objectId, 2))
        } finally {
            scope.cancel()
        }
    }

    @Test fun rigFetch404SettlesWithoutABinding() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            seedAnimesh(socket)
            await("animesh detected") { session.animesh.isAnimesh(objectId) }
            assertTrue(session.requestAnimeshRig(7L))
            await("rig settled") { session.animesh.objectFor(objectId)?.rigResolved == true }
            assertNull(session.animesh.objectFor(objectId)?.rig)
            // Already settled: a second request is a no-op.
            assertFalse(session.requestAnimeshRig(7L))
        } finally {
            scope.cancel()
        }
    }
}
