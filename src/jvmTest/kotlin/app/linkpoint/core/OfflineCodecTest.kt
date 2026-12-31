package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.OfflineMessagesProtocol
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-19 offline IM codecs: the legacy retrieval request
 * (RetrieveInstantMessages, Low 255 — AgentData only, per
 * message_template.msg) and the ReadOfflineMsgs capability payload
 * parser, whose two live shapes (bare array-of-arrays, map with a
 * "messages" key) and per-field defaults come from the official
 * viewer's requestOfflineMessagesCoro, cross-checked against
 * LibreMetaverse's OfflineMessageHandlerCallback.
 */
class OfflineCodecTest {
    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val region = Uuid(77L, 88L)
    private val pair = Messages.imSessionId(agent, friend)

    @Test fun retrieveInstantMessagesIsAgentDataOnly() {
        val out = Messages.retrieveInstantMessages(agent, session)
        assertEquals(Msg.RetrieveInstantMessages, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(0, r.remaining)
    }

    /** One stored message as the capability serves it; override or drop keys per test. */
    private fun msg(vararg overrides: Pair<String, Any?>): Map<String, Any?> =
        mapOf(
            "from_agent_id" to friend,
            "from_agent_name" to "Buddy Friend",
            "to_agent_id" to agent,
            "region_id" to region,
            "dialog" to ImDialog.MESSAGE_FROM_AGENT,
            "transaction-id" to pair,
            "timestamp" to 1_700_000_000,
            "message" to "hello while you were out",
            "local_x" to 10.0,
            "local_y" to 20.0,
            "local_z" to 30.0,
        ) + overrides

    private fun bodyOf(root: Any?): ByteArray = Llsd.toXml(root).encodeToByteArray()

    @Test fun bareArrayShapeParses() {
        val parsed = OfflineMessagesProtocol.parseResponse(bodyOf(listOf(listOf(msg(), msg("message" to "second")))))
        assertEquals(2, parsed!!.size)
        val first = parsed[0]
        assertEquals(friend, first.fromAgentId)
        assertEquals(agent, first.toAgentId)
        assertEquals(region, first.regionId)
        assertEquals(ImDialog.MESSAGE_FROM_AGENT, first.dialog)
        assertEquals(pair, first.sessionId)
        assertEquals(1_700_000_000L, first.timestamp)
        assertEquals("Buddy Friend", first.fromName)
        assertEquals("hello while you were out", first.message)
        assertEquals("second", parsed[1].message)
    }

    @Test fun mapShapeParses() {
        val parsed = OfflineMessagesProtocol.parseResponse(bodyOf(mapOf("messages" to listOf(msg()))))
        assertEquals(1, parsed!!.size)
        assertEquals("hello while you were out", parsed[0].message)
    }

    @Test fun defaultsMatchTheViewer() {
        // No offline key (defaults to offline), no binary bucket (a
        // single zero byte), no from_group (false), position from the
        // local_* triple.
        val parsed = OfflineMessagesProtocol.parseResponse(bodyOf(listOf(listOf(msg()))))!!
        val m = parsed[0]
        assertEquals(1, m.offline)
        assertTrue(m.binaryBucket.contentEquals(byteArrayOf(0)))
        assertFalse(m.fromGroup)
        assertTrue(m.position.contentEquals(floatArrayOf(10f, 20f, 30f)))
    }

    @Test fun explicitFieldsWinOverDefaults() {
        val parsed =
            OfflineMessagesProtocol.parseResponse(
                bodyOf(
                    listOf(
                        listOf(
                            msg(
                                "offline" to 0,
                                "binary_bucket" to byteArrayOf(1, 2, 3),
                                "position" to listOf(1.5, 2.5, 3.5),
                            ),
                        ),
                    ),
                ),
            )!!
        val m = parsed[0]
        assertEquals(0, m.offline)
        assertTrue(m.binaryBucket.contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(m.position.contentEquals(floatArrayOf(1.5f, 2.5f, 3.5f)))
    }

    @Test fun fromGroupAcceptsAllThreeEncodings() {
        fun groupOf(v: Any?): Boolean =
            OfflineMessagesProtocol.parseResponse(bodyOf(listOf(listOf(msg("from_group" to v)))))!![0].fromGroup
        assertTrue(groupOf(true))
        assertTrue(groupOf(1))
        assertTrue(groupOf("Y"))
        assertFalse(groupOf(false))
        assertFalse(groupOf(0))
        assertFalse(groupOf("N"))
    }

    @Test fun taskMessageFallsBackToAssetIdForTheSession() {
        val asset = Uuid(99L, 111L)
        val task = msg("dialog" to ImDialog.MESSAGE_FROM_OBJECT, "transaction-id" to Uuid.ZERO, "asset_id" to asset)
        val parsed = OfflineMessagesProtocol.parseResponse(bodyOf(listOf(listOf(task))))!!
        assertEquals(asset, parsed[0].sessionId)
        // A real transaction id still wins for the same dialog.
        val withTxn = msg("dialog" to ImDialog.MESSAGE_FROM_OBJECT, "asset_id" to asset)
        assertEquals(pair, OfflineMessagesProtocol.parseResponse(bodyOf(listOf(listOf(withTxn))))!![0].sessionId)
    }

    @Test fun undecodableBodiesReturnNull() {
        assertNull(OfflineMessagesProtocol.parseResponse("this is not llsd".encodeToByteArray()))
        assertNull(OfflineMessagesProtocol.parseResponse(bodyOf(mapOf("something_else" to 1))))
        assertNull(OfflineMessagesProtocol.parseResponse(bodyOf(listOf(mapOf("not" to "messages")))))
        assertNull(OfflineMessagesProtocol.parseResponseResult("this is not llsd".encodeToByteArray()))
        assertNull(OfflineMessagesProtocol.parseResponseResult(bodyOf(mapOf("something_else" to 1))))
    }

    @Test fun malformedEntriesAreSkippedWithoutDroppingValidMessages() {
        // A message missing its sender cannot be delivered, but it must not discard sibling entries.
        val noSender = msg().toMutableMap().apply { remove("from_agent_id") }
        val singleBad = OfflineMessagesProtocol.parseResponseResult(bodyOf(listOf(listOf(noSender))))!!
        assertTrue(singleBad.messages.isEmpty())
        assertEquals(1, singleBad.skippedCount)

        // Mixed batch with non-map element and missing required fields preserves all valid messages in order.
        val missingDialog = msg().toMutableMap().apply { remove("dialog") }
        val mixed =
            listOf(
                msg("message" to "first"),
                "corrupted-not-a-map",
                msg("message" to "second"),
                noSender,
                missingDialog,
                msg("message" to "third"),
            )
        val parsedArray = OfflineMessagesProtocol.parseResponseResult(bodyOf(listOf(mixed)))!!
        assertEquals(listOf("first", "second", "third"), parsedArray.messages.map { it.message })
        assertEquals(3, parsedArray.skippedCount)

        val parsedMap = OfflineMessagesProtocol.parseResponseResult(bodyOf(mapOf("messages" to mixed)))!!
        assertEquals(listOf("first", "second", "third"), parsedMap.messages.map { it.message })
        assertEquals(3, parsedMap.skippedCount)

        // parseResponse delegates to parseResponseResult and returns the preserved valid messages.
        assertEquals(
            listOf("first", "second", "third"),
            OfflineMessagesProtocol.parseResponse(bodyOf(mapOf("messages" to mixed)))!!.map { it.message },
        )
    }

    @Test fun emptyBodiesAreAnEmptyBacklog() {
        assertEquals(emptyList<Any>(), OfflineMessagesProtocol.parseResponse(ByteArray(0)))
        assertEquals(0, OfflineMessagesProtocol.parseResponse(bodyOf(emptyList<Any>()))!!.size)
        assertEquals(0, OfflineMessagesProtocol.parseResponse(bodyOf(listOf(emptyList<Any>())))!!.size)
    }
}
