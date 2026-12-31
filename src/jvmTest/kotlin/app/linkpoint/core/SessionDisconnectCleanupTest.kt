package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLineSettings
import app.linkpoint.core.directory.DirectoryPage
import app.linkpoint.core.directory.PlaceHit
import app.linkpoint.core.env.RegionEnvironment
import app.linkpoint.core.filter.FilterLogEntry
import app.linkpoint.core.filter.OmnifilterSettings
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.im.LiveOccurrence
import app.linkpoint.core.im.LiveTimeSource
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.Buddy
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.macro.MacroSettings
import app.linkpoint.core.mode.TextModeSettings
import app.linkpoint.core.mode.ViewerMode
import app.linkpoint.core.mode.ViewerModeState
import app.linkpoint.core.model.AvatarProfile
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.model.MediaPlayback
import app.linkpoint.core.model.MediaState
import app.linkpoint.core.model.ParcelInfo
import app.linkpoint.core.model.ParcelMedia
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteFlags
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.MapBlockInfo
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.render.RenderExceptions
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.render.VisualMuteSettings
import app.linkpoint.core.scene.AnimeshSettings
import app.linkpoint.core.scene.CameraMode
import app.linkpoint.core.scene.CameraPresetSettings
import app.linkpoint.core.scene.CameraState
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.voice.VoiceProcessingSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Disconnect cleanup contract tests across logout(), KickUser, watchdog(), and failed connect(). */
class SessionDisconnectCleanupTest {
    private val noHttp = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun llsdOk(value: Any) = HttpResponse(200, Llsd.toXml(value).toByteArray())

    private suspend fun <T> eventually(
        timeoutMs: Long = 8000,
        f: () -> T?,
    ): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            f()?.let { return it }
            delay(25)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    private fun login(
        port: Int,
        agent: Uuid,
        friend: Uuid = Uuid.random(),
        seed: String = "",
    ) = LoginResult(
        agentId = agent.toString(),
        sessionId = Uuid.random().toString(),
        secureSessionId = "",
        circuitCode = 99,
        simIp = "127.0.0.1",
        simPort = port,
        seedCapability = seed,
        firstName = "Test",
        lastName = "Resident",
        regionX = 256000,
        regionY = 256256,
        message = "",
        buddies = listOf(Buddy(friend.toString(), 1, 1)),
        inventoryRootId = Uuid.random().toString(),
        inventorySkeleton = listOf(InventoryFolder(Uuid.random(), Uuid.ZERO, "Objects", 6, 1)),
        mfaHash = null,
        raw = emptyMap(),
    )

    private fun populatePrivateState(
        session: ViewerSession,
        agentId: Uuid,
    ): Uuid {
        val otherId = Uuid.random()
        val groupId = Uuid.random()
        populatePrivateFlows(session, agentId, otherId, groupId)
        populatePrivateStores(session, agentId, otherId, groupId)
        return populateSceneOverridesAndFlags(session)
    }

    private fun populatePrivateFlows(
        session: ViewerSession,
        agentId: Uuid,
        otherId: Uuid,
        groupId: Uuid,
    ) {
        val itemId = Uuid.random()
        val folderId = Uuid.random()
        session.ctx._balance.value = 12345
        session.ctx._groups.value = listOf(GroupInfo(groupId, "Secret Group", true))
        session.ctx._offers.value = listOf(PendingOffer.Friend(Uuid.random(), otherId, "Alice", "Be my friend?"))
        session.ctx._parcel.value =
            ParcelInfo(
                localId = 7,
                name = "Private Home",
                description = "Secret parcel",
                areaSqm = 512,
                ownerId = agentId,
                maxPrims = 117,
                totalPrims = 12,
                musicUrl = "https://music.example/stream",
                mediaUrl = "https://media.example/video",
            )
        session.ctx._parcelMedia.value =
            ParcelMedia(
                url = "https://media.example/video",
                mediaId = Uuid.random(),
                autoScale = true,
                type = "video/mp4",
                description = "Media",
                width = 640,
                height = 480,
                loop = true,
            )
        session.ctx._mediaPlayback.value = MediaPlayback(MediaState.PLAYING, 42f, true)
        session.ctx._orphanedItems.value =
            listOf(InventoryItem(itemId, folderId, "Private Note", 7, 7, "", Uuid.random()))
        session.ctx._orphanedFolders.value = listOf(InventoryFolder(folderId, Uuid.ZERO, "Orphan Folder", -1, 1))
        session.ctx._activeConversation.value = otherId
        session.ctx._capabilities.value = mapOf("EventQueueGet" to "https://caps.example/eq")
        session.ctx._filterLog.value = listOf(FilterLogEntry(1000L, "rule", "blocked"))
    }

    private fun populatePrivateStores(
        session: ViewerSession,
        agentId: Uuid,
        otherId: Uuid,
        groupId: Uuid,
    ) {
        session.transactionHistory.record(
            MoneyTransaction(5001, agentId, false, otherId, false, 250, "Private purchase", true),
            agentId,
            12345,
            1000L,
        )
        session.conversationStore.noteInbound(otherId, otherId, active = false, nowMs = 1000L)
        session.chatHistoryStore.recordLive(
            otherId,
            LiveOccurrence("Private DM", "Private DM", otherId, "Alice", 1000L, LiveTimeSource.RECEIPT),
            1000L,
        )
        session.muteStore.replaceAll(listOf(MuteEntry(MuteType.RESIDENT, otherId, "Muted Person", MuteFlags.ALL)))
        session.profileStore.putProperties(
            AvatarProfile(otherId, "Private bio", "2020-01-01", null, "", 0L),
        )
        session.groupStore.applyNotice(
            GroupNotice(Uuid.random(), groupId, "Alice", "Secret Notice", "Body", 1000L),
        )
        session.directoryStore.recordPlaces(
            DirectoryPage(
                queryId = Uuid.random(),
                queryStart = 0,
                hits = listOf(PlaceHit(Uuid.random(), "Secret Club", forSale = false, auction = false, dwell = 10f)),
                status = 0,
            ),
        )
    }

    private fun populateSceneOverridesAndFlags(session: ViewerSession): Uuid {
        val derenderedObjectId = Uuid.random()
        session.derender(derenderedObjectId)
        session.ctx.drawDistanceOverrideMeters = 256f
        session.ctx.bandwidthKbps = 1500
        session.updateCameraState(
            CameraState(
                position = Vec3(10f, 20f, 30f),
                rotation = Quat.IDENTITY,
                focus = Vec3(11f, 20f, 30f),
                fovRadians = 1.2f,
                mode = CameraMode.Orbit,
            ),
        )
        session.ctx._environment.value = RegionEnvironment(emptyMap(), 14400.0, 0.0)
        session.ctx.legacyPoseAnimation = Uuid.random()
        session.ctx.offlineMessagesRequested = true
        session.ctx.chatHistoryRequested = true
        session.ctx.orphanRecoveryDone = true
        return derenderedObjectId
    }

    private fun assertAllSessionStateCleared(
        session: ViewerSession,
        derenderedObjectId: Uuid? = null,
    ) {
        assertEquals(ConnectionState.DISCONNECTED, session.state.value)
        assertNull(session.currentCircuit)
        assertPrivateFlowsCleared(session)
        assertStoresAndSceneCleared(session, derenderedObjectId)
        assertIdentityAndFlagsCleared(session)
    }

    private fun assertPrivateFlowsCleared(session: ViewerSession) {
        assertTrue("chat must be empty", session.chat.value.isEmpty())
        assertTrue("friends must be empty", session.friends.value.isEmpty())
        assertEquals("inventory must be empty", InventoryState(), session.inventory.value)
        assertNull("balance must be null", session.balance.value)
        assertTrue("groups must be empty", session.groups.value.isEmpty())
        assertTrue("offers must be empty", session.offers.value.isEmpty())
        assertNull("region must be null", session.region.value)
        assertNull("parcel must be null", session.parcel.value)
        assertNull("parcelMedia must be null", session.parcelMedia.value)
        assertEquals("mediaPlayback must reset", MediaPlayback(), session.mediaPlayback.value)
        assertTrue("orphanedItems must be empty", session.orphanedItems.value.isEmpty())
        assertTrue("orphanedFolders must be empty", session.orphanedFolders.value.isEmpty())
        assertNull("activeConversation must be null", session.activeConversation.value)
        assertTrue("capabilities must be empty", session.capabilities.value.isEmpty())
        assertTrue("filterLog must be empty", session.filterLog.value.isEmpty())
        assertTrue("nearby must be empty", session.nearby.value.isEmpty())
        assertNull("teleportSession must be null", session.teleportSession.value)
    }

    private fun assertStoresAndSceneCleared(
        session: ViewerSession,
        derenderedObjectId: Uuid?,
    ) {
        assertTrue(
            "transactionHistory must be empty",
            session.transactionHistory.entries.value
                .isEmpty(),
        )
        assertEquals("conversationStore must be empty", 0, session.conversationStore.totalUnread)
        assertTrue(
            "chatHistoryStore must be empty",
            session.chatHistoryStore.histories.value
                .isEmpty(),
        )
        assertTrue(
            "muteStore must be empty",
            session.muteStore.entries.value
                .isEmpty(),
        )
        assertTrue(
            "profileStore must be empty",
            session.profileStore.profiles.value
                .isEmpty(),
        )
        assertTrue(
            "groupStore notices must be empty",
            session.groupStore.notices.value
                .isEmpty(),
        )
        assertTrue(
            "nameStore must be empty",
            session.nameStore.names.value
                .isEmpty(),
        )
        assertNull("directoryStore placesPage must be null", session.directoryStore.placesPage.value)
        assertNull("directoryStore eventsPage must be null", session.directoryStore.eventsPage.value)
        assertNull("directoryStore peoplePage must be null", session.directoryStore.peoplePage.value)

        assertTrue("scene must be empty", session.scene.snapshot().isEmpty())
        if (derenderedObjectId != null) {
            assertFalse("derenderStore must be cleared", session.isDerendered(derenderedObjectId))
        }
        assertSame("environment must reset to FALLBACK", RegionEnvironment.FALLBACK, session.environment.value)
        assertNull("drawDistanceOverrideMeters must reset to null", session.ctx.drawDistanceOverrideMeters)
        assertEquals(
            "bandwidthKbps must reset to default",
            session.ctx.defaultBandwidthKbps(),
            session.ctx.bandwidthKbps,
        )
        assertEquals(
            "cameraState must reset to DEFAULT_STATE",
            CameraPresetSettings.DEFAULT_STATE,
            session.cameraState.value,
        )
        assertNull("legacyPoseAnimation must reset to null", session.ctx.legacyPoseAnimation)
    }

    private fun assertIdentityAndFlagsCleared(session: ViewerSession) {
        assertNull("login must be null", session.ctx.login)
        assertNull("selfId must be null", session.selfId)
        assertNull("selfName must be null", session.selfName)
        assertFalse("isAgentIdInitialized must be false", session.ctx.isAgentIdInitialized)
        assertNull("voice.localAgentId must be null", session.voice.localAgentId)
        assertFalse("offlineMessagesRequested must be false", session.ctx.offlineMessagesRequested)
        assertFalse("chatHistoryRequested must be false", session.ctx.chatHistoryRequested)
        assertFalse("orphanRecoveryDone must be false", session.ctx.orphanRecoveryDone)
    }

    private data class AccountPreferencesSnapshot(
        val viewerMode: ViewerModeState,
        val renderSettings: RenderSettings,
        val renderExceptions: RenderExceptions,
        val animeshSettings: AnimeshSettings,
        val macroSettings: MacroSettings,
        val textModeSettings: TextModeSettings,
        val cameraPresetSettings: CameraPresetSettings,
        val voiceProcessingSettings: VoiceProcessingSettings,
        val languagePreference: LanguagePreference,
        val omnifilterSettings: OmnifilterSettings,
        val cmdLineSettings: CmdLineSettings,
        val blacklistedAsset: Uuid,
    )

    private fun configureAccountPreferences(session: ViewerSession): AccountPreferencesSnapshot {
        val blacklistedAsset = Uuid.random()
        session.setViewerMode(ViewerMode.Extended)
        session.ctx._renderSettings.value = RenderSettings.DEFAULT.copy(maxNonImpostors = 24)
        session.ctx._renderExceptions.value = RenderExceptions(mapOf(Uuid.random() to VisualMuteSettings.ALWAYS_RENDER))
        session.ctx._animeshSettings.value = AnimeshSettings.DEFAULT.copy(allowLeftClick = true)
        session.updateMacroSettings(MacroSettings.DEFAULT.copy(commandPrefix = "/run"))
        session.updateTextModeSettings(TextModeSettings.DEFAULT.copy(noAssetFetch = true))
        session.updateCameraPresetSettings(CameraPresetSettings.DEFAULT.copy(activeName = "Front View"))
        session.updateVoiceProcessingSettings(VoiceProcessingSettings.DEFAULT.copy(echoCancellation = false))
        session.updateLanguagePreference(LanguagePreference(language = "fr"))
        session.updateOmnifilterSettings(OmnifilterSettings(enabled = true))
        session.updateCmdLineSettings(CmdLineSettings.DEFAULT.copy(enabled = false))
        session.blacklistAsset(blacklistedAsset)
        return AccountPreferencesSnapshot(
            viewerMode = session.viewerMode.value.copy(firstRun = false),
            renderSettings = session.renderSettings.value,
            renderExceptions = session.renderExceptions.value,
            animeshSettings = session.animeshSettings.value,
            macroSettings = session.macroSettings.value,
            textModeSettings = session.textModeSettings.value,
            cameraPresetSettings = session.cameraPresetSettings.value,
            voiceProcessingSettings = session.voiceProcessingSettings.value,
            languagePreference = session.languagePreference.value,
            omnifilterSettings = session.omnifilterSettings.value,
            cmdLineSettings = session.cmdLineSettings.value,
            blacklistedAsset = blacklistedAsset,
        )
    }

    private fun assertAccountPreferencesPreserved(
        session: ViewerSession,
        expected: AccountPreferencesSnapshot,
    ) {
        assertEquals(expected.viewerMode, session.viewerMode.value)
        assertEquals(expected.renderSettings, session.renderSettings.value)
        assertEquals(expected.renderExceptions, session.renderExceptions.value)
        assertEquals(expected.animeshSettings, session.animeshSettings.value)
        assertEquals(expected.macroSettings, session.macroSettings.value)
        assertEquals(expected.textModeSettings, session.textModeSettings.value)
        assertEquals(expected.cameraPresetSettings, session.cameraPresetSettings.value)
        assertEquals(expected.voiceProcessingSettings, session.voiceProcessingSettings.value)
        assertEquals(expected.languagePreference, session.languagePreference.value)
        assertEquals(expected.omnifilterSettings, session.omnifilterSettings.value)
        assertEquals(expected.cmdLineSettings, session.cmdLineSettings.value)
        assertTrue("assetBlacklist must survive disconnect", session.isBlacklisted(expected.blacklistedAsset))
    }

    private fun registerInFlightWaiters(session: ViewerSession): List<CompletableDeferred<*>> {
        val key = Uuid.random()
        val profileWait = CompletableDeferred<Incoming.AvatarProperties>()
        val interestsWait = CompletableDeferred<Incoming.AvatarInterests>()
        val profileGroupsWait = CompletableDeferred<Incoming.AvatarGroups>()
        val picksWait = CompletableDeferred<Incoming.AvatarPicks>()
        val pickInfoWait = CompletableDeferred<Incoming.PickInfo>()
        val classifiedsWait = CompletableDeferred<Incoming.AvatarClassifieds>()
        val classifiedInfoWait = CompletableDeferred<Incoming.ClassifiedInfo>()
        val notesWait = CompletableDeferred<Incoming.AvatarNotes>()
        val peopleWait = CompletableDeferred<List<app.linkpoint.core.names.PeopleHit>>()
        val placesWait = CompletableDeferred<Pair<List<PlaceHit>, Int>>()
        val eventsWait = CompletableDeferred<Pair<List<app.linkpoint.core.directory.EventHit>, Int>>()
        val propertiesWait = CompletableDeferred<app.linkpoint.core.scene.ObjectProperties>()
        val createItemWait = CompletableDeferred<InventoryItem>()
        val movementWait = CompletableDeferred<Unit>()
        val mapWait = CompletableDeferred<List<MapBlockInfo>>()

        session.ctx.profileWaits[key] = profileWait
        session.ctx.interestsWaits[key] = interestsWait
        session.ctx.profileGroupsWaits[key] = profileGroupsWait
        session.ctx.picksWaits[key] = picksWait
        session.ctx.pickInfoWaits[key] = pickInfoWait
        session.ctx.classifiedsWaits[key] = classifiedsWait
        session.ctx.classifiedInfoWaits[key] = classifiedInfoWait
        session.ctx.notesWaits[key] = notesWait
        session.ctx.peopleWaits[key] = peopleWait
        session.ctx.placesWaits[key] = placesWait
        session.ctx.eventsWaits[key] = eventsWait
        session.ctx.propertiesWaits[key] = propertiesWait
        session.ctx.createItemWaiters[key] = createItemWait
        session.ctx.movementDone = movementWait
        session.ctx.mapReply = mapWait

        return listOf(
            profileWait,
            interestsWait,
            profileGroupsWait,
            picksWait,
            pickInfoWait,
            classifiedsWait,
            classifiedInfoWait,
            notesWait,
            peopleWait,
            placesWait,
            eventsWait,
            propertiesWait,
            createItemWait,
            movementWait,
            mapWait,
        )
    }

    private fun assertAllWaiterMapsEmpty(session: ViewerSession) {
        assertEquals(0, session.ctx.profileWaits.size)
        assertEquals(0, session.ctx.interestsWaits.size)
        assertEquals(0, session.ctx.profileGroupsWaits.size)
        assertEquals(0, session.ctx.picksWaits.size)
        assertEquals(0, session.ctx.pickInfoWaits.size)
        assertEquals(0, session.ctx.classifiedsWaits.size)
        assertEquals(0, session.ctx.classifiedInfoWaits.size)
        assertEquals(0, session.ctx.notesWaits.size)
        assertEquals(0, session.ctx.peopleWaits.size)
        assertEquals(0, session.ctx.placesWaits.size)
        assertEquals(0, session.ctx.eventsWaits.size)
        assertEquals(0, session.ctx.propertiesWaits.size)
        assertEquals(0, session.ctx.createItemWaiters.size)
        assertNull(session.ctx.movementDone)
        assertNull(session.ctx.logoutDone)
        assertNull(session.ctx.mapReply)
    }

    @Test
    fun logoutClearsAllPrivateStateAndPreservesAccountPreferencesAndFlowIdentity() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val http =
                    FakeHttp { url, _ ->
                        when {
                            url.endsWith("/seed") -> llsdOk(mapOf("EventQueueGet" to "http://caps.test/eq"))
                            url.endsWith("/eq") -> {
                                Thread.sleep(25)
                                HttpResponse(499, ByteArray(0))
                            }
                            else -> HttpResponse(404, ByteArray(0))
                        }
                    }
                val s = ViewerSession(http, sc)
                val initialFlows =
                    listOf(
                        s.chat,
                        s.friends,
                        s.inventory,
                        s.balance,
                        s.groups,
                        s.offers,
                        s.capabilities,
                        s.region,
                        s.parcel,
                    )
                val expectedPrefs = configureAccountPreferences(s)

                s.connect(login(sim.socket.localPort, sim.agent, sim.friend, "http://caps.test/seed"))
                eventually { s.scene.get(5) }
                eventually { s.chat.value.firstOrNull { it.text == "welcome" } }
                eventually { s.region.value?.takeIf { it.name == "Testville" } }
                val derenderedId = populatePrivateState(s, sim.agent)

                assertNotNull(s.selfId)
                assertEquals("Test Resident", s.selfName)
                assertEquals(sim.agent, s.voice.localAgentId)

                s.logout()

                assertAllSessionStateCleared(s, derenderedId)
                val afterFlows =
                    listOf(
                        s.chat,
                        s.friends,
                        s.inventory,
                        s.balance,
                        s.groups,
                        s.offers,
                        s.capabilities,
                        s.region,
                        s.parcel,
                    )
                initialFlows.zip(afterFlows).forEach { (before, after) -> assertSame(before, after) }
                assertAccountPreferencesPreserved(s, expectedPrefs)
                sc.cancel()
            }
        }

    @Test
    fun kickUserClearsAllPrivateStateIdenticallyToLogout() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                val notices = CopyOnWriteArrayList<ViewerNotice>()
                sc.launch(start = CoroutineStart.UNDISPATCHED) { s.notices.collect { notices += it } }

                s.connect(login(sim.socket.localPort, sim.agent, sim.friend))
                eventually { s.scene.get(5) }
                eventually { s.chat.value.firstOrNull { it.text == "welcome" } }
                val derenderedId = populatePrivateState(s, sim.agent)

                val kickBody =
                    WireWriter()
                        .bytes(ByteArray(6))
                        .uuid(sim.agent)
                        .uuid(Uuid.random())
                        .str2("Kicked for test")
                        .toByteArray()
                sim.inject(Outgoing(Msg.KickUser, kickBody, true))

                eventually { notices.filterIsInstance<ViewerNotice.Disconnected>().firstOrNull() }
                eventually { s.state.value.takeIf { it == ConnectionState.DISCONNECTED } }

                assertAllSessionStateCleared(s, derenderedId)
                sc.cancel()
            }
        }

    @Test
    fun watchdogTimeoutClearsAllPrivateStateIdenticallyToLogout() =
        runBlocking {
            val sim = FakeSim()
            val sc = scope()
            val s = ViewerSession(noHttp, sc, silenceTimeoutMs = 400, watchdogIntervalMs = 80)
            val notices = CopyOnWriteArrayList<ViewerNotice>()
            sc.launch(start = CoroutineStart.UNDISPATCHED) { s.notices.collect { notices += it } }

            s.connect(login(sim.socket.localPort, sim.agent, sim.friend))
            eventually { s.scene.get(5) }
            eventually { s.chat.value.firstOrNull { it.text == "welcome" } }
            val derenderedId = populatePrivateState(s, sim.agent)

            sim.close()

            eventually { notices.filterIsInstance<ViewerNotice.Disconnected>().firstOrNull() }
            eventually { s.state.value.takeIf { it == ConnectionState.DISCONNECTED } }

            assertAllSessionStateCleared(s, derenderedId)
            sc.cancel()
        }

    @Test
    fun failedConnectClearsAllPartiallyPopulatedSessionState() =
        runBlocking {
            val silent = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            val sc = scope()
            val s = ViewerSession(noHttp, sc, handshakeTimeoutMs = 350)
            val agent = Uuid.random()

            assertThrows(HttpException::class.java) {
                runBlocking { s.connect(login(silent.localPort, agent)) }
            }

            assertAllSessionStateCleared(s)
            silent.close()
            sc.cancel()
        }

    @Test
    fun teardownCancelsAndClearsAllInFlightWaiters() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim.socket.localPort, sim.agent, sim.friend))

                val waiters = registerInFlightWaiters(s)
                s.logout()

                waiters.forEach { assertTrue("Waiter must be cancelled on teardown", it.isCancelled) }
                assertAllWaiterMapsEmpty(s)
                sc.cancel()
            }
        }

    @Test
    fun concurrentTeardownCallsAreSafeAndIdempotent() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim.socket.localPort, sim.agent, sim.friend))
                eventually { s.scene.get(5) }
                val derenderedId = populatePrivateState(s, sim.agent)

                val kickBody =
                    WireWriter()
                        .bytes(ByteArray(6))
                        .uuid(sim.agent)
                        .uuid(Uuid.random())
                        .str2("Concurrent kick")
                        .toByteArray()
                sim.inject(Outgoing(Msg.KickUser, kickBody, true))

                // Race logout() and direct teardown() calls concurrently with Incoming.KickUser
                listOf(
                    async { s.logout() },
                    async { s.ctx.connection.teardown() },
                    async { s.ctx.connection.teardown() },
                ).awaitAll()

                assertAllSessionStateCleared(s, derenderedId)
                sc.cancel()
            }
        }
}
