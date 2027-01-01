package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLineResult
import app.linkpoint.core.filter.MessageRule
import app.linkpoint.core.filter.MessageSourceType
import app.linkpoint.core.filter.OmnifilterImportResult
import app.linkpoint.core.filter.OmnifilterNotecard
import app.linkpoint.core.filter.OmnifilterRuleSet
import app.linkpoint.core.filter.OmnifilterSettings
import app.linkpoint.core.im.toRawBytes
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Omnifilter + CmdLine end-to-end at the session level (U-65): the
 * chat/IM replace-or-drop hook, dialog auto-answer by label, textbox
 * auto-answer on the dialog's channel, inventory-offer auto-accept,
 * LoadURL suppression, the RLVa gate, notecard import, and the CmdLine
 * dispatch (dd / tph / calc / clrchat / offline behaviour). Scripted
 * socket only — no live sockets (Joe's rule). The live grid leg (chat
 * hook + a CmdLine word against the local OpenSim) is in DESIGN.md.
 */
class OmnifilterSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val friend = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val owner = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val objectId = Uuid.fromString("44444444-5555-6666-7777-888888888888")

    private fun skeleton() =
        listOf(
            InventoryFolder(root, null, "My Inventory", 8, 1),
        )

    private fun testHttp(): FakeHttp {
        val caps =
            mapOf<String, Any?>(
                "FetchInventoryDescendents2" to "http://test/fetch",
            )
        val http =
            FakeHttp { url, _ ->
                when {
                    url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                    url == "http://test/fetch" ->
                        HttpResponse(
                            200,
                            Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray(),
                        )
                    else -> HttpResponse(200, ByteArray(0))
                }
            }
        return http
    }

    private suspend fun connectReady(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        connect(
            session,
            socket,
            agent,
            sessionId,
            ConnectOptions(
                seedCapability = "http://test/seed",
                inventoryRootId = root,
                inventorySkeleton = skeleton(),
            ),
        )
    }

    /** An inbound ChatFromSimulator in template order. */
    private fun chatPacket(
        seq: Int,
        fromName: String,
        sourceId: Uuid,
        ownerId: Uuid,
        sourceType: Int,
        text: String,
    ) = packet(
        seq,
        Msg.ChatFromSimulator,
        WireWriter()
            .str1(fromName)
            .uuid(sourceId)
            .uuid(ownerId)
            .u8(sourceType)
            .u8(1)
            .u8(1)
            .vec3(0f, 0f, 0f)
            .str2(text)
            .toByteArray(),
    )

    /** An inbound ImprovedInstantMessage in template order. */
    private fun imPacket(
        seq: Int,
        from: Uuid,
        fromName: String,
        dialog: Int,
        imSession: Uuid,
        text: String,
        bucket: ByteArray = ByteArray(0),
        fromGroup: Boolean = false,
    ) = packet(
        seq,
        Msg.ImprovedInstantMessage,
        WireWriter()
            .uuid(from)
            .uuid(sessionId)
            .bool(fromGroup)
            .uuid(agent)
            .u32(0)
            .uuid(Uuid.ZERO)
            .vec3(0f, 0f, 0f)
            .u8(0)
            .u8(dialog)
            .uuid(imSession)
            .u32(0)
            .str1(fromName)
            .str2(text)
            .bin2(bucket)
            .u32(0)
            .toByteArray(),
    )

    /** An inbound ScriptDialog in template order. */
    private fun dialogPacket(
        seq: Int,
        buttons: List<String>,
        channel: Int = 42,
    ) = packet(
        seq,
        Msg.ScriptDialog,
        WireWriter()
            .uuid(objectId)
            .str1("Vendor")
            .str1("")
            .str1("Vendor Box")
            .str2("Buy this?")
            .s32(channel)
            .uuid(Uuid.ZERO)
            .u8(buttons.size)
            .apply { buttons.forEach { str1(it) } }
            .u8(1)
            .uuid(owner)
            .toByteArray(),
    )

    /** An inbound LoadURL in template order. */
    private fun loadUrlPacket(seq: Int) =
        packet(
            seq,
            Msg.LoadURL,
            WireWriter()
                .str1("Vendor Box")
                .uuid(objectId)
                .uuid(owner)
                .bool(false)
                .str1("Click here")
                .str1("https://example.com")
                .toByteArray(),
        )

    /** The (channel, buttonIndex, label) of a sent ScriptDialogReply body. */
    private fun dialogReplyOf(body: ByteArray): Triple<Int, Int, String> {
        val r = WireReader(body)
        r.uuid()
        r.uuid()
        r.uuid()
        return Triple(r.s32(), r.s32(), r.str1())
    }

    /** The (text, channel) of a sent ChatFromViewer body. */
    private fun chatFromViewerOf(body: ByteArray): Pair<String, Int> {
        val r = WireReader(body)
        r.uuid()
        r.uuid()
        val text = r.str2()
        r.u8()
        return text to r.s32()
    }

    /** The dialog code of a sent ImprovedInstantMessage body. */
    private fun imDialogOf(body: ByteArray): Int {
        val r = WireReader(body)
        r.uuid()
        r.uuid()
        r.bool()
        r.uuid()
        r.u32()
        r.uuid()
        r.vec3()
        r.u8()
        return r.u8()
    }

    private fun filterSettings(vararg rules: MessageRule) =
        OmnifilterSettings(
            enabled = true,
            selectedRuleSet = "Default",
            ruleSets = listOf(OmnifilterRuleSet("Default", rules.toList())),
        )

    private fun chatTexts(session: ViewerSession) = session.chat.value.map { it.text }

    @Test fun chatReplaceRewritesLocalChat() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(name = "spam", enabled = true, content = "spam", chatReplace = "filtered"),
                    ),
                )
                socket.enqueue(chatPacket(2, "Neighbour", friend, friend, 1, "this is spam here"))
                await("replaced line delivered") { chatTexts(session).any { it.startsWith("Omnifilter Replacement:") } }
                assertEquals(listOf("Omnifilter Replacement: [filtered]"), chatTexts(session))
                assertEquals(1, session.filterLog.value.size)
                assertTrue(
                    session.filterLog.value
                        .first()
                        .action
                        .contains("Replaced"),
                )
            } finally {
                scope.cancel()
            }
        }

    @Test fun emptyReplaceDropsLocalChat() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(name = "spam", enabled = true, content = "spam", chatReplace = ""),
                    ),
                )
                socket.enqueue(chatPacket(2, "Neighbour", friend, friend, 1, "spam spam spam"))
                Thread.sleep(500)
                assertTrue(chatTexts(session).isEmpty())
                assertEquals(1, session.filterLog.value.size)
                assertTrue(
                    session.filterLog.value
                        .first()
                        .action
                        .contains("Dropped"),
                )
            } finally {
                scope.cancel()
            }
        }

    @Test fun filterIsOffByDefault() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                assertFalse(session.omnifilterSettings.value.enabled)
                socket.enqueue(chatPacket(2, "Neighbour", friend, friend, 1, "spam spam spam"))
                await("unfiltered line delivered") { chatTexts(session).contains("spam spam spam") }
                assertTrue(session.filterLog.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test fun imReplaceDropsAndSkipsHistory() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(name = "spam", enabled = true, content = "spam", chatReplace = ""),
                    ),
                )
                socket.enqueue(imPacket(2, friend, "Buddy Friend", 0, Uuid(900L, 9L), "spam for you"))
                Thread.sleep(500)
                assertTrue(chatTexts(session).isEmpty())
                assertEquals(1, session.filterLog.value.size)
            } finally {
                scope.cancel()
            }
        }

    @Test fun scriptDialogAutoAnswersByLabel() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "vendor",
                            enabled = true,
                            content = "Ignore",
                            buttonReply = "Ignore",
                            types = setOf(MessageSourceType.DIALOG),
                        ),
                    ),
                )
                socket.enqueue(dialogPacket(2, listOf("Buy", "Ignore")))
                await("dialog reply on the wire") { sentPackets(socket, Msg.ScriptDialogReply).isNotEmpty() }
                assertEquals(
                    Triple(42, 1, "Ignore"),
                    dialogReplyOf(sentPackets(socket, Msg.ScriptDialogReply).first().body),
                )
                assertTrue(session.offers.value.isEmpty())
                assertEquals(1, session.filterLog.value.size)
            } finally {
                scope.cancel()
            }
        }

    @Test fun scriptDialogWithUnknownLabelSurfaces() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "vendor",
                            enabled = true,
                            content = "Buy",
                            buttonReply = "Refund",
                            types = setOf(MessageSourceType.DIALOG),
                        ),
                    ),
                )
                socket.enqueue(dialogPacket(2, listOf("Buy", "Ignore")))
                await("dialog surfaces") { session.offers.value.isNotEmpty() }
                assertTrue(sentPackets(socket, Msg.ScriptDialogReply).isEmpty())
                assertEquals(1, session.filterLog.value.size)
                assertTrue(
                    session.filterLog.value
                        .first()
                        .action
                        .contains("No button"),
                )
            } finally {
                scope.cancel()
            }
        }

    @Test fun textboxDialogAutoAnswersOnChannel() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "box",
                            enabled = true,
                            content = "Buy",
                            textBoxReply = "yes",
                            types = setOf(MessageSourceType.DIALOG),
                        ),
                    ),
                )
                socket.enqueue(dialogPacket(2, emptyList(), channel = 7))
                await("textbox reply on the wire") { sentPackets(socket, Msg.ChatFromViewer).isNotEmpty() }
                val sent = sentPackets(socket, Msg.ChatFromViewer).first()
                assertEquals("yes" to 7, chatFromViewerOf(sent.body))
                assertTrue(session.offers.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test fun textboxDialogEmptyReplySendsTrue() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "box",
                            enabled = true,
                            content = "Buy",
                            textBoxReply = "",
                            types = setOf(MessageSourceType.DIALOG),
                        ),
                    ),
                )
                socket.enqueue(dialogPacket(2, emptyList(), channel = 7))
                await("textbox reply on the wire") { sentPackets(socket, Msg.ChatFromViewer).isNotEmpty() }
                val sent = sentPackets(socket, Msg.ChatFromViewer).first()
                // An empty textbox reply submits a blank — carried as boolean "true" (Firestorm).
                assertEquals("true" to 7, chatFromViewerOf(sent.body))
            } finally {
                scope.cancel()
            }
        }

    @Test fun inventoryOfferAutoAccepts() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "gifts",
                            enabled = true,
                            content = "hat",
                            buttonReply = "Accept",
                            types = setOf(MessageSourceType.OFFER),
                        ),
                    ),
                )
                val bucket = byteArrayOf(0) + objectId.toRawBytes()
                socket.enqueue(imPacket(2, friend, "Buddy Friend", 4, Uuid(901L, 9L), "A cool hat", bucket))
                await("offer answered") { sentPackets(socket, Msg.ImprovedInstantMessage).isNotEmpty() }
                // Accept for an inventory offer is the offer's dialog + 1 (4 -> 5).
                val sent = sentPackets(socket, Msg.ImprovedInstantMessage).first()
                assertEquals(5, imDialogOf(sent.body))
                assertTrue(session.offers.value.isEmpty())
                assertTrue(chatTexts(session).none { it.contains("offered you an item") })
            } finally {
                scope.cancel()
            }
        }

    @Test fun loadUrlOfferIsSuppressed() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "urls",
                            enabled = true,
                            content = "Click",
                            types = setOf(MessageSourceType.LOAD_URL),
                        ),
                    ),
                )
                socket.enqueue(loadUrlPacket(2))
                Thread.sleep(500)
                assertTrue(session.offers.value.isEmpty())
                assertTrue(chatTexts(session).none { it.contains("web page offer") })
                assertEquals(1, session.filterLog.value.size)
                assertTrue(
                    session.filterLog.value
                        .first()
                        .action
                        .contains("Suppressed"),
                )
            } finally {
                scope.cancel()
            }
        }

    @Test fun rlvaGateBlocksAutoReplyAndOfferSurfaces() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.setMacroEnforcement(
                    object : MacroEnforcement {
                        override fun check(action: String) = EnforcementDecision.Deny("RLVa: no chat")
                    },
                )
                session.updateOmnifilterSettings(
                    filterSettings(
                        MessageRule(
                            name = "vendor",
                            enabled = true,
                            content = "Ignore",
                            buttonReply = "Ignore",
                            types = setOf(MessageSourceType.DIALOG),
                        ),
                    ),
                )
                socket.enqueue(dialogPacket(2, listOf("Buy", "Ignore")))
                await("dialog surfaces despite the rule") { session.offers.value.isNotEmpty() }
                assertTrue(sentPackets(socket, Msg.ScriptDialogReply).isEmpty())
                assertTrue(session.filterLog.value.any { it.action.contains("blocked by enforcement") })
            } finally {
                scope.cancel()
            }
        }

    @Test fun notecardImportRejectsDuplicateName() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                val body =
                    OmnifilterNotecard.serialize(
                        OmnifilterRuleSet(
                            "Imported",
                            listOf(
                                MessageRule(name = "a", enabled = true, content = "hi"),
                            ),
                        ),
                    )
                val first = session.importOmnifilterRuleSet("Imported", body)
                assertTrue(first is OmnifilterImportResult.Imported)
                val second = session.importOmnifilterRuleSet("Imported", body)
                assertTrue(second is OmnifilterImportResult.Rejected)
                assertTrue((second as OmnifilterImportResult.Rejected).reason.contains("already exists"))
                val bad = session.importOmnifilterRuleSet("Bad", "not a notecard")
                assertTrue(bad is OmnifilterImportResult.Rejected)
                assertEquals(
                    1,
                    session.exportOmnifilterRuleSet("Imported")?.let { OmnifilterNotecard.parse(it)?.rules?.size },
                )
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineDdSetsDrawDistance() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                val result = session.runChatCommand("dd 300")
                assertTrue(result is CmdLineResult.Consumed)
                assertEquals("Draw distance 300.0 m", (result as CmdLineResult.Consumed).report)
                assertEquals(300f, session.drawDistanceMeters())
                // Clamped to the Linkpoint range (D65.10).
                session.runChatCommand("dd 5000")
                assertEquals(1024f, session.drawDistanceMeters())
                session.runChatCommand("dd 1")
                assertEquals(16f, session.drawDistanceMeters())
                // Relative form.
                session.runChatCommand("dd +10")
                assertEquals(26f, session.drawDistanceMeters())
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineTphSendsTeleportHome() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                val result = session.runChatCommand("tph")
                assertTrue(result is CmdLineResult.Consumed)
                assertEquals("Teleporting home", (result as CmdLineResult.Consumed).report)
                await("teleport home on the wire") { sentPackets(socket, Msg.TeleportLandmarkRequest).isNotEmpty() }
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineCalcAndClrchatWorkOffline() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                val calc = session.runChatCommand("calc 2 + 3 * 4")
                assertEquals(CmdLineResult.Consumed("calc: 2 + 3 * 4 = 14"), calc)
                val unknown = session.runChatCommand("hello world")
                assertEquals(CmdLineResult.NotACommand, unknown)
                val offline = session.runChatCommand("tph")
                assertEquals(CmdLineResult.Consumed("Not connected to Second Life"), offline)
                val dice = session.runChatCommand("rolld")
                assertTrue(dice is CmdLineResult.Consumed)
                assertTrue((dice as CmdLineResult.Consumed).report.startsWith("Rolled 1d6:"))
                val clear = session.runChatCommand("clrchat")
                assertEquals(CmdLineResult.Consumed("Chat cleared"), clear)
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineDisabledSendsAsChat() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                session.updateCmdLineSettings(
                    app.linkpoint.core.cmdline.CmdLineSettings.DEFAULT
                        .copy(enabled = false),
                )
                val consumed = session.sendChatLine("dd 300")
                assertFalse(consumed)
                await("line sent as chat") { sentPackets(socket, Msg.ChatFromViewer).isNotEmpty() }
                val sent = sentPackets(socket, Msg.ChatFromViewer).first()
                assertEquals("dd 300" to 0, chatFromViewerOf(sent.body))
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineSendChatLineConsumesCommands() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                val consumed = session.sendChatLine("calc 1 + 1")
                assertTrue(consumed)
                assertTrue(sentPackets(socket, Msg.ChatFromViewer).isEmpty())
                await("report as a system line") { chatTexts(session).any { it == "calc: 1 + 1 = 2" } }
            } finally {
                scope.cancel()
            }
        }

    @Test fun cmdLineBwClampsAndReports() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            try {
                connectReady(session, socket)
                val default = session.bandwidthKbps()
                assertTrue(default in 1400..1500)
                val set = session.runChatCommand("bw 500")
                assertEquals(CmdLineResult.Consumed("Bandwidth 500 KBPS"), set)
                assertEquals(500, session.bandwidthKbps())
                session.runChatCommand("bw 99999")
                assertEquals(3000, session.bandwidthKbps())
                session.runChatCommand("bw 1")
                assertEquals(50, session.bandwidthKbps())
            } finally {
                scope.cancel()
            }
        }
}
