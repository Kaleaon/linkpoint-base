package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.ScriptPermission
import app.linkpoint.core.im.destinationFolderId
import app.linkpoint.core.im.offerResponseDialog
import app.linkpoint.core.im.parseAgentOfferBucket
import app.linkpoint.core.im.parseGotoUrlBucket
import app.linkpoint.core.im.parseGroupInviteBucket
import app.linkpoint.core.im.parseTaskOfferBucket
import app.linkpoint.core.im.toRawBytes
import app.linkpoint.core.im.uuidFromBytes
import app.linkpoint.core.im.validateLoadUrl
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-24 codec level: the offer bucket parsers, the reply-dialog
 * arithmetic, the destination-folder rule, and the wire shapes of
 * the three messages the chunk adds (ScriptDialog / ScriptQuestion /
 * LoadURL in, ScriptDialogReply / ScriptAnswerYes out) — all read
 * back field by field against message_template.msg.
 */
class OfferCodecTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val item = Uuid(1000L, 7L)
    private val folder = Uuid(1000L, 8L)

    // ---- buckets ------------------------------------------------------

    @Test fun agentOfferBucketDecodesTypeAndItem() {
        val bucket = byteArrayOf(6) + item.toRawBytes()
        val parsed = parseAgentOfferBucket(bucket)
        assertEquals(6, parsed?.assetType)
        assertEquals(item, parsed?.objectId)
    }

    @Test fun agentOfferBucketRejectsOtherSizes() {
        assertNull(parseAgentOfferBucket(ByteArray(16)))
        assertNull(parseAgentOfferBucket(ByteArray(18)))
        assertNull(parseAgentOfferBucket(ByteArray(0)))
    }

    @Test fun taskOfferBucketDecodesSingleByteAndLegacyString() {
        assertEquals(6, parseTaskOfferBucket(byteArrayOf(6)))
        // The pre-DRTSIM-451 string shape the viewer still salvages.
        assertEquals(10, parseTaskOfferBucket("10|something".encodeToByteArray()))
        assertEquals(-1, parseTaskOfferBucket("junk".encodeToByteArray()))
        assertEquals(-1, parseTaskOfferBucket(ByteArray(0)))
    }

    @Test fun groupInviteBucketDecodesBigEndianFeeAndRole() {
        val role = Uuid(2000L, 9L)
        val bucket = byteArrayOf(0, 0, 0x01, 0x2C) + role.toRawBytes() // fee 300
        val parsed = parseGroupInviteBucket(bucket)
        assertEquals(300, parsed?.fee)
        assertEquals(role, parsed?.roleId)
        assertNull(parseGroupInviteBucket(ByteArray(19)))
        assertNull(parseGroupInviteBucket(ByteArray(21)))
    }

    @Test fun gotoUrlBucketDropsTheTrailingNul() {
        assertEquals("https://example.com/x", parseGotoUrlBucket("https://example.com/x\u0000".encodeToByteArray()))
        assertEquals("https://example.com/x", parseGotoUrlBucket("https://example.com/x".encodeToByteArray()))
        assertNull(parseGotoUrlBucket(ByteArray(0)))
        assertNull(parseGotoUrlBucket(byteArrayOf(0)))
        assertNull(parseGotoUrlBucket("https://example.com/\u0000evil\u0000".encodeToByteArray()))
        assertNull(parseGotoUrlBucket("https://example.com\u0000\u0000".encodeToByteArray()))
        assertNull(parseGotoUrlBucket("file:///tmp/inert\u0000".encodeToByteArray()))
        assertNull(parseGotoUrlBucket("unsafe-scheme://inert\u0000".encodeToByteArray()))
    }

    @Test fun validateLoadUrlAllowsHttpAndHttpsOnly() {
        assertEquals("http://example.com", validateLoadUrl("http://example.com"))
        assertEquals("https://example.com/path?q=1#frag", validateLoadUrl("https://example.com/path?q=1#frag"))
        assertEquals("HTTPS://example.com/upper", validateLoadUrl("HTTPS://example.com/upper"))
        assertEquals("HTTP://example.com:8080/a", validateLoadUrl("  HTTP://example.com:8080/a  "))
        assertEquals("http://127.0.0.1:8080/local", validateLoadUrl("http://127.0.0.1:8080/local"))

        // Non-http(s) schemes and schemeless inputs are rejected.
        assertNull(validateLoadUrl("file:///tmp/inert-loadurl-marker"))
        assertNull(validateLoadUrl("javascript:alert(1)"))
        assertNull(validateLoadUrl("unsafe-scheme://inert-im28-marker"))
        assertNull(validateLoadUrl("ftp://example.com/file"))
        assertNull(validateLoadUrl("example.com/no-scheme"))
        assertNull(validateLoadUrl("http:example.com"))
        assertNull(validateLoadUrl(""))
        assertNull(validateLoadUrl("   "))

        // Embedded credentials, missing/invalid hosts, and control characters are rejected.
        assertNull(validateLoadUrl("https://user:pass@example.com"))
        assertNull(validateLoadUrl("https://user@example.com"))
        assertNull(validateLoadUrl("https://@example.com"))
        assertNull(validateLoadUrl("https://"))
        assertNull(validateLoadUrl("https:///path"))
        assertNull(validateLoadUrl("https://example.com:notaport/"))
        assertNull(validateLoadUrl("https://example.com/a\nb"))
        assertNull(validateLoadUrl("https://example.com/a\rb"))
        assertNull(validateLoadUrl("https://example.com\n"))
        assertNull(validateLoadUrl("https://example.com\u0000"))
        assertNull(validateLoadUrl("https://example.com/\u007F"))
    }

    @Test fun uuidRawBytesRoundTrip() {
        val id = Uuid(0x0123456789ABCDEFL, -0x123456789ABCDEFL)
        assertEquals(id, uuidFromBytes(id.toRawBytes(), 0))
        assertEquals(16, id.toRawBytes().size)
    }

    // ---- reply rules ----------------------------------------------------

    @Test fun offerResponseDialogIsPlusOnePlusTwo() {
        assertEquals(5, offerResponseDialog(4, accept = true))
        assertEquals(6, offerResponseDialog(4, accept = false))
        assertEquals(10, offerResponseDialog(9, accept = true))
        assertEquals(11, offerResponseDialog(9, accept = false))
        assertEquals(33, offerResponseDialog(32, accept = true))
        assertEquals(34, offerResponseDialog(32, accept = false))
    }

    @Test fun destinationFolderPrefersTheRootsTypedChild() {
        val root = Uuid(3000L, 1L)
        val textures = Uuid(3000L, 2L)
        val nestedTextures = Uuid(3000L, 3L)
        val state = InventoryState(
            rootId = root,
            folders = mapOf(
                root to InventoryFolder(root, null, "My Inventory", 8, 1),
                textures to InventoryFolder(textures, root, "Textures", 0, 1),
                nestedTextures to InventoryFolder(nestedTextures, textures, "Old Textures", 0, 1),
            ),
        )
        assertEquals(textures, destinationFolderId(state, 0))
        // An unknown type falls back to the root; so does a folder offer (type 8 = the root's own type).
        assertEquals(root, destinationFolderId(state, 99))
        assertEquals(root, destinationFolderId(state, 8))
        assertNull(destinationFolderId(InventoryState(), 0))
    }

    @Test fun scriptPermissionBitsMatchLsl() {
        assertEquals(0, ScriptPermission.NONE)
        assertEquals(2, ScriptPermission.DEBIT)
        assertEquals(4, ScriptPermission.TAKE_CONTROLS)
        assertEquals(16, ScriptPermission.TRIGGER_ANIMATION)
        assertEquals(4096, ScriptPermission.TELEPORT)
    }

    // ---- message parses ---------------------------------------------------

    @Test fun scriptDialogParsesWithAndWithoutOwnerData() {
        val objectId = Uuid(4000L, 1L)
        val owner = Uuid(4000L, 2L)
        fun body(withOwner: Boolean): ByteArray {
            val w = WireWriter().uuid(objectId).str1("Script").str1("Owner").str1("Door")
                .str2("Open?").s32(-4242).uuid(Uuid.ZERO).u8(2).str1("Yes").str1("No")
            if (withOwner) w.u8(1).uuid(owner)
            return w.toByteArray()
        }
        val with = Messages.parse(Msg.ScriptDialog, body(true)) as Incoming.ScriptDialog
        assertEquals(objectId, with.objectId)
        assertEquals("Door", with.objectName)
        assertEquals("Open?", with.message)
        assertEquals(-4242, with.chatChannel)
        assertEquals(listOf("Yes", "No"), with.buttons)
        assertEquals(owner, with.ownerId)

        val without = Messages.parse(Msg.ScriptDialog, body(false)) as Incoming.ScriptDialog
        assertNull(without.ownerId)
        assertEquals(listOf("Yes", "No"), without.buttons)
    }

    @Test fun scriptQuestionParsesQuestionsAndExperience() {
        val task = Uuid(5000L, 1L)
        val scriptItem = Uuid(5000L, 2L)
        val experience = Uuid(5000L, 3L)
        val questions = ScriptPermission.TRIGGER_ANIMATION or ScriptPermission.TELEPORT
        val body = WireWriter().uuid(task).uuid(scriptItem).str1("Elevator").str1("Some Owner")
            .s32(questions).uuid(experience).toByteArray()
        val parsed = Messages.parse(Msg.ScriptQuestion, body) as Incoming.ScriptQuestion
        assertEquals(task, parsed.taskId)
        assertEquals(scriptItem, parsed.itemId)
        assertEquals("Elevator", parsed.objectName)
        assertEquals(questions, parsed.questions)
        assertEquals(experience, parsed.experienceId)

        // Without the Experience tail the request reads as ordinary.
        val short = WireWriter().uuid(task).uuid(scriptItem).str1("Elevator").str1("Some Owner").s32(questions).toByteArray()
        val ordinary = Messages.parse(Msg.ScriptQuestion, short) as Incoming.ScriptQuestion
        assertEquals(Uuid.ZERO, ordinary.experienceId)
    }

    @Test fun loadUrlParses() {
        val objectId = Uuid(6000L, 1L)
        val owner = Uuid(6000L, 2L)
        val body = WireWriter().str1("Sign").uuid(objectId).uuid(owner).bool(true)
            .str1("Visit us").str1("https://example.com").toByteArray()
        val parsed = Messages.parse(Msg.LoadURL, body) as Incoming.LoadUrl
        assertEquals("Sign", parsed.objectName)
        assertEquals(objectId, parsed.objectId)
        assertEquals(owner, parsed.ownerId)
        assertTrue(parsed.ownerIsGroup)
        assertEquals("Visit us", parsed.message)
        assertEquals("https://example.com", parsed.url)
    }

    // ---- reply builders -----------------------------------------------------

    @Test fun scriptDialogReplyShape() {
        val out = Messages.scriptDialogReply(agent, sessionId, item, -4242, 1, "No")
        assertEquals(Msg.ScriptDialogReply, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(item, r.uuid())
        assertEquals(-4242, r.s32())
        assertEquals(1, r.s32())
        assertEquals("No", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun scriptAnswerYesShape() {
        val out = Messages.scriptAnswerYes(agent, sessionId, item, folder, ScriptPermission.TELEPORT)
        assertEquals(Msg.ScriptAnswerYes, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(item, r.uuid())
        assertEquals(folder, r.uuid())
        assertEquals(ScriptPermission.TELEPORT, r.s32())
        assertEquals(0, r.remaining)
    }
}
