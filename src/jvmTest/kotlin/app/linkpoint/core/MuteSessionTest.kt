package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.audio.SoundEvent
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-15 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): connect asks for the mute list, the MuteListUpdate's
 * file arrives over Xfer, and the store then filters local chat, IM,
 * object chat and sounds at the session's delivery points.
 */
class MuteSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val chatty = Uuid(55L, 66L) // muted for text only
    private val loud = Uuid(77L, 88L) // muted for object sounds only
    private val noisyObject = Uuid(99L, 111L) // muted for everything (flags 0)
    private val friend = Uuid(121L, 131L) // not muted

    @Test fun muteListLoadsOverXferAndFiltersDelivery() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            val soundEvents = CopyOnWriteArrayList<SoundEvent>()
            val soundJob = scope.launch { session.soundEvents.collect { soundEvents.add(it) } }

            var seq = connect(session, socket, agent, sessionId)

            // Connect asked for the mute list, with CRC 0.
            val request = socket.sent.map { PacketCodec.decode(it) }.firstOrNull { it.messageId == Msg.MuteListRequest }
            assertTrue("connect sent MuteListRequest", request != null)
            val rr = WireReader(request!!.body)
            assertEquals(agent, rr.uuid())
            assertEquals(sessionId, rr.uuid())
            assertEquals(0L, rr.u32())
            assertTrue(!session.muteStore.loaded.value)

            // The grid answers: the list is the file "mutes<agent id>".
            val filename = "mutes$agent"
            socket.enqueue(packet(++seq, Msg.MuteListUpdate, WireWriter().uuid(agent).str1(filename).toByteArray()))
            await("RequestXfer sent") {
                socket.sent.map { PacketCodec.decode(it) }.any { it.messageId == Msg.RequestXfer }
            }
            val xferReq = socket.sent.map { PacketCodec.decode(it) }.first { it.messageId == Msg.RequestXfer }
            val xr = WireReader(xferReq.body)
            val xferId = xr.u64().toULong()
            assertEquals(filename, xr.str1())

            // The file arrives in one packet (size prefix + contents, last-packet bit set).
            val file =
                "1 $chatty Chatty Resident|1\n1 $loud Loud Resident|8\n2 $noisyObject Noisy Object|0\n"
                    .encodeToByteArray()
            val payload = ByteArray(4) { (file.size ushr (8 * it)).toByte() } + file
            socket.enqueue(
                packet(
                    ++seq,
                    Msg.SendXferPacket,
                    WireWriter()
                        .u64(xferId.toLong())
                        .u32(0x80000000L)
                        .bin2(payload)
                        .toByteArray(),
                ),
            )
            await("mute list loaded") { session.muteStore.loaded.value }
            assertEquals(3, session.muteStore.entries.value.size)
            await("ConfirmXferPacket sent") {
                socket.sent.map { PacketCodec.decode(it) }.any { it.messageId == Msg.ConfirmXferPacket }
            }

            fun chatFrom(
                sourceType: Int,
                sourceId: Uuid,
                ownerId: Uuid,
                name: String,
                text: String,
            ) = packet(
                ++seq,
                Msg.ChatFromSimulator,
                WireWriter()
                    .str1(name)
                    .uuid(sourceId)
                    .uuid(ownerId)
                    .u8(sourceType)
                    .u8(1)
                    .u8(1)
                    .vec3(0f, 0f, 0f)
                    .str2(text)
                    .toByteArray(),
            )

            fun im(
                dialog: Int,
                from: Uuid,
                name: String,
                text: String,
                sessionForIm: Uuid,
                bucket: ByteArray = ByteArray(0),
            ) = packet(
                ++seq,
                Msg.ImprovedInstantMessage,
                WireWriter()
                    .uuid(from)
                    .uuid(sessionId)
                    .bool(false)
                    .uuid(agent)
                    .u32(0)
                    .uuid(Uuid.ZERO)
                    .vec3(0f, 0f, 0f)
                    .u8(0)
                    .u8(dialog)
                    .uuid(sessionForIm)
                    .u32(0)
                    .str1(name)
                    .str2(text)
                    .bin2(bucket)
                    .toByteArray(),
            )

            // Local chat: text-muted avatar is dropped, sound-only-muted avatar is not,
            // an unmuted avatar is not, and the flags-0 object's chat is dropped.
            socket.enqueue(chatFrom(1, chatty, chatty, "Chatty Resident", "spam one"))
            socket.enqueue(chatFrom(1, loud, loud, "Loud Resident", "audible hello"))
            socket.enqueue(chatFrom(1, friend, friend, "Friendly Resident", "hi there"))
            socket.enqueue(chatFrom(2, noisyObject, loud, "Noisy Object", "object spam"))
            await("two chat lines delivered") { session.chat.value.size == 2 }
            assertEquals(listOf("audible hello", "hi there"), session.chat.value.map { it.text })

            // IM: the text-muted avatar's message is dropped; the friend's arrives.
            socket.enqueue(im(0, chatty, "Chatty Resident", "muted im", Uuid(1L, 2L)))
            socket.enqueue(im(0, friend, "Friendly Resident", "friendly im", Uuid(3L, 4L)))
            await("friend IM delivered") { session.chat.value.any { it.text == "friendly im" } }
            assertTrue(session.chat.value.none { it.text == "muted im" })

            // An inventory offer from the text-muted avatar is not surfaced; the friend's is.
            // (U-24: a dialog-4 offer needs its 17-byte bucket — type byte + item id — to be a
            // well-formed offer at all; both senders get valid buckets so the mute gate is
            // what decides.)
            val offerBucket = WireWriter().u8(0).uuid(Uuid(9L, 9L)).toByteArray()
            socket.enqueue(im(4, chatty, "Chatty Resident", "junk item", Uuid(5L, 6L), offerBucket))
            socket.enqueue(im(4, friend, "Friendly Resident", "nice item", Uuid(7L, 8L), offerBucket))
            await("friend offer surfaced") { session.chat.value.any { it.text.contains("nice item") } }
            assertTrue(session.chat.value.none { it.text.contains("junk item") })

            // Sounds: the sound-muted owner's trigger is dropped; the friend's plays.
            fun soundTrigger(
                owner: Uuid,
                objectId: Uuid,
            ) = packet(
                ++seq,
                Msg.SoundTrigger,
                WireWriter()
                    .uuid(Uuid(201L, 202L))
                    .uuid(owner)
                    .uuid(objectId)
                    .uuid(Uuid.ZERO)
                    .u64(0L)
                    .vec3(0f, 0f, 0f)
                    .f32(1f)
                    .toByteArray(),
            )
            socket.enqueue(soundTrigger(loud, Uuid(301L, 302L)))
            socket.enqueue(soundTrigger(friend, Uuid(303L, 304L)))
            await("one sound delivered") { soundEvents.size == 1 }

            // OpenSim's empty-list answer empties the store and keeps it loaded.
            socket.enqueue(
                packet(
                    ++seq,
                    Msg.GenericMessage,
                    WireWriter()
                        .uuid(agent)
                        .uuid(sessionId)
                        .uuid(Uuid.ZERO)
                        .str1("emptymutelist")
                        .uuid(Uuid.ZERO)
                        .u8(1)
                        .bin1(ByteArray(0))
                        .toByteArray(),
                ),
            )
            await("store emptied") {
                session.muteStore.entries.value
                    .isEmpty()
            }
            assertTrue(session.muteStore.loaded.value)

            soundJob.cancel()
            scope.cancel()
        }
}
