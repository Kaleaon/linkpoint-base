@file:Suppress(
    "MaxLineLength",
    "ktlint:standard:max-line-length",
    "LargeClass",
    "LongParameterList",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
    "VariableNaming",
    "ktlint:standard:backing-property-naming",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.base.systemLanguage
import app.linkpoint.core.cmdline.CmdLineSettings
import app.linkpoint.core.concurrent.SynchronizedMap
import app.linkpoint.core.env.RegionEnvironment
import app.linkpoint.core.filter.FilterLogEntry
import app.linkpoint.core.filter.OmnifilterSettings
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.i18n.LanguageResolver
import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.i18n.StringsTable
import app.linkpoint.core.input.GameControlActions
import app.linkpoint.core.input.GameControlEngine
import app.linkpoint.core.inventory.UdpInventoryDataSource
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.macro.AllowAllMacroEnforcement
import app.linkpoint.core.macro.MacroActions
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.macro.MacroEngine
import app.linkpoint.core.macro.MacroSettings
import app.linkpoint.core.mode.TextModeSettings
import app.linkpoint.core.mode.ViewerModeState
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.EstateCovenantInfo
import app.linkpoint.core.model.Friend
import app.linkpoint.core.model.GroupInfo
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.model.MediaPlayback
import app.linkpoint.core.model.NearbyAvatar
import app.linkpoint.core.model.ObjectPayPriceInfo
import app.linkpoint.core.model.ParcelInfo
import app.linkpoint.core.model.ParcelMedia
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.RadarPresenceEvent
import app.linkpoint.core.model.RegionInfo
import app.linkpoint.core.model.SessionRecoveryState
import app.linkpoint.core.model.TaskInventoryItem
import app.linkpoint.core.model.TeleportSessionState
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.ErrorRecoveryManager
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.NetworkMonitor
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.XferDownloader
import app.linkpoint.core.render.AvatarComplexityGatherer
import app.linkpoint.core.render.AvatarRenderInfoLoop
import app.linkpoint.core.render.ComplexityProviders
import app.linkpoint.core.render.RenderExceptions
import app.linkpoint.core.render.RenderInfoRegionReport
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.scene.AnimeshSettings
import app.linkpoint.core.scene.AnimeshStore
import app.linkpoint.core.scene.AoEngine
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Poser
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.terrain.Heightmap
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

internal const val ARRIVAL_GRACE_MS = 2_500L

/** How long after a re-request a TeleportFailed (before the next TeleportStart) is taken to belong to the replaced attempt. */
internal const val STALE_FAILURE_WINDOW_MS = 45_000L

/** How long to wait for a teleport destination to accept us when the teleport can still be re-requested. */
internal const val TELEPORT_ARRIVAL_TIMEOUT_MS = 12_000L

/** How long a properties request waits for its answers (the search verbs' 15 s budget). */
internal const val PROPERTIES_TIMEOUT_MS = 15_000L

/**
 * How many object-properties requests may be outstanding at once
 * (Firestorm's Area Search per-region cap: MAX_OBJECTS_PER_PACKET
 * 255, outstanding (255*3)-3 = 762 — fsareasearch.cpp).
 */
internal const val MAX_PROPERTIES_IN_FLIGHT = 762

/** Sale-type names in wire order (llsaleinfo.cpp's FOR_SALE_NAMES); the index is the SaleType code. */
internal val SALE_TYPE_NAMES = listOf("not", "orig", "copy", "cntn")

/** Maximum consecutive EventQueue 404/failure recovery cycles before giving up. */
internal const val MAX_EVENT_QUEUE_RECOVERIES = 3

/** Default retry budget for capability refetch and circuit recovery. */
internal const val CAPS_RECOVERY_MAX_RETRIES = 3
internal const val CIRCUIT_RECOVERY_MAX_RETRIES = 2

/** Bounded retry budget and initial backoff when a mute-list Xfer download fails. */
internal const val MUTE_LIST_XFER_MAX_RETRIES = 3
internal const val MUTE_LIST_XFER_INITIAL_BACKOFF_MS = 1_000L

internal class SessionContext(
    val http: Http,
    val scope: CoroutineScope,
    val circuitFactory: (CoroutineScope, String, Int) -> Circuit,
    val clock: () -> Long,
    val handshakeTimeoutMs: Long,
    val silenceTimeoutMs: Long,
    val watchdogIntervalMs: Long,
    val complexityDebounceMs: Long,
    val complexityMaxWaitMs: Long,
    val complexityDispatcher: CoroutineDispatcher,
    val networkMonitor: NetworkMonitor,
    val errorRecoveryManager: ErrorRecoveryManager,
) {
    lateinit var connection: SessionConnectionDelegate
    lateinit var dispatch: SessionDispatchDelegate
    lateinit var social: SessionSocialDelegate
    lateinit var areaSearch: SessionAreaSearchDelegate
    lateinit var directorPoser: SessionDirectorPoserDelegate
    lateinit var group: SessionGroupDelegate
    lateinit var inventoryDelegate: SessionInventoryDelegate
    lateinit var economyRender: SessionEconomyRenderDelegate
    lateinit var automation: SessionAutomationDelegate
    lateinit var teleport: TeleportCoordinator

    internal val ids = atomic(1L)

    internal val _state = MutableStateFlow(ConnectionState.DISCONNECTED)

    val state: StateFlow<ConnectionState> = _state

    internal val _recoveryState = MutableStateFlow(SessionRecoveryState(isOnline = networkMonitor.isOnline.value))

    val recoveryState: StateFlow<SessionRecoveryState> = _recoveryState.asStateFlow()

    internal val _chat = MutableStateFlow<List<ChatEntry>>(emptyList())

    val chat: StateFlow<List<ChatEntry>> = _chat

    internal val _friends = MutableStateFlow<List<Friend>>(emptyList())

    val friends: StateFlow<List<Friend>> = _friends

    internal val _nearby = MutableStateFlow<List<NearbyAvatar>>(emptyList())

    val nearby: StateFlow<List<NearbyAvatar>> = _nearby

    internal val _radarPresenceEvents = MutableSharedFlow<RadarPresenceEvent>(extraBufferCapacity = 64)

    val radarPresenceEvents: SharedFlow<RadarPresenceEvent> = _radarPresenceEvents

    internal val nearbyFirstSeenMs = HashMap<Uuid, Long>()
    internal var nearbyPresenceSeeded = false

    internal val _region = MutableStateFlow<RegionInfo?>(null)

    val region: StateFlow<RegionInfo?> = _region

    internal val _balance = MutableStateFlow<Int?>(null)

    val balance: StateFlow<Int?> = _balance

    internal val _moneyTransactions = MutableSharedFlow<MoneyTransaction>(extraBufferCapacity = 32)

    val moneyTransactions: SharedFlow<MoneyTransaction> = _moneyTransactions

    val transactionHistory =
        app.linkpoint.core.money
            .TransactionHistoryStore()

    internal val _teleportSession = MutableStateFlow<TeleportSessionState?>(null)

    val teleportSession: StateFlow<TeleportSessionState?> = _teleportSession

    internal val _notices = MutableSharedFlow<ViewerNotice>(extraBufferCapacity = 32)

    val notices: SharedFlow<ViewerNotice> = _notices

    internal val _raw =
        MutableSharedFlow<Received>(extraBufferCapacity = 2048, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val rawMessages: SharedFlow<Received> = _raw

    internal val _inventory = MutableStateFlow(InventoryState())

    val inventory: StateFlow<InventoryState> = _inventory

    internal val _orphanedItems = MutableStateFlow<List<InventoryItem>>(emptyList())

    val orphanedItems: StateFlow<List<InventoryItem>> = _orphanedItems

    internal val _orphanedFolders = MutableStateFlow<List<InventoryFolder>>(emptyList())

    val orphanedFolders: StateFlow<List<InventoryFolder>> = _orphanedFolders

    internal val _groups = MutableStateFlow<List<GroupInfo>>(emptyList())

    val groups: StateFlow<List<GroupInfo>> = _groups

    internal val _parcel = MutableStateFlow<ParcelInfo?>(null)

    val parcel: StateFlow<ParcelInfo?> = _parcel

    internal val _offers = MutableStateFlow<List<PendingOffer>>(emptyList())

    val offers: StateFlow<List<PendingOffer>> = _offers

    internal val profileWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarProperties>>()

    val profileStore =
        app.linkpoint.core.profile
            .ProfileStore()

    internal val interestsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarInterests>>()

    internal val profileGroupsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarGroups>>()

    internal val picksWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarPicks>>()

    internal val pickInfoWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.PickInfo>>()

    internal val classifiedsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarClassifieds>>()

    internal val classifiedInfoWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.ClassifiedInfo>>()

    internal val notesWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarNotes>>()

    internal val estateCovenantWaits = SynchronizedMap<Int, CompletableDeferred<EstateCovenantInfo>>()

    @Volatile
    internal var estateCovenantSequence: Int = 1

    internal val _environment = MutableStateFlow(RegionEnvironment.FALLBACK)

    val environment: StateFlow<RegionEnvironment> = _environment

    internal val _soundEvents =
        MutableSharedFlow<app.linkpoint.core.audio.SoundEvent>(
            extraBufferCapacity = 256,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val soundEvents: SharedFlow<app.linkpoint.core.audio.SoundEvent> = _soundEvents

    internal val _parcelMedia = MutableStateFlow<ParcelMedia?>(null)

    val parcelMedia: StateFlow<ParcelMedia?> = _parcelMedia

    internal val _mediaPlayback = MutableStateFlow(MediaPlayback())

    val mediaPlayback: StateFlow<MediaPlayback> = _mediaPlayback

    internal val _capabilities = MutableStateFlow<Map<String, String>>(emptyMap())

    val capabilities: StateFlow<Map<String, String>> = _capabilities

    val voice: app.linkpoint.core.voice.VoiceController =
        app.linkpoint.core.voice.VoiceController(http, scope) { _capabilities.value }.apply {
            language = ::resolvedLanguage
        }

    val appearances =
        app.linkpoint.core.scene
            .AvatarAppearanceStore { selfId }

    val attachments =
        app.linkpoint.core.scene
            .AttachmentStore { selfId }

    val animesh =
        app.linkpoint.core.scene
            .AnimeshStore()

    val macros = MacroEngine()

    val groupStore =
        app.linkpoint.core.groups
            .GroupStore()

    val muteStore =
        app.linkpoint.core.mute
            .MuteStore()

    val nameStore =
        app.linkpoint.core.names
            .NameStore()

    internal val peopleWaits = SynchronizedMap<Uuid, CompletableDeferred<List<app.linkpoint.core.names.PeopleHit>>>()

    val directoryStore =
        app.linkpoint.core.directory
            .DirectoryStore()

    internal val placesWaits =
        SynchronizedMap<Uuid, CompletableDeferred<Pair<List<app.linkpoint.core.directory.PlaceHit>, Int>>>()

    internal val eventsWaits =
        SynchronizedMap<Uuid, CompletableDeferred<Pair<List<app.linkpoint.core.directory.EventHit>, Int>>>()

    internal val groupsWaits =
        SynchronizedMap<Uuid, CompletableDeferred<List<app.linkpoint.core.directory.GroupHit>>>()

    internal val directoryClassifiedsWaits =
        SynchronizedMap<Uuid, CompletableDeferred<Pair<List<app.linkpoint.core.directory.ClassifiedHit>, Int>>>()

    internal val landWaits =
        SynchronizedMap<Uuid, CompletableDeferred<List<app.linkpoint.core.directory.LandHit>>>()

    internal val parcelInfoWaits =
        SynchronizedMap<Uuid, CompletableDeferred<app.linkpoint.core.directory.DirectoryParcelInfo>>()

    internal val eventInfoWaits =
        SynchronizedMap<Long, CompletableDeferred<app.linkpoint.core.directory.DirectoryEventInfo>>()

    internal val groupProfileWaits =
        SynchronizedMap<Uuid, CompletableDeferred<GroupProfile>>()

    internal val joinGroupWaits =
        SynchronizedMap<Uuid, CompletableDeferred<Boolean>>()

    internal var directoryTimeoutMs: Long = 8_000L

    internal fun cancelDirectoryAndInspectorWaiters() {
        peopleWaits.valuesSnapshot().forEach { it.cancel() }
        peopleWaits.clear()
        placesWaits.valuesSnapshot().forEach { it.cancel() }
        placesWaits.clear()
        eventsWaits.valuesSnapshot().forEach { it.cancel() }
        eventsWaits.clear()
        groupsWaits.valuesSnapshot().forEach { it.cancel() }
        groupsWaits.clear()
        directoryClassifiedsWaits.valuesSnapshot().forEach { it.cancel() }
        directoryClassifiedsWaits.clear()
        landWaits.valuesSnapshot().forEach { it.cancel() }
        landWaits.clear()
        parcelInfoWaits.valuesSnapshot().forEach { it.cancel() }
        parcelInfoWaits.clear()
        eventInfoWaits.valuesSnapshot().forEach { it.cancel() }
        eventInfoWaits.clear()
        groupProfileWaits.valuesSnapshot().forEach { it.cancel() }
        groupProfileWaits.clear()
        joinGroupWaits.valuesSnapshot().forEach { it.cancel() }
        joinGroupWaits.clear()
    }

    val conversationStore =
        app.linkpoint.core.im
            .ConversationStore()

    val chatHistoryStore =
        app.linkpoint.core.im
            .ChatHistoryStore()

    internal val chatHistoryClient =
        app.linkpoint.core.im.ChatHistoryClient(
            http,
            { _capabilities.value[app.linkpoint.core.im.ChatHistoryProtocol.LIST_CAP] },
            { _capabilities.value[app.linkpoint.core.im.ChatHistoryProtocol.HISTORY_CAP] },
            clock,
        )

    internal var chatHistoryRequested = false

    internal val chatHistoryRefreshJobs = mutableMapOf<Uuid, Job>()

    internal val _activeConversation = MutableStateFlow<Uuid?>(null)

    val activeConversation: StateFlow<Uuid?> = _activeConversation

    internal val _presenceStatus =
        MutableStateFlow(app.linkpoint.core.im.PresenceStatus.ONLINE)

    val presenceStatus: StateFlow<app.linkpoint.core.im.PresenceStatus> = _presenceStatus

    internal val _presenceAutoResponseConfig =
        MutableStateFlow(
            app.linkpoint.core.im
                .PresenceAutoResponseConfig(),
        )

    val presenceAutoResponseConfig: StateFlow<app.linkpoint.core.im.PresenceAutoResponseConfig> =
        _presenceAutoResponseConfig

    internal val presenceAutoResponsePolicy =
        app.linkpoint.core.im
            .PresenceAutoResponsePolicy()

    internal val xfer = XferDownloader(send = { circuit?.send(it) })

    internal var muteListLoadTimeoutMs: Long = 20_000L

    internal var muteListRetryInitialBackoffMs: Long = MUTE_LIST_XFER_INITIAL_BACKOFF_MS

    @Volatile internal var muteListXferRetries: Int = 0

    internal var muteListRetryJob: Job? = null

    val centralBake: app.linkpoint.core.scene.BakeController =
        app.linkpoint.core.scene.BakeController(
            http,
            { _capabilities.value },
            { appearances.selfCofVersion },
            { ownAppearance.sendAvatarTexturesRequest() },
        )

    val ownAppearance: app.linkpoint.core.scene.OwnAppearance =
        app.linkpoint.core.scene.OwnAppearance(
            send = { circuit?.send(it) },
            agentId = { selfId },
            sessionId = { _sessionId },
            requestBake = { cof -> scope.launch { centralBake.requestBake(cof) } },
            requestForcedBake = { cof -> scope.launch { centralBake.requestBake(cof, force = true) } },
        )

    val animationAssets: app.linkpoint.core.scene.AnimationFetcher =
        app.linkpoint.core.scene.AnimationFetcher(http, scope, {
            _capabilities.value["ViewerAsset"]
        }, { !_textModeSettings.value.noAssetFetch })

    val materialFetcher: app.linkpoint.core.scene.MaterialFetcher =
        app.linkpoint.core.scene.MaterialFetcher(http, scope, {
            _capabilities.value["ViewerAsset"]
        }, { !_textModeSettings.value.noAssetFetch })

    val meshFetcher: app.linkpoint.core.scene.MeshFetcher =
        app.linkpoint.core.scene.MeshFetcher(http, scope, {
            _capabilities.value["GetMesh2"]
                ?: _capabilities.value["GetMesh"]
        }, { !_textModeSettings.value.noAssetFetch })

    val gestureFetcher: app.linkpoint.core.scene.GestureFetcher =
        app.linkpoint.core.scene.GestureFetcher(http, scope, {
            _capabilities.value["ViewerAsset"]
        }, { !_textModeSettings.value.noAssetFetch })

    /** Active inventory gesture item IDs tracked by this session. */
    internal val _activeGestureIds = MutableStateFlow<Set<Uuid>>(emptySet())

    val activeGestureIds: StateFlow<Set<Uuid>> get() = _activeGestureIds

    /** Parsed trigger/replacement metadata for active or loaded inventory gestures. */
    internal val _activeGestureTriggers = MutableStateFlow<List<ActiveGestureTrigger>>(emptyList())

    val activeGestureTriggers: StateFlow<List<ActiveGestureTrigger>> get() = _activeGestureTriggers

    val materialWriter: app.linkpoint.core.scene.MaterialWriter =
        app.linkpoint.core.scene.MaterialWriter(http, {
            _capabilities.value["ModifyMaterialParams"]
        }, { scope.launch { inventoryDelegate.flushMaterialUpdates() } })

    val materialUpdatesPending: kotlinx.coroutines.flow.StateFlow<Int> get() = _materialUpdatesPending

    internal val _materialUpdatesPending = kotlinx.coroutines.flow.MutableStateFlow(0)

    val materialFlushNeeded: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _materialFlushNeeded

    internal val _materialFlushNeeded = kotlinx.coroutines.flow.MutableStateFlow(false)

    var unknownStreamingMethodsSeen: Int = 0
        internal set

    internal val animationOrigin = TimeSource.Monotonic.markNow()

    val animationPlayer: app.linkpoint.core.scene.AnimationPlayer =
        app.linkpoint.core.scene.AnimationPlayer(
            loader = { id -> animationAssets.request(id)?.await()?.getOrNull() },
            scope = scope,
            clock = { animationOrigin.elapsedNow().inWholeNanoseconds / 1e9 },
        )

    val animationOverride: AoEngine =
        AoEngine(clock = { animationOrigin.elapsedNow().inWholeNanoseconds / 1e9 })

    val poser: Poser = Poser()

    internal val _photoSettings = MutableStateFlow(PhotoSettings.DEFAULT)

    val photoSettings: StateFlow<PhotoSettings> get() = _photoSettings

    val gameControl: GameControlEngine = GameControlEngine(clock = clock)

    internal val _gameControlEnabled = MutableStateFlow(false)

    val gameControlEnabled: StateFlow<Boolean> get() = _gameControlEnabled

    internal val _gameControlActions = MutableStateFlow(GameControlActions())

    val gameControlActions: StateFlow<GameControlActions> get() = _gameControlActions

    internal val _viewerMode = MutableStateFlow(ViewerModeState())

    val viewerMode: StateFlow<ViewerModeState> get() = _viewerMode

    internal val _loginFirstLogin = MutableStateFlow<Boolean?>(null)

    val loginFirstLogin: StateFlow<Boolean?> get() = _loginFirstLogin

    internal val _renderSettings = MutableStateFlow(RenderSettings.DEFAULT)

    val renderSettings: StateFlow<RenderSettings> get() = _renderSettings

    internal val _renderExceptions = MutableStateFlow(RenderExceptions.EMPTY)

    val renderExceptions: StateFlow<RenderExceptions> get() = _renderExceptions

    internal val _avatarComplexity = MutableStateFlow<Map<Uuid, Long>>(emptyMap())

    val avatarComplexity: StateFlow<Map<Uuid, Long>> get() = _avatarComplexity

    internal val _controlAvatarComplexity = MutableStateFlow<Map<Uuid, Long>>(emptyMap())

    val controlAvatarComplexity: StateFlow<Map<Uuid, Long>> get() = _controlAvatarComplexity

    internal val _animeshSettings = MutableStateFlow(AnimeshSettings.DEFAULT)

    val animeshSettings: StateFlow<AnimeshSettings> get() = _animeshSettings

    internal val _macroSettings = MutableStateFlow(MacroSettings.DEFAULT)

    val macroSettings: StateFlow<MacroSettings> get() = _macroSettings

    internal val _textModeSettings = MutableStateFlow(app.linkpoint.core.mode.TextModeSettings.DEFAULT)

    val textModeSettings: StateFlow<app.linkpoint.core.mode.TextModeSettings> get() = _textModeSettings

    internal val _cameraPresetSettings = MutableStateFlow(app.linkpoint.core.scene.CameraPresetSettings.DEFAULT)

    val cameraPresetSettings: StateFlow<app.linkpoint.core.scene.CameraPresetSettings> get() = _cameraPresetSettings

    internal val _voiceProcessingSettings = MutableStateFlow(app.linkpoint.core.voice.VoiceProcessingSettings.DEFAULT)

    val voiceProcessingSettings: StateFlow<app.linkpoint.core.voice.VoiceProcessingSettings> get() = _voiceProcessingSettings

    internal val _languagePreference = MutableStateFlow(LanguagePreference.DEFAULT)

    val languagePreference: StateFlow<LanguagePreference> get() = _languagePreference

    internal val _omnifilterSettings = MutableStateFlow(OmnifilterSettings.DEFAULT)

    val omnifilterSettings: StateFlow<OmnifilterSettings> get() = _omnifilterSettings

    internal val _cmdLineSettings = MutableStateFlow(CmdLineSettings.DEFAULT)

    val cmdLineSettings: StateFlow<CmdLineSettings> get() = _cmdLineSettings

    internal val _filterLog = MutableStateFlow<List<FilterLogEntry>>(emptyList())

    val filterLog: StateFlow<List<FilterLogEntry>> get() = _filterLog

    internal var drawDistanceOverrideMeters: Float? = null

    internal var bandwidthKbps: Int = defaultBandwidthKbps()

    internal val _cameraState = MutableStateFlow(app.linkpoint.core.scene.CameraPresetSettings.DEFAULT_STATE)

    val cameraState: StateFlow<app.linkpoint.core.scene.CameraState> get() = _cameraState

    internal val _directorTrack = MutableStateFlow<app.linkpoint.core.scene.DirectorTrack?>(null)

    val directorTrack: StateFlow<app.linkpoint.core.scene.DirectorTrack?> get() = _directorTrack

    internal val _directorState = MutableStateFlow(app.linkpoint.core.scene.DirectorPlaybackState.IDLE)

    val directorState: StateFlow<app.linkpoint.core.scene.DirectorPlaybackState> get() = _directorState

    internal val directorLockResolver =
        object : app.linkpoint.core.scene.DirectorLockResolver {
            override fun resolveTarget(
                target: app.linkpoint.core.scene.DirectorLockTarget,
            ): app.linkpoint.core.scene.Vec3? {
                return when (target.kind) {
                    app.linkpoint.core.scene.DirectorLockTarget.Kind.OBJECT ->
                        scene.findByFullId(target.id)?.position
                    app.linkpoint.core.scene.DirectorLockTarget.Kind.AVATAR -> {
                        val joint = target.joint ?: return null
                        val root = directorPoser.avatarRootPosition(target.id) ?: return null
                        val offset = target.jointWorldOffset()
                        root +
                            app.linkpoint.core.scene.Quat
                                .aroundZ(bodyYaw)
                                .rotate(offset)
                    }
                }
            }

            /** v1: no dance-state signal exists in core (follow-up) — the lock always smooths at 0.15 s. */
            override fun isDancing(target: app.linkpoint.core.scene.DirectorLockTarget): Boolean = false
        }

    internal val directorMachine =
        app.linkpoint.core.scene.DirectorPlaybackMachine(
            clock =
                app.linkpoint.core.scene
                    .DirectorClock { clock() },
            enforcement = { macroEnforcement },
            lockResolver = directorLockResolver,
        )

    internal var directorTicker: Job? = null

    internal var macroEnforcement: MacroEnforcement = AllowAllMacroEnforcement

    internal val macroActions =
        object : MacroActions {
            override suspend fun say(
                text: String,
                chatType: Int,
            ) = social.sendChat(text, chatType)

            override suspend fun im(
                toId: Uuid,
                text: String,
            ) = social.sendInstantMessage(toId, text)

            override suspend fun teleport(
                region: String,
                x: Float,
                y: Float,
                z: Float,
            ) = teleport.teleport(region, x, y, z)

            override suspend fun teleportHome() = teleport.teleportHome()

            override suspend fun sit() = connection.sitOnGround()

            override suspend fun stand() = connection.standUp()

            override suspend fun moveItem(
                itemId: Uuid,
                folderId: Uuid,
                newName: String,
            ) = inventoryDelegate.moveInventoryItem(itemId, folderId, newName)

            override fun log(text: String) { /* the run result carries the log; nothing to surface here */ }
        }

    internal val _reportedComplexity = MutableStateFlow<Map<Uuid, Int>>(emptyMap())

    val reportedComplexity: StateFlow<Map<Uuid, Int>> get() = _reportedComplexity

    internal val _renderInfoRegion = MutableStateFlow<RenderInfoRegionReport?>(null)

    val renderInfoRegion: StateFlow<RenderInfoRegionReport?> get() = _renderInfoRegion

    internal val avatarRenderTimes = SynchronizedMap<Uuid, Float>()

    internal val complexityGatherer by lazy { AvatarComplexityGatherer(scene, appearances, attachments) }

    internal val complexityTrigger = Channel<Unit>(Channel.CONFLATED)

    internal val complexityWorkerLock = SynchronizedObject()

    internal var complexityWorkerJob: Job? = null

    internal val _complexityRecomputeCount = atomic(0L)

    internal val complexityRecomputeCount: Long get() = _complexityRecomputeCount.value

    internal var renderInfoLoop: AvatarRenderInfoLoop? = null

    var complexityProviders: ComplexityProviders = ComplexityProviders()

    internal val poserPresets = HashMap<String, Map<String, Any?>>()

    internal var legacyPoseAnimation: Uuid? = null

    val scene = SceneStore()

    val propertiesStore =
        app.linkpoint.core.scene
            .ObjectPropertiesStore()

    internal val propertiesWaits =
        SynchronizedMap<Uuid, CompletableDeferred<app.linkpoint.core.scene.ObjectProperties>>()

    internal val _objectProperties = MutableStateFlow<Map<Uuid, app.linkpoint.core.scene.ObjectProperties>>(emptyMap())

    val objectProperties: StateFlow<Map<Uuid, app.linkpoint.core.scene.ObjectProperties>> = _objectProperties

    internal val _taskInventories = MutableStateFlow<Map<Uuid, List<TaskInventoryItem>>>(emptyMap())

    val taskInventories: StateFlow<Map<Uuid, List<TaskInventoryItem>>> = _taskInventories

    internal val createItemWaiters = SynchronizedMap<Uuid, CompletableDeferred<InventoryItem>>()

    internal val objectPayPrices = SynchronizedMap<Uuid, ObjectPayPriceInfo>()

    internal val payPriceWaits = SynchronizedMap<Uuid, CompletableDeferred<ObjectPayPriceInfo>>()

    internal fun clearPayPriceState() {
        objectPayPrices.clear()
        payPriceWaits.valuesSnapshot().forEach { it.cancel() }
        payPriceWaits.clear()
    }

    internal val requestedProperties = HashSet<Uuid>()

    val derenderStore =
        app.linkpoint.core.scene
            .DerenderStore()

    val assetBlacklist =
        app.linkpoint.core.scene
            .AssetBlacklist()

    val particleScene =
        app.linkpoint.core.scene
            .ParticleScene()

    val grassScene =
        app.linkpoint.core.scene
            .GrassScene()

    val heightmap = Heightmap()

    internal var login: LoginResult? = null

    @Volatile internal var _agentId: Uuid? = null

    internal val agentId: Uuid
        get() = checkNotNull(_agentId) { "Not connected: agentId is not set" }

    internal val isAgentIdInitialized: Boolean get() = _agentId != null

    @Volatile internal var _sessionId: Uuid? = null

    internal val sessionId: Uuid
        get() = checkNotNull(_sessionId) { "Not connected: sessionId is not set" }

    internal val isSessionIdInitialized: Boolean get() = _sessionId != null

    @Volatile internal var circuit: Circuit? = null

    internal var jobs = mutableListOf<Job>()

    internal var circuitJobs = mutableListOf<Job>()

    internal val requestedNames = HashSet<Uuid>()

    internal var movementDone: CompletableDeferred<Unit>? = null

    internal var logoutDone: CompletableDeferred<Unit>? = null

    internal var coarse: Incoming.CoarseLocations? = null

    val selfId: Uuid? get() = _agentId

    val selfName: String? get() = login?.fullName

    val currentCircuit: Circuit? get() = circuit

    internal val switchLock = kotlinx.coroutines.sync.Mutex()

    internal val teardownLock = kotlinx.coroutines.sync.Mutex()

    internal class Child(
        val circuit: Circuit,
        val job: Job,
        val openedAt: Long,
        @Volatile var handshake: Received?,
    ) {
        /** True once the neighbour has sent us anything: its side of the child agent exists. */
        @Volatile var heard = false
    }

    internal val children = SynchronizedMap<String, Child>()

    internal val pendingChildren = SynchronizedMap<String, Int>()

    @Volatile internal var arrivedAt = 0L

    internal val teleportInFlight get() = teleport.isInFlight

    internal var capsJob: Job? = null

    internal var eventQueueJob: Job? = null

    @Volatile internal var currentSimIp: String = ""

    @Volatile internal var currentSimPort: Int = 0

    @Volatile internal var currentCircuitCode: Int = 0

    @Volatile internal var currentSeedCapability: String = ""

    @Volatile internal var consecutiveEventQueueRecoveries: Int = 0

    @Volatile internal var intentionalLogout: Boolean = false

    internal var capsSettled = CompletableDeferred<Unit>()

    fun resolvedLanguage(): String = LanguageResolver.resolve(_languagePreference.value.language, systemLanguage())

    internal fun t(
        key: String,
        vars: Map<String, String> = emptyMap(),
    ): String = StringsTable.text(key, resolvedLanguage(), vars)

    internal fun t(message: LocalizedMessage): String = StringsTable.text(message, resolvedLanguage())

    internal val ownAnimations = SynchronizedMap<Uuid, Unit>()

    internal val gesturePlayer =
        app.linkpoint.core.scene.GesturePlayer(
            object : app.linkpoint.core.scene.GestureActions {
                override suspend fun startAnimation(id: Uuid) {
                    areaSearch.startAnimation(id)
                }

                override suspend fun stopAnimation(id: Uuid) {
                    areaSearch.stopAnimation(id)
                }

                override suspend fun say(text: String) {
                    social.sendChat(text, 1, 0)
                }

                override suspend fun triggerSound(id: Uuid) {
                    val p = _region.value?.position
                    val at =
                        if (p != null) {
                            app.linkpoint.core.scene
                                .Vec3(p[0], p[1], p[2])
                        } else {
                            app.linkpoint.core.scene
                                .Vec3(0f, 0f, 0f)
                        }
                    val aid = _agentId ?: Uuid.ZERO
                    areaSearch.sendSoundTrigger(id, position = p)
                    _soundEvents.tryEmit(
                        app.linkpoint.core.audio.SoundEvent
                            .Trigger(id, aid, aid, at, 1f),
                    )
                }

                override suspend fun sleepMs(ms: Long) {
                    delay(ms)
                }

                override fun isAnimationPlaying(id: Uuid): Boolean =
                    id in animationOverride.signaledIds ||
                        id in animationOverride.playing ||
                        ownAnimations.keysSnapshot().contains(id)
            },
        )

    internal var offlineMessagesRequested = false

    val totalUnreadCount: Int get() = conversationStore.totalUnread

    internal class FetchedFolderGroup(
        val folderId: Uuid,
        val categories: List<InventoryFolder>,
        val items: List<InventoryItem>,
    )

    internal var orphanRecoveryDone = false

    internal val udpInventory =
        UdpInventoryDataSource(
            send = { circuit?.send(it) },
            agentId = { agentId },
            sessionId = { sessionId },
        )

    @Volatile internal var controlFlags = 0L

    @Volatile internal var keyboardControlFlags = 0L

    @Volatile internal var keyboardRunning = false

    @Volatile internal var controllerControlFlags = 0L

    @Volatile internal var bodyYaw = 0f

    val bodyYawRadians: Float get() = bodyYaw

    internal fun defaultBandwidthKbps(): Int = (Messages.DEFAULT_THROTTLE.sum() / 1024f).toInt()

    internal fun requireConnected() =
        check(_state.value == ConnectionState.CONNECTED) { "Not connected to Second Life" }

    internal fun nextId() = ids.getAndIncrement()

    internal fun system(text: String) =
        addChat(ChatEntry(nextId(), ChatKind.SYSTEM, null, "System", text, 1, null, false, clock()))

    internal fun addChat(e: ChatEntry) {
        _chat.update { (it + e).takeLast(1000) }
        // U-59 (D59.7): inbound chat/IM lines fire `on chat` / `on im`
        // macro callbacks. Outbound, SYSTEM, and history rows never
        // fire — a macro must not trigger itself.
        if (e.kind != ChatKind.SYSTEM && !e.outgoing && !e.history) {
            scope.launch { macros.fire(e, macroActions, _macroSettings.value, macroEnforcement) }
        }
    }
}

/**
 * Parsed chat-trigger metadata for an inventory gesture asset (asset type 21).
 * Exposed via [ViewerSession.activeGestureTriggers] for shell-side composer
 * expansion and playback.
 */
data class ActiveGestureTrigger(
    val itemId: Uuid,
    val assetId: Uuid,
    val trigger: String,
    val replaceWith: String,
)
