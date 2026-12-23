package app.linkpoint.core
import kotlin.concurrent.Volatile

import app.linkpoint.base.Uuid
import app.linkpoint.base.systemLanguage
import app.linkpoint.core.cmdline.*
import app.linkpoint.core.env.RegionEnvironment
import app.linkpoint.core.filter.*
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.inventory.AisAlreadyGoneException
import app.linkpoint.core.inventory.AisClient
import app.linkpoint.core.inventory.AisHttpException
import app.linkpoint.core.inventory.HttpAisTransport
import app.linkpoint.core.inventory.InventoryOrphans
import app.linkpoint.core.inventory.InventoryRepository
import app.linkpoint.core.inventory.NotecardParser
import app.linkpoint.core.inventory.TaskInventoryParser
import app.linkpoint.core.inventory.UdpInventoryDataSource
import app.linkpoint.core.i18n.*
import app.linkpoint.core.im.ScriptPermission
import app.linkpoint.core.im.destinationFolderId
import app.linkpoint.core.im.offerResponseDialog
import app.linkpoint.core.im.parseAgentOfferBucket
import app.linkpoint.core.im.parseGotoUrlBucket
import app.linkpoint.core.im.parseGroupInviteBucket
import app.linkpoint.core.im.parseTaskOfferBucket
import app.linkpoint.core.im.toRawBytes
import app.linkpoint.core.im.validateLoadUrl
import app.linkpoint.core.input.*
import app.linkpoint.core.macro.*
import app.linkpoint.core.mode.*
import app.linkpoint.core.model.*
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.money.TransactionFlags
import app.linkpoint.core.net.*
import app.linkpoint.core.render.*
import app.linkpoint.core.scene.ObjectDecoder
import app.linkpoint.core.scene.AoEngine
import app.linkpoint.core.scene.AnimeshSettings
import app.linkpoint.core.scene.AnimeshStore
import app.linkpoint.core.scene.AoSet
import app.linkpoint.core.scene.AoSignaled
import app.linkpoint.core.scene.AoState
import app.linkpoint.core.scene.AoStateConfig
import app.linkpoint.core.scene.AoToggle
import app.linkpoint.core.scene.CycleMode
import app.linkpoint.core.scene.JointPose
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Poser
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.terrain.Heightmap
import app.linkpoint.core.terrain.TerrainDecoder
import app.linkpoint.core.concurrent.SynchronizedMap
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * A live Second Life session: one UDP circuit, the capability event queue, and the state the UI
 * shows. The UI observes the StateFlows and calls the suspend/plain functions; it never touches
 * packets.
 *
 * Not yet exercised against a live grid (see android-kotlin/README.md): behaviour is covered by
 * unit tests and a loopback fake simulator.
 */
private const val ARRIVAL_GRACE_MS = 2_500L

/** How long after a re-request a TeleportFailed (before the next TeleportStart) is taken to belong to the replaced attempt. */
private const val STALE_FAILURE_WINDOW_MS = 45_000L

/** How long to wait for a teleport destination to accept us when the teleport can still be re-requested. */
private const val TELEPORT_ARRIVAL_TIMEOUT_MS = 12_000L

/** How long a properties request waits for its answers (the search verbs' 15 s budget). */
private const val PROPERTIES_TIMEOUT_MS = 15_000L

/**
 * How many object-properties requests may be outstanding at once
 * (Firestorm's Area Search per-region cap: MAX_OBJECTS_PER_PACKET
 * 255, outstanding (255*3)-3 = 762 — fsareasearch.cpp).
 */
private const val MAX_PROPERTIES_IN_FLIGHT = 762

/** Sale-type names in wire order (llsaleinfo.cpp's FOR_SALE_NAMES); the index is the SaleType code. */
private val SALE_TYPE_NAMES = listOf("not", "orig", "copy", "cntn")


/** Maximum consecutive EventQueue 404/failure recovery cycles before giving up. */
private const val MAX_EVENT_QUEUE_RECOVERIES = 3

/** Default retry budget for capability refetch and circuit recovery. */
private const val CAPS_RECOVERY_MAX_RETRIES = 3
private const val CIRCUIT_RECOVERY_MAX_RETRIES = 2

class ViewerSession(
    private val http: Http,
    private val scope: CoroutineScope,
    private val circuitFactory: (CoroutineScope, String, Int) -> Circuit = { s, h, p -> Circuit.to(s, h, p) },
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val handshakeTimeoutMs: Long = 30_000,
    private val silenceTimeoutMs: Long = 60_000,
    private val watchdogIntervalMs: Long = 5_000,
    private val complexityDebounceMs: Long = 250L,
    private val complexityMaxWaitMs: Long = 1_000L,
    private val complexityDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val networkMonitor: NetworkMonitor = BasicNetworkMonitor(),
    val errorRecoveryManager: ErrorRecoveryManager = ErrorRecoveryManager(networkMonitor, scope),
) {
    private val ids = atomic(1L)
    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state
    private val _recoveryState = MutableStateFlow(SessionRecoveryState(isOnline = networkMonitor.isOnline.value))
    /** Read-only session recovery state exposed to platform shells. */
    val recoveryState: StateFlow<SessionRecoveryState> = _recoveryState.asStateFlow()
    private val _chat = MutableStateFlow<List<ChatEntry>>(emptyList())
    val chat: StateFlow<List<ChatEntry>> = _chat
    private val _friends = MutableStateFlow<List<Friend>>(emptyList())
    val friends: StateFlow<List<Friend>> = _friends
    private val _nearby = MutableStateFlow<List<NearbyAvatar>>(emptyList())
    val nearby: StateFlow<List<NearbyAvatar>> = _nearby
    private val _region = MutableStateFlow<RegionInfo?>(null)
    val region: StateFlow<RegionInfo?> = _region
    private val _balance = MutableStateFlow<Int?>(null)
    val balance: StateFlow<Int?> = _balance
    private val _moneyTransactions = MutableSharedFlow<MoneyTransaction>(extraBufferCapacity = 32)
    /**
     * Payments the grid reports against this account — made by us or
     * to us — as they arrive in MoneyBalanceReply TransactionInfo
     * blocks (design §14 U-20). A transaction whose [MoneyTransaction.success]
     * is false was refused (for example for insufficient funds) and
     * moved no money. Pure balance updates are not emitted here;
     * they only move [balance].
     */
    val moneyTransactions: SharedFlow<MoneyTransaction> = _moneyTransactions
    /**
     * The transaction-history ledger (design §14 U-21): every
     * transaction on [moneyTransactions], recorded from our side of
     * the books with its direction, counterpart and the balance its
     * confirming reply carried. This is a session ledger — the
     * viewer protocol serves no older history on any grid (see
     * [app.linkpoint.core.money.TransactionHistoryStore]) — cleared
     * on each new login.
     */
    val transactionHistory = app.linkpoint.core.money.TransactionHistoryStore()
    private val _teleportSession = MutableStateFlow<TeleportSessionState?>(null)
    val teleportSession: StateFlow<TeleportSessionState?> = _teleportSession
    private val _notices = MutableSharedFlow<ViewerNotice>(extraBufferCapacity = 32)
    val notices: SharedFlow<ViewerNotice> = _notices
    /** Raw simulator messages the 3D layer subscribes to (object updates etc.). */
    private val _raw = MutableSharedFlow<Received>(extraBufferCapacity = 2048, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rawMessages: SharedFlow<Received> = _raw
    private val _inventory = MutableStateFlow(InventoryState())
    val inventory: StateFlow<InventoryState> = _inventory
    private val _orphanedItems = MutableStateFlow<List<InventoryItem>>(emptyList())
    /**
     * The inventory items orphan recovery (U-23) has found and
     * recovered this session — their records as they arrived,
     * with the broken parent they carried. Recovery is the
     * viewer's: automatic, at login and whenever fetched
     * content lands parentless, and the recovered items
     * themselves live under Lost and Found in [inventory].
     * A shell can use this to show a "recovered into Lost and
     * Found" note; it is a per-login record, cleared by the
     * next [connect].
     */
    val orphanedItems: StateFlow<List<InventoryItem>> = _orphanedItems
    private val _orphanedFolders = MutableStateFlow<List<InventoryFolder>>(emptyList())
    /** The folders orphan recovery has found and re-filed this session; see [orphanedItems]. */
    val orphanedFolders: StateFlow<List<InventoryFolder>> = _orphanedFolders
    private val _groups = MutableStateFlow<List<GroupInfo>>(emptyList())
    val groups: StateFlow<List<GroupInfo>> = _groups
    private val _parcel = MutableStateFlow<ParcelInfo?>(null)
    val parcel: StateFlow<ParcelInfo?> = _parcel
    private val _offers = MutableStateFlow<List<PendingOffer>>(emptyList())
    val offers: StateFlow<List<PendingOffer>> = _offers
    private val profileWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarProperties>>()

    /**
     * Profiles and picks (U-26): the assembled per-resident profile
     * records — properties, interests, groups, picks, classifieds,
     * notes — filled by [requestProfile] and its sibling verbs and
     * by profile replies arriving on their own; see
     * [app.linkpoint.core.profile.ProfileStore]. Shells render the
     * Profile screen from it.
     */
    val profileStore = app.linkpoint.core.profile.ProfileStore()

    /** Interests sections in flight, by the avatar they describe. */
    private val interestsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarInterests>>()

    /** Profile group lists in flight, by the avatar they describe. */
    private val profileGroupsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarGroups>>()

    /** Picks lists in flight, by the avatar they belong to. */
    private val picksWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarPicks>>()

    /** Pick details in flight, by pick id. */
    private val pickInfoWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.PickInfo>>()

    /** Classified lists in flight, by the avatar they belong to. */
    private val classifiedsWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarClassifieds>>()

    /** Classified details in flight, by classified id. */
    private val classifiedInfoWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.ClassifiedInfo>>()

    /** Notes answers in flight, by the avatar the notes are about. */
    private val notesWaits = SynchronizedMap<Uuid, CompletableDeferred<Incoming.AvatarNotes>>()
    private val _environment = MutableStateFlow(RegionEnvironment.FALLBACK)
    /** The region's sky/water settings, or an estimated Windlight sky until the region answers. */
    val environment: StateFlow<RegionEnvironment> = _environment
    private val _soundEvents = MutableSharedFlow<app.linkpoint.core.audio.SoundEvent>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Sounds the simulator asks us to play; object sounds that arrive inside object updates are in [scene] instead. */
    val soundEvents: SharedFlow<app.linkpoint.core.audio.SoundEvent> = _soundEvents
    private val _parcelMedia = MutableStateFlow<ParcelMedia?>(null)
    /** The media (stream, video or page) of the parcel we are on, or null when it has none. */
    val parcelMedia: StateFlow<ParcelMedia?> = _parcelMedia
    private val _mediaPlayback = MutableStateFlow(MediaPlayback())
    /** Play / pause / seek commands the simulator has sent for that media. */
    val mediaPlayback: StateFlow<MediaPlayback> = _mediaPlayback
    private val _capabilities = MutableStateFlow<Map<String, String>>(emptyMap())
    val capabilities: StateFlow<Map<String, String>> = _capabilities

    /**
     * WebRTC voice: the gate, the active channel and its participants.
     * The app installs a platform engine on it (`voice.engine`) and calls
     * its join/leave functions; see docs/VOICE-SIGNALING.md.
     */
    val voice: app.linkpoint.core.voice.VoiceController =
        app.linkpoint.core.voice.VoiceController(http, scope) { _capabilities.value }.apply {
            language = ::resolvedLanguage
        }

    /** Per-agent appearance + animation state (AV-3), fed by the AvatarAppearance/AvatarAnimation messages. */
    val appearances = app.linkpoint.core.scene.AvatarAppearanceStore { selfId }

    /**
     * Per-agent worn attachments (U-30, design §14), fed by AvatarAppearance's
     * AttachmentBlock and by ObjectUpdate for objects parented to an avatar.
     * Shells read the world set for Pass 1 and [AttachmentStore.hudAttachments]
     * for the Pass-2 HUD draw.
     */
    val attachments = app.linkpoint.core.scene.AttachmentStore { selfId }

    /**
     * Animeshes of the current region (U-58, design §14), fed by
     * ObjectUpdate's 0x70 extended-mesh flag on the linkset root; the
     * control avatar's identity is the root's full id. Shells read the
     * set for the control-avatar draw and sample [animeshPose] for the
     * joint poses. An animesh root is NOT also an attachment (the
     * viewer skips the attachment path for animeshes).
     */
    val animesh = app.linkpoint.core.scene.AnimeshStore()

    /**
     * User-driven macros (U-59, design §14): the Kotlin-native macro
     * DSL engine. Shells load the automation script file and hand the
     * text to [runMacro]; the `/lua` console and chat-bar prefix go
     * through [runMacroCommand]. Callbacks registered by `on ...`
     * lines live here until [clear] (logout).
     */
    val macros = MacroEngine()

    /**
     * Group state beyond the membership list (U-14): notices, profiles,
     * roles, members, titles and chat sessions, fed by the group messages
     * and caps events; see [app.linkpoint.core.groups.GroupStore]. The
     * membership list itself is [groups].
     */
    val groupStore = app.linkpoint.core.groups.GroupStore()

    /**
     * The grid-synced mute list (U-15): entries + the loaded flag, fed by
     * the MuteListUpdate → Xfer download, the grid's empty-list reply and
     * our own add/remove sends; see [app.linkpoint.core.mute.MuteStore].
     * Enforcement lives here, at the core's delivery points (local chat,
     * IM, object IM, inventory offers, sounds); shells additionally read
     * the store's queries for the surfaces they render themselves
     * (particles, voice peers).
     */
    val muteStore = app.linkpoint.core.mute.MuteStore()

    /**
     * Agent names (U-17): the session's name cache, fed by every name
     * source (UUIDNameReply, the GetDisplayNames cap, people-search
     * hits, login and IM sender names); see
     * [app.linkpoint.core.names.NameStore] for the resolution order.
     * Shells read [nameStore] / [nameOf] and call [resolveNames],
     * [searchPeople] and [sendFriendRequestByName].
     */
    val nameStore = app.linkpoint.core.names.NameStore()

    /** People searches in flight, by the query id the grid answers under. */
    private val peopleWaits = SynchronizedMap<Uuid, CompletableDeferred<List<app.linkpoint.core.names.PeopleHit>>>()

    /**
     * Directory search (U-25): the latest completed page per kind —
     * people, places, events — published by [searchPeople],
     * [searchPlaces] and [searchEvents] as their answers land; see
     * [app.linkpoint.core.directory.DirectoryStore]. Shells render
     * the Search screen's directory tabs from it (or just use the
     * search calls' return values).
     */
    val directoryStore = app.linkpoint.core.directory.DirectoryStore()

    /** Places searches in flight, by the query id the grid answers under: (hits, reply status). */
    private val placesWaits = SynchronizedMap<Uuid, CompletableDeferred<Pair<List<app.linkpoint.core.directory.PlaceHit>, Int>>>()

    /** Events searches in flight, by the query id the grid answers under: (hits, reply status). */
    private val eventsWaits = SynchronizedMap<Uuid, CompletableDeferred<Pair<List<app.linkpoint.core.directory.EventHit>, Int>>>()

    /**
     * Per-conversation unread counts and typing state (U-18), keyed by
     * the IM session id the chat entries carry; see
     * [app.linkpoint.core.im.ConversationStore] for the counting and
     * typing rules. Shells read [app.linkpoint.core.im.ConversationStore.conversations]
     * (or [unreadCount] / [totalUnreadCount]) and drive the read side
     * through [setActiveConversation] and [markConversationRead].
     */
    val conversationStore = app.linkpoint.core.im.ConversationStore()

    /**
     * Cross-device chat history (U-54): the per-resident synced
     * service history — the store, the capability client, and the
     * session verbs below. The store is cleared on each new login;
     * the shell sets [app.linkpoint.core.im.ChatHistoryStore.transcriptConsent],
     * [app.linkpoint.core.im.ChatHistoryStore.historySuppressed] and
     * [app.linkpoint.core.im.ChatHistoryStore.deletedBeforeTicks]
     * from its own settings and state file, and owns the per-resident
     * CSV archives (see [app.linkpoint.core.im.ChatHistoryCsv]).
     */
    val chatHistoryStore = app.linkpoint.core.im.ChatHistoryStore()

    /** The chat-service HTTP client, over the two Linden history caps (null when a region does not offer them). */
    private val chatHistoryClient = app.linkpoint.core.im.ChatHistoryClient(
        http,
        { _capabilities.value[app.linkpoint.core.im.ChatHistoryProtocol.LIST_CAP] },
        { _capabilities.value[app.linkpoint.core.im.ChatHistoryProtocol.HISTORY_CAP] },
        clock,
    )

    /** Whether the once-per-login history sync has already run (it runs once per login, like the offline retrieval). */
    private var chatHistoryRequested = false

    /** Pending quiet-refresh jobs per resident, cancelled and re-armed on each new activity. */
    private val chatHistoryRefreshJobs = mutableMapOf<Uuid, Job>()

    /** The conversation the shell currently has on screen, if it named one. */
    private val _activeConversation = MutableStateFlow<Uuid?>(null)
    val activeConversation: StateFlow<Uuid?> = _activeConversation

    /** Xfer file downloads (the mute list's transport today). */
    private val xfer = XferDownloader(send = { circuit?.send(it) })

    /**
     * Central (server-side) baking of our own avatar (AV-4): the app calls
     * `centralBake.requestBake(cofVersion)` when the outfit changes and
     * sets `centralBake.appearanceServiceUrl` from its login layer; see
     * [app.linkpoint.core.scene.BakeController].
     */
    val centralBake: app.linkpoint.core.scene.BakeController =
        app.linkpoint.core.scene.BakeController(
            http, { _capabilities.value }, { appearances.selfCofVersion },
            { ownAppearance.sendAvatarTexturesRequest() },
        )

    /**
     * Our own avatar's outbound appearance (AV-6): wearable state fed by
     * AgentWearablesUpdate, and the appearance sends — the app sets the
     * local appearance on it and calls
     * `ownAppearance.updateAppearanceFromCOF(items, cofVersion)` when
     * the outfit changes; see [app.linkpoint.core.scene.OwnAppearance].
     */
    val ownAppearance: app.linkpoint.core.scene.OwnAppearance =
        app.linkpoint.core.scene.OwnAppearance(
            send = { circuit?.send(it) },
            agentId = { selfId },
            sessionId = { if (::sessionId.isInitialized) sessionId else null },
            requestBake = { cof -> scope.launch { centralBake.requestBake(cof) } },
        )

    /** Animation asset downloads (AV-5): `.anim` files fetched by Uuid through the ViewerAsset cap. */
    val animationAssets: app.linkpoint.core.scene.AnimationFetcher =
        app.linkpoint.core.scene.AnimationFetcher(http, scope, { _capabilities.value["ViewerAsset"] }, { !_textModeSettings.value.noAssetFetch })

    /** prim.mat material asset downloads (U-29, design §6 step 2): parsed glTF materials fetched by Uuid through the ViewerAsset cap. */
    val materialFetcher: app.linkpoint.core.scene.MaterialFetcher =
        app.linkpoint.core.scene.MaterialFetcher(http, scope, { _capabilities.value["ViewerAsset"] }, { !_textModeSettings.value.noAssetFetch })

    /** Mesh asset downloads (U-30): LLMesh assets fetched by Uuid through the GetMesh2 cap (GetMesh as fallback), decoded for rigged attachments. */
    val meshFetcher: app.linkpoint.core.scene.MeshFetcher =
        app.linkpoint.core.scene.MeshFetcher(http, scope, { _capabilities.value["GetMesh2"] ?: _capabilities.value["GetMesh"] }, { !_textModeSettings.value.noAssetFetch })

    /** Gesture asset downloads (U-60): v2 gesture assets fetched by Uuid through the ViewerAsset cap, parsed on arrival. */
    val gestureFetcher: app.linkpoint.core.scene.GestureFetcher =
        app.linkpoint.core.scene.GestureFetcher(http, scope, { _capabilities.value["ViewerAsset"] }, { !_textModeSettings.value.noAssetFetch })

    /** Outbound ModifyMaterialParams writes (U-29, design §6 step 7): queued updates flushed as one LLSD array per POST. */
    val materialWriter: app.linkpoint.core.scene.MaterialWriter =
        app.linkpoint.core.scene.MaterialWriter(http, { _capabilities.value["ModifyMaterialParams"] }, { scope.launch { flushMaterialUpdates() } })

    /** Pending outbound material updates (U-29); shells show the count while a flush is owed. */
    val materialUpdatesPending: kotlinx.coroutines.flow.StateFlow<Int> get() = _materialUpdatesPending
    private val _materialUpdatesPending = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** True once 255 material updates are pending (U-29): the flush trigger, mirroring the viewer's 255-task coro launch. */
    val materialFlushNeeded: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _materialFlushNeeded
    private val _materialFlushNeeded = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** GenericStreamingMessage methods seen that are not 0x4175 (U-29): the viewer logs-and-ignores them; the count is the diagnostic. */
    var unknownStreamingMethodsSeen: Int = 0; private set

    /**
     * Animation playback (AV-5): per-subject playing sets fed by the
     * AvatarAnimation messages; renderers sample [posedPose] for the
     * blended joint poses (the player's pose with poser overrides
     * applied — identical while nothing is being posed).
     */
    /** Monotonic origin for the animation clock (seam #7 rule 4): one mark, captured at construction. */
    private val animationOrigin = TimeSource.Monotonic.markNow()

    val animationPlayer: app.linkpoint.core.scene.AnimationPlayer =
        app.linkpoint.core.scene.AnimationPlayer(
            loader = { id -> animationAssets.request(id)?.await()?.getOrNull() },
            scope = scope,
            clock = { animationOrigin.elapsedNow().inWholeNanoseconds / 1e9 },
        )

    /**
     * Animation override (U-52): the AO engine over [animationPlayer]. It watches
     * the self avatar's signaled animation list and starts the mapped
     * replacements for the active state, with per-state step cycling, parallel
     * tracks and the Always pseudo-state (Firestorm's AOEngine). The session
     * intercepts AvatarAnimation for self ([applyOwnAnimations]), sends the
     * engine's toggles as one batched AgentAnimation message, and drives the
     * engine's timers from [animationOverrideTickLoop]. Other avatars pass
     * through raw. Shells drive it through the verbs below; the AO floater /
     * editor / set picker are shell-side.
     */
    val animationOverride: AoEngine =
        AoEngine(clock = { animationOrigin.elapsedNow().inWholeNanoseconds / 1e9 })

    /**
     * Photo-studio poser (U-53): the bone-by-bone override map over
     * [animationPlayer]'s output (Firestorm's Poser — see
     * [app.linkpoint.core.scene.Poser]). Renderers sample [posedPose],
     * never the raw player pose, so a posed avatar skins, culls and
     * bounds by its posed joints; the override needs no blender change.
     * Live sessions are per-login (cleared on connect); saved poses and
     * presets are the shell's per-account persistence, like U-51/U-52.
     */
    val poser: Poser = Poser()

    /** The photo-studio settings the shell's Filament post-processing consumes (U-53). */
    private val _photoSettings = MutableStateFlow(PhotoSettings.DEFAULT)
    val photoSettings: StateFlow<PhotoSettings> get() = _photoSettings

    /**
     * Game controller / joystick support (U-55): the core input abstraction
     * (see [app.linkpoint.core.input.GameControlEngine]). Shells feed
     * canonical controller input through [feedGameControlInput]; the engine
     * translates it into AgentUpdate control flags (merged with the keyboard
     * flags in [setMovement]) and into GameControlData for scripts. The
     * per-platform adapters (iOS GameController, Android gamepad APIs, PC
     * XInput-or-SDL) are shell-side; the mode is shell-set
     * ([setGameControlMode]). Cleared on connect / disconnect.
     */
    val gameControl: GameControlEngine = GameControlEngine(clock = clock)

    /** Whether the current region advertises SimulatorFeatures `GameControlEnabled` (U-55 gate — fails closed). */
    private val _gameControlEnabled = MutableStateFlow(false)
    val gameControlEnabled: StateFlow<Boolean> get() = _gameControlEnabled

    /** The latest controller-derived local-avatar actions (turn/look amplitudes, mouse/zoom/scroll, flycam channels) for shells (U-55). */
    private val _gameControlActions = MutableStateFlow(GameControlActions())
    val gameControlActions: StateFlow<GameControlActions> get() = _gameControlActions

    /**
     * Simplified / onboarding mode (U-56, Scenegate — see
     * [ViewerModeState]). The mode is a per-account preference: the
     * shell loads it from its per-account file before login
     * ([loadViewerMode]) and saves it when it changes ([viewerModeText]);
     * it is NOT cleared on connect/disconnect (like the U-51 asset
     * blacklist). The active mode's draw distance flows through the
     * `agentUpdate` far value in [sendAgentUpdate], and the shell reads
     * [ViewerModeState.defaults] for the camera tuning to apply.
     */
    private val _viewerMode = MutableStateFlow(ViewerModeState())
    val viewerMode: StateFlow<ViewerModeState> get() = _viewerMode

    /**
     * The login response's `first_login` flag for the current login
     * (U-56); null when the grid does not send it. Per-login — reset on
     * disconnect. This is the grid's "first login ever for this
     * account", NOT the install first-run flag
     * ([ViewerModeState.firstRun]); the two must never be conflated.
     */
    private val _loginFirstLogin = MutableStateFlow<Boolean?>(null)
    val loginFirstLogin: StateFlow<Boolean?> get() = _loginFirstLogin

    /**
     * Render-others-as / avatar-complexity management (U-57, Catznip —
     * see [app.linkpoint.core.render]). The settings and the exceptions
     * are per-account preferences: the shell loads them from its
     * per-account files before login ([loadRenderExceptions]) and saves
     * them when they change ([renderExceptionsText]); they are NOT
     * cleared on connect/disconnect (like the U-56 mode and the U-51
     * asset blacklist). The complexity values, the reported weights and
     * the region report are per-region state, cleared on connect and on
     * teardown.
     */
    private val _renderSettings = MutableStateFlow(RenderSettings.DEFAULT)
    val renderSettings: StateFlow<RenderSettings> get() = _renderSettings

    private val _renderExceptions = MutableStateFlow(RenderExceptions.EMPTY)
    val renderExceptions: StateFlow<RenderExceptions> get() = _renderExceptions

    /** This region's per-avatar ARC totals ([AvatarComplexityBreakdown.total]), keyed by agent id. */
    private val _avatarComplexity = MutableStateFlow<Map<Uuid, Long>>(emptyMap())
    val avatarComplexity: StateFlow<Map<Uuid, Long>> get() = _avatarComplexity

    /** This region's per-animesh ARC totals (U-58 — the viewer's `calculateControlAvatarComplexity`), keyed by the animesh root's full id. Attached roots also join their owner's total; in-world roots live only here. */
    private val _controlAvatarComplexity = MutableStateFlow<Map<Uuid, Long>>(emptyMap())
    val controlAvatarComplexity: StateFlow<Map<Uuid, Long>> get() = _controlAvatarComplexity

    /** The animesh settings (U-58 — the official `AnimatedObjects*` settings); per-account preference, NOT cleared on connect/disconnect. */
    private val _animeshSettings = MutableStateFlow(AnimeshSettings.DEFAULT)
    val animeshSettings: StateFlow<AnimeshSettings> get() = _animeshSettings

    /** The macro settings (U-59); per-account preference, NOT cleared on connect/disconnect. */
    private val _macroSettings = MutableStateFlow(MacroSettings.DEFAULT)
    val macroSettings: StateFlow<MacroSettings> get() = _macroSettings

    /** The text-mode settings (U-60, D60.4); per-account preference, NOT cleared on connect/disconnect. */
    private val _textModeSettings = MutableStateFlow(app.linkpoint.core.mode.TextModeSettings.DEFAULT)
    val textModeSettings: StateFlow<app.linkpoint.core.mode.TextModeSettings> get() = _textModeSettings

    /** The camera preset settings (U-61, D61.2); per-account preference, NOT cleared on connect/disconnect. */
    private val _cameraPresetSettings = MutableStateFlow(app.linkpoint.core.scene.CameraPresetSettings.DEFAULT)
    val cameraPresetSettings: StateFlow<app.linkpoint.core.scene.CameraPresetSettings> get() = _cameraPresetSettings

    private val _voiceProcessingSettings = MutableStateFlow(app.linkpoint.core.voice.VoiceProcessingSettings.DEFAULT)
    /** The voice-processing settings (U-62): echo / AGC / noise-suppression level the engine applies. */
    val voiceProcessingSettings: StateFlow<app.linkpoint.core.voice.VoiceProcessingSettings> get() = _voiceProcessingSettings

    /** The UI-language preference (U-63); per-account preference, NOT cleared on connect/disconnect. */
    private val _languagePreference = MutableStateFlow(LanguagePreference.DEFAULT)
    val languagePreference: StateFlow<LanguagePreference> get() = _languagePreference

    /** The Omnifilter settings (U-65); per-account preference, NOT cleared on connect/disconnect. Ships OFF. */
    private val _omnifilterSettings = MutableStateFlow(OmnifilterSettings.DEFAULT)
    val omnifilterSettings: StateFlow<OmnifilterSettings> get() = _omnifilterSettings

    /** The CmdLine settings (U-65); per-account preference, NOT cleared on connect/disconnect. Ships ON. */
    private val _cmdLineSettings = MutableStateFlow(CmdLineSettings.DEFAULT)
    val cmdLineSettings: StateFlow<CmdLineSettings> get() = _cmdLineSettings

    /**
     * The visible filter log (U-65 scope guard): every auto-reply and
     * every drop is recorded here for the shell to show. Cleared on
     * disconnect; capped at 200 rows so a busy filter cannot grow it
     * without bound.
     */
    private val _filterLog = MutableStateFlow<List<FilterLogEntry>>(emptyList())
    val filterLog: StateFlow<List<FilterLogEntry>> get() = _filterLog

    /** The per-login draw-distance override (U-65 `dd`); null = the viewer-mode default. Cleared on disconnect. */
    private var drawDistanceOverrideMeters: Float? = null

    /** The bandwidth target in KBPS (U-65 `bw`); defaults to the sum of [Messages.DEFAULT_THROTTLE]. Cleared on disconnect. */
    private var bandwidthKbps: Int = defaultBandwidthKbps()

    /**
     * The camera's state of record (U-61, D61.3): presets resolve into it,
     * the shell drives it for mouselook / flycam / orbit, and the LEAP
     * read-out ([leapCameraReply]) answers from it. Cleared to the default
     * (Rear View at the origin) on disconnect.
     */
    private val _cameraState = MutableStateFlow(app.linkpoint.core.scene.CameraPresetSettings.DEFAULT_STATE)
    val cameraState: StateFlow<app.linkpoint.core.scene.CameraState> get() = _cameraState

    /** The Director track published by the shell (U-66, the document); the machine plays a snapshot of it. Cleared on disconnect. */
    private val _directorTrack = MutableStateFlow<app.linkpoint.core.scene.DirectorTrack?>(null)
    val directorTrack: StateFlow<app.linkpoint.core.scene.DirectorTrack?> get() = _directorTrack

    /** The Director playback state (U-66): idle / delay / playing / stop-hold / end-hold. */
    private val _directorState = MutableStateFlow(app.linkpoint.core.scene.DirectorPlaybackState.IDLE)
    val directorState: StateFlow<app.linkpoint.core.scene.DirectorPlaybackState> get() = _directorState

    /**
     * The Director lock resolver (U-66, D66.14): avatar joints resolve to
     * the avatar's root position + the joint's rest offset from the
     * skeleton chain, rotated by body yaw; objects resolve to their scene
     * position. A worn body counts as its wearer — the SHELL maps an
     * attachment click to the wearer before building the lock target; the
     * core never looks a name up. Null when the target is gone (the
     * segment plays free, never aborts).
     */
    private val directorLockResolver = object : app.linkpoint.core.scene.DirectorLockResolver {
        override fun resolveTarget(target: app.linkpoint.core.scene.DirectorLockTarget): app.linkpoint.core.scene.Vec3? {
            return when (target.kind) {
                app.linkpoint.core.scene.DirectorLockTarget.Kind.OBJECT ->
                    scene.findByFullId(target.id)?.position
                app.linkpoint.core.scene.DirectorLockTarget.Kind.AVATAR -> {
                    val joint = target.joint ?: return null
                    val root = avatarRootPosition(target.id) ?: return null
                    val offset = target.jointWorldOffset()
                    root + app.linkpoint.core.scene.Quat.aroundZ(bodyYaw).rotate(offset)
                }
            }
        }

        /** v1: no dance-state signal exists in core (follow-up) — the lock always smooths at 0.15 s. */
        override fun isDancing(target: app.linkpoint.core.scene.DirectorLockTarget): Boolean = false
    }

    /** The Director playback machine (U-66): track + sampler + pace + lock + RLVa gate + frame clock. */
    private val directorMachine = app.linkpoint.core.scene.DirectorPlaybackMachine(
        clock = app.linkpoint.core.scene.DirectorClock { clock() },
        enforcement = { macroEnforcement },
        lockResolver = directorLockResolver,
    )

    /** The ticker driving the playback machine (~33 ms while active). */
    private var directorTicker: Job? = null

    /** The RLVa enforcement gate (U-59, D59.2) — U-42 plugs the real gate here later; allow-all until then. */
    private var macroEnforcement: MacroEnforcement = AllowAllMacroEnforcement

    /** The macro engine's view of this session's action surface (D59.8). */
    private val macroActions = object : MacroActions {
        override suspend fun say(text: String, chatType: Int) = sendChat(text, chatType)
        override suspend fun im(toId: Uuid, text: String) = sendInstantMessage(toId, text)
        override suspend fun teleport(region: String, x: Float, y: Float, z: Float) =
            this@ViewerSession.teleport(region, x, y, z)
        override suspend fun teleportHome() = this@ViewerSession.teleportHome()
        override suspend fun sit() = sitOnGround()
        override suspend fun stand() = standUp()
        override suspend fun moveItem(itemId: Uuid, folderId: Uuid, newName: String) =
            moveInventoryItem(itemId, folderId, newName)
        override fun log(text: String) { /* the run result carries the log; nothing to surface here */ }
    }

    /** The region's reported complexity per avatar id (AvatarRenderInfo GET). */
    private val _reportedComplexity = MutableStateFlow<Map<Uuid, Int>>(emptyMap())
    val reportedComplexity: StateFlow<Map<Uuid, Int>> get() = _reportedComplexity

    /** The region's reporting-limit / over-limit counts (AvatarRenderInfo GET), when the region reports them. */
    private val _renderInfoRegion = MutableStateFlow<RenderInfoRegionReport?>(null)
    val renderInfoRegion: StateFlow<RenderInfoRegionReport?> get() = _renderInfoRegion

    /** Per-avatar GPU render times in ms, from the shell's renderer (O298.4 — the ART feed); absent means not slow. */
    private val avatarRenderTimes = SynchronizedMap<Uuid, Float>()

    private val complexityGatherer by lazy { AvatarComplexityGatherer(scene, appearances, attachments) }
    private val complexityTrigger = Channel<Unit>(Channel.CONFLATED)
    private val complexityWorkerLock = SynchronizedObject()
    private var complexityWorkerJob: Job? = null
    private val _complexityRecomputeCount = atomic(0L)
    internal val complexityRecomputeCount: Long get() = _complexityRecomputeCount.value
    private var renderInfoLoop: AvatarRenderInfoLoop? = null

    /**
     * The mesh/texture providers the complexity gatherer reads from;
     * the shell sets its caches here (mesh cost data via
     * [LlMesh.costData], texture sizes via its texture cache). The
     * defaults are "unknown" (see [ComplexityProviders] and the
     * gatherer's F57 gaps).
     */
    var complexityProviders: ComplexityProviders = ComplexityProviders()

    /** Named saved poses in this session (name → LLSD record); the shell owns the per-account file. */
    private val poserPresets = HashMap<String, Map<String, Any?>>()

    /** The legacy pose animation currently started on self, if any (U-53: Firestorm's `FSPose`). */
    private var legacyPoseAnimation: Uuid? = null

    /** Objects of the current region, kept up to date from the simulator's object messages. */
    val scene = SceneStore()

    /**
     * Object properties (U-51): the name/owner/description cache
     * Area Search filters on — see
     * [app.linkpoint.core.scene.ObjectPropertiesStore]. Filled by
     * [requestObjectProperties] and by ObjectPropertiesFamily
     * replies arriving on their own.
     */
    val propertiesStore = app.linkpoint.core.scene.ObjectPropertiesStore()

    /** Object-properties replies in flight, by the object they describe. */
    private val propertiesWaits = SynchronizedMap<Uuid, CompletableDeferred<app.linkpoint.core.scene.ObjectProperties>>()

    private val _objectProperties = MutableStateFlow<Map<Uuid, app.linkpoint.core.scene.ObjectProperties>>(emptyMap())
    /** Reactive map of known object properties keyed by object full UUID. */
    val objectProperties: StateFlow<Map<Uuid, app.linkpoint.core.scene.ObjectProperties>> = _objectProperties

    private val _taskInventories = MutableStateFlow<Map<Uuid, List<TaskInventoryItem>>>(emptyMap())
    /** Reactive map of fetched task-inventory items keyed by task (object) UUID. */
    val taskInventories: StateFlow<Map<Uuid, List<TaskInventoryItem>>> = _taskInventories

    /** Convenience lookup for Swift/Kotlin callers reading one object's fetched task inventory. */
    fun taskInventoryFor(taskId: Uuid): List<TaskInventoryItem>? = _taskInventories.value[taskId]

    /** Pending `CreateInventoryItem` waiters keyed by transaction UUID. */
    private val createItemWaiters = SynchronizedMap<Uuid, CompletableDeferred<InventoryItem>>()


    /** Object ids already asked for (dedup — the [requestedNames] pattern); cleared on login. */
    private val requestedProperties = HashSet<Uuid>()

    /**
     * Session-only temporary derender (U-51, F289.1): object
     * instance UUIDs hidden until relog — see
     * [app.linkpoint.core.scene.DerenderStore]. Cleared on login.
     */
    val derenderStore = app.linkpoint.core.scene.DerenderStore()

    /**
     * The permanent Asset Blacklist (U-51, F289.1): asset UUIDs
     * hidden everywhere they appear — see
     * [app.linkpoint.core.scene.AssetBlacklist]. The shell loads it
     * from its per-account file after login ([loadAssetBlacklist])
     * and saves it ([assetBlacklistText]) when it changes; the
     * session never clears it on connect.
     */
    val assetBlacklist = app.linkpoint.core.scene.AssetBlacklist()

    /** Live particle systems of the current region; shells tick it per frame against [scene] and draw the sprites. */
    val particleScene = app.linkpoint.core.scene.ParticleScene()

    /** Grass clumps of the current region; shells build it against [scene] + [heightmap] when the camera moves and draw the blades. */
    val grassScene = app.linkpoint.core.scene.GrassScene()

    /** Terrain heights of the current region, filled in as LayerData arrives. */
    val heightmap = Heightmap()

    private var login: LoginResult? = null
    private lateinit var agentId: Uuid
    private lateinit var sessionId: Uuid
    @Volatile private var circuit: Circuit? = null
    private var jobs = mutableListOf<Job>()
    private var circuitJobs = mutableListOf<Job>()
    private val requestedNames = HashSet<Uuid>()
    private var movementDone: CompletableDeferred<Unit>? = null
    private var logoutDone: CompletableDeferred<Unit>? = null
    private var mapReply: CompletableDeferred<List<MapBlockInfo>>? = null
    private var coarse: Incoming.CoarseLocations? = null

    val selfId: Uuid? get() = if (::agentId.isInitialized) agentId else null
    val selfName: String? get() = login?.fullName
    val currentCircuit: Circuit? get() = circuit

    suspend fun connect(result: LoginResult) {
        check(_state.value == ConnectionState.DISCONNECTED) { "Already connected" }
        intentionalLogout = false
        errorRecoveryManager.cancelPendingTasks(clearExhausted = true)
        errorRecoveryManager.clearActiveError()
        _recoveryState.value = SessionRecoveryState(isOnline = networkMonitor.isOnline.value)
        _state.value = ConnectionState.CONNECTING
        _chat.value = emptyList(); _filterLog.value = emptyList(); drawDistanceOverrideMeters = null; bandwidthKbps = defaultBandwidthKbps(); _region.value = null; _balance.value = null; scene.clear(); particleScene.clear(); grassScene.clear(); heightmap.clear(); appearances.clear(); attachments.clear(); animesh.clear(); macros.clear(); animationPlayer.clear(); poser.clear(); legacyPoseAnimation = null; animationAssets.clear(); materialFetcher.clear(); meshFetcher.clear(); gestureFetcher.clear(); ownAnimations.clear(); materialWriter.clear(); _materialUpdatesPending.value = 0; _materialFlushNeeded.value = false; unknownStreamingMethodsSeen = 0; ownAppearance.onDisconnected(); gameControl.clear(); _gameControlEnabled.value = false; _gameControlActions.value = GameControlActions(); _cameraState.value = app.linkpoint.core.scene.CameraPresetSettings.DEFAULT_STATE; directorMachine.reset(); _directorTrack.value = null; _directorState.value = app.linkpoint.core.scene.DirectorPlaybackState.IDLE; directorTicker?.cancel(); directorTicker = null
        cancelComplexityWorker()
        _avatarComplexity.value = emptyMap(); _controlAvatarComplexity.value = emptyMap(); _reportedComplexity.value = emptyMap(); _renderInfoRegion.value = null; avatarRenderTimes.clear()
        _groups.value = emptyList(); groupStore.clear(); muteStore.clear(); nameStore.clear(); directoryStore.clear(); conversationStore.clear(); chatHistoryStore.clear(); chatHistoryRefreshJobs.values.forEach { it.cancel() }; chatHistoryRefreshJobs.clear(); transactionHistory.clear(); profileStore.clear(); propertiesStore.clear(); derenderStore.clear(); _activeConversation.value = null; requestedNames.clear(); requestedProperties.clear(); xfer.clear(); _parcel.value = null; _offers.value = emptyList()
        capsSettled = CompletableDeferred(); offlineMessagesRequested = false; chatHistoryRequested = false; orphanRecoveryDone = false
        _taskInventories.value = emptyMap(); _objectProperties.value = emptyMap()
        for ((txId, deferred) in createItemWaiters.entriesSnapshot()) {
            createItemWaiters.remove(txId)?.cancel()
        }
        _orphanedItems.value = emptyList(); _orphanedFolders.value = emptyList()
        _parcelMedia.value = null; _mediaPlayback.value = MediaPlayback()
        try {
            login = result
            agentId = Uuid.fromString(result.agentId)
            sessionId = Uuid.fromString(result.sessionId)
            // U-62: the voice session needs our id to recognise a
            // moderator-mute aimed at us, and the current
            // voice-processing settings to hand the engine at join.
            voice.localAgentId = agentId
            voice.voiceProcessingSettings = { _voiceProcessingSettings.value }
            nameStore.put(app.linkpoint.core.names.AgentName(agentId, result.firstName, result.lastName))
            _inventory.value = InventoryState(
                rootId = result.inventoryRootId?.let { runCatching { Uuid.fromString(it) }.getOrNull() },
                folders = result.inventorySkeleton.associateBy { it.id },
            )
            _friends.value = result.buddies.mapNotNull { b ->
                runCatching { Friend(Uuid.fromString(b.id), null, null, b.rightsGiven, b.rightsHas) }.getOrNull()
            }
            enterSimulator(result.simIp, result.simPort, result.seedCapability)
            _state.value = ConnectionState.CONNECTED
            // U-56: record the grid's `first_login` flag, and clear the
            // install first-run flag now that a login has succeeded
            // (mirrors FirstLoginThisInstall semantics; the mode itself
            // is untouched — a new user stays Simplified until they flip
            // the preference). The shell persists the transition with
            // viewerModeText().
            _loginFirstLogin.value = result.firstLogin
            if (_viewerMode.value.firstRun) _viewerMode.value = _viewerMode.value.copy(firstRun = false)
            jobs += scope.launch { agentUpdateLoop() }
            jobs += scope.launch { watchdog() }
            jobs += scope.launch { animationOverrideTickLoop() }
            jobs += scope.launch {
                networkMonitor.isOnline.collect { online ->
                    _recoveryState.update { cur ->
                        val msg = if (!online && (cur.phase == RecoveryPhase.DETECTING || cur.phase == RecoveryPhase.RECONNECTING)) {
                            t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK)
                        } else {
                            cur.message
                        }
                        cur.copy(isOnline = online, message = msg)
                    }
                }
            }
            requestNames(_friends.value.map { it.id })
            circuit?.send(Messages.moneyBalanceRequest(agentId, sessionId))
            circuit?.send(Messages.muteListRequest(agentId, sessionId))
            jobs += scope.launch { retrieveOfflineMessages() }
            jobs += scope.launch { syncChatHistoryAtLogin() }
            jobs += scope.launch { recoverOrphansAtLogin() }
        } catch (e: Throwable) {
            teardown()
            throw e
        }
    }

    private val switchLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Circuits to neighbouring simulators ("child agents"). A grid tells us about them with EnableSimulator and expects
     * us to open a circuit to each (UseCircuitCode) so that a region crossing or teleport can hand our agent over;
     * without them OpenSim answers a crossing with "agent update failed".
     */
    private class Child(val circuit: Circuit, val job: Job, val openedAt: Long, @Volatile var handshake: Received?) {
        /** True once the neighbour has sent us anything: its side of the child agent exists. */
        @Volatile var heard = false
    }
    private val children = SynchronizedMap<String, Child>()
    private val pendingChildren = SynchronizedMap<String, Int>()

    @Volatile private var arrivedAt = 0L

    /**
     * The teleport request we last sent (by name or home), kept for one automatic retry. OpenSim can accept the teleport
     * (TeleportFinish) and then drop our connection into a region that still holds a stale presence of ours; its
     * arrival authorisation is spent, so reconnecting cannot help, but asking for the teleport again works at once.
     */
    @Volatile private var lastTeleportRequest: Outgoing? = null
    @Volatile private var teleportRetriesLeft = 0
    @Volatile private var retriedAt = -STALE_FAILURE_WINDOW_MS
    /** After a re-request: true until OpenSim announces the new attempt (TeleportStart); a failure before that is the old one. */
    @Volatile private var awaitingRetryStart = false
    private fun sendTeleportRequest(msg: Outgoing) {
        setMovement(0, 0, 0, fly = false)
        lastTeleportRequest = msg; teleportRetriesLeft = 1
        teleportAskedAt = clock()
        circuit?.send(msg)
    }

    fun startTeleportSession(destination: String): TeleportSessionState {
        // U-66 (D66.1): a teleport ends Director playback — positions are
        // global, and the camera returns to its pre-play view.
        endDirectorPlayback()
        val state = TeleportSessionState(
            active = true,
            destination = destination,
            phase = TeleportPhase.INITIATING,
            stepPercent = 15,
            statusText = t(StringKeys.SESSION_TELEPORT_RESOLVING, mapOf("destination" to destination)),
            startedAt = clock()
        )
        _teleportSession.value = state
        return state
    }

    fun updateTeleportProgress(
        phase: TeleportPhase,
        stepPercent: Int,
        statusText: String,
        regionName: String? = null
    ) {
        val cur = _teleportSession.value
        val validPercent = stepPercent.coerceIn(0, 100)
        _teleportSession.value = if (cur == null) {
            TeleportSessionState(
                active = true,
                destination = regionName ?: t(StringKeys.SESSION_TELEPORT_DESTINATION),
                regionName = regionName,
                phase = phase,
                stepPercent = validPercent,
                statusText = statusText,
                startedAt = clock()
            )
        } else {
            cur.copy(
                phase = phase,
                stepPercent = validPercent,
                statusText = statusText.ifBlank { cur.statusText },
                regionName = regionName ?: cur.regionName
            )
        }
    }

    fun failTeleportSession(reason: String) {
        val cur = _teleportSession.value
        _teleportSession.value = if (cur == null) {
            TeleportSessionState(
                active = true,
                destination = t(StringKeys.SESSION_TELEPORT_DESTINATION),
                phase = TeleportPhase.FAILED,
                stepPercent = 0,
                statusText = t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                error = reason,
                startedAt = clock()
            )
        } else {
            cur.copy(
                phase = TeleportPhase.FAILED,
                statusText = t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                error = reason
            )
        }
    }

    fun completeTeleportSession(regionName: String? = null) {
        val cur = _teleportSession.value ?: return
        _teleportSession.value = cur.copy(
            phase = TeleportPhase.COMPLETED,
            stepPercent = 100,
            statusText = t(StringKeys.SESSION_TELEPORT_ARRIVED),
            regionName = regionName ?: cur.regionName,
            completedAt = clock()
        )
        scope.launch {
            delay(500)
            _teleportSession.value = null
        }
    }

    fun cancelTeleportSession() {
        teleportAskedAt = 0
        lastTeleportRequest = null
        awaitingRetryStart = false
        _teleportSession.value = null
    }

    fun retryTeleport() {
        val current = _teleportSession.value
        val dest = current?.destination ?: return
        startTeleportSession(dest)
        val lastReq = lastTeleportRequest
        if (dest.equals("home", ignoreCase = true)) {
            teleportHome()
        } else if (lastReq != null) {
            scope.launch {
                settleChildren()
                sendTeleportRequest(lastReq)
            }
        } else {
            scope.launch {
                try {
                    teleport(dest)
                } catch (e: Exception) {
                    failTeleportSession(e.message ?: "Teleport failed")
                }
            }
        }
    }

    /** Set when we have asked for a teleport and not yet arrived or heard that it failed. */
    @Volatile private var teleportAskedAt = 0L
    private val teleportInFlight get() = teleportAskedAt != 0L && clock() - teleportAskedAt < 60_000

    private fun enableChild(ip: String, port: Int, circuitCode: Int = login!!.circuitCode) {
        if (_state.value == ConnectionState.DISCONNECTED) return
        // Opening a child circuit while a teleport is under way makes OpenSim race our UseCircuitCode against the
        // teleport's agent update (it throws and the teleport fails); we will be told about the neighbours again on arrival.
        if (teleportInFlight) {
            pendingChildren["$ip:$port"] = circuitCode
            return
        }
        pendingChildren.remove("$ip:$port")
        val key = "$ip:$port"
        val root = circuit?.remote
        if (children.containsKey(key) || (root != null && root.host == ip && root.port == port)) return
        val c = circuitFactory(scope, ip, port)
        lateinit var child: Child
        c.start()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            c.messages.collect { rx ->
                child.heard = true
                if (rx.id == Msg.RegionHandshake) {
                    child.handshake = rx
                    c.send(Messages.regionHandshakeReply(agentId, sessionId))
                    c.send(Messages.agentThrottle(agentId, sessionId, circuitCode, throttleList()))
                }
            }
        }
        child = Child(c, job, clock(), null)
        children[key] = child
        c.send(Messages.useCircuitCode(circuitCode, sessionId, agentId))
    }

    private fun processPendingChildren() {
        if (teleportInFlight) return
        val pending = pendingChildren.entriesSnapshot().associate { it.first to it.second }
        for ((key, code) in pending) {
            val ip = key.substringBeforeLast(":")
            val portStr = key.substringAfterLast(":")
            val port = portStr.toIntOrNull() ?: continue
            enableChild(ip, port, code)
        }
    }

    /**
     * Give child circuits that were opened a moment ago time to be accepted before a teleport request goes out. OpenSim
     * handles a UseCircuitCode for a region and a teleport into that same region concurrently, throws, drops our
     * presence there and fails the teleport 25 s later ("UpdateAgent failed"); seen live when a viewer teleports within
     * a second of arriving next to the target. Bounded so a silent neighbour cannot stall a teleport.
     */
    private suspend fun settleChildren(maxWaitMs: Long = 3_000) {
        val startWait = clock()
        while (teleportInFlight && clock() - startWait < 30_000) delay(50)
        // Right after arriving, the new region's event queue has usually not announced its neighbours yet; if we sent the
        // request now they would be announced (and connected) in the middle of the teleport. Let that happen first.
        val grace = arrivedAt + ARRIVAL_GRACE_MS - clock()
        if (arrivedAt != 0L && grace > 0) delay(grace)
        val end = clock() + maxWaitMs
        while (clock() < end && children.valuesSnapshot().any { !it.heard && clock() - it.openedAt < maxWaitMs }) delay(50)
        if (children.size > 0) delay(500) // the neighbour answered; let its presence finish setting up
    }

    private fun closeChildren() {
        pendingChildren.clear()
        for (k in children.keysSnapshot()) children.remove(k)?.let { it.job.cancel(); it.circuit.close() }
    }

    /** Open a circuit to a simulator and complete the handshake. Used at login, teleport and region crossing. */
    private suspend fun enterSimulator(
        ip: String,
        port: Int,
        seedCapability: String,
        timeoutMs: Long = handshakeTimeoutMs,
        initialPosition: FloatArray? = null,
        circuitCode: Int = login!!.circuitCode,
    ) = switchLock.withLock {
        val code = circuitCode
        val previous = circuit
        val previousJobs = circuitJobs
        // Stop listening to the old simulator and forget its region *before* the new circuit starts: the new
        // simulator begins streaming terrain and objects as soon as it accepts us, and those must not be wiped.
        previousJobs.forEach { it.cancel() }
        cancelComplexityWorker()
        scene.clear(); particleScene.clear(); grassScene.clear(); heightmap.clear(); _nearby.value = emptyList()
        _parcel.value = null; _parcelMedia.value = null; _mediaPlayback.value = MediaPlayback() // the old parcel's stream must not follow us

        if (initialPosition != null) {
            _region.update { it?.copy(position = initialPosition) }
        }

        // A neighbour we already hold a circuit to is promoted: it has seen UseCircuitCode, so only the movement completes.
        val promoted = children.remove("$ip:$port")
        promoted?.job?.cancel()
        val fresh = promoted?.circuit ?: circuitFactory(scope, ip, port)
        val done = CompletableDeferred<Unit>()
        movementDone = done
        circuitJobs = mutableListOf()
        circuit = fresh
        // UNDISPATCHED: the flows do not replay, so we must be subscribed before the first packet can arrive.
        // The subscription therefore has to be registered BEFORE start():
        // the receive loop runs on its own dispatcher and can process a
        // queued datagram (a fast local simulator's movement completion)
        // in the gap, emitting it to nobody.
        circuitJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { fresh.messages.collect { onMessage(it) } }
        if (promoted == null) fresh.start()
        circuitJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) { fresh.lost.collect { if (it == Msg.UseCircuitCode && !(lastTeleportRequest != null && teleportRetriesLeft > 0)) _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_CIRCUIT_NO_ANSWER))) } }
        // The region handshake may already have arrived while this simulator was only a neighbour: process it now.
        promoted?.handshake?.let { onMessage(it) }
        if (promoted == null) fresh.send(Messages.useCircuitCode(code, sessionId, agentId))
        fresh.send(Messages.completeAgentMovement(agentId, sessionId, code))
        sendAgentUpdate()
        try {
            withTimeout(timeoutMs) { done.await() }
        } catch (e: TimeoutCancellationException) {
            fresh.close(); circuitJobs.forEach { it.cancel() }
            // Go back to listening to the old simulator, if there was one.
            circuit = previous
            circuitJobs = if (previous != null) mutableListOf(scope.launch(start = CoroutineStart.UNDISPATCHED) { previous.messages.collect { onMessage(it) } }) else mutableListOf()
            val seconds = (timeoutMs / 1000.0).toString().removeSuffix(".0")
            val localized = LocalizedMessage.of(StringKeys.SESSION_HANDSHAKE_TIMEOUT, "seconds" to seconds)
            throw HttpException(t(localized), localized = localized)
        }
        previous?.close()
        currentSimIp = ip
        currentSimPort = port
        currentCircuitCode = code
        currentSeedCapability = seedCapability
        consecutiveEventQueueRecoveries = 0
        teleportAskedAt = 0
        arrivedAt = clock()
        // Teleport / region change (llagent.cpp:5719): re-assert the Always animations in full.
        reassertAlwaysAnimations()
        // The grid announces the new neighbours (including the region we just left) once we are in.
        closeChildren()
        processPendingChildren()
        startCaps(seedCapability)
    }

    private var capsJob: Job? = null
    private var eventQueueJob: Job? = null
    @Volatile private var currentSimIp: String = ""
    @Volatile private var currentSimPort: Int = 0
    @Volatile private var currentCircuitCode: Int = 0
    @Volatile private var currentSeedCapability: String = ""
    @Volatile private var consecutiveEventQueueRecoveries: Int = 0
    @Volatile private var intentionalLogout: Boolean = false

    /**
     * Completed when the current region's capability fetch has settled
     * (answered or failed — or immediately, when there is no seed to
     * fetch). The offline-IM retrieval (U-19) waits on this: its
     * cap-vs-legacy choice needs the region's capability set, the same
     * gate the official viewer applies ("capabilitiesReceived").
     * Recreated per [connect]; completing an already-completed one (a
     * teleport's re-entry) is a no-op.
     */
    private var capsSettled = CompletableDeferred<Unit>()

    private fun startCaps(seed: String) {
        capsJob?.cancel()
        eventQueueJob?.cancel()
        currentSeedCapability = seed
        if (seed.isBlank()) {
            capsSettled.complete(Unit)
            return
        }
        capsJob = scope.launch {
            try {
                val seedResult = Caps.fetchWithFeatures(http, seed)
                applyFetchedCapsAndRunEventQueue(seed, seedResult)
            } catch (e: CancellationException) {
                capsSettled.complete(Unit)
                throw e
            } catch (e: Exception) {
                capsSettled.complete(Unit)
                val reason = (e as? HttpException)?.localized?.let { t(it) }
                    ?: (e.message ?: "")
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_CAPS_UNREACHABLE, mapOf("reason" to reason))))
            }
        }
    }

    private fun restartCapsWithFetched(seed: String, seedResult: Caps.SeedResult) {
        currentSeedCapability = seed
        val caps = seedResult.caps
        _capabilities.value = caps
        capsSettled.complete(Unit)
        val eq = caps["EventQueueGet"] ?: return
        startEventQueueLoop(seed, eq)
    }

    private fun startEventQueueLoop(seed: String, eq: String) {
        eventQueueJob?.cancel()
        eventQueueJob = scope.launch {
            val exit = EventQueue(http, eq).run(
                scope = this,
                onEvent = ::onEvent,
                onHealthy = {
                    consecutiveEventQueueRecoveries = 0
                    if (_state.value == ConnectionState.RECOVERING) {
                        _state.value = ConnectionState.CONNECTED
                    }
                    if (_recoveryState.value.phase == RecoveryPhase.DETECTING || _recoveryState.value.phase == RecoveryPhase.RECONNECTING) {
                        _recoveryState.value = SessionRecoveryState(
                            phase = RecoveryPhase.RECOVERED,
                            isOnline = networkMonitor.isOnline.value,
                            message = t(StringKeys.SESSION_RECOVERED),
                        )
                    }
                },
            )
            handleEventQueueExit(seed, exit)
        }
    }

    private suspend fun CoroutineScope.applyFetchedCapsAndRunEventQueue(seed: String, seedResult: Caps.SeedResult) {
        val caps = seedResult.caps
        _capabilities.value = caps
        capsSettled.complete(Unit)
        // Voice and game-control gates: resolve SimulatorFeatures once per
        // region entry (inline from seed or a single GET to the cap URL)
        // and pass the map to both gates without extra seed POSTs.
        // Fails closed — a region that never answers leaves game-control
        // shut and voice availability Unknown.
        launch {
            _gameControlEnabled.value = false
            val features = Caps.fetchSimulatorFeatures(http, seedResult)
            _gameControlEnabled.value = GameControlGate.isEnabled(features)
            voice.onRegionEntered(seed, prefetchedFeatures = features, featuresKnown = true)
        }
        // UI language (U-63): the grid learns the agent language
        // after login / region change, per LLAgentLanguage::update.
        // No-op when the region does not offer the cap.
        launch { updateAgentLanguage() }
        // AvatarRenderInfo loop (U-57): the region reports avatar
        // weights (GET every 15 s) and this viewer reports its
        // own (POST every 60 s + 2 s per avatar). Only when the
        // region offers the cap — OpenSim 0.9.3.0 does not, so
        // the loop never starts there. A region change cancels
        // the caps job, which cancels the loop with it.
        caps["AvatarRenderInfo"]?.let { url ->
            val client = AvatarRenderInfoClient(http, url)
            val loop = AvatarRenderInfoLoop(client, ::renderInfoEntries) { result ->
                _reportedComplexity.value = result.reported
                val reporting = result.reportingLimit
                val over = result.overlimit
                if (reporting != null && over != null) _renderInfoRegion.value = RenderInfoRegionReport(reporting, over)
            }
            renderInfoLoop = loop
            loop.start(this)
        }
        caps["ExtEnvironment"]?.let { url ->
            launch {
                try {
                    val r = http.get("$url?parcelid=-1", mapOf("Accept" to "application/llsd+xml"), 30_000)
                    if (r.ok) RegionEnvironment.fromLlsd(Llsd.parseXml(r.body).asLlsdMap())?.let { _environment.value = it }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { /* keep the estimated sky */ }
            }
        }
        val eq = caps["EventQueueGet"] ?: return
        startEventQueueLoop(seed, eq)
    }

    private suspend fun handleEventQueueExit(seed: String, exit: EventQueueExit) {
        if (exit is EventQueueExit.Cancelled) return
        val (exitMessage, exitError) = when (exit) {
            is EventQueueExit.Expired -> exit.message to exit.error
            is EventQueueExit.TransientFailure -> exit.message to exit.error
            EventQueueExit.Cancelled -> return
        }
        _notices.tryEmit(ViewerNotice.Error(t(exitError.localized)))
        if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT || _state.value == ConnectionState.DISCONNECTED) {
            return
        }
        val activeSeed = currentSeedCapability.ifBlank { seed }
        if (activeSeed.isBlank()) {
            val sanitized = ErrorRecoveryManager.sanitizeMessage(exitMessage)
            failSessionRecovery(
                DiagnosticError(
                    code = "EVENT_QUEUE_RECOVERY",
                    category = "caps",
                    message = sanitized,
                    attempts = 1,
                    details = mapOf("cause" to sanitized),
                ),
                disconnectReason = t(StringKeys.SESSION_RECOVERY_FAILED, mapOf("reason" to sanitized)),
            )
            return
        }
        consecutiveEventQueueRecoveries++
        if (consecutiveEventQueueRecoveries > MAX_EVENT_QUEUE_RECOVERIES) {
            val sanitized = ErrorRecoveryManager.sanitizeMessage(exitMessage)
            val err = DiagnosticError(
                code = "EVENT_QUEUE_RECOVERY",
                category = "caps",
                message = "Operation failed after $MAX_EVENT_QUEUE_RECOVERIES retries: $sanitized",
                attempts = MAX_EVENT_QUEUE_RECOVERIES,
                details = mapOf("cause" to sanitized),
            )
            failSessionRecovery(
                err,
                disconnectReason = t(StringKeys.SESSION_RECOVERY_FAILED, mapOf("reason" to err.message)),
            )
            return
        }
        scheduleCapsRecovery(activeSeed)
    }

    private fun scheduleCapsRecovery(seed: String) {
        if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT || _state.value == ConnectionState.DISCONNECTED) return
        _state.value = ConnectionState.RECOVERING
        val online = networkMonitor.isOnline.value
        _recoveryState.value = SessionRecoveryState(
            phase = RecoveryPhase.DETECTING,
            attempts = 0,
            maxRetries = CAPS_RECOVERY_MAX_RETRIES,
            isOnline = online,
            message = if (online) t(StringKeys.SESSION_RECONNECTING) else t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK),
        )
        errorRecoveryManager.enqueueRetryAsync(
            category = "caps",
            code = "EVENT_QUEUE_RECOVERY",
            description = "Refetch simulator capabilities and restart event queue",
            maxRetries = CAPS_RECOVERY_MAX_RETRIES,
            onAttempt = { attempt, max ->
                if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                    _recoveryState.value = SessionRecoveryState(
                        phase = RecoveryPhase.RECONNECTING,
                        attempts = attempt,
                        maxRetries = max,
                        isOnline = networkMonitor.isOnline.value,
                        message = t(StringKeys.SESSION_RECONNECTING_ATTEMPT, mapOf("attempt" to attempt.toString(), "max" to max.toString())),
                    )
                }
            },
            onExhausted = { error ->
                if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                    failSessionRecovery(
                        error,
                        disconnectReason = t(StringKeys.SESSION_RECOVERY_FAILED, mapOf("reason" to error.message)),
                    )
                }
            },
        ) {
            if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT) return@enqueueRetryAsync
            val freshSeedResult = Caps.fetchWithFeatures(http, seed)
            if (freshSeedResult.caps["EventQueueGet"].isNullOrBlank()) {
                throw HttpException("Seed capability did not return EventQueueGet", 404)
            }
            if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT) return@enqueueRetryAsync
            _state.value = ConnectionState.CONNECTED
            _recoveryState.value = SessionRecoveryState(
                phase = RecoveryPhase.RECOVERED,
                isOnline = networkMonitor.isOnline.value,
                message = t(StringKeys.SESSION_RECOVERED),
            )
            restartCapsWithFetched(seed, freshSeedResult)
        }
    }

    private fun scheduleCircuitRecovery() {
        if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT || _state.value == ConnectionState.DISCONNECTED) return
        val ip = currentSimIp
        val port = currentSimPort
        val code = currentCircuitCode
        val seed = currentSeedCapability
        if (ip.isBlank() || port <= 0) {
            scope.launch {
                _notices.tryEmit(ViewerNotice.Disconnected(t(StringKeys.SESSION_DISCONNECTED_NO_RESPONSE)))
                teardown()
            }
            return
        }
        _state.value = ConnectionState.RECOVERING
        val online = networkMonitor.isOnline.value
        _recoveryState.value = SessionRecoveryState(
            phase = RecoveryPhase.DETECTING,
            attempts = 0,
            maxRetries = CIRCUIT_RECOVERY_MAX_RETRIES,
            isOnline = online,
            message = if (online) t(StringKeys.SESSION_RECONNECTING) else t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK),
        )
        val recoveryTimeoutMs = minOf(handshakeTimeoutMs, maxOf(silenceTimeoutMs, 500L))
        errorRecoveryManager.enqueueRetryAsync(
            category = "circuit",
            code = "CIRCUIT_RECOVERY",
            description = "Re-establish simulator circuit to $ip:$port",
            maxRetries = CIRCUIT_RECOVERY_MAX_RETRIES,
            onAttempt = { attempt, max ->
                if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                    _recoveryState.value = SessionRecoveryState(
                        phase = RecoveryPhase.RECONNECTING,
                        attempts = attempt,
                        maxRetries = max,
                        isOnline = networkMonitor.isOnline.value,
                        message = t(StringKeys.SESSION_RECONNECTING_ATTEMPT, mapOf("attempt" to attempt.toString(), "max" to max.toString())),
                    )
                }
            },
            onExhausted = { error ->
                if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                    failSessionRecovery(
                        error,
                        disconnectReason = "${t(StringKeys.SESSION_DISCONNECTED_NO_RESPONSE)}: ${error.message}",
                    )
                }
            },
        ) {
            if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT) return@enqueueRetryAsync
            enterSimulator(ip, port, seed, timeoutMs = recoveryTimeoutMs, circuitCode = code)
            if (intentionalLogout || _state.value == ConnectionState.LOGGING_OUT) return@enqueueRetryAsync
            _state.value = ConnectionState.CONNECTED
            _recoveryState.value = SessionRecoveryState(
                phase = RecoveryPhase.RECOVERED,
                isOnline = networkMonitor.isOnline.value,
                message = t(StringKeys.SESSION_RECOVERED),
            )
        }
    }

    private suspend fun failSessionRecovery(error: DiagnosticError, disconnectReason: String) {
        _recoveryState.value = SessionRecoveryState(
            phase = RecoveryPhase.FAILED,
            attempts = error.attempts,
            maxRetries = error.attempts,
            isOnline = networkMonitor.isOnline.value,
            message = disconnectReason,
            activeError = error,
            canRetry = errorRecoveryManager.exhaustedTasks.value.isNotEmpty(),
        )
        teardown(preserveRecoveryFailure = true)
        _notices.tryEmit(ViewerNotice.Disconnected(disconnectReason))
    }

    /** Explicitly retries any exhausted recovery tasks (for shell retry/reconnect actions). */
    suspend fun retryRecovery(): Int {
        if (errorRecoveryManager.exhaustedTasks.value.isEmpty()) return 0
        intentionalLogout = false
        _state.value = ConnectionState.RECOVERING
        _recoveryState.update {
            it.copy(
                phase = RecoveryPhase.RECONNECTING,
                isOnline = networkMonitor.isOnline.value,
                message = t(StringKeys.SESSION_RECONNECTING),
                canRetry = false,
            )
        }
        return errorRecoveryManager.retryAllExhausted()
    }

    private suspend fun onEvent(e: SimEvent) {
        when (e.message) {
            "TeleportFinish" -> {
                val info = (e.body["Info"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: (e.body["Info"] as? Map<*, *>) ?: return
                val ip = when (val raw = info["SimIP"]) {
                    is ByteArray -> raw.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    is String -> raw
                    else -> return
                }
                val port = (info["SimPort"] as? Number)?.toInt() ?: return
                val seed = info["SeedCapability"]?.toString() ?: ""
                val code = (info["CircuitCode"] as? Number)?.toInt() ?: login!!.circuitCode
                _notices.tryEmit(ViewerNotice.Teleport(t(StringKeys.SESSION_TELEPORT_ARRIVING)))
                updateTeleportProgress(TeleportPhase.ARRIVING, 90, t(StringKeys.SESSION_TELEPORT_ARRIVING_PROGRESS))
                val retry = lastTeleportRequest?.takeIf { teleportRetriesLeft > 0 }
                try {
                    // With a retry available, do not wait the full handshake budget on a connection that is not going to work.
                    enterSimulator(ip, port, seed, if (retry != null) minOf(handshakeTimeoutMs, TELEPORT_ARRIVAL_TIMEOUT_MS) else handshakeTimeoutMs, circuitCode = code)
                    lastTeleportRequest = null
                } catch (ex: Exception) {
                    if (retry != null && teleportRetriesLeft > 0) {
                        teleportRetriesLeft--
                        _notices.tryEmit(ViewerNotice.Teleport(t(StringKeys.SESSION_TELEPORT_RETRYING)))
                        updateTeleportProgress(TeleportPhase.CONTACTING, 40, t(StringKeys.SESSION_TELEPORT_RETRYING))
                        delay(1_000)
                        teleportAskedAt = clock()
                        retriedAt = clock(); awaitingRetryStart = true
                        circuit?.send(retry)
                    } else {
                        val reason = (ex as? HttpException)?.localized?.let { t(it) } ?: ex.message
                        failTeleportSession(reason ?: t(StringKeys.SESSION_TELEPORT_FAILED_GENERIC))
                        _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to (reason ?: "")))))
                    }
                }
            }
            // Event bodies are LLSD values: since seam #4 their uuid entries are the
            // common Uuid, used directly.
            "AgentGroupDataUpdate" -> {
                // The dataserver sends the whole membership set every time:
                // replace unconditionally, so leaving the last group empties
                // the list (the old non-empty guard stranded it).
                _groups.value = app.linkpoint.core.groups.groupInfosFromEvent(e.body)
            }
            "ChatterBoxSessionStartReply" -> {
                groupStore.applySessionStartReply(e.body)
            }
            "ChatterBoxSessionEventReply" -> {
                // A failed session event means the simulator dropped the
                // session; LibreMetaverse re-joins. Only for sessions we
                // still track as group chats.
                val failed = groupStore.applySessionEventReply(e.body)
                if (failed != null && failed in groupStore.chats.value && _groups.value.any { it.id == failed }) {
                    circuit?.send(groupChatIm(failed, "", ImDialog.SESSION_GROUP_START, ByteArray(0)))
                    groupStore.markChatJoined(failed, false)
                }
            }
            "ChatterBoxInvitation" -> {
                groupStore.applyInvitation(e.body)?.let { invite ->
                    system(t(StringKeys.CHAT_SESSION_INVITED, mapOf("name" to invite.fromName)))
                }
            }
            "ForceCloseChatterBoxSession" -> {
                val sessionId = e.body["session_id"] as? Uuid
                if (sessionId != null) {
                    groupStore.forgetSession(sessionId)
                    conversationStore.clearTyping(sessionId)
                    val reason = e.body["reason"]?.toString().orEmpty()
                    system(if (reason.isBlank()) t(StringKeys.CHAT_SESSION_CLOSED) else t(StringKeys.CHAT_SESSION_CLOSED_REASON, mapOf("reason" to reason)))
                }
            }
            "ParcelProperties" -> {
                val d = e.body["ParcelData"].asLlsdList()?.firstOrNull().asLlsdMap() ?: return
                fun int(k: String) = (d[k] as? Number)?.toInt()
                fun bool(k: String) = when (val v = d[k]) { is Boolean -> v; is Number -> v.toInt() != 0; else -> false }
                _parcel.value = ParcelInfo(
                    int("LocalID") ?: -1, d["Name"]?.toString() ?: "", d["Desc"]?.toString() ?: "", int("Area") ?: 0,
                    (d["OwnerID"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L },
                    int("MaxPrims"), int("TotalPrims"), d["MusicURL"]?.toString() ?: "", d["MediaURL"]?.toString() ?: "",
                    media = parcelMediaOf(d, e.body["MediaData"].asLlsdList()?.firstOrNull().asLlsdMap()),
                    parcelFlags = int("ParcelFlags"),
                    groupId = (d["GroupID"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L },
                    isGroupOwned = bool("IsGroupOwned"),
                ).also { info ->
                    val old = _parcelMedia.value
                    _parcelMedia.value = info.media
                    if (info.media == null || old?.url != info.media.url) _mediaPlayback.value = MediaPlayback()
                }
            }
            "EnableSimulator" -> {
                for (info in e.body["SimulatorInfo"].asLlsdList().orEmpty()) {
                    val m = info.asLlsdMap() ?: continue
                    val ip = (m["IP"] as? ByteArray)?.takeIf { it.size == 4 }?.joinToString(".") { (it.toInt() and 0xFF).toString() } ?: continue
                    val port = (m["Port"] as? Number)?.toInt() ?: continue
                    val code = (m["CircuitCode"] as? Number)?.toInt() ?: login!!.circuitCode
                    if (_state.value != ConnectionState.DISCONNECTED) enableChild(ip, port, code)
                }
            }
            "CrossedRegion" -> {
                val rd = (e.body["RegionData"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: (e.body["RegionData"] as? Map<*, *>) ?: return
                val ip = when (val raw = rd["SimIP"]) {
                    is ByteArray -> raw.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    is String -> raw
                    else -> return
                }
                val port = (rd["SimPort"] as? Number)?.toInt() ?: return
                val posList = rd["Position"] as? List<*>
                val pos = if (posList != null && posList.size >= 3) {
                    floatArrayOf(
                        (posList[0] as? Number)?.toFloat() ?: 128f,
                        (posList[1] as? Number)?.toFloat() ?: 128f,
                        (posList[2] as? Number)?.toFloat() ?: 30f
                    )
                } else null
                try { enterSimulator(ip, port, rd["SeedCapability"]?.toString() ?: "", initialPosition = pos) } catch (ex: Exception) {
                    _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_TELEPORT_REGION_CROSS_FAILED, mapOf("reason" to (ex.message ?: "")))))
                }
            }
        }
    }

    /** Media settings from ParcelProperties: the basics live in ParcelData, description/size/type/loop in MediaData (or alongside, on some grids). */
    private fun parcelMediaOf(d: Map<*, *>, extra: Map<*, *>?): ParcelMedia? {
        fun str(k: String) = (extra?.get(k) ?: d[k])?.toString().orEmpty()
        fun int(k: String) = ((extra?.get(k) ?: d[k]) as? Number)?.toInt() ?: 0
        fun bool(k: String) = when (val v = extra?.get(k) ?: d[k]) { is Boolean -> v; is Number -> v.toInt() != 0; else -> false }
        val url = d["MediaURL"]?.toString().orEmpty()
        val id = (d["MediaID"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
        if (url.isBlank() && id == null) return null
        return ParcelMedia(url, id, bool("MediaAutoScale"), mediaType(str("MediaType")), str("MediaDesc"), int("MediaWidth"), int("MediaHeight"), bool("MediaLoop"))
    }

    /** Grids send "none/none" for "no type given"; that is the absence of a type, not a type. */
    private fun mediaType(raw: String) = raw.takeUnless { it.equals("none/none", ignoreCase = true) }.orEmpty()

    private fun applyMediaCommand(c: Incoming.ParcelMediaCommand) {
        _mediaPlayback.update { cur ->
            when (c.command) {
                0L -> MediaPlayback(MediaState.STOPPED, 0f, cur.loop)            // STOP
                1L -> cur.copy(state = MediaState.PAUSED)                        // PAUSE
                2L -> cur.copy(state = MediaState.PLAYING)                       // PLAY
                3L -> MediaPlayback(MediaState.PLAYING, cur.timeSeconds, true)   // LOOP
                6L -> cur.copy(timeSeconds = c.time.coerceAtLeast(0f))           // TIME: seek
                8L -> MediaPlayback()                                            // UNLOAD
                13L -> cur.copy(loop = c.time != 0f)                             // LOOP_SET
                else -> cur // texture/url/agent/align/type/size/desc arrive as a ParcelMediaUpdate
            }
        }
        if (c.command == 8L) _parcelMedia.value = null
    }

    private fun onMessage(rx: Received) {
        _raw.tryEmit(rx)
        if (rx.id in ObjectDecoder.MESSAGE_IDS) {
            // Objects announced by id only (we keep no cache) must be requested in full.
            val result = scene.applyAndReport(rx)
            for (chunk in result.need.chunked(255)) circuit?.send(Messages.requestMultipleObjects(agentId, sessionId, chunk))
            // Attachment bookkeeping (U-30): a full object parented to an avatar is a worn
            // attachment (its State byte is the point); a killed one stops being worn.
            // Animesh detection (U-58): the linkset root's 0x70 flag is re-evaluated on
            // every Full object (root or child, whichever arrives last fixes the record).
            // An animesh part is NOT also an attachment (the viewer skips the attachment
            // path for animeshes), so it is kept out of the attachment store.
            var animeshChanged = false
            for (obj in result.full) {
                if (animesh.noteObject(obj, scene)) animeshChanged = true
                if (animesh.isAnimeshPart(obj, scene)) continue
                val parentAgent = if (obj.parentId != 0L) scene.get(obj.parentId)?.takeIf { it.isAvatar }?.fullId else null
                attachments.applyObject(obj, parentAgent)
            }
            for (localId in result.killed) { attachments.removeObject(localId); if (animesh.removeObject(localId)) animeshChanged = true }
            // U-57: an avatar or attachment-tree object arriving in full
            // changes the ARC inputs (appearance, attachments, scale,
            // sculpt, faces) — schedule a debounced complexity refresh.
            // U-58: an animesh root/child arriving, or a record flipping,
            // changes the control-avatar costs too. Ordinary world linkset
            // child prims are ignored.
            if (animeshChanged || result.full.any { it.isAvatar || (it.parentId != 0L && scene.root(it)?.isAvatar == true) || animesh.isAnimeshPart(it, scene) }) {
                scheduleComplexityRecompute()
            }
            return
        }
        when (val m = Messages.parse(rx.id, rx.body)) {
            is Incoming.ChatFromSimulator -> if (m.message.isNotBlank() && !chatMuted(m)) {
                // Omnifilter (U-65): the replace-or-drop hook runs
                // before delivery — a dropped line never reaches chat
                // history, _chat, or macro callbacks (D65.3).
                val kind = if (m.sourceType == 2) ChatKind.OBJECT_IM else ChatKind.LOCAL
                val owner = if (m.sourceType == 2) m.ownerId else m.sourceId
                val entry = ChatEntry(
                    nextId(), kind, m.sourceId, m.fromName, m.message, m.chatType, null, false, clock(),
                    ownerId = m.ownerId.takeIf { it != Uuid.ZERO },
                )
                val type = if (m.sourceType == 2) MessageSourceType.OBJECT_CHAT else MessageSourceType.LOCAL_CHAT
                filterInboundChat(entry, MessageHaystack(m.fromName, m.message, _region.value?.name, owner, type))?.let { addChat(it) }
            }
            is Incoming.GenericStreaming -> onGenericStreaming(m)
            is Incoming.InstantMessage -> onInstantMessage(m)
            is Incoming.ScriptDialog -> onScriptDialog(m)
            is Incoming.ScriptQuestion -> onScriptQuestion(m)
            is Incoming.LoadUrl -> onLoadUrl(m)
            is Incoming.RegionHandshake -> {
                circuit?.send(Messages.regionHandshakeReply(agentId, sessionId))
                circuit?.send(Messages.agentThrottle(agentId, sessionId, login!!.circuitCode, throttleList()))
                _region.update {
                    val t = if (m.terrainStartHeights != null && m.terrainHeightRanges != null && m.terrainDetail.size == 4) TerrainInfo(m.terrainDetail, m.terrainStartHeights, m.terrainHeightRanges) else null
                    RegionInfo(m.regionName, m.simAccess, it?.handle ?: 0, it?.position, m.waterHeight, t, m.simOwner, m.isEstateManager)
                }
            }
            is Incoming.AgentMovementComplete -> {
                val oldHandle = _region.value?.handle ?: 0L
                _region.update { RegionInfo(it?.name, it?.access, m.regionHandle, m.position, it?.waterHeight, it?.terrain, it?.simOwner, it?.isEstateManager ?: false) }
                // U-66 (D66.1): a region crossing ends Director playback.
                // The initial login (old handle 0) also lands here, when
                // nothing plays — the call is a no-op then.
                if (m.regionHandle != 0L && m.regionHandle != oldHandle) endDirectorPlayback()
                movementDone?.complete(Unit)
                sendAgentUpdate()
                completeTeleportSession(_region.value?.name)
            }
            is Incoming.OnlineStatus -> _friends.update { list ->
                list.map { f -> if (f.id in m.ids) f.copy(online = m.online) else f }
            }
            is Incoming.FriendshipTerminated -> {
                val ex = _friends.value.firstOrNull { it.id == m.otherId }
                _friends.update { list -> list.filterNot { it.id == m.otherId } }
                if (ex != null) {
                    system(t(StringKeys.FRIENDS_REMOVED_YOU, mapOf("name" to (ex.name ?: t(StringKeys.FRIENDS_UNKNOWN_FRIEND)))))
                }
            }
            is Incoming.FriendRightsChanged -> applyFriendRights(m)
            is Incoming.UuidNames -> {
                for ((id, first, last) in m.names) nameStore.put(app.linkpoint.core.names.AgentName(id, first, last))
                refreshFriendNames()
                coarse?.let { applyCoarse(it) }
            }
            is Incoming.PeopleSearchResults -> {
                for (h in m.hits) nameStore.put(app.linkpoint.core.names.AgentName(h.id, h.firstName, h.lastName))
                refreshFriendNames()
                peopleWaits.remove(m.queryId)?.complete(m.hits)
            }
            is Incoming.PlacesSearchResults -> {
                // Query correlation is the wait map: a reply whose
                // query id has no wait outstanding is stale (the
                // search timed out, or a later page superseded it)
                // and drops here, exactly as the viewer drops a
                // reply whose query id names no live search.
                placesWaits.remove(m.queryId)?.complete(m.hits to m.status)
            }
            is Incoming.EventsSearchResults -> {
                eventsWaits.remove(m.queryId)?.complete(m.hits to m.status)
            }
            is Incoming.ObjectPropertiesFamily -> {
                // The reply lands in the store whether or not a
                // request is still outstanding for it — a late answer
                // after a timeout is still an answer — and completes
                // the wait of the call that asked, if any.
                val props = app.linkpoint.core.scene.ObjectProperties(
                    fullId = m.objectId, ownerId = m.ownerId, groupId = m.groupId,
                    baseMask = m.baseMask, ownerMask = m.ownerMask, groupMask = m.groupMask,
                    everyoneMask = m.everyoneMask, nextOwnerMask = m.nextOwnerMask,
                    ownershipCost = m.ownershipCost, saleType = m.saleType, salePrice = m.salePrice,
                    category = m.category, lastOwnerId = m.lastOwnerId,
                    name = m.name, description = m.description, requestFlags = m.requestFlags,
                )
                propertiesStore.put(props)
                _objectProperties.value = _objectProperties.value + (props.fullId to props)
                propertiesWaits.remove(props.fullId)?.complete(props)
            }
            is Incoming.ReplyTaskInventory -> {
                if (m.filename.isEmpty()) {
                    _taskInventories.value = _taskInventories.value + (m.taskId to emptyList())
                } else {
                    xfer.download(m.filename) { bytes ->
                        if (bytes != null) {
                            val parsed = TaskInventoryParser.parse(bytes)
                            _taskInventories.value = _taskInventories.value + (m.taskId to parsed)
                        }
                    }
                }
            }
            is Incoming.UpdateCreateInventoryItem -> {
                if (m.simApproved && m.items.isNotEmpty()) {
                    mergeLiveInventoryUpdate(emptyList(), m.items)
                    createItemWaiters.remove(m.transactionId)?.complete(m.items.first())
                }
            }
            is Incoming.BulkUpdateInventory -> {
                mergeLiveInventoryUpdate(m.folders, m.items)
                if (m.items.isNotEmpty()) {
                    createItemWaiters.remove(m.transactionId)?.complete(m.items.first())
                }
            }
            is Incoming.CoarseLocations -> { coarse = m; applyCoarse(m) }
            is Incoming.MoneyBalance -> {
                if (m.success) _balance.value = m.balance
                // A reply carrying a real transaction (not a pure
                // balance update) is the confirmation of a payment —
                // ours or one made to us; surface it as it arrived,
                // and record it in the history ledger (U-21) with the
                // balance this reply leaves us at (the new balance on
                // success, the unchanged one on a refusal).
                m.transaction?.let {
                    if (!it.isPureBalanceUpdate) {
                        _moneyTransactions.tryEmit(it)
                        transactionHistory.record(it, agentId, _balance.value, clock())
                    }
                }
            }
            is Incoming.TeleportStart -> {
                awaitingRetryStart = false
                updateTeleportProgress(TeleportPhase.CONTACTING, 40, t(StringKeys.SESSION_TELEPORT_CONTACTING))
                _notices.tryEmit(ViewerNotice.Teleport(t(StringKeys.SESSION_TELEPORT_STARTED)))
            }
            is Incoming.TeleportProgress -> {
                val currentPct = _teleportSession.value?.stepPercent ?: 40
                val nextPct = if (currentPct < 65) 65 else currentPct
                val msg = m.message.ifBlank { "Preparing avatar transfer..." }
                updateTeleportProgress(TeleportPhase.PREPARING, nextPct, msg)
                _notices.tryEmit(ViewerNotice.Teleport(m.message.ifBlank { t(StringKeys.SESSION_TELEPORT_TELEPORTING) }))
            }
            is Incoming.TeleportFailed -> if (awaitingRetryStart && clock() - retriedAt < STALE_FAILURE_WINDOW_MS) {
                // OpenSim reports the abandoned first attempt as failed before it starts the one we re-requested
                // (it handles the new request only once the old transfer has timed out).
                awaitingRetryStart = false
                updateTeleportProgress(TeleportPhase.CONTACTING, 40, t(StringKeys.SESSION_TELEPORT_CONTINUING))
                _notices.tryEmit(ViewerNotice.Teleport(t(StringKeys.SESSION_TELEPORT_CONTINUING)))
            } else {
                teleportAskedAt = 0
                failTeleportSession(m.reason)
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to m.reason))))
            }
            is Incoming.TeleportLocal -> {
                // Same region, new spot: our position (which is also the camera we report) must follow.
                teleportAskedAt = 0; lastTeleportRequest = null
                _region.update { it?.copy(position = m.position) }
                sendAgentUpdate()
                if (_teleportSession.value != null) {
                    completeTeleportSession()
                }
                _notices.tryEmit(ViewerNotice.Teleport(t(StringKeys.SESSION_TELEPORT_WITHIN_REGION)))
                processPendingChildren()
            }
            is Incoming.CrossedRegion -> {
                scope.launch {
                    try { enterSimulator(m.ip, m.port, m.seedCap, initialPosition = m.position) } catch (ex: Exception) {
                        _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_TELEPORT_REGION_CROSS_FAILED, mapOf("reason" to (ex.message ?: "")))))
                    }
                }
            }
            is Incoming.MapBlocks -> mapReply?.complete(m.blocks)
            is Incoming.KickUser -> {
                _notices.tryEmit(ViewerNotice.Disconnected(m.reason.ifBlank { t(StringKeys.SESSION_DISCONNECTED_BY_SIMULATOR) }))
                scope.launch { teardown() }
            }
            Incoming.LogoutReply -> logoutDone?.complete(Unit)
            is Incoming.TerrainLayer -> try {
                TerrainDecoder.decode(m.data).patches.forEach(heightmap::put)
            } catch (_: IllegalArgumentException) { /* a damaged layer packet: keep what we have */ }
            is Incoming.AvatarProperties -> {
                profileStore.putProperties(profilePropertiesOf(m))
                profileWaits.remove(m.avatarId)?.complete(m)
            }
            is Incoming.AvatarInterests -> {
                profileStore.putInterests(m.avatarId, app.linkpoint.core.profile.AvatarInterests(m.wantToMask, m.wantToText, m.skillsMask, m.skillsText, m.languagesText))
                interestsWaits.remove(m.avatarId)?.complete(m)
            }
            is Incoming.AvatarGroups -> {
                profileStore.putGroups(m.avatarId, m.groups.map {
                    app.linkpoint.core.profile.AvatarGroupMembership(it.groupId, it.groupName, it.groupTitle, it.groupPowers, it.acceptNotices, it.groupInsigniaId)
                })
                profileGroupsWaits.remove(m.avatarId)?.complete(m)
            }
            is Incoming.AvatarPicks -> {
                profileStore.putPicks(m.targetId, m.picks.map { app.linkpoint.core.profile.ProfilePick(it.pickId, it.pickName) })
                picksWaits.remove(m.targetId)?.complete(m)
            }
            is Incoming.PickInfo -> pickInfoWaits.remove(m.pickId)?.complete(m)
            is Incoming.AvatarClassifieds -> {
                profileStore.putClassifieds(m.targetId, m.classifieds.map { app.linkpoint.core.profile.ClassifiedSummary(it.classifiedId, it.name) })
                classifiedsWaits.remove(m.targetId)?.complete(m)
            }
            is Incoming.ClassifiedInfo -> classifiedInfoWaits.remove(m.classifiedId)?.complete(m)
            is Incoming.AvatarNotes -> {
                profileStore.putNotes(m.targetId, m.notes)
                notesWaits.remove(m.targetId)?.complete(m)
            }
            is Incoming.SoundTrigger -> if (!soundMuted(m.objectId, m.ownerId)) _soundEvents.tryEmit(app.linkpoint.core.audio.SoundEvent.Trigger(m.soundId, m.objectId, m.ownerId, app.linkpoint.core.scene.Vec3(m.position[0], m.position[1], m.position[2]), m.gain.coerceIn(0f, 1f)))
            is Incoming.AttachedSound -> if (!soundMuted(m.objectId, m.ownerId)) _soundEvents.tryEmit(app.linkpoint.core.audio.SoundEvent.Attached(m.soundId, m.objectId, m.gain.coerceIn(0f, 1f), m.flags))
            is Incoming.AttachedSoundGainChange -> if (!muteStore.isMuted(m.objectId, null, app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS)) _soundEvents.tryEmit(app.linkpoint.core.audio.SoundEvent.GainChange(m.objectId, m.gain.coerceIn(0f, 1f)))
            is Incoming.PreloadSound -> _soundEvents.tryEmit(app.linkpoint.core.audio.SoundEvent.Preload(m.entries.filterNot { soundMuted(it.first, it.second) }.map { it.third }.distinct()))
            is Incoming.ParcelMediaUpdate -> {
                val id = m.mediaId.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
                _parcelMedia.value = if (m.url.isBlank() && id == null) null else ParcelMedia(m.url, id, m.autoScale, mediaType(m.type), m.description, m.width, m.height, m.loop)
            }
            is Incoming.ParcelMediaCommand -> applyMediaCommand(m)
            is Incoming.AvatarAppearance -> {
                appearances.apply(m)
                attachments.applyAppearance(m.agentId, m.attachments)
                // U-57: a new appearance changes the body-parts cost and
                // the worn-attachment list — schedule a debounced recompute.
                scheduleComplexityRecompute()
            }
            is Incoming.AgentWearablesUpdate -> ownAppearance.applyWearablesUpdate(m)
            is Incoming.AvatarAnimation -> {
                appearances.apply(m)
                if (m.agentId == agentId) applyOwnAnimations(m) else animationPlayer.setAnimations(
                    m.agentId,
                    m.animations.map { app.linkpoint.core.scene.AnimationPlayer.Request(it.animId, it.sequenceId) },
                )
            }
            is Incoming.ObjectAnimation -> {
                // Animesh pose feed (U-58): the same subject-generic player as
                // avatars, keyed by the object's full id. Detection is the 0x70
                // flag, never this message — an animation for an unknown object
                // still feeds the player; the pose is only meaningful once the
                // rig resolves.
                animationPlayer.setAnimations(
                    m.objectId,
                    m.animations.map { app.linkpoint.core.scene.AnimationPlayer.Request(it.animId, it.sequenceId) },
                )
            }
            is Incoming.GroupNoticesList -> groupStore.applyNoticesList(m.groupId, m.entries)
            is Incoming.GroupProfileReply -> groupStore.applyProfile(m.profile)
            is Incoming.GroupCreated -> system(
                if (m.success) (m.message.ifBlank { t(StringKeys.GROUPS_CREATED) })
                else if (m.message.isNotBlank()) t(StringKeys.GROUPS_CREATE_FAILED_REASON, mapOf("reason" to m.message))
                else t(StringKeys.GROUPS_CREATE_FAILED),
            )
            is Incoming.GroupJoined -> if (m.success) {
                system(t(StringKeys.GROUPS_JOINED))
            } else {
                system(t(StringKeys.GROUPS_JOIN_REFUSED))
            }
            is Incoming.GroupMemberEjected -> system(t(if (m.success) StringKeys.GROUPS_MEMBER_EJECTED else StringKeys.GROUPS_EJECT_REFUSED))
            is Incoming.GroupLeft -> if (m.success) {
                _groups.update { list -> list.filterNot { it.id == m.groupId } }
                groupStore.forgetSession(m.groupId)
                system(t(StringKeys.GROUPS_LEFT))
            } else {
                system(t(StringKeys.GROUPS_LEAVE_REFUSED))
            }
            is Incoming.GroupInviteResponse -> system(t(StringKeys.GROUPS_INVITE_SENT))
            is Incoming.GroupMembersData -> groupStore.applyMembers(m.groupId, m.members)
            is Incoming.GroupRolesData -> groupStore.applyRoles(m.groupId, m.roles)
            is Incoming.GroupTitlesData -> groupStore.applyTitleChoices(m.groupId, m.titles)
            is Incoming.GroupTitlesUpdate -> groupStore.applyTitlesUpdate(m.entries, selfId)
            is Incoming.AgentGroupsData -> if (m.agentId == selfId) {
                // The UDP form of the membership feed (Low 389): a full
                // replacement like the caps event, but it carries no
                // ListInProfile — keep the value the caps feed gave us.
                val previous = _groups.value.associateBy { it.id }
                _groups.value = m.groups.map { g ->
                    if (g.listInProfile == null) g.copy(listInProfile = previous[g.id]?.listInProfile) else g
                }.sortedBy { it.name.lowercase() }
            }
            is Incoming.MuteListUpdate -> if (m.agentId == selfId) {
                // The list itself is a file: pull it down over Xfer, then
                // replace the store with what the grid actually holds.
                xfer.download(m.filename) { bytes ->
                    if (bytes != null) muteStore.replaceAll(app.linkpoint.core.mute.parseMuteListFile(bytes))
                }
            }
            is Incoming.UseCachedMuteList -> if (m.agentId == selfId) muteStore.markLoaded()
            is Incoming.GenericMessage -> if (m.method == "emptymutelist") {
                // OpenSim's answer to a list request when the list is
                // empty: a real answer, not missing data.
                muteStore.replaceAll(emptyList())
            }
            is Incoming.XferPacket -> xfer.onPacket(m)
            is Incoming.XferAborted -> xfer.onAbort(m.id)
            is Incoming.Unhandled -> Unit
        }
    }

    /**
     * Local-chat mute enforcement (U-15): avatar chat (source type 1) is
     * suppressed when the speaker is muted for text; object chat (type 2)
     * when the object itself or its owner is. System chat (type 0) is
     * never suppressed.
     */
    private fun chatMuted(m: Incoming.ChatFromSimulator): Boolean = when (m.sourceType) {
        1 -> muteStore.isMuted(m.sourceId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
        2 -> muteStore.isMuted(m.sourceId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT) ||
            muteStore.isMuted(m.ownerId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
        else -> false
    }

    /** Sound mute enforcement (U-15): an object's sounds are suppressed when the object or its owner is muted for object sounds. */
    private fun soundMuted(objectId: Uuid, ownerId: Uuid): Boolean =
        muteStore.isMuted(objectId, null, app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS) ||
            muteStore.isMuted(ownerId, null, app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS)

    /**
     * The chat-model timestamp for an inbound IM (U-19): a message the
     * grid held for offline delivery keeps the moment the sender sent
     * it (the IM's Timestamp field, unix seconds) — the official viewer
     * displays offline IMs under their original time, with a "saved
     * message" decoration — while a live message is stamped on arrival.
     */
    private fun imTimestampMs(m: Incoming.InstantMessage): Long =
        if (m.offline != 0 && m.timestamp > 0) m.timestamp * 1000 else clock()

    private fun onInstantMessage(m: Incoming.InstantMessage) {
        val from = m.fromAgentId
        val text = m.message
        // Cross-device history activity (U-54): a 1:1 message with a
        // persisted dialog from someone else — muted senders excluded,
        // as in the viewer — queues that conversation for a quiet
        // refresh (the live capture itself is recorded in the
        // dialog-0 arm below, where the chat line is added).
        if (!m.fromGroup && from != selfId && m.dialog in app.linkpoint.core.im.PERSISTED_DIRECT_DIALOGS &&
            !muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
        ) {
            noteChatHistoryActivity(from)
        }
        when (m.dialog) {
            // A plain message flagged FromGroup is group traffic (the
            // simulator redistributes group chat this way too); an unflagged
            // one is a one-to-one IM.
            0 -> if (m.fromGroup) {
                if (!imMuted(m)) {
                    groupStore.noteSession(m.sessionId, _groups.value.firstOrNull { it.id == m.sessionId }?.name)
                    val entry = ChatEntry(nextId(), ChatKind.IM, from, m.fromName, text, 1, m.sessionId, false, imTimestampMs(m), offline = m.offline != 0)
                    filterInboundChat(entry, MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.GROUP_CHAT))?.let {
                        addChat(it)
                        noteConversationInbound(m)
                    }
                }
            } else if (!muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)) {
                val entry = ChatEntry(nextId(), ChatKind.IM, from, m.fromName, text, 1, m.sessionId, false, imTimestampMs(m), offline = m.offline != 0)
                filterInboundChat(entry, MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.INSTANT_MESSAGE))?.let {
                    addChat(it)
                    noteConversationInbound(m)
                    noteChatHistoryLiveInbound(m)
                }
            }
            19 -> if (!muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)) {
                val entry = ChatEntry(nextId(), ChatKind.OBJECT_IM, m.fromAgentId, m.fromName, text, 1, null, false, imTimestampMs(m), offline = m.offline != 0)
                filterInboundChat(entry, MessageHaystack(m.fromName, text, _region.value?.name, null, MessageSourceType.OBJECT_IM))?.let { addChat(it) }
            }
            // Inventory offers (4 = from an agent, 9 = from a task/object):
            // a muted sender's offers are not surfaced at all — the
            // protocol has no offers flag; the entry's existence is the
            // block (see MuteFlags). A well-formed offer also becomes a
            // pending offer the shell can accept or decline (U-24). A
            // malformed agent-offer bucket (not the 17-byte shape) is
            // dropped whole: the official viewer and LibreMetaverse
            // both discard it without surfacing anything.
            4, 9 -> if (!muteStore.isMutedAny(from, m.fromName)) {
                val offer = if (m.dialog == ImDialog.INVENTORY_OFFERED) {
                    parseAgentOfferBucket(m.binaryBucket)?.let { parsed ->
                        PendingOffer.Inventory(m.sessionId, from, m.fromName, text, parsed.assetType, parsed.objectId, fromTask = false)
                    }
                } else {
                    PendingOffer.Inventory(m.sessionId, from, m.fromName, text, parseTaskOfferBucket(m.binaryBucket), null, fromTask = true)
                }
                if (offer != null) {
                    // Omnifilter (U-65): a matching rule answers the
                    // offer silently and it never surfaces.
                    val haystack = MessageHaystack(m.fromName, text, MessageHaystack.parseOfferRegion(text), from, MessageSourceType.OFFER)
                    if (!maybeAutoAnswerOffer(offer, haystack)) {
                        val header = t(StringKeys.INVENTORY_OFFER_RECEIVED, mapOf("name" to m.fromName))
                        system(if (text.isNotBlank()) "$header: $text" else header)
                        _offers.update { it + offer }
                    }
                }
            }
            // A group invitation (3): the bucket carries the fee and
            // the role; a malformed bucket is dropped, as the viewer
            // drops it. An invitation the grid stored while we were
            // offline arrives with no transaction id (the session id
            // is null) — its answer goes by capability, not IM (U-24).
            3 -> if (!muteStore.isMutedAny(from, m.fromName)) {
                parseGroupInviteBucket(m.binaryBucket)?.let { bucket ->
                    val transactionId = m.sessionId.takeIf { it != Uuid.ZERO }
                    val offer = PendingOffer.GroupInvite(
                        transactionId ?: from, from, m.fromName, text, bucket.fee, bucket.roleId,
                        transactionId, offline = transactionId == null && m.offline != 0,
                    )
                    // Omnifilter (U-65): a matching rule answers the
                    // invite silently and it never surfaces.
                    val haystack = MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.INVITE)
                    if (!maybeAutoAnswerOffer(offer, haystack)) {
                        _offers.update { it + offer }
                        system(t(StringKeys.GROUPS_INVITE_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
                    }
                }
            }
            // A system offer to open a web page (28): the URL rides
            // NUL-terminated in the bucket. No protocol reply exists —
            // accepting just hands the URL to the shell (U-24).
            // Omnifilter (U-65): a matching rule suppresses it outright.
            28 -> parseGotoUrlBucket(m.binaryBucket)?.let { url ->
                val offer = PendingOffer.LoadUrl(Uuid.random(), from, m.fromName, text, url, null, ownerIsGroup = false)
                val haystack = MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.LOAD_URL)
                if (!maybeAutoAnswerLoadUrl(offer, haystack)) {
                    _offers.update { it + offer }
                    system(t(StringKeys.NOTICES_WEB_PAGE_OFFER_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
                }
            }
            // A message box (1) is display-only — the protocol has no
            // answer for it — so it reaches the chat model as a system
            // line and nothing more.
            1 -> system(text)
            // GroupVote (7) is a proposal/vote notification from a group —
            // not a group notice (those are dialogs 32/37, below).
            7 -> system(t(StringKeys.GROUPS_VOTE_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
            // A group session start (15): the session id is the group id.
            // A cardless/conference start (16) registers its session the
            // same way; neither carries chat text of its own.
            15 -> groupStore.noteSession(m.sessionId, _groups.value.firstOrNull { it.id == m.sessionId }?.name)
            16 -> groupStore.noteSession(m.sessionId)
            // Session traffic (17): group and conference chat text, keyed
            // by the session id (for a group, the group id).
            17 -> if (!imMuted(m)) {
                groupStore.noteSession(m.sessionId, _groups.value.firstOrNull { it.id == m.sessionId }?.name)
                val entry = ChatEntry(nextId(), ChatKind.IM, from, m.fromName, text, 1, m.sessionId, false, imTimestampMs(m), offline = m.offline != 0)
                filterInboundChat(entry, MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.GROUP_CHAT))?.let {
                    addChat(it)
                    noteConversationInbound(m)
                }
            }
            // A session drop (18) about ourselves ends our side of it;
            // nobody is typing in a session we have left.
            18 -> if (from == selfId) {
                groupStore.forgetSession(m.sessionId)
                conversationStore.clearTyping(m.sessionId)
            }
            22 -> {
                val offer = PendingOffer.Lure(m.sessionId, from, m.fromName, text)
                // Omnifilter (U-65): a matching rule answers the lure
                // silently and it never surfaces.
                val haystack = MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.TP_LURE)
                if (!maybeAutoAnswerOffer(offer, haystack)) {
                    val header = t(StringKeys.TELEPORT_OFFER_RECEIVED, mapOf("name" to m.fromName))
                    system(if (text.isNotBlank()) "$header: $text" else header)
                    _offers.update { it + offer }
                }
            }
            // Group notices: 32 is a fresh push (announce it), 37 answers
            // our GroupNoticeRequest. Both feed the one notice store.
            // Omnifilter (U-65, D65.6): a matching rule auto-answers a
            // notice's attachment only — the notice always lands.
            32 -> app.linkpoint.core.groups.groupNoticeFromIm(m)?.let { notice ->
                groupStore.applyNotice(notice)
                val groupName = _groups.value.firstOrNull { it.id == notice.groupId }?.name ?: m.fromName
                system(t(StringKeys.GROUPS_NOTICE_RECEIVED, mapOf("name" to groupName, "subject" to notice.subject)))
                maybeAutoAnswerGroupNotice(notice, groupName)
            }
            37 -> app.linkpoint.core.groups.groupNoticeFromIm(m)?.let { groupStore.applyNotice(it) }
            39 -> {
                system(t(StringKeys.FRIENDS_OFFER_ACCEPTED, mapOf("name" to m.fromName)))
                // A fresh friendship starts with see-online granted both
                // ways and the friend online (LibreMetaverse's accept arm;
                // OpenSim stores CanSeeOnline both ways at creation).
                _friends.update { list ->
                    if (list.any { it.id == from }) list.map { f ->
                        if (f.id == from) f.copy(name = m.fromName, online = true, rightsGiven = FriendRights.SEE_ONLINE, rightsHas = FriendRights.SEE_ONLINE) else f
                    } else list + Friend(from, m.fromName, true, FriendRights.SEE_ONLINE, FriendRights.SEE_ONLINE)
                }
                nameStore.put(app.linkpoint.core.names.AgentName.fromFullName(from, m.fromName))
            }
            40 -> system(t(StringKeys.FRIENDS_OFFER_DECLINED, mapOf("name" to m.fromName)))
            38 -> {
                val offer = PendingOffer.Friend(m.sessionId, from, m.fromName, text)
                // Omnifilter (U-65): a matching rule answers the
                // friendship offer silently and it never surfaces.
                val haystack = MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.FRIENDSHIP)
                if (!maybeAutoAnswerOffer(offer, haystack)) {
                    system(t(StringKeys.FRIENDS_OFFER_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
                    _offers.update { it + offer }
                }
            }
            // Typing indications (41 start / 42 stop, U-18): state for
            // the conversation store, never chat text. (Dialog 41 was
            // previously grouped with the friendship offer above —
            // LibreMetaverse's InstantMessageDialog pins 41 as
            // StartTyping and 38 alone as FriendshipOffered.) Our own
            // indications, echoed back inside group sessions, are not
            // shown either.
            41, 42 -> if (from != selfId) {
                conversationStore.noteTyping(m.sessionId, from, m.dialog == ImDialog.START_TYPING, clock())
            }
            else -> Unit // the notice-attachment receipts (33/34) and unhandled dialogs are not shown
        }
    }

    /**
     * A scripted object's dialog (U-24): the official viewer drops it
     * silently when the object or its owner is muted; otherwise it
     * becomes a pending offer for the shell to render as a dialog.
     * Omnifilter (U-65) answers it first when a rule matches — the
     * floater never opens for a matched dialog.
     */
    private fun onScriptDialog(m: Incoming.ScriptDialog) {
        if (muteStore.isMutedAny(m.objectId, m.objectName)) return
        if (m.ownerId != null && muteStore.isMutedAny(m.ownerId, null)) return
        val offer = PendingOffer.ScriptDialog(
            Uuid.random(), m.ownerId ?: m.objectId, m.objectName, m.message,
            m.objectId, m.ownerId, m.chatChannel, m.buttons,
        )
        if (!maybeAutoAnswerScriptDialog(offer)) {
            _offers.update { it + offer }
        }
    }

    /**
     * A script permission request (U-24): it becomes a pending offer
     * the shell presents for a grant/deny answer. A muted object's
     * questions are suppressed like its dialogs — the viewer purges
     * queued questions from a source the moment it is muted.
     */
    private fun onScriptQuestion(m: Incoming.ScriptQuestion) {
        if (muteStore.isMutedAny(m.taskId, m.objectName)) return
        _offers.update { it + PendingOffer.ScriptPermissions(
            Uuid.random(), m.taskId, m.objectName, m.objectOwner,
            m.taskId, m.itemId, m.questions, m.experienceId,
        ) }
    }

    /**
     * An object's load-URL offer (U-24): dropped when the object or
     * its owner is muted (the viewer's rule), else a pending offer.
     * Omnifilter (U-65): a matching rule suppresses the offer
     * outright — there is no reply to send for a LoadURL.
     */
    private fun onLoadUrl(m: Incoming.LoadUrl) {
        val url = validateLoadUrl(m.url) ?: return
        if (muteStore.isMutedAny(m.objectId, m.objectName)) return
        if (muteStore.isMutedAny(m.ownerId, null)) return
        val offer = PendingOffer.LoadUrl(
            Uuid.random(), m.ownerId, m.objectName, m.message, url, m.objectId, m.ownerIsGroup,
        )
        val haystack = MessageHaystack(m.objectName, m.message, _region.value?.name, m.ownerId, MessageSourceType.LOAD_URL)
        if (maybeAutoAnswerLoadUrl(offer, haystack)) return
        _offers.update { it + offer }
    }

    /**
     * A GenericStreamingMessage (U-29, design §6 step 3a): method 0x4175
     * carries per-face glTF material overrides, parsed and applied to
     * the scene store (cached even when the object is unknown, as the
     * viewer caches them). Any other method is counted and dropped —
     * the viewer's default arm logs once and ignores it. A malformed
     * 0x4175 payload is dropped the same way, never crashing the
     * message loop.
     */
    private fun onGenericStreaming(m: Incoming.GenericStreaming) {
        if (m.method != 0x4175) { unknownStreamingMethodsSeen++; return }
        val payload = runCatching { app.linkpoint.core.scene.parseOverridePayload(m.data) }.getOrNull() ?: return
        scene.applyOverride(payload.localId.toLong(), payload.faces)
    }

    /**
     * Session-traffic mute enforcement (U-15): group/conference chat is
     * suppressed when the session's group is muted for text, or when the
     * individual sender is. (For a group session the session id is the
     * group id, which is how group entries key.)
     */
    private fun imMuted(m: Incoming.InstantMessage): Boolean =
        muteStore.isMuted(m.sessionId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT) ||
            muteStore.isMuted(m.fromAgentId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)

    /**
     * Feed an inbound conversation message to the conversation store
     * (U-18): it counts as unread unless its conversation is the one
     * the shell has on screen, and it clears the sender's typing
     * indication in that conversation. Our own redistributed session
     * copies never count.
     */
    private fun noteConversationInbound(m: Incoming.InstantMessage) {
        if (m.fromAgentId == selfId) return
        conversationStore.noteInbound(m.sessionId, m.fromAgentId, m.sessionId == _activeConversation.value, clock())
    }

    /**
     * Apply a ChangeUserRights report (U-16), LibreMetaverse's rule: a
     * block naming a friend updates the rights that friend holds over us
     * ([Friend.rightsGiven]) — that is the shape of the echo of our own
     * GrantUserRights, where the granter is us. A block naming *us* means
     * the packet's granter (a friend) changed the rights we hold over
     * them, so that friend's [Friend.rightsHas] updates instead.
     */
    private fun applyFriendRights(m: Incoming.FriendRightsChanged) {
        for ((related, rights) in m.changes) {
            if (related == agentId) {
                _friends.update { list -> list.map { f -> if (f.id == m.granterId) f.copy(rightsHas = rights) else f } }
            } else {
                _friends.update { list -> list.map { f -> if (f.id == related) f.copy(rightsGiven = rights) else f } }
            }
        }
    }

    /** Ask [toId] to be friends. The answer arrives later as a friendship accepted/declined message. */
    fun sendFriendRequest(toId: Uuid, message: String = "Would you like to be my friend?") {
        requireConnected()
        require(toId != agentId) { t(StringKeys.FRIENDS_CANNOT_BEFRIEND_SELF) }
        // The transaction id of a friendship offer is carried in the IM session id field.
        circuit!!.send(Messages.instantMessage(agentId, sessionId, login!!.fullName, toId, message.trim(), dialog = 38, sessionIdForIm = Uuid.random()))
        system(t(StringKeys.FRIENDS_REQUEST_SENT))
    }

    /**
     * End the friendship with [friendId] (TerminateFriendship, U-16). The
     * local list drops the friend with the send — LibreMetaverse does the
     * same, and the protocol has no confirmation back to the terminator;
     * the grid deletes both sides and delivers a TerminateFriendship to
     * the other viewer, whose session drops us in turn. An id that is not
     * a friend sends nothing (LibreMetaverse guards identically — there
     * is no friendship to end).
     */
    fun removeFriend(friendId: Uuid) {
        requireConnected()
        if (_friends.value.none { it.id == friendId }) return
        val ex = _friends.value.first { it.id == friendId }
        _friends.update { list -> list.filterNot { it.id == friendId } }
        circuit!!.send(Messages.terminateFriendship(agentId, sessionId, friendId))
        system(t(StringKeys.FRIENDS_YOU_REMOVED, mapOf("name" to (ex.name ?: t(StringKeys.FRIENDS_A_FRIEND)))))
    }

    /**
     * Set the rights [friendId] holds over us (GrantUserRights, U-16):
     * [rights] is a [FriendRights] bit set replacing the current one
     * wholesale — grant map/modify by adding bits, revoke everything with
     * [FriendRights.NONE]. Unlike removal, the local copy does NOT change
     * with the send: the grid answers with a ChangeUserRights echo (the
     * template guarantees it reaches the originator), and that report is
     * what updates [Friend.rightsGiven] — LibreMetaverse's flow. The
     * friend is notified too, and when the see-online bit flips they get
     * an online/offline notification, which the session's presence arm
     * applies like any other.
     */
    fun setFriendRights(friendId: Uuid, rights: Int) {
        requireConnected()
        require(rights and FriendRights.ALL.inv() == 0) { "unknown friend-rights bits in $rights" }
        circuit!!.send(Messages.grantUserRights(agentId, sessionId, friendId, rights))
    }

    // ---- names (U-17) -------------------------------------------------------------------------------

    /** The cached full name for [id], or null when the grid has not told us yet. See [nameStore]. */
    fun nameOf(id: Uuid): String? = nameStore.nameOf(id)

    /**
     * Resolve the names of [ids]: cache hits come back at once; the
     * rest are fetched through GetDisplayNames when the region offers
     * it (awaited), else asked for over UDP — those answers land in
     * [nameStore] asynchronously and are not in the returned map.
     * Returns the names known when the call finishes, keyed by id.
     */
    suspend fun resolveNames(ids: Collection<Uuid>): Map<Uuid, app.linkpoint.core.names.AgentName> {
        val missing = ids.distinct().filter { nameStore.agentName(it) == null }
        if (missing.isNotEmpty()) {
            val cap = _capabilities.value["GetDisplayNames"]
            val fresh = missing.filter { requestedNames.add(it) }
            if (cap != null && fresh.isNotEmpty()) {
                val answered = try {
                    fetchDisplayNames(cap, fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                if (!answered) sendUdpNameRequests(fresh)
            } else if (cap == null) {
                sendUdpNameRequests(fresh)
            }
        }
        return ids.mapNotNull { id -> nameStore.agentName(id)?.let { id to it } }.toMap()
    }

    /**
     * Search the people directory for [text] (DirFindQuery with the
     * People flag): one page of hits, or null when the grid does not
     * answer in time. A page holds about 100 hits (OpenSim sends up to
     * 101, the extra hit being its more-pages signal); page forward
     * with [queryStart] += the page size. Hits also land in [nameStore].
     * This is the protocol's only name→id mechanism — no capability
     * offers a reverse lookup — and it is what the viewer's avatar
     * picker is built on.
     */
    suspend fun searchPeople(text: String, queryStart: Int = 0): List<app.linkpoint.core.names.PeopleHit>? {
        requireConnected()
        val q = text.trim()
        require(q.isNotEmpty()) { "Search text is empty" }
        val queryId = Uuid.random()
        val wait = peopleWaits[queryId] ?: run {
            val d = CompletableDeferred<List<app.linkpoint.core.names.PeopleHit>>()
            peopleWaits.putIfAbsent(queryId, d) ?: d
        }
        circuit!!.send(Messages.dirFindQuery(agentId, sessionId, queryId, q, app.linkpoint.core.names.DirFindFlags.PEOPLE, queryStart))
        val hits = withTimeoutOrNull(15_000) { wait.await() } ?: run { peopleWaits.remove(queryId); return null }
        // The page joins the directory store (U-25) so shells can
        // render every search kind from one surface; people replies
        // carry no StatusData, so the status is 0.
        directoryStore.recordPeople(app.linkpoint.core.directory.DirectoryPage(queryId, queryStart, hits, 0))
        return hits
    }

    /**
     * Search the places directory for [text] (DirPlacesQuery): one
     * page of parcel hits, or null when the grid does not answer in
     * time — grids without a search service (stock OpenSim raises
     * the query and no module answers it) simply never reply, so a
     * null here means "search unavailable on this grid", never an
     * empty result; an answered-but-empty page is a non-null page
     * with no hits. [text] may be empty (the viewer's places panel
     * opens with an all-Linden-places query that has none). The
     * default [flags] are the ones both references send: dwell sort
     * with all maturities included. Page forward with [queryStart]
     * += [app.linkpoint.core.directory.DirectoryStore.PAGE_SIZE]
     * while the returned page's `hasMore` holds. The completed page
     * also lands in [directoryStore].
     */
    suspend fun searchPlaces(
        text: String,
        queryStart: Int = 0,
        category: Int = app.linkpoint.core.directory.ParcelCategory.ANY,
        flags: Int = app.linkpoint.core.names.DirFindFlags.DWELL_SORT or app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.PlaceHit>? {
        requireConnected()
        val queryId = Uuid.random()
        val wait = placesWaits[queryId] ?: run {
            val d = CompletableDeferred<Pair<List<app.linkpoint.core.directory.PlaceHit>, Int>>()
            placesWaits.putIfAbsent(queryId, d) ?: d
        }
        circuit!!.send(Messages.dirPlacesQuery(agentId, sessionId, queryId, text.trim(), flags, category, "", queryStart))
        val (hits, status) = withTimeoutOrNull(15_000) { wait.await() }
            ?: run { placesWaits.remove(queryId); return null }
        val page = app.linkpoint.core.directory.DirectoryPage(queryId, queryStart, hits, status)
        directoryStore.recordPlaces(page)
        return page
    }

    /**
     * Search the events directory (DirFindQuery with the
     * DateEvents flag): one page of event hits, or null when the
     * grid does not answer in time (same unavailable-vs-empty rule
     * as [searchPlaces]). The query text on the wire is the packed
     * form both references send — `"<day>|<category>|<text>"` —
     * where [day] is "u" for in-progress and upcoming events or a
     * signed day offset from today as a decimal string ("0" today,
     * "1" tomorrow, "-1" yesterday), and [category] an
     * [app.linkpoint.core.directory.EventCategory] id. [flags] must
     * keep [app.linkpoint.core.names.DirFindFlags.DATE_EVENTS] set —
     * it is what makes the query an events query; the default adds
     * all maturity includes, as the viewer's events panel does.
     * Page forward like [searchPlaces]; the completed page also
     * lands in [directoryStore].
     */
    suspend fun searchEvents(
        text: String,
        queryStart: Int = 0,
        day: String = "u",
        category: Int = app.linkpoint.core.directory.EventCategory.ALL,
        flags: Int = app.linkpoint.core.names.DirFindFlags.DATE_EVENTS or app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.EventHit>? {
        requireConnected()
        val queryId = Uuid.random()
        val wait = eventsWaits[queryId] ?: run {
            val d = CompletableDeferred<Pair<List<app.linkpoint.core.directory.EventHit>, Int>>()
            eventsWaits.putIfAbsent(queryId, d) ?: d
        }
        val packed = "$day|$category|${text.trim()}"
        circuit!!.send(Messages.dirFindQuery(agentId, sessionId, queryId, packed, flags, queryStart))
        val (hits, status) = withTimeoutOrNull(15_000) { wait.await() }
            ?: run { eventsWaits.remove(queryId); return null }
        val page = app.linkpoint.core.directory.DirectoryPage(queryId, queryStart, hits, status)
        directoryStore.recordEvents(page)
        return page
    }

    // ---- object properties + area search (U-51) -----------------------------------------------------

    /**
     * The properties of [ids] (ObjectPropertiesFamily replies):
     * store hits come back at once; the rest are asked for over
     * UDP, one RequestObjectPropertiesFamily per object — the
     * template has no bulk query — and the answers land in
     * [propertiesStore] as they arrive. Returns the properties
     * known when the call finishes, keyed by id.
     *
     * Dedup follows the [requestedNames] pattern: an id asked for
     * once is not asked again while its request is in flight or
     * its answer is in the store. Unlike names, an id whose answer
     * never arrives IS retriable: the call waits up to
     * [PROPERTIES_TIMEOUT_MS] for the outstanding answers, then
     * drops the in-flight marks of the ids that did not answer, so
     * the next search re-asks them instead of losing them for the
     * session (a busy region can drop some of a 500-request burst,
     * and a late reply still lands in the store through the
     * dispatch arm). At most [MAX_PROPERTIES_IN_FLIGHT] requests
     * are outstanding at once; ids past the cap stay unasked and
     * come back missing — the caller re-requests them on its next
     * pass. [requestFlags] is 0 for a plain request (see
     * [Messages.requestObjectPropertiesFamily]).
     */
    suspend fun requestObjectProperties(ids: Collection<Uuid>, requestFlags: Long = 0): Map<Uuid, app.linkpoint.core.scene.ObjectProperties> {
        requireConnected()
        val wanted = ids.distinct().filter { propertiesStore[it] == null }
        if (wanted.isEmpty()) return ids.mapNotNull { id -> propertiesStore[id]?.let { id to it } }.toMap()
        val inFlight = wanted.filter { it in requestedProperties }
        val room = (MAX_PROPERTIES_IN_FLIGHT - propertiesWaits.size).coerceAtLeast(0)
        val toSend = wanted.filter { it !in requestedProperties && requestedProperties.add(it) }.take(room)
        val joining = (inFlight + toSend).map { id ->
            val d = CompletableDeferred<app.linkpoint.core.scene.ObjectProperties>()
            propertiesWaits.putIfAbsent(id, d) ?: d
        }
        toSend.forEach { id -> circuit!!.send(Messages.requestObjectPropertiesFamily(agentId, sessionId, requestFlags, id)) }
        withTimeoutOrNull(PROPERTIES_TIMEOUT_MS) { joining.forEach { it.await() } }
        for ((id, d) in (inFlight + toSend).zip(joining)) {
            if (!d.isCompleted) {
                propertiesWaits.remove(id, d)
                if (propertiesStore[id] == null) requestedProperties.remove(id)
            }
        }
        return ids.mapNotNull { id -> propertiesStore[id]?.let { id to it } }.toMap()
    }

    /**
     * Run an Area Search over the current region (design §14 U-51):
     * the [SceneStore] snapshot joined to the properties store.
     * Objects whose properties the query needs and the store lacks
     * are asked for first (one request per object, deduped and
     * bounded — see [requestObjectProperties]); owner names are
     * warmed through [resolveNames] so the owner-name filter and
     * the hits' owner names resolve. Returns the hits in scene
     * order; the shell sorts for display. Distances come from
     * world positions ([SceneStore.worldTransform] for children)
     * against our region position, which [followOwnAvatar] keeps
     * current.
     *
     * Hits carry the properties the store already had (or the
     * query just fetched). A search with no property filter does
     * NOT fetch properties for the whole region — that would be a
     * burst of hundreds of requests for a list the user may never
     * scroll — so its hits carry null properties; a shell showing
     * names for such a search calls [requestObjectProperties] on
     * the visible rows itself, as Firestorm fetches on demand.
     */
    suspend fun searchArea(query: app.linkpoint.core.scene.AreaQuery): List<app.linkpoint.core.scene.AreaHit> {
        requireConnected()
        val snapshot = scene.snapshot()
        val candidates = snapshot.filter { app.linkpoint.core.scene.isAreaCandidate(it, query, scene::isAttachment) }
        val needsProperties = query.name != null || query.ownerId != null || query.ownerName != null || query.description != null
        if (needsProperties) {
            requestObjectProperties(candidates.mapNotNull { it.fullId })
            // Warm the owner names of the candidates that answered, so the owner-name filter and the hits' ownerName resolve.
            val owners = candidates.mapNotNull { it.fullId }.mapNotNull { propertiesStore[it]?.ownerId }.distinct()
            if (owners.isNotEmpty()) resolveNames(owners)
        }
        val self = _region.value?.position?.let { app.linkpoint.core.scene.Vec3(it[0], it[1], it[2]) }
        return app.linkpoint.core.scene.searchArea(
            snapshot, propertiesStore, self, query,
            worldPositionOf = { scene.worldTransform(it)?.first },
            ownerNameOf = { nameOf(it) },
            isAttachment = scene::isAttachment,
        )
    }

    /** Hide this object instance for the rest of the session (temporary derender, U-51). */
    fun derender(fullId: Uuid) = derenderStore.derender(fullId)

    /** Show a temporarily derendered object again. */
    fun underender(fullId: Uuid) = derenderStore.underender(fullId)

    /** True when this object instance is temporarily derendered this session. */
    fun isDerendered(fullId: Uuid): Boolean = derenderStore.isDerendered(fullId)

    /**
     * Blacklist one of an object's assets permanently (U-51): the
     * asset stays hidden everywhere it appears, across relogs,
     * until [unblacklistAsset]. The shell persists the list
     * ([assetBlacklistText]) to its per-account file.
     */
    fun blacklistAsset(assetId: Uuid) = assetBlacklist.add(assetId)

    /** Remove an asset from the permanent blacklist. */
    fun unblacklistAsset(assetId: Uuid) = assetBlacklist.remove(assetId)

    /** True when this asset is on the permanent blacklist. */
    fun isBlacklisted(assetId: Uuid): Boolean = assetBlacklist.isBlacklisted(assetId)

    /**
     * The draw-loop predicate (U-51): true when the shell's Pass-1
     * draw list must skip [obj] — its instance is derendered this
     * session, or any asset it is made of is blacklisted (see
     * [app.linkpoint.core.scene.candidateAssets]). Enforcement
     * lives in the shell; this is the core's answer to "draw this
     * object?".
     */
    fun isHidden(obj: app.linkpoint.core.scene.SimObject): Boolean =
        (obj.fullId?.let { isDerendered(it) } ?: false) || app.linkpoint.core.scene.candidateAssets(obj).any { isBlacklisted(it) }

    /** Load the permanent blacklist the shell read from its per-account file (replaces the set whole). */
    fun loadAssetBlacklist(text: String) {
        assetBlacklist.loadFrom(app.linkpoint.core.scene.AssetBlacklist.deserialize(text).snapshot())
    }

    /** The permanent blacklist in its persisted form, for the shell to save to its per-account file. */
    fun assetBlacklistText(): String = assetBlacklist.serialize()

    /** The blacklisted asset ids, for the Asset Blacklist manager. */
    fun blacklistedAssets(): List<Uuid> = assetBlacklist.snapshot()

    // ------------------------------------------------------------------
    // Animation override (U-52) — the session surface shells consume.
    // ------------------------------------------------------------------

    /** The AO state currently driving a step, from the last signaled built-in (null when none). */
    fun aoCurrentState(): AoState? = animationOverride.currentState

    /** The AO animations the engine currently has started (steps + tracks + Always). */
    fun aoPlaying(): Set<Uuid> = animationOverride.playing

    /**
     * Enable or disable the animation override. Enabling starts the Always
     * animations, stops the overridden built-in on the sim, and re-applies the
     * override for the last signaled motion; disabling stops every AO animation
     * and restores the Linden one. The transition toggles go out as one batched
     * AgentAnimation message.
     */
    fun setAnimationOverrideEnabled(enabled: Boolean) {
        sendOwnAnimations(if (enabled) animationOverride.enable() else animationOverride.disable())
    }

    /** Select the active AO set (null deselects); the new set takes over the current motion when enabled. */
    fun selectAoSet(set: AoSet?) {
        sendOwnAnimations(animationOverride.selectSet(set))
    }

    /** Replace one state's configuration in the active set; a playing state re-syncs its step and tracks. */
    fun updateAoState(state: AoState, config: AoStateConfig) {
        sendOwnAnimations(animationOverride.updateAoState(state, config))
    }

    /** Cycle the active state's step forward (the shell's next-stand). */
    fun cycleAoStateNext() {
        sendOwnAnimations(animationOverride.cycle(CycleMode.NEXT))
    }

    /** Cycle the active state's step backward (the shell's previous-stand). */
    fun cycleAoStatePrevious() {
        sendOwnAnimations(animationOverride.cycle(CycleMode.PREVIOUS))
    }

    /** Re-assert the Always animations in full (teleport / region change, llagent.cpp:5719). */
    fun reassertAlwaysAnimations() {
        sendOwnAnimations(animationOverride.reassertAlways(animationOverride.signaledIds, onlyIfMissing = false))
    }

    /**
     * Send AgentAnimation toggles for our own avatar as ONE batched message
     * (the Slipstream "one message" rule, via the proven [Messages.agentAnimation]
     * codec). No-op when the list is empty or we are not connected.
     */
    fun sendOwnAnimations(toggles: List<AoToggle>) {
        if (toggles.isEmpty()) return
        circuit?.send(Messages.agentAnimation(agentId, sessionId, toggles.map { it.animationId to it.start }))
    }

    // ------------------------------------------------------------------
    // Text-only client mode (U-60) — the session verbs a text shell
    // needs: touch / grab, landmarks, animation + gesture playback,
    // and the no-asset-fetch option. The shells themselves (native
    // SwiftUI text shell, Kotlin/JVM CLI shell) are shell-side.
    // ------------------------------------------------------------------

    /** Replaces the text-mode settings (per-account preference; the shell persists them). */
    fun updateTextModeSettings(settings: TextModeSettings) {
        _textModeSettings.value = settings
    }

    // ------------------------------------------------------------------
    // Camera presets + LEAP-style camera API (U-61) — the session verbs
    // a shell needs: apply / save / delete / reset presets, drive the
    // live camera, and read it back the way 26.5's LEAP `getCamera` does.
    // The shells themselves (native camera floater, FoV slider) are
    // shell-side; the core owns the preset values, the resolve math, the
    // settings format, and the reply shape.
    // ------------------------------------------------------------------

    /** Replaces the camera preset settings (per-account preference; the shell persists them). */
    fun updateCameraPresetSettings(settings: app.linkpoint.core.scene.CameraPresetSettings) {
        _cameraPresetSettings.value = settings
    }

    /** Loads the camera preset settings from the shell's per-account file text (null/blank = defaults). */
    fun loadCameraPresetSettings(text: String?) {
        _cameraPresetSettings.value =
            if (text.isNullOrBlank()) app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
            else app.linkpoint.core.scene.CameraPresetSettings.parse(text)
    }

    /** Serializes the current camera preset settings for the shell's per-account file. */
    fun cameraPresetSettingsText(): String = _cameraPresetSettings.value.serialize()

    // ------------------------------------------------------------------
    // Parcel/group voice moderation + AI noise suppression (U-62) —
    // the session verbs a shell needs: the voice-processing settings,
    // the moderation eligibility context, and the client-side trust
    // rank. The shells themselves (Conversations-floater moderation
    // menu, nameplate badges) are shell-side; the core owns the cap
    // POSTs, the eligibility predicate, the settings format, and the
    // rank model. The engine owns the audio processing.
    // ------------------------------------------------------------------

    /** Replaces the voice-processing settings (per-account preference; the shell persists them). */
    fun updateVoiceProcessingSettings(settings: app.linkpoint.core.voice.VoiceProcessingSettings) {
        _voiceProcessingSettings.value = settings
        voice.applyVoiceProcessing(settings)
    }

    /** Loads the voice-processing settings from the shell's per-account file text (null/blank = defaults). */
    fun loadVoiceProcessingSettings(text: String?) {
        _voiceProcessingSettings.value =
            if (text.isNullOrBlank()) app.linkpoint.core.voice.VoiceProcessingSettings.DEFAULT
            else app.linkpoint.core.voice.VoiceProcessingSettings.parse(text)
    }

    /** Serializes the current voice-processing settings for the shell's per-account file. */
    fun voiceProcessingSettingsText(): String = _voiceProcessingSettings.value.serialize()

    // ------------------------------------------------------------------
    // i18n — English / French / Japanese UI (U-63) — the session verbs
    // a shell needs: the language preference, the resolved catalogue
    // code, and the agent-language cap POST. The shells themselves
    // (Preferences language picker, xcstrings / values-xx / .resw / .ts
    // catalogues generated from StringKeys) are shell-side; the core
    // owns the preference format, the resolve ladder, the grid code,
    // the cap POST, and the locale seam.
    // ------------------------------------------------------------------

    /** The resolved UI-language catalogue code for the current preference + this host's system language. */
    fun resolvedLanguage(): String =
        LanguageResolver.resolve(_languagePreference.value.language, systemLanguage())

    /**
     * Renders a core-owned string through the i18n table in the resolved
     * language (U-63). Variables are `{name}`-substituted; untranslated
     * keys fall back to English, never to blank.
     */
    private fun t(key: String, vars: Map<String, String> = emptyMap()): String =
        StringsTable.text(key, resolvedLanguage(), vars)

    private fun t(message: LocalizedMessage): String =
        StringsTable.text(message, resolvedLanguage())

    /** Replaces the language preference (per-account preference; the shell persists it). */
    fun updateLanguagePreference(preference: LanguagePreference) {
        val oldPreference = _languagePreference.value
        val oldResolved = resolvedLanguage()
        val newResolved = LanguageResolver.resolve(preference.language, systemLanguage())
        val languageChanged = newResolved != oldResolved
        val publicChanged = preference.languageIsPublic != oldPreference.languageIsPublic
        _languagePreference.value =
            if (languageChanged) preference.copy(purgeCacheOnNextStartup = true)
            else preference
        if (languageChanged || publicChanged) scope.launch { updateAgentLanguage() }
    }

    /** Loads the language preference from the shell's per-account file text (null/blank = defaults). */
    fun loadLanguagePreference(text: String?) {
        _languagePreference.value =
            if (text.isNullOrBlank()) LanguagePreference.DEFAULT
            else LanguagePreference.parse(text)
    }

    /** Serializes the current language preference for the shell's per-account file. */
    fun languagePreferenceText(): String = _languagePreference.value.serialize()

    /** Clears the cache-purge flag after the shell has purged the inventory-name cache (EXT-8308). */
    fun markLanguageCachePurged() {
        _languagePreference.value = _languagePreference.value.copy(purgeCacheOnNextStartup = false)
    }

    /**
     * POSTs the agent language to the UpdateAgentLanguage capability
     * (U-63, official viewer's `LLAgentLanguage::update`):
     * `{language, language_is_public}` where `language` is the grid code
     * (first subtag) of the resolved language. Called after login /
     * region change (from [startCaps]) and on preference change. Returns
     * false when the region does not offer the cap (OpenSim 0.9.3.0 does
     * not) or the POST fails — the grid keeps the last language either
     * way; a failed POST is silent by design.
     */
    suspend fun updateAgentLanguage(): Boolean {
        val cap = _capabilities.value["UpdateAgentLanguage"] ?: return false
        val pref = _languagePreference.value
        val body = mapOf<String, Any?>(
            "language" to LanguageResolver.gridCode(resolvedLanguage()),
            "language_is_public" to pref.languageIsPublic,
        )
        return try {
            val r = http.post(
                cap, Llsd.toXml(body).encodeToByteArray(),
                "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 30_000,
            )
            r.ok
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Builds the moderation eligibility context from the session's
     * current state, or null before login (no local id yet). The app
     * passes the result to [VoiceModeration.isNearbyChatModerator] to
     * decide whether to show the moderation menu; the verbs themselves
     * live on [voice]. Godlike is always false here — the login
     * response carries no god level in this core (open pin O62.1).
     */
    fun moderationContext(): app.linkpoint.core.voice.VoiceModeration.Context? {
        val self = selfId ?: return null
        val region = _region.value
        return app.linkpoint.core.voice.VoiceModeration.Context(
            regionWebRtcEnabled = voice.availability.value is app.linkpoint.core.voice.VoiceAvailability.WebRtc,
            isSpatialChannel = voice.isSpatialChannel.value,
            voiceConnected = voice.state.value == app.linkpoint.core.voice.VoiceSessionState.CONNECTED,
            parcel = app.linkpoint.core.voice.VoiceModeration.ParcelView.from(_parcel.value),
            isGodlike = false,
            isEstateManager = region?.isEstateManager ?: false,
            regionOwnerId = region?.simOwner,
            localAgentId = self,
            hasGroupPower = { groupId, power ->
                _groups.value.firstOrNull { it.id == groupId }?.powers?.and(power) != 0L
            },
        )
    }

    /**
     * The client-side trust rank for one avatar (U-62), from the
     * session's own data: friend status from the buddy list, shared
     * groups from our group list, locally blocked/muted from our mute
     * list. [ageDays] comes from the avatar's profile (`member_since`
     * → days); null when the profile was never fetched. The rank is a
     * display badge plus local defaults — never moderation power.
     */
    fun trustRankFor(agentId: Uuid, ageDays: Long?, avatarGroupIds: List<Uuid> = emptyList()): app.linkpoint.core.voice.TrustRank {
        val isFriend = _friends.value.any { it.id == agentId }
        val shared = avatarGroupIds.count { gid -> _groups.value.any { it.id == gid } }
        val blockedOrMuted = muteStore.isMutedAny(agentId, null)
        return app.linkpoint.core.voice.TrustRank.forAvatar(ageDays, isFriend, shared, blockedOrMuted)
    }

    /**
     * Applies the preset named [name]: resolves it against the session's
     * tracked avatar position (the region position, 128/128/30 when not
     * yet known — the same fallback `sendAgentUpdate` uses) and body yaw,
     * installs the resulting state, and makes it the active preset.
     * Returns false (plus a notice) when no preset of that name exists.
     */
    fun applyCameraPreset(name: String): Boolean {
        val preset = _cameraPresetSettings.value.presetByName(name)
            ?: run {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_NOT_FOUND, mapOf("name" to name))))
                return false
            }
        val p = _region.value?.position
        val avatarPosition = app.linkpoint.core.scene.Vec3(
            p?.get(0) ?: 128f, p?.get(1) ?: 128f, p?.get(2) ?: 30f,
        )
        _cameraState.value = preset.resolve(avatarPosition, app.linkpoint.core.scene.Quat.aroundZ(bodyYaw))
        _cameraPresetSettings.value = _cameraPresetSettings.value.copy(activeName = preset.name)
        return true
    }

    /**
     * Saves a custom preset (replaces a custom of the same name, or a
     * built-in by name — the official Save floater permits replacing a
     * default; [resetCameraPresets] restores it). Returns false (plus a
     * notice) when the name is blank.
     */
    fun saveCameraPreset(preset: app.linkpoint.core.scene.CameraPreset): Boolean {
        if (preset.name.isBlank()) {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_NEEDS_NAME)))
            return false
        }
        _cameraPresetSettings.value = _cameraPresetSettings.value.withCustom(preset)
        return true
    }

    /**
     * Deletes a custom preset by name. Built-ins cannot be deleted —
     * returns false (plus a notice); use [resetCameraPresets] to restore
     * a replaced default. Returns false when no custom of that name exists.
     */
    fun deleteCameraPreset(name: String): Boolean {
        val settings = _cameraPresetSettings.value
        if (settings.customs.none { it.name == name }) {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_BUILTIN_LOCKED)))
            return false
        }
        val next = settings.withoutCustom(name)
        _cameraPresetSettings.value =
            if (next.activeName == name) next.copy(activeName = app.linkpoint.core.scene.CameraPreset.DEFAULT_ACTIVE_NAME) else next
        return true
    }

    /** Restores the defaults: Rear View active, no customs; re-resolves the camera at the avatar. */
    fun resetCameraPresets() {
        _cameraPresetSettings.value = app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
        val p = _region.value?.position
        val avatarPosition = app.linkpoint.core.scene.Vec3(
            p?.get(0) ?: 128f, p?.get(1) ?: 128f, p?.get(2) ?: 30f,
        )
        _cameraState.value = app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
            .resolve(avatarPosition, app.linkpoint.core.scene.Quat.aroundZ(bodyYaw))
    }

    /**
     * Replaces the live camera state (U-61, D61.3): the shell drives this
     * for mouselook / flycam / orbit / focus changes — the shell owns the
     * live camera, the core holds the state of record for LEAP + consumers.
     */
    fun updateCameraState(state: app.linkpoint.core.scene.CameraState) {
        _cameraState.value = state
    }

    /**
     * The LEAP `getCamera` reply for the current camera state (U-61,
     * D61.4): `position`, `rotation` [x,y,z,w], `fov` (radians),
     * `focus_position` — agent coordinates, reals as Double. The LEAP
     * transport routes this to the request's `reply` pump; the transport
     * itself does not exist in core.
     */
    fun leapCameraReply(): Map<String, Any?> =
        app.linkpoint.core.scene.LeapCameraApi.getCameraReply(_cameraState.value)

    /** Dispatches a LEAP-style camera request over the current state (see [LeapCameraApi.dispatch]). */
    fun dispatchLeapCamera(api: String, op: String): Map<String, Any?>? =
        app.linkpoint.core.scene.LeapCameraApi.dispatch(api, op, _cameraState.value)

    // ---- Director (U-66) ----

    /**
     * Publishes a Director track (the document). The track is validated
     * first; an invalid track is rejected with a notice and nothing
     * changes. Publishing while playing stops playback and returns the
     * camera to its pre-play view (D66.22) — the playing snapshot is
     * always the current document.
     */
    fun setDirectorTrack(track: app.linkpoint.core.scene.DirectorTrack): Boolean {
        if (!track.isValid()) {
            _notices.tryEmit(ViewerNotice.Error("Director track is not valid: ${track.validate().firstOrNull()}"))
            return false
        }
        directorMachine.setTrack(track)?.let { _cameraState.value = it }
        _directorTrack.value = track
        _directorState.value = directorMachine.state
        return true
    }

    /**
     * Captures a keyframe from the live camera at [timeSeconds] (D66.16:
     * the U-65 CmdLine `pos|focus|roll` spec — [DirectorKeyframe.fromCameraState]).
     * The first keyframe stays at 0 and a capture never lands past a
     * neighbour (the track validates). Publishing stops playback
     * (D66.22); the captured frame is in the document for the next play.
     */
    fun captureDirectorKeyframe(timeSeconds: Double, durationSeconds: Double = app.linkpoint.core.scene.DirectorKeyframe.DEFAULT_SEGMENT_SECONDS): Boolean {
        val track = _directorTrack.value ?: run {
            _notices.tryEmit(ViewerNotice.Error("No Director track"))
            return false
        }
        val keyframe = app.linkpoint.core.scene.DirectorKeyframe.fromCameraState(_cameraState.value, timeSeconds, durationSeconds)
        val next = track.addKeyframe(keyframe, timeSeconds)
        if (!next.isValid()) {
            _notices.tryEmit(ViewerNotice.Error("Keyframe at $timeSeconds s is not valid: ${next.validate().firstOrNull()}"))
            return false
        }
        return setDirectorTrack(next)
    }

    /** Starts playback of the published track from the current camera view (2 s delay holding the first view, D66.8's RLVa gate inside). */
    fun playDirectorTrack(loop: Boolean = false, startDelayMs: Long = app.linkpoint.core.scene.DirectorPlaybackMachine.DEFAULT_START_DELAY_MS): Boolean {
        val track = _directorTrack.value ?: run {
            _notices.tryEmit(ViewerNotice.Error("No Director track"))
            return false
        }
        directorMachine.setTrack(track)?.let { _cameraState.value = it }
        if (!directorMachine.play(_cameraState.value, loop, startDelayMs)) {
            _notices.tryEmit(ViewerNotice.Error(directorMachine.lastDenial ?: "Director track is not valid"))
            return false
        }
        _directorState.value = directorMachine.state
        ensureDirectorTicker()
        return true
    }

    /** Ends playback (Escape) and returns the camera to its pre-play view. */
    fun stopDirectorPlayback() {
        directorMachine.stop()?.let { _cameraState.value = it }
        _directorState.value = directorMachine.state
    }

    /**
     * Scrubs to [timeSeconds] (RLVa-gated) and publishes the sampled
     * view when idle. When playing, the scrub re-anchors the playing
     * track at the new time and the ticker keeps it moving.
     */
    fun scrubDirectorTo(timeSeconds: Double): Boolean {
        if (directorMachine.track == null) {
            val track = _directorTrack.value ?: return false
            directorMachine.setTrack(track)
        }
        val frame = directorMachine.scrubTo(timeSeconds, _cameraState.value) ?: run {
            directorMachine.lastDenial?.let { _notices.tryEmit(ViewerNotice.Error(it)) }
            return false
        }
        _cameraState.value = frame
        _directorState.value = directorMachine.state
        ensureDirectorTicker()
        return true
    }

    /** Resumes from a stop-hold (the keyframe's hold is over; playback continues from the next segment). */
    fun resumeDirectorPlayback(): Boolean {
        if (!directorMachine.resume()) return false
        _directorState.value = directorMachine.state
        ensureDirectorTicker()
        return true
    }

    /**
     * Sets the live lock (U-66 (11)): with no keyframe, the user's own
     * camera follows [target] (avatar joint / object) with 0.15 s
     * smoothing; null clears it. RLVa-gated; a denial leaves the
     * previous lock untouched.
     */
    fun setDirectorLiveLock(target: app.linkpoint.core.scene.DirectorLockTarget?): Boolean {
        if (!directorMachine.setLiveLock(target)) {
            directorMachine.lastDenial?.let { _notices.tryEmit(ViewerNotice.Error(it)) }
            return false
        }
        _directorState.value = directorMachine.state
        if (target != null) ensureDirectorTicker()
        return true
    }

    /**
     * The recorder seam (U-66 (10), D66.6): the frame index the shell's
     * encoder should stamp at [nowMs] for [fps], or -1 when nothing is
     * playing. The core paces frames in real time; a late frame is
     * repeated, never skipped.
     */
    fun directorFrameIndexAt(nowMs: Long, fps: Int): Long = directorMachine.frameIndexAt(nowMs, fps)

    /** Ends Director playback for a teleport / region crossing (D66.1) and returns the camera to its pre-play view. */
    private fun endDirectorPlayback() {
        directorMachine.endForTeleport()?.let { _cameraState.value = it }
        _directorState.value = directorMachine.state
    }

    /** Starts the ~33 ms ticker while the machine is active or a live lock is set; it stops itself when both end. */
    private fun ensureDirectorTicker() {
        if (directorTicker?.isActive == true) return
        directorTicker = scope.launch {
            while (currentCoroutineContext().isActive) {
                val next = directorMachine.tick(_cameraState.value)
                if (next != null) _cameraState.value = next
                _directorState.value = directorMachine.state
                if (!directorMachine.isActive && directorMachine.liveLock() == null) break
                delay(33)
            }
            directorTicker = null
        }
    }

    /** An avatar's root (region) position: self from the region record, others from the nearby list. */
    private fun avatarRootPosition(id: Uuid): app.linkpoint.core.scene.Vec3? {
        if (id == agentId) {
            val p = _region.value?.position ?: return null
            return app.linkpoint.core.scene.Vec3(p[0], p[1], p[2])
        }
        val n = _nearby.value.firstOrNull { it.id == id } ?: return null
        return app.linkpoint.core.scene.Vec3(n.x.toFloat(), n.y.toFloat(), n.z.toFloat())
    }

    /** Animations this session started itself (startAnimation); cleared on disconnect. */
    private val ownAnimations = SynchronizedMap<Uuid, Unit>()

    /** The gesture player's view of this session's action surface (D60.3). */
    private val gesturePlayer = app.linkpoint.core.scene.GesturePlayer(object : app.linkpoint.core.scene.GestureActions {
        override suspend fun startAnimation(id: Uuid) {
            this@ViewerSession.startAnimation(id)
        }

        override suspend fun stopAnimation(id: Uuid) {
            this@ViewerSession.stopAnimation(id)
        }

        override suspend fun say(text: String) {
            sendChat(text, 1, 0)
        }

        override suspend fun triggerSound(id: Uuid) {
            val p = _region.value?.position
            val at = if (p != null) app.linkpoint.core.scene.Vec3(p[0], p[1], p[2])
                else app.linkpoint.core.scene.Vec3(0f, 0f, 0f)
            _soundEvents.tryEmit(app.linkpoint.core.audio.SoundEvent.Trigger(id, agentId, agentId, at, 1f))
        }

        override suspend fun sleepMs(ms: Long) {
            delay(ms)
        }

        override fun isAnimationPlaying(id: Uuid): Boolean =
            id in animationOverride.signaledIds || id in animationOverride.playing ||
                ownAnimations.keysSnapshot().contains(id)
    })

    /**
     * Touches an object (U-60, ObjectGrab + ObjectDeGrab): the
     * LibreMetaverse ClickObject shape — a grab with the given surface,
     * then the matching de-grab 50 ms later, both on the live circuit.
     * Fire-and-forget (launched in the session scope); the default
     * surface is one zeroed entry, exactly libomv's `ClickObject(localID)`.
     */
    fun touchObject(localId: Long, surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO) {
        requireConnected()
        scope.launch {
            circuit?.send(Messages.objectGrab(agentId, sessionId, localId, surface = surface))
            delay(50)
            circuit?.send(Messages.objectDeGrab(agentId, sessionId, localId, surface))
        }
    }

    /**
     * Grabs an object and holds it (U-60, ObjectGrab, Low 117):
     * [grabOffset] is the region-space offset from the object's
     * position to the grab point (Zero for a plain grab). The grab is
     * held until [releaseGrab]; drag updates go through
     * [moveGrabbedObject].
     */
    fun grabObject(localId: Long, grabOffset: FloatArray? = null, surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO) {
        requireConnected()
        circuit?.send(Messages.objectGrab(agentId, sessionId, localId, grabOffset ?: floatArrayOf(0f, 0f, 0f), surface))
    }

    /**
     * Moves a grabbed object (U-60, ObjectGrabUpdate, Low 118): takes
     * the object's full id, per the template (the shell resolves the
     * local id via SceneStore). [timeSinceLastMs] is the milliseconds
     * since the last update (the sim caps it at 100).
     */
    fun moveGrabbedObject(objectId: Uuid, grabOffsetInitial: FloatArray, grabPosition: FloatArray, timeSinceLastMs: Long, surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO) {
        requireConnected()
        circuit?.send(Messages.objectGrabUpdate(agentId, sessionId, objectId, grabOffsetInitial, grabPosition, timeSinceLastMs, surface))
    }

    /**
     * Releases a grabbed object (U-60, ObjectDeGrab, Low 119): the
     * same surface that went out with the grab goes out here.
     */
    fun releaseGrab(localId: Long, surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO) {
        requireConnected()
        circuit?.send(Messages.objectDeGrab(agentId, sessionId, localId, surface))
    }

    /** The Landmarks system folder's id, or null until inventory knows it. */
    fun landmarksFolderId(): Uuid? =
        _inventory.value.folders.values.firstOrNull { it.typeDefault == InventoryOrphans.FT_LANDMARK }?.id

    /**
     * Creates a landmark at the agent's current position (U-60):
     * CreateInventoryItem (Low 305) with Type = AT_LANDMARK (3) and
     * InvType = IT_LANDMARK (3) into the Landmarks folder, TransactionID
     * all-zero — the simulator builds the landmark asset from where the
     * agent stands (Lumiya's DoCreateNewLandmark), so no asset data and
     * no position are sent. Returns true on send, false when the folder
     * is not known yet (the shell fetches inventory first) or the name
     * is blank. The created item's id is sim-assigned and arrives via
     * UpdateCreateInventoryItem / the folder's next fetch — never invented.
     */
    fun createLandmark(name: String, description: String = ""): Boolean {
        requireConnected()
        val folder = landmarksFolderId() ?: run {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.INVENTORY_LANDMARKS_UNKNOWN)))
            return false
        }
        val n = name.trim()
        if (n.isEmpty()) return false
        circuit?.send(
            Messages.createInventoryItem(agentId, sessionId, folder, Uuid.ZERO, 0x7FFFFFFF, 3, 3, 0, n, description),
        )
        return true
    }

    /** The landmarks in the Landmarks folder, from inventory state (empty until the shell fetches it). */
    fun landmarks(): List<InventoryItem> {
        val folder = landmarksFolderId() ?: return emptyList()
        return _inventory.value.items[folder].orEmpty()
    }

    /** Teleports to a landmark by its inventory item id (U-60, TeleportLandmarkRequest, Low 65). */
    fun teleportToLandmark(landmarkId: Uuid) {
        requireConnected()
        circuit?.send(Messages.teleportLandmark(agentId, sessionId, landmarkId))
    }

    /**
     * Starts an animation on our own avatar (U-60): one AgentAnimation
     * toggle out (the same batched codec the AO engine uses). The
     * animation is remembered in [ownAnimations] so [stopAllAnimations]
     * can stop it later.
     */
    fun startAnimation(animId: Uuid) {
        requireConnected()
        ownAnimations.putIfAbsent(animId, Unit)
        sendOwnAnimations(listOf(AoToggle(animId, true)))
    }

    /** Stops an animation on our own avatar (U-60): one AgentAnimation toggle out. */
    fun stopAnimation(animId: Uuid) {
        requireConnected()
        ownAnimations.remove(animId)
        sendOwnAnimations(listOf(AoToggle(animId, false)))
    }

    /**
     * Stops every animation on our own avatar (U-60, Radegast's "stop
     * all animations"): one batched AgentAnimation with an off toggle
     * for each animation we started, each AO animation currently
     * playing, and each animation the sim last signaled. A pulse, not
     * an AO disable — the AO engine re-asserts its animations on the
     * next motion signal.
     */
    fun stopAllAnimations() {
        requireConnected()
        val ids = (ownAnimations.keysSnapshot() + animationOverride.playing + animationOverride.signaledIds).toSet()
        if (ids.isEmpty()) return
        sendOwnAnimations(ids.map { AoToggle(it, false) })
        ownAnimations.clear()
    }

    /**
     * Plays a gesture by its inventory item id (U-60): resolves the
     * item to its asset id, fetches the v2 asset through the ViewerAsset
     * cap, and plays it in the session scope. Returns true when the
     * playback started, false (plus a notice) when the item is not in
     * the loaded inventory or has no asset id. A fetch failure is
     * reported the same way; the play itself runs asynchronously.
     */
    fun playGesture(itemId: Uuid): Boolean {
        requireConnected()
        val item = _inventory.value.items.values.flatten().firstOrNull { it.id == itemId }
            ?: run {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NOT_IN_INVENTORY)))
                return false
            }
        val assetId = item.assetId ?: run {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NO_ASSET)))
            return false
        }
        return playGestureAsset(assetId)
    }

    /**
     * Plays a gesture by its asset id (U-60): fetches the v2 asset and
     * plays it in the session scope. Returns false when the fetch cannot
     * start (no-asset-fetch is on, or no ViewerAsset cap yet).
     */
    fun playGestureAsset(assetId: Uuid): Boolean {
        requireConnected()
        val deferred = gestureFetcher.request(assetId) ?: return false
        scope.launch {
            try {
                val gesture = runCatching { deferred.await().getOrNull() }.getOrNull()
                if (gesture == null) {
                    _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_FETCH_FAILED)))
                    return@launch
                }
                gesturePlayer.play(gesture)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_PLAY_FAILED, mapOf("reason" to (e.message ?: "")))))
            }
        }
        return true
    }

    /**
     * The self avatar's signaled animations through the AO engine: pair each
     * animation with its source, hand the engine the seat inputs, send its
     * toggles, and feed its effective playlist to the player.
     */
    private fun applyOwnAnimations(m: Incoming.AvatarAnimation) {
        val signaled = m.animations.mapIndexed { i, ref ->
            AoSignaled(ref.animId, ref.sequenceId, m.sourceObjects.getOrNull(i))
        }
        val (foreign, onPrim) = foreignAnimationsFor(signaled)
        animationOverride.foreignAnimations = foreign
        animationOverride.sittingOnPrim = onPrim
        sendOwnAnimations(animationOverride.onSignaled(signaled))
        animationPlayer.setAnimations(m.agentId, animationOverride.effectivePlaylist(signaled))
    }

    /**
     * The seat is the root of the self avatar's parent chain in the scene; a
     * signaled animation is foreign when its source is not self, not an
     * attachment, and its root is the seat (Firestorm's `foreignAnimations()`).
     * Returns (foreign, sittingOnPrim); both false when the scene cannot place
     * the avatar yet.
     */
    private fun foreignAnimationsFor(signaled: List<AoSignaled>): Pair<Boolean, Boolean> {
        val selfObj = scene.findByFullId(agentId) ?: return false to false
        val seat = scene.root(selfObj) ?: return false to false
        val onPrim = seat.fullId != agentId
        if (!onPrim) return false to false
        val foreign = signaled.any { s ->
            val source = s.sourceId ?: return@any false
            if (source == agentId) return@any false
            val obj = scene.findByFullId(source) ?: return@any false
            if (scene.isAttachment(obj)) return@any false
            scene.root(obj)?.fullId == seat.fullId
        }
        return foreign to onPrim
    }

    /** Drive the AO engine's timers while connected (100 ms cadence; the engine's deadlines are time-based). */
    private suspend fun animationOverrideTickLoop() {
        while (true) {
            delay(100)
            sendOwnAnimations(animationOverride.tick(animationNow()))
        }
    }

    // ---- photo studio: poser (U-53) ---------------------------------------------------------------

    /**
     * The posed map for [subjectId]: the player's blended pose with this
     * subject's poser overrides applied (Firestorm's posing motion,
     * applied at the pose-map level — see [Poser]). Renderers and the
     * bounds verbs below sample this, never the raw player pose. Returns
     * the player's map unchanged while the subject is not being posed.
     */
    fun posedPose(
        subjectId: Uuid,
        now: Double = animationNow(),
    ): Map<String, JointPose> = poser.posedPose(subjectId, animationPlayer.pose(subjectId, now), now)

    /** Begin posing [subjectId] (default self): creates its live posing session. No wire traffic. */
    fun startPosing(subjectId: Uuid = agentId) {
        poser.session(subjectId)
    }

    /** Stop posing [subjectId] (default self): drops its overrides and interpolation state. No wire traffic. */
    fun stopPosing(subjectId: Uuid = agentId) {
        poser.remove(subjectId)
    }

    /** True while [subjectId] has a live posing session. */
    fun isPosing(subjectId: Uuid = agentId): Boolean = poser.sessionOrNull(subjectId) != null

    /** Set a joint's rotation delta on [subjectId]; false on an unknown joint name (see [Poser.setJointRotation]). */
    fun setPoserJointRotation(subjectId: Uuid = agentId, jointName: String, delta: Quat, zeroBase: Boolean = false): Boolean =
        poser.setJointRotation(subjectId, jointName, delta, zeroBase)

    /** Set a joint's position delta on [subjectId]; false on an unknown joint name. */
    fun setPoserJointPosition(subjectId: Uuid = agentId, jointName: String, delta: Vec3?): Boolean =
        poser.setJointPosition(subjectId, jointName, delta)

    /** Set a joint's scale delta on [subjectId]; false on an unknown joint name (scale is saved, not rendered — see [Poser]). */
    fun setPoserJointScale(subjectId: Uuid = agentId, jointName: String, delta: Vec3?): Boolean =
        poser.setJointScale(subjectId, jointName, delta)

    /** Drop one joint's override on [subjectId]; false when there was none. */
    fun clearPoserJoint(subjectId: Uuid = agentId, jointName: String): Boolean =
        poser.clearJoint(subjectId, jointName)

    /** Drop every override on [subjectId]. */
    fun clearPoserJoints(subjectId: Uuid = agentId) = poser.clearJoints(subjectId)

    /** Mirror [fromJoint]'s posed rotation onto [toJoint]; false on an unknown joint name. */
    fun mirrorPoserJointTo(subjectId: Uuid = agentId, fromJoint: String, toJoint: String): Boolean =
        poser.mirrorJointTo(subjectId, fromJoint, toJoint, animationPlayer.pose(subjectId, animationNow()))

    /** Copy [fromJoint]'s posed rotation onto [toJoint]; false on an unknown joint name. */
    fun clonePoserJointTo(subjectId: Uuid = agentId, fromJoint: String, toJoint: String): Boolean =
        poser.cloneJointTo(subjectId, fromJoint, toJoint, animationPlayer.pose(subjectId, animationNow()))

    /** Exchange two joints' posed rotations; false on an unknown joint name. */
    fun swapPoserJoints(subjectId: Uuid = agentId, aJoint: String, bJoint: String): Boolean =
        poser.swapJoints(subjectId, aJoint, bJoint, animationPlayer.pose(subjectId, animationNow()))

    /** Undo the last poser change on [subjectId]; false when there is nothing to undo. */
    fun undoPoserChange(subjectId: Uuid = agentId): Boolean =
        poser.sessionOrNull(subjectId)?.undo() ?: false

    /** Redo the last undone poser change on [subjectId]; false when there is nothing to redo. */
    fun redoPoserChange(subjectId: Uuid = agentId): Boolean =
        poser.sessionOrNull(subjectId)?.redo() ?: false

    /** Pose every bone at its rest rotation (Firestorm's T-pose); the undo queue is cleared. */
    fun poserToRest(subjectId: Uuid = agentId) =
        poser.toRest(subjectId, animationPlayer.pose(subjectId, animationNow()))

    /** Capture the animations currently posing [subjectId] for the next [savePose] (Firestorm's `captureMotionStates`). */
    fun capturePoseMotionStates(subjectId: Uuid = agentId) =
        poser.captureMotionStates(subjectId, animationPlayer.playingStartedAt(subjectId), animationNow())

    /** The animations captured posing [subjectId] (see [capturePoseMotionStates]). */
    fun poseMotionStates(subjectId: Uuid = agentId) =
        poser.sessionOrNull(subjectId)?.motionStates ?: emptyList()

    /**
     * Save [subjectId]'s pose as an LLSD-XML string (Firestorm's
     * `savePosingState`; the record form is [Poser.savePose]). The shell
     * persists the string per account; the core holds no files.
     */
    fun savePose(subjectId: Uuid = agentId): String = Llsd.toXml(poser.savePose(subjectId))

    /**
     * Load a pose from an LLSD-XML string onto [subjectId] (Firestorm's
     * `loadPosingState`). False when the string is not a pose record, and
     * then nothing is applied. A loaded pose's captured motion states are
     * restored to the session; call [startPoseAnimations] to play them on
     * self (they start as ordinary animations, and the overrides apply on
     * top of them).
     */
    fun loadPose(subjectId: Uuid = agentId, xml: String): Boolean {
        val record = runCatching { Llsd.parseXml(xml) as? Map<String, Any?> }.getOrNull() ?: return false
        return poser.loadPose(subjectId, record, animationPlayer.pose(subjectId, animationNow()))
    }

    /**
     * Start the loaded pose's captured animations on self, as one batched
     * AgentAnimation message (Firestorm's `applyMotionStatesToPosingMotion`
     * loads the motions; here the sim is asked to start them, and its
     * AvatarAnimation echo feeds the player). No-op when no motion states
     * are captured, or when not connected.
     */
    fun startPoseAnimations(subjectId: Uuid = agentId) {
        if (subjectId != agentId) return // only self can ask the sim to start animations
        val states = poser.sessionOrNull(subjectId)?.motionStates ?: return
        if (states.isEmpty()) return
        sendOwnAnimations(states.map { app.linkpoint.core.scene.AoToggle(it.motionId, true) })
    }

    /**
     * Set the legacy pose animation on self (Firestorm's `FSPose::setPose`):
     * a pose that IS an animation asset. The previous pose animation is
     * stopped, then the new one starts, as one batched AgentAnimation
     * message; null clears the pose (stops it, `FSPose::stopPose`).
     * No-op when the requested pose is already the current one.
     */
    fun setLegacyPoseAnimation(id: Uuid?) {
        if (id == legacyPoseAnimation) return
        val toggles = ArrayList<app.linkpoint.core.scene.AoToggle>()
        legacyPoseAnimation?.let { toggles += app.linkpoint.core.scene.AoToggle(it, false) }
        id?.let { toggles += app.linkpoint.core.scene.AoToggle(it, true) }
        legacyPoseAnimation = id
        sendOwnAnimations(toggles)
    }

    /** The legacy pose animation currently started on self, if any. */
    fun legacyPoseAnimation(): Uuid? = legacyPoseAnimation

    /** Save [subjectId]'s current pose under [name] in this session's preset store. */
    fun savePoserPreset(name: String, subjectId: Uuid = agentId) {
        require(name.isNotBlank()) { "preset name must not be blank" }
        poserPresets[name] = poser.savePose(subjectId)
    }

    /** Load the named preset onto [subjectId]; false when no preset of that name exists or the record is not a pose. */
    fun loadPoserPreset(name: String, subjectId: Uuid = agentId): Boolean {
        val record = poserPresets[name] ?: return false
        return poser.loadPose(subjectId, record, animationPlayer.pose(subjectId, animationNow()))
    }

    /** Delete the named preset; false when there was none. */
    fun deletePoserPreset(name: String): Boolean = poserPresets.remove(name) != null

    /** The preset names saved in this session. */
    fun poserPresets(): Set<String> = poserPresets.keys.toSet()

    /** Replace the photo-studio settings (the shell's Filament post-processing reads [photoSettings]). */
    fun setPhotoSettings(settings: PhotoSettings) {
        _photoSettings.value = settings
    }

    /** Adjust the photo-studio settings in place. */
    fun updatePhotoSettings(transform: (PhotoSettings) -> PhotoSettings) {
        _photoSettings.value = transform(_photoSettings.value)
    }

    /**
     * The id of the resident whose full name is exactly [fullName]
     * (case-insensitive): the name cache first, then a people search.
     * Null when nobody matches exactly — partial matches are search
     * results for a picker, not an identity, so they never resolve here.
     */
    suspend fun findUuidByName(fullName: String): Uuid? {
        nameStore.findByName(fullName)?.let { return it.id }
        val hits = searchPeople(fullName) ?: return null
        return hits.firstOrNull { it.fullName.equals(fullName.trim(), ignoreCase = true) }?.id
    }

    /**
     * Offer friendship to the resident named exactly [fullName],
     * resolving the name first (see [findUuidByName]). False when no
     * resident matches the name exactly; the offer itself behaves
     * exactly like [sendFriendRequest].
     */
    suspend fun sendFriendRequestByName(fullName: String, message: String = "Would you like to be my friend?"): Boolean {
        val id = findUuidByName(fullName) ?: return false
        sendFriendRequest(id, message)
        return true
    }

    /** Offer [toId] a teleport to where we are. */
    fun offerTeleport(toId: Uuid, message: String = "Join me") {
        offerTeleportInternal(toId, message, report = true)
    }

    /** The offerTeleport core (U-65): CmdLine's `offertp` reports in its own words, so it suppresses this one. */
    private fun offerTeleportInternal(toId: Uuid, message: String, report: Boolean) {
        requireConnected()
        require(toId != agentId) { t(StringKeys.TELEPORT_CANNOT_OFFER_SELF) }
        circuit!!.send(Messages.startLure(agentId, sessionId, toId, message.trim()))
        if (report) system(t(StringKeys.TELEPORT_OFFER_SENT))
    }

    private fun applyCoarse(c: Incoming.CoarseLocations) {
        val me = c.locations.getOrNull(c.youIndex)
        val missing = ArrayList<Uuid>()
        val out = ArrayList<NearbyAvatar>()
        // AgentData is parallel to Location and includes our own slot (verified against a live OpenSim 0.9.3; the
        // official viewer also reads the two lists by the same index). A location without an id is skipped.
        for ((i, loc) in c.locations.withIndex()) {
            if (i == c.youIndex) continue
            val id = c.ids.getOrNull(i) ?: continue
            if (id == agentId) continue
            val z = loc[2] * 4
            val dist = me?.let { sqrt((loc[0] - it[0]).toDouble().pow(2.0) + (loc[1] - it[1]).toDouble().pow(2.0) + (z - it[2] * 4).toDouble().pow(2.0)) }
            out += NearbyAvatar(id, nameStore.nameOf(id), loc[0], loc[1], z, dist)
            if (nameStore.agentName(id) == null) missing += id
        }
        _nearby.value = out.sortedBy { it.distance ?: Double.MAX_VALUE }
        requestNames(missing)
    }

    /** Fill friend names from the name cache wherever the cache has learned one. */
    private fun refreshFriendNames() {
        _friends.update { list -> list.map { f -> nameStore.nameOf(f.id)?.let { f.copy(name = it) } ?: f } }
    }

    /**
     * Ask the grid for the names of [wanted] that are neither cached nor
     * already asked for (U-17): through the GetDisplayNames capability
     * when the region offers it — the official viewer's name cache and
     * LibreMetaverse both prefer the cap — with the UDP name request as
     * the fallback when there is no cap or the cap fails. Answers land
     * in [nameStore] either way.
     */
    private fun requestNames(wanted: List<Uuid>) {
        val fresh = wanted.filter { nameStore.agentName(it) == null && requestedNames.add(it) }
        if (fresh.isEmpty()) return
        val cap = _capabilities.value["GetDisplayNames"]
        if (cap == null) {
            sendUdpNameRequests(fresh)
            return
        }
        scope.launch {
            val answered = try {
                fetchDisplayNames(cap, fresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!answered) sendUdpNameRequests(fresh)
        }
    }

    private fun sendUdpNameRequests(ids: List<Uuid>) {
        for (chunk in ids.chunked(50)) circuit?.send(Messages.uuidNameRequest(chunk))
    }

    /**
     * One GetDisplayNames round for [ids] (at most 90 per request, the
     * cap's documented batch) executed concurrently with bounded
     * parallelism: true when every batch answered — ids the grid does
     * not know are simply absent from its answer, which still counts as
     * answered — false when any batch has an HTTP or parse failure
     * (valid batches still apply to [nameStore]).
     */
    private suspend fun fetchDisplayNames(
        capUrl: String,
        ids: List<Uuid>,
        maxConcurrent: Int = 4,
    ): Boolean {
        val chunks = ids.chunked(90)
        if (chunks.isEmpty()) return true
        val gate = Semaphore(maxConcurrent)
        val results = coroutineScope {
            chunks.map { chunk ->
                async {
                    gate.withPermit {
                        try {
                            val r = http.get(
                                app.linkpoint.core.names.DisplayNamesProtocol.url(capUrl, chunk),
                                mapOf("Accept" to "application/llsd+xml"),
                                30_000,
                            )
                            if (!r.ok) return@withPermit false
                            val parsed = app.linkpoint.core.names.DisplayNamesProtocol.parseResponse(Llsd.parseXml(r.body))
                                ?: return@withPermit false
                            if (parsed.names.isNotEmpty()) {
                                nameStore.putAll(parsed.names)
                                refreshFriendNames()
                            }
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
            }.awaitAll()
        }
        return results.all { it }
    }

    // ---- actions ---------------------------------------------------------------------------------

    fun sendChat(text: String, chatType: Int = 1, channel: Int = 0) {
        requireConnected()
        val t = text.trim()
        if (t.isEmpty()) return
        circuit!!.send(Messages.chatFromViewer(agentId, sessionId, t, chatType, channel))
    }

    fun sendInstantMessage(toId: Uuid, text: String) {
        requireConnected()
        val t = text.trim()
        if (t.isEmpty()) return
        val sid = Messages.imSessionId(agentId, toId)
        circuit!!.send(Messages.instantMessage(agentId, sessionId, login!!.fullName, toId, t))
        addChat(ChatEntry(nextId(), ChatKind.IM, toId, login!!.fullName, t, 1, sid, true, clock()))
        conversationStore.noteOutbound(sid, clock())
        // Cross-device history (U-54): the send is activity, and the
        // live capture carries the latest service key known when the
        // message went out — service rows at or below that key cannot
        // be this message's echo (the viewer's after-key rule).
        noteChatHistoryActivity(toId)
        recordChatHistoryLive(
            toId,
            app.linkpoint.core.im.LiveOccurrence(
                text = t,
                originalText = t,
                fromId = agentId,
                fromName = login!!.fullName,
                timestampSec = clock() / 1000,
                timeSource = app.linkpoint.core.im.LiveTimeSource.LOCAL,
                afterKey = chatHistoryStore.latestServiceKey(toId),
            ),
        )
    }

    // ---- offline IM (U-19) ----------------------------------------------------------------------------

    /** Whether this connection has already asked for its offline IMs (the retrieval runs once per login). */
    private var offlineMessagesRequested = false

    /**
     * Retrieve the instant messages the grid stored while we were
     * offline, once per login — the official viewer's
     * `requestOfflineMessages` shape: wait until the region's
     * capabilities have settled (and the mute list request is out —
     * cap-delivered offers from muted senders must be suppressible,
     * which is why the viewer gates on the mute list too), then take
     * exactly one path. When the region offers `ReadOfflineMsgs`
     * together with `AcceptFriendship` and `AcceptGroupInvite`, a GET
     * on the cap delivers the backlog as LLSD (see
     * [app.linkpoint.core.im.OfflineMessagesProtocol]); an HTTP
     * failure or an undecodable body falls back to the legacy path —
     * the UDP `RetrieveInstantMessages` request — as does any region
     * without the cap trio (OpenSim offers no such cap; its offline
     * module answers the UDP request). The store drains on retrieval
     * and only one path runs, so nothing can arrive twice. Delivered
     * messages go through the ordinary IM dispatch, marked offline
     * with their original timestamps, and count as unread like any
     * other arrival — at login no conversation is active yet.
     */
    private suspend fun retrieveOfflineMessages() {
        if (offlineMessagesRequested) return
        offlineMessagesRequested = true
        // Bounded wait: a region whose capability fetch never settles
        // still gets its legacy retrieval rather than none.
        withTimeoutOrNull(20_000) { capsSettled.await() }
        val caps = _capabilities.value
        val capUrl = caps["ReadOfflineMsgs"]
        if (capUrl != null && caps.containsKey("AcceptFriendship") && caps.containsKey("AcceptGroupInvite")) {
            val delivered = try {
                val r = http.get(capUrl, emptyMap(), 30_000)
                if (r.ok) app.linkpoint.core.im.OfflineMessagesProtocol.parseResponse(r.body) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (delivered != null) {
                delivered.forEach { onInstantMessage(it) }
                return
            }
        }
        circuit?.send(Messages.retrieveInstantMessages(agentId, sessionId))
    }

    // ---- cross-device chat history (U-54) --------------------------------------------------------------------

    /**
     * Records direct-message activity with a resident and arms the
     * quiet refresh: 15 s after the last activity the conversation
     * re-syncs, unless newer activity re-arms the timer first (the
     * viewer's activity quiet deadline). No-op while history
     * presentation is gated off.
     */
    private fun noteChatHistoryActivity(residentId: Uuid) {
        if (!chatHistoryStore.historyAllowed()) return
        chatHistoryStore.noteActivity(residentId, clock())
        chatHistoryRefreshJobs[residentId]?.cancel()
        chatHistoryRefreshJobs[residentId] = scope.launch {
            delay(app.linkpoint.core.im.CHAT_HISTORY_ACTIVITY_REFRESH_DELAY_MS)
            syncChatHistoryResident(residentId)
        }
    }

    /** Records an inbound 1:1 text message as a live occurrence for dedup (called from the dialog-0 arm). */
    private fun noteChatHistoryLiveInbound(m: Incoming.InstantMessage) {
        if (!chatHistoryStore.historyAllowed()) return
        val timestampSec = if (m.timestamp > 0) m.timestamp else clock() / 1000
        recordChatHistoryLive(
            m.fromAgentId,
            app.linkpoint.core.im.LiveOccurrence(
                text = m.message,
                originalText = m.message,
                fromId = m.fromAgentId,
                fromName = m.fromName,
                timestampSec = timestampSec,
                timeSource = if (m.offline != 0) app.linkpoint.core.im.LiveTimeSource.SENT else app.linkpoint.core.im.LiveTimeSource.RECEIPT,
            ),
        )
    }

    /** Records one live 1:1 message for dedup. */
    private fun recordChatHistoryLive(residentId: Uuid, occurrence: app.linkpoint.core.im.LiveOccurrence) {
        chatHistoryStore.recordLive(residentId, occurrence, clock())
    }

    /** Whether both history caps are offered by this region. */
    private fun chatHistoryCapsAvailable(): Boolean =
        _capabilities.value.containsKey(app.linkpoint.core.im.ChatHistoryProtocol.LIST_CAP) &&
            _capabilities.value.containsKey(app.linkpoint.core.im.ChatHistoryProtocol.HISTORY_CAP)

    /**
     * Once-per-login history sync, then the hourly list refresh (the
     * viewer's cadence): wait for the caps and the mute list to
     * settle (both bounded at 20 s), fetch the conversation list,
     * then run a pass for every listed conversation that needs one.
     * Regions without the caps, a gated-off store, or an unloaded
     * mute list simply skip the round — the loop retries next hour.
     * The job lives in [jobs] and dies on disconnect.
     */
    private suspend fun syncChatHistoryAtLogin(maxConcurrent: Int = 4) {
        if (chatHistoryRequested) return
        chatHistoryRequested = true
        withTimeoutOrNull(20_000) { capsSettled.await() }
        withTimeoutOrNull(20_000) { muteStore.loaded.first { it } }
        while (_state.value == ConnectionState.CONNECTED) {
            if (chatHistoryCapsAvailable() && chatHistoryStore.historyAllowed() && muteStore.loaded.value) {
                val fetch = try {
                    chatHistoryClient.fetchList(agentId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (fetch != null) {
                    chatHistoryStore.updateList(fetch.entries, clock())
                    val pending = fetch.entries
                        .map { it.residentId }
                        .distinct()
                        .filter { chatHistoryStore.needsSync(it) }
                    if (pending.isNotEmpty()) {
                        val gate = Semaphore(maxConcurrent)
                        coroutineScope {
                            pending.forEach { residentId ->
                                launch {
                                    gate.withPermit {
                                        if (_state.value == ConnectionState.CONNECTED) {
                                            syncChatHistoryResident(residentId)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            delay(app.linkpoint.core.im.CHAT_HISTORY_LIST_INTERVAL_MS)
        }
    }

    /**
     * One sync pass for a resident: page from the newest row down
     * until the page is terminal (empty, or a row reaches the
     * deletion cutoff), bounded at 50000 rows / 64 MB like the
     * viewer. Muted residents never sync, and an unloaded mute list
     * fails closed — the pass does not run until the list is known.
     * A failed or interrupted pass leaves the resident due for a
     * retry; a complete pass records the advertised token as
     * covered.
     */
    private suspend fun syncChatHistoryResident(residentId: Uuid) {
        if (_state.value != ConnectionState.CONNECTED) return
        if (!chatHistoryStore.historyAllowed()) return
        if (!chatHistoryCapsAvailable()) return
        if (!muteStore.loaded.value) return
        if (muteStore.isMuted(residentId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)) return
        val advertisedAtPassStart = chatHistoryStore.historyFor(residentId)?.advertisedToken
        chatHistoryStore.beginSync(residentId, clock())
        val stagedRows = ArrayList<app.linkpoint.core.im.ServiceChatRow>()
        var firstPageApplied = false
        var terminal = false
        var terminalApplied = false
        fun flushStaged(isTerminal: Boolean) {
            if (stagedRows.isEmpty() && (!isTerminal || terminalApplied)) return
            chatHistoryStore.applyPage(residentId, stagedRows, isTerminal, advertisedAtPassStart, clock())
            stagedRows.clear()
            if (isTerminal) terminalApplied = true
        }
        try {
            var cursor: String? = null
            var rowsStaged = 0
            var bytesStaged = 0L
            while (!terminal && _state.value == ConnectionState.CONNECTED) {
                val fetch = chatHistoryClient.fetchPage(
                    agentId,
                    residentId,
                    cursor,
                    chatHistoryStore.deletedBeforeTicks,
                ) ?: break
                bytesStaged += fetch.responseBytes
                if (bytesStaged > app.linkpoint.core.im.CHAT_HISTORY_MAX_PASS_BYTES) break
                rowsStaged += fetch.page.rows.size
                if (rowsStaged > app.linkpoint.core.im.CHAT_HISTORY_MAX_PASS_ROWS) break
                if (!firstPageApplied) {
                    chatHistoryStore.applyPage(residentId, fetch.page.rows, fetch.page.terminal, advertisedAtPassStart, clock())
                    firstPageApplied = true
                    if (fetch.page.terminal) terminalApplied = true
                } else {
                    stagedRows.addAll(fetch.page.rows)
                }
                terminal = fetch.page.terminal
                cursor = fetch.page.nextCursor
                if (cursor == null) break
            }
            flushStaged(terminal)
            if (!terminal) chatHistoryStore.endSync(residentId, clock())
        } catch (e: CancellationException) {
            flushStaged(false)
            chatHistoryStore.endSync(residentId, clock())
            throw e
        } catch (e: Exception) {
            flushStaged(false)
            chatHistoryStore.endSync(residentId, clock())
        }
    }

    /**
     * Prioritized history sync for one resident — the shell calls
     * this when a conversation is opened, so the newest rows arrive
     * without waiting for the hourly list refresh. No-op when the
     * caps are absent or history is gated off; the pass itself is
     * still subject to the mute-list and consent gates.
     */
    fun requestChatHistory(residentId: Uuid) {
        requireConnected()
        if (!chatHistoryCapsAvailable() || !chatHistoryStore.historyAllowed()) return
        scope.launch { syncChatHistoryResident(residentId) }
    }

    /**
     * The stitched conversation with a resident (the viewer's
     * stitched read): service rows the live flow does not already
     * cover, interleaved with this login's live 1:1 messages by
     * timestamp, oldest first. Service rows arrive as [ChatEntry]
     * lines with [ChatEntry.history] set — they are not unread and
     * never notify. Returns the newest [limit] lines.
     */
    fun chatHistoryEntries(residentId: Uuid, limit: Int = 200): List<ChatEntry> {
        val self = selfId ?: return emptyList()
        val sid = Messages.imSessionId(self, residentId)
        val liveEntries = _chat.value
            .filter { it.kind == ChatKind.IM && it.sessionId == sid && !it.history }
            .sortedBy { it.timestampMs }
        val history = chatHistoryStore.historyFor(residentId) ?: return liveEntries.takeLast(limit)
        val unmatched = app.linkpoint.core.im.filterDuplicates(history.rows, history.live)
        val composed = app.linkpoint.core.im.interleaveHistory(unmatched, liveEntries) { row ->
            ChatEntry(
                nextId(), ChatKind.IM, row.fromId, row.fromName, row.message, 1, sid,
                row.fromId == self, row.createdAtUnix * 1000, history = true,
            )
        }
        return composed.takeLast(limit)
    }

    // ---- conversations (U-18) ------------------------------------------------------------------------

    /** The unread count of one conversation (its IM session id), 0 when nothing is pending. */
    fun unreadCount(conversationKey: Uuid): Int = conversationStore.unreadIn(conversationKey)

    /** The unread count across every conversation — the shell's total badge. */
    val totalUnreadCount: Int get() = conversationStore.totalUnread

    /**
     * Name the conversation the shell has on screen (null when none).
     * Naming one marks it read — opening a conversation is reading it —
     * and while it stays active its incoming messages do not count as
     * unread. Switching away re-arms counting for it.
     */
    fun setActiveConversation(key: Uuid?) {
        _activeConversation.value = key
        if (key != null) conversationStore.markRead(key)
    }

    /** Mark a conversation read without changing which one is active. */
    fun markConversationRead(key: Uuid) = conversationStore.markRead(key)

    /**
     * Tell [toId] we started (or stopped) typing in our one-to-one
     * conversation: an ImprovedInstantMessage with dialog 41/42 and
     * the literal text "typing" — the official viewer's
     * `LLIMModel::sendTypingState` (llimview.cpp) packs exactly that
     * string for both dialogs; the dialog byte is the whole signal and
     * the text is a fixed token, never shown. (F247.1: an earlier
     * version sent empty text on a KDoc's say-so that LibreMetaverse's
     * send shape was the model — LibreMetaverse has no typing send at
     * all; the viewer source is the authority.) Fire-and-forget — the
     * grid drops typing for offline recipients rather than storing it
     * (OpenSim's offline filter), so there is nothing to confirm.
     */
    fun sendTyping(toId: Uuid, typing: Boolean) {
        requireConnected()
        val dialog = if (typing) ImDialog.START_TYPING else ImDialog.STOP_TYPING
        circuit!!.send(Messages.instantMessage(agentId, sessionId, login!!.fullName, toId, "typing", dialog = dialog))
    }

    /**
     * The session form of [sendTyping]: typing inside a group or
     * conference session, addressed to the session the way its other
     * traffic is (see [groupChatIm]), with the same "typing" text.
     */
    fun sendSessionTyping(sessionKey: Uuid, typing: Boolean) {
        requireConnected()
        val dialog = if (typing) ImDialog.START_TYPING else ImDialog.STOP_TYPING
        circuit!!.send(groupChatIm(sessionKey, "typing", dialog, ByteArray(0)))
    }

    // ---- materials (U-29, design §6 steps 2–7) -----------------------------------------------

    /**
     * One face's resolved PBR state (design §6 step 3a): the override
     * wins field by field, the face's base material asset (ExtraParams
     * 0x80, fetched through the ViewerAsset cap) fills the rest, the
     * sDefault fills what's left. A face with no material id and no
     * override resolves to the sDefault; the fetch is started on
     * demand by [requestFaceMaterial] — this call never blocks.
     */
    fun resolveFaceMaterial(localId: Long, face: Int): app.linkpoint.core.scene.ResolvedPbr {
        val obj = scene.get(localId)
        val override = scene.overridesFor(localId)?.get(face)
        val baseId = obj?.materialIds?.get(face)?.takeIf { it != Uuid.ZERO }
        val base = baseId?.let { materialFetcher.peek(it) }
        return app.linkpoint.core.scene.ResolvedPbr.resolve(base, override)
    }

    /** Start fetching the material asset a face's base id names, if one is known and not yet fetched. */
    fun requestFaceMaterial(localId: Long, face: Int) {
        val id = scene.get(localId)?.materialIds?.get(face)?.takeIf { it != Uuid.ZERO } ?: return
        materialFetcher.request(id)
    }

    /**
     * Queue setting one face's material override to [material] (design
     * §6 step 7). Returns false when the update is invalid (null object
     * id, side below −1). [side] −1 addresses all faces. The update is
     * sent on the next [flushMaterialUpdates]; reaching 255 pending
     * updates flushes immediately, as the viewer launches its coro.
     */
    fun queueFaceMaterialModify(objectId: Uuid, side: Int, material: app.linkpoint.core.scene.GltfMaterial): Boolean {
        val ok = materialWriter.queueModify(objectId, side, material.toGltfJson())
        if (ok) publishMaterialPending()
        return ok
    }

    /** Queue clearing one face's material override (the viewer's clear form: an empty glTF string). */
    fun queueFaceMaterialClear(objectId: Uuid, side: Int): Boolean {
        val ok = materialWriter.queueModify(objectId, side, "")
        if (ok) publishMaterialPending()
        return ok
    }

    /** Queue applying a whole material asset to one face (a null id is the viewer's blank form). */
    fun queueFaceMaterialApply(objectId: Uuid, side: Int, assetId: Uuid): Boolean {
        val ok = materialWriter.queueApply(objectId, side, assetId)
        if (ok) publishMaterialPending()
        return ok
    }

    /**
     * Flush the queued material updates to the ModifyMaterialParams
     * capability (design §6 step 7): one LLSD array per POST; the queue
     * clears on send regardless of outcome — no retry, no re-queue.
     * Returns false when the cap is missing or the region refuses.
     */
    suspend fun flushMaterialUpdates(): Boolean {
        val ok = materialWriter.flush()
        publishMaterialPending()
        return ok
    }

    private fun publishMaterialPending() {
        _materialUpdatesPending.value = materialWriter.pendingCount
        _materialFlushNeeded.value = materialWriter.flushNeeded
    }

    // ---- attachments (U-30) ------------------------------------------------------------------------

    /**
     * Rez one inventory object as an attachment (RezSingleAttachmentFromInv, Low 395).
     * [point] is an [AttachmentPoint] id; 0 means the item's default point (its last
     * point, or the right hand when it has none). The item id is remembered against
     * the point so the appearance echo can carry it to the object id; the simulator
     * never sends the item id itself.
     */
    fun rezAttachment(item: Messages.RezAttachment) {
        requireConnected()
        attachments.noteRezzed(item.point, item.itemId)
        circuit!!.send(Messages.rezSingleAttachmentFromInv(agentId, sessionId, item))
    }

    /**
     * Rez several inventory objects as attachments (RezMultipleAttachmentsFromInv,
     * Low 396): chunked at four per packet, one compound id for the whole set.
     * [firstDetachAll] detaches everything worn before rezzing the set.
     */
    fun rezAttachments(items: List<Messages.RezAttachment>, firstDetachAll: Boolean = false) {
        requireConnected()
        require(items.isNotEmpty()) { "at least one attachment to rez" }
        val compoundId = Uuid.random()
        for (chunk in items.chunked(4)) {
            chunk.forEach { attachments.noteRezzed(it.point, it.itemId) }
            circuit!!.send(Messages.rezMultipleAttachmentsFromInv(agentId, sessionId, compoundId, items.size, firstDetachAll, chunk))
        }
    }

    /**
     * Detach one of our attachments back into inventory (DetachAttachmentIntoInv,
     * Low 397), by inventory item id. The item id is the one [rezAttachment]
     * recorded — the simulator never sends it, so detaching an attachment we did
     * not rez this login needs the item id from the inventory (invType 17).
     */
    fun detachAttachment(itemId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.detachAttachmentIntoInv(agentId, itemId))
    }

    /** Attach an in-world object to our avatar (ObjectAttach, Low 112). */
    fun attachObject(localId: Long, point: Int, rotation: app.linkpoint.core.scene.Quat = app.linkpoint.core.scene.Quat.IDENTITY) {
        requireConnected()
        circuit!!.send(Messages.objectAttach(agentId, sessionId, point, listOf(localId), rotation))
    }

    /** Detach an attachment by object local id (ObjectDetach, Low 113); the object is derezzed. */
    fun detachObject(localId: Long) {
        requireConnected()
        circuit!!.send(Messages.objectDetach(agentId, sessionId, listOf(localId)))
    }

    /** Drop an attachment onto the ground (ObjectDrop, Low 114). */
    fun dropObject(localId: Long) {
        requireConnected()
        circuit!!.send(Messages.objectDrop(agentId, sessionId, listOf(localId)))
    }

    /**
     * "Make New Outfit": copy worn attachments into a new folder
     * (CreateNewOutfitAttachments, Low 398). [items] are (old item id, old folder id)
     * pairs, chunked at 255 per packet.
     */
    fun createNewOutfitAttachments(newFolderId: Uuid, items: List<Pair<Uuid, Uuid>>) {
        requireConnected()
        require(items.isNotEmpty()) { "at least one attachment to copy" }
        for (chunk in items.chunked(255)) {
            circuit!!.send(Messages.createNewOutfitAttachments(agentId, sessionId, newFolderId, chunk))
        }
    }

    /**
     * Start fetching the mesh asset a rigged attachment's sculpt names, then resolve
     * its rig against the avatar skeleton and store the binding on the record.
     * Returns false when the object is not a rigged attachment, has no mesh id, or
     * its rig fetch has already settled ([AvatarAttachment.rigResolved] — the
     * shell calls this only while the flag is false, so a per-frame call never
     * spawns a coroutine per frame for a skinless or failed mesh). This call never
     * blocks; the binding lands when the fetch completes. A fetch failure or a
     * skinless mesh settles the record too ([AttachmentStore.markRigResolved]),
     * leaving `rig = null` with `rigResolved = true` — the shell then draws the
     * attachment unrigged and stops asking.
     */
    fun requestAttachmentRig(localId: Long): Boolean {
        val obj = scene.get(localId) ?: return false
        val meshId = obj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return false
        val objectId = obj.fullId ?: return false
        if (attachments.attachmentByObjectId(objectId)?.rigResolved == true) return false
        return launchRigResolution(
            meshId = meshId,
            onUnresolved = { attachments.markRigResolved(objectId) },
            onResolved = { rig ->
                val currentId = scene.get(localId)?.fullId ?: return@launchRigResolution
                attachments.setRig(currentId, rig)
            },
        )
    }

    private fun launchRigResolution(
        meshId: Uuid,
        onUnresolved: () -> Unit,
        onResolved: (app.linkpoint.core.scene.RigBinding) -> Unit,
    ): Boolean {
        val deferred = meshFetcher.request(meshId) ?: return false
        scope.launch {
            val decoded = runCatching { deferred.await().getOrNull() }.getOrNull()
            val rig = decoded?.let { app.linkpoint.core.scene.RigBinding.resolve(it.skin) }
            if (rig == null) {
                onUnresolved()
            } else {
                onResolved(rig)
            }
        }
        return true
    }

    /** Player-clock seconds (monotonic), the clock `animationPlayer.pose` samples on by default. */
    private fun animationNow(): Double = animationOrigin.elapsedNow().inWholeNanoseconds / 1e9

    /**
     * The avatar's own pose-aware spatial extents (U-31): the AABB over all
     * joint world positions at [now], padded 0.25 on all sides, unioned with
     * the caller's static (non-rigged) attachment boxes — the viewer's
     * `calculateSpatialExtents`. In avatar space: the shell composes with
     * the avatar's region transform (8 corners) to cull in region space.
     * Refresh on pose change, or batched per the viewer's
     * AvatarExtentRefreshPeriodBatch / MaxPerBatch precedent — not every
     * frame for every avatar.
     */
    fun avatarSpatialExtents(
        agentId: Uuid,
        now: Double = animationNow(),
        staticAttachmentBoxes: List<app.linkpoint.core.scene.Aabb> = emptyList(),
    ): app.linkpoint.core.scene.Aabb {
        val world = app.linkpoint.core.scene.SkeletonPose.worldMatrices(posedPose(agentId, now))
        return app.linkpoint.core.scene.SkinningBounds.avatarSpatialExtents(world, staticAttachmentBoxes)
    }

    /**
     * The exact pose-aware bound of a rigged attachment (U-31): the
     * attachment's decoded mesh deformed by the current pose, in avatar
     * space — the viewer's `LLRiggedVolume::update` + `genBBoxes` path.
     * Null while the mesh has not arrived or the rig is unresolved: the
     * shell draws the attachment unculled until then (the old §6 exclusion,
     * per attachment, until the bound exists). HUD points (31–38) get the
     * same avatar-space bound; the shell uses it for Pass-2 hit-testing and
     * layout, not world culling.
     */
    fun riggedAttachmentBounds(
        agentId: Uuid,
        point: app.linkpoint.core.scene.AttachmentPoint,
        now: Double = animationNow(),
    ): app.linkpoint.core.scene.Aabb? {
        val record = attachments.attachment(agentId, point) ?: return null
        val rig = record.rig ?: return null
        val meshId = record.meshAssetId ?: return null
        return computeSkinnedBounds(agentId, meshId, rig, now)
    }

    private fun computeSkinnedBounds(
        subjectId: Uuid,
        meshId: Uuid,
        rig: app.linkpoint.core.scene.RigBinding,
        now: Double,
    ): app.linkpoint.core.scene.Aabb? {
        val decoded = meshFetcher.peek(meshId) ?: return null
        val skin = decoded.skin ?: return null
        val world = app.linkpoint.core.scene.SkeletonPose.worldMatrices(
            posedPose(subjectId, now),
            app.linkpoint.core.scene.SkeletonPose.jointPositionOverrides(skin),
            app.linkpoint.core.scene.Vec3(0f, 0f, rig.pelvisOffset ?: 0f),
        )
        val matrices = app.linkpoint.core.scene.SkinningBounds.skinMatrices(rig, world)
        return app.linkpoint.core.scene.SkinningBounds.skinnedBounds(decoded.faces, matrices)
    }

    // ---- groups (U-14) ----------------------------------------------------------------------------

    /**
     * A group/conference session IM: addressed to the session, with the
     * session id as its own IM session id (never the one-to-one XOR id).
     * Group sessions use the group id for both. FromGroup stays false on
     * sends, as in LibreMetaverse — the simulator marks the copies it
     * redistributes.
     */
    private fun groupChatIm(sessionId: Uuid, text: String, dialog: Int, binaryBucket: ByteArray) =
        Messages.instantMessage(
            agentId, sessionId, login!!.fullName, sessionId, text,
            dialog = dialog, sessionIdForIm = sessionId, binaryBucket = binaryBucket,
        )

    /** Open (join) a group's chat session. The simulator confirms with a ChatterBoxSessionStartReply caps event. */
    fun openGroupChat(groupId: Uuid) {
        requireConnected()
        groupStore.noteSession(groupId, _groups.value.firstOrNull { it.id == groupId }?.name)
        circuit!!.send(groupChatIm(groupId, "", ImDialog.SESSION_GROUP_START, ByteArray(0)))
    }

    /** Send text into a group's chat session (it must be open; see [openGroupChat]). */
    fun sendGroupChat(groupId: Uuid, text: String) {
        requireConnected()
        val t = text.trim()
        if (t.isEmpty()) return
        circuit!!.send(groupChatIm(groupId, t, ImDialog.SESSION_SEND, byteArrayOf(0)))
        addChat(ChatEntry(nextId(), ChatKind.IM, agentId, login!!.fullName, t, 1, groupId, true, clock()))
        conversationStore.noteOutbound(groupId, clock())
    }

    /** Leave a group's chat session. */
    fun leaveGroupChat(groupId: Uuid) {
        requireConnected()
        circuit!!.send(groupChatIm(groupId, "", ImDialog.SESSION_DROP, ByteArray(0)))
        groupStore.forgetSession(groupId)
    }

    /**
     * Accept a chat-session invitation through the ChatSessionRequest
     * capability, and dismiss it locally either way it was answered.
     * Declining has no wire form in the mirrored message set — dismissing
     * is local only.
     */
    fun acceptGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) {
        requireConnected()
        val cap = _capabilities.value["ChatSessionRequest"]
        groupStore.removeInvite(invite.sessionId)
        if (cap == null) {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CHAT_SESSION_NO_CAP)))
            return
        }
        groupStore.noteSession(invite.sessionId)
        scope.launch {
            try {
                val body = Llsd.toXml(app.linkpoint.core.groups.GroupCapsProtocol.acceptInvitationBody(invite.sessionId))
                val r = http.post(cap, body.encodeToByteArray(), "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 30_000)
                if (!r.ok) _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CHAT_INVITE_REFUSED, mapOf("status" to r.status.toString()))))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CHAT_INVITE_FAILED, mapOf("reason" to (e.message ?: "")))))
            }
        }
    }

    /** Dismiss a chat-session invitation without joining (no wire message exists for declining). */
    fun dismissGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) {
        groupStore.removeInvite(invite.sessionId)
    }

    /** Ask for a group's notice summaries; the answer fills `groupStore.noticeLists`. */
    fun requestGroupNotices(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupNoticesListRequest(agentId, sessionId, groupId))
    }

    /** Ask for one notice's full text; the answer (dialog 37) fills `groupStore.notices`. */
    fun requestGroupNotice(noticeId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupNoticeRequest(agentId, sessionId, noticeId))
    }

    /**
     * Post a notice to a group: an IM to the group with dialog 32, the text
     * packed as `subject + "|" + body`, and — with an attachment — the
     * bucket carrying the LibreMetaverse attachment LLSD ({item_id,
     * owner_id}); without one the bucket is empty.
     */
    fun sendGroupNotice(groupId: Uuid, subject: String, body: String, attachmentItemId: Uuid? = null) {
        requireConnected()
        val bucket = if (attachmentItemId != null) {
            Llsd.toXml(mapOf("item_id" to attachmentItemId, "owner_id" to agentId)).encodeToByteArray()
        } else {
            ByteArray(0)
        }
        circuit!!.send(
            Messages.instantMessage(
                agentId, sessionId, login!!.fullName, groupId, "${subject.trim()}|${body.trim()}",
                dialog = ImDialog.GROUP_NOTICE, sessionIdForIm = Uuid.ZERO, binaryBucket = bucket,
            ),
        )
    }

    /** Ask for a group's profile; the answer fills `groupStore.profiles`. */
    fun requestGroupProfile(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupProfileRequest(agentId, sessionId, groupId))
    }

    /** Ask for a group's roles; the answer fills `groupStore.roles`. */
    fun requestGroupRoles(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupRoleDataRequest(agentId, sessionId, groupId, Uuid.random()))
    }

    /** Ask which of a group's titles are ours and which is selected; the answer fills `groupStore.titleChoices`. */
    fun requestGroupTitles(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupTitlesRequest(agentId, sessionId, groupId, Uuid.random()))
    }

    /**
     * Fetch a group's members: through the GroupMemberData capability when
     * the region offers it (the large-group path), else the UDP request.
     * Either answer fills `groupStore.members`.
     */
    suspend fun requestGroupMembers(groupId: Uuid) {
        requireConnected()
        val cap = _capabilities.value["GroupMemberData"]
        if (cap == null) {
            circuit!!.send(Messages.groupMembersRequest(agentId, sessionId, groupId, Uuid.random()))
            return
        }
        val body = Llsd.toXml(app.linkpoint.core.groups.GroupCapsProtocol.memberDataRequestBody(groupId))
        val r = http.post(cap, body.encodeToByteArray(), "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 60_000)
        if (!r.ok) throw HttpException("Group member service answered HTTP ${r.status}", r.status)
        val parsed = app.linkpoint.core.groups.GroupCapsProtocol.parseMemberDataResponse(Llsd.parseXml(r.body))
            ?: throw HttpException("Group member service answered an unreadable response")
        groupStore.applyMembers(parsed.first, parsed.second)
    }

    /** Create a group. The dataserver answers with success and a message (CreateGroupReply). */
    fun createGroup(
        name: String, charter: String = "", showInList: Boolean = true, insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0, openEnrollment: Boolean = false, allowPublish: Boolean = false, maturePublish: Boolean = false,
    ) {
        requireConnected()
        circuit!!.send(
            Messages.createGroupRequest(
                agentId, sessionId, name.trim(), charter, showInList, insigniaId,
                membershipFee, openEnrollment, allowPublish, maturePublish,
            ),
        )
    }

    /** Join a group (open-enrollment, or one we were invited to). */
    fun joinGroup(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.joinGroupRequest(agentId, sessionId, groupId))
    }

    /** Leave a group. On success the group leaves the local membership list at once. */
    fun leaveGroup(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.leaveGroupRequest(agentId, sessionId, groupId))
    }

    /** Invite a resident into a group, optionally with a starting role (the zero id = the default Everyone role). */
    fun inviteToGroup(groupId: Uuid, inviteeId: Uuid, roleId: Uuid = Uuid.ZERO) {
        requireConnected()
        circuit!!.send(Messages.inviteGroupRequest(agentId, sessionId, groupId, listOf(inviteeId to roleId)))
    }

    /** Eject a member from a group. */
    fun ejectGroupMember(groupId: Uuid, memberId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.ejectGroupMemberRequest(agentId, sessionId, groupId, listOf(memberId)))
    }

    /** Replace a group's editable profile fields (UpdateGroupInfo). */
    fun updateGroupInfo(
        groupId: Uuid, charter: String, showInList: Boolean, insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0, openEnrollment: Boolean = false, allowPublish: Boolean = false, maturePublish: Boolean = false,
    ) {
        requireConnected()
        circuit!!.send(
            Messages.updateGroupInfo(
                agentId, sessionId, groupId, charter, showInList, insigniaId,
                membershipFee, openEnrollment, allowPublish, maturePublish,
            ),
        )
    }

    /** Add a member to a role, or remove them from it (GroupRoleChanges). */
    fun setGroupRoleMembership(groupId: Uuid, roleId: Uuid, memberId: Uuid, add: Boolean) {
        requireConnected()
        circuit!!.send(Messages.groupRoleChanges(agentId, sessionId, groupId, listOf(GroupRoleChange(roleId, memberId, add))))
    }

    /** Make a group our active group (ActivateGroup). */
    fun activateGroup(groupId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.activateGroup(agentId, sessionId, groupId))
    }

    /** Choose which role's title we show in a group (GroupTitleUpdate). */
    fun setGroupTitleRole(groupId: Uuid, roleId: Uuid) {
        requireConnected()
        circuit!!.send(Messages.groupTitleUpdate(agentId, sessionId, groupId, roleId))
    }

    /** Set whether a group's notices reach us and whether it lists in our profile (SetGroupAcceptNotices). */
    fun setGroupAcceptNotices(groupId: Uuid, acceptNotices: Boolean, listInProfile: Boolean) {
        requireConnected()
        // Keep the local copy in step, as the viewer does; the next
        // AgentGroupDataUpdate confirms it.
        _groups.update { list -> list.map { if (it.id == groupId) it.copy(acceptNotices = acceptNotices, listInProfile = listInProfile) else it } }
        circuit!!.send(Messages.setGroupAcceptNotices(agentId, sessionId, groupId, acceptNotices, listInProfile))
    }

    /** Ask the grid for our mute list again; the answer replaces `muteStore.entries` and sets `muteStore.loaded`. */
    fun requestMuteList() {
        requireConnected()
        circuit!!.send(Messages.muteListRequest(agentId, sessionId))
    }

    /**
     * Mute a resident, object, group or name (UpdateMuteListEntry). The
     * local store updates with the send — the protocol has no
     * confirmation for mute changes (see [app.linkpoint.core.mute.MuteStore]).
     * [flags] defaults to a full mute, spelled [app.linkpoint.core.mute.MuteFlags.ALL].
     */
    fun addMute(
        type: app.linkpoint.core.mute.MuteType, id: Uuid, name: String,
        flags: Int = app.linkpoint.core.mute.MuteFlags.ALL,
    ) {
        requireConnected()
        val entry = app.linkpoint.core.mute.MuteEntry(type, id, name, flags)
        muteStore.addOrUpdate(entry)
        circuit!!.send(Messages.updateMuteListEntry(agentId, sessionId, entry))
    }

    /** Change the channel flags of an existing mute entry (UpdateMuteListEntry with the entry's own type/id/name). */
    fun setMuteFlags(id: Uuid, name: String, flags: Int) {
        requireConnected()
        val current = muteStore.entry(id, name) ?: return
        val entry = current.copy(flags = flags)
        muteStore.addOrUpdate(entry)
        circuit!!.send(Messages.updateMuteListEntry(agentId, sessionId, entry))
    }

    /** Unmute (RemoveMuteListEntry): entries are keyed by id + name, so both are needed. */
    fun removeMute(id: Uuid, name: String) {
        requireConnected()
        muteStore.remove(id, name)
        circuit!!.send(Messages.removeMuteListEntry(agentId, sessionId, id, name))
    }

    /** Fetch the contents of one inventory folder through the region's inventory capability. */
    suspend fun fetchInventoryFolder(folderId: Uuid) {
        requireConnected()
        val cap = _capabilities.value["FetchInventoryDescendents2"] ?: throw HttpException("This region does not offer inventory fetching")
        val request = Llsd.toXml(mapOf("folders" to listOf(mapOf("folder_id" to folderId, "owner_id" to agentId, "fetch_folders" to true, "fetch_items" to true, "sort_order" to 1))))
        val r = http.post(cap, request.encodeToByteArray(), "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 60_000)
        if (!r.ok) throw HttpException("Inventory service answered HTTP ${r.status}", r.status)
        applyFetchReply(parseFetchGroups(Llsd.parseXml(r.body)), lostOnly = false)
    }

    /** One folder group of a descendents-shaped reply, parsed: the group folder, its categories and its items. */
    private class FetchedFolderGroup(val folderId: Uuid, val categories: List<InventoryFolder>, val items: List<InventoryItem>)

    /** Parse the `folders` array of a FetchInventoryDescendents2-shaped reply body. */
    private fun parseFetchGroups(root: Any?): List<FetchedFolderGroup> {
        val folders = root.asLlsdMap()?.get("folders").asLlsdList().orEmpty()
        return folders.mapNotNull { f ->
            val fm = f.asLlsdMap() ?: return@mapNotNull null
            val fid = (fm["folder_id"] as? Uuid) ?: return@mapNotNull null
            val categories = fm["categories"].asLlsdList().orEmpty().mapNotNull { c ->
                val cm = c.asLlsdMap() ?: return@mapNotNull null
                InventoryFolder(cm["category_id"] as? Uuid ?: return@mapNotNull null, (cm["parent_id"] as? Uuid) ?: fid, cm["name"]?.toString() ?: "", (cm["type_default"] as? Number)?.toInt() ?: -1, (cm["version"] as? Number)?.toInt() ?: 0)
            }
            val items = fm["items"].asLlsdList().orEmpty().mapNotNull { i ->
                val im = i.asLlsdMap() ?: return@mapNotNull null
                parseFetchedItem(im, fid)
            }.sortedBy { it.name.lowercase() }
            FetchedFolderGroup(fid, categories, items)
        }
    }

    /**
     * Parse one fetched item map (the descendents / AIS3 item
     * shape), with [fallbackParent] when the map carries no
     * parent. The full item record (U-22): the reply carries
     * permissions / sale_info / flags / created_at alongside the
     * identity fields, and the model holds them all — the UDP
     * UpdateInventoryItem fallback writes the whole record, so a
     * fetch that dropped them would corrupt an item on rename.
     * Shapes are read defensively (flags also arrives as a
     * 4-byte big-endian binary in AIS3-shaped replies; sale_type
     * as its FOR_SALE_NAMES string there).
     */
    private fun parseFetchedItem(im: Map<String, Any?>, fallbackParent: Uuid): InventoryItem? {
        val perms = im["permissions"].asLlsdMap()
        val sale = im["sale_info"].asLlsdMap()
        return InventoryItem(
            (im["item_id"] as? Uuid) ?: return null, (im["parent_id"] as? Uuid) ?: fallbackParent, im["name"]?.toString() ?: "",
            (im["type"] as? Number)?.toInt() ?: -1, (im["inv_type"] as? Number)?.toInt() ?: -1, im["desc"]?.toString() ?: "",
            (im["asset_id"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L },
            creatorId = (perms?.get("creator_id") as? Uuid) ?: Uuid.ZERO,
            ownerId = (perms?.get("owner_id") as? Uuid) ?: Uuid.ZERO,
            groupId = (perms?.get("group_id") as? Uuid) ?: Uuid.ZERO,
            baseMask = (perms?.get("base_mask") as? Number)?.toInt() ?: 0,
            ownerMask = (perms?.get("owner_mask") as? Number)?.toInt() ?: 0,
            groupMask = (perms?.get("group_mask") as? Number)?.toInt() ?: 0,
            everyoneMask = (perms?.get("everyone_mask") as? Number)?.toInt() ?: 0,
            nextOwnerMask = (perms?.get("next_owner_mask") as? Number)?.toInt() ?: 0,
            groupOwned = (perms?.get("is_owner_group") as? Boolean) ?: false,
            flags = when (val f = im["flags"]) {
                is Number -> f.toInt()
                is ByteArray -> f.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                else -> 0
            },
            saleType = when (val s = sale?.get("sale_type")) {
                is Number -> s.toInt()
                is String -> SALE_TYPE_NAMES.indexOf(s).takeIf { it >= 0 } ?: 0
                else -> 0
            },
            salePrice = (sale?.get("sale_price") as? Number)?.toInt() ?: 0,
            creationDate = (im["created_at"] as? Number)?.toInt() ?: 0,
        )
    }

    /**
     * File a parsed descendents-shaped reply into the local
     * model, running orphan recovery (U-23) over what it
     * carried. Normal filing replaces each fetched folder's
     * contents wholesale, so deleted items disappear. Two
     * diversions run first, the viewer's rules (see
     * [InventoryOrphans]):
     *
     * - A group whose folder id is the null id is the lost
     *   group: everything in it is parentless by construction.
     * - Any other item whose parent is null or names no known
     *   folder is a lost item.
     *
     * Lost items are filed into Lost and Found (the root when
     * the skeleton carries no Lost and Found folder; left
     * recorded-but-unmoved when neither exists), the grid is
     * told with MoveInventoryItem, and the arrivals are
     * recorded in [orphanedItems]. Categories the reply carried
     * join the folder map, and any of them the skeleton rules
     * call orphaned are re-filed by [applyFolderRecovery].
     *
     * With [lostOnly] (the login lost-items fetch) the reply is
     * mined for lost entries only: normally-parented content is
     * not merged and no folder is marked loaded — that fetch
     * asks the service a different question than "what is in
     * this folder", and re-filing its answer wholesale could
     * revert fresher local state.
     */
    private fun applyFetchReply(groups: List<FetchedFolderGroup>, lostOnly: Boolean) {
        val before = _inventory.value
        val carriedCategories = groups.flatMap { it.categories }
        // The folder set the reply's parents are judged against:
        // the model so far, the categories this reply carries,
        // and the root (which counts as known even before its
        // own folder record lands).
        val replyFolderIds = HashSet<Uuid>(carriedCategories.size + groups.size)
        for (c in carriedCategories) replyFolderIds.add(c.id)
        for (g in groups) {
            if (g.folderId != Uuid.ZERO) replyFolderIds.add(g.folderId)
        }
        val lostItems = mutableListOf<InventoryItem>()
        val filedItems = HashMap<Uuid, MutableList<InventoryItem>>()
        for (g in groups) {
            if (g.folderId == Uuid.ZERO) {
                lostItems += g.items
                continue
            }
            for (item in g.items) {
                val parentId = item.parentId
                if (parentId == Uuid.ZERO ||
                    (parentId != g.folderId &&
                        parentId !in before.folders &&
                        parentId != before.rootId &&
                        parentId !in replyFolderIds)
                ) {
                    lostItems += item
                } else if (!lostOnly) {
                    filedItems.getOrPut(g.folderId) { ArrayList() }.add(item)
                }
            }
        }
        val lostAndFoundId = before.folders.values
            .firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }?.id
            ?: carriedCategories.firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }?.id
        val filingTarget = lostAndFoundId ?: before.rootId
        _inventory.update { st ->
            var items = st.items
            if (!lostOnly) items = items + filedItems
            if (lostItems.isNotEmpty() && filingTarget != null) {
                val lostIds = lostItems.map { it.id }.toSet()
                items = items.mapValues { (key, list) ->
                    if (key == filingTarget) list else list.filterNot { it.id in lostIds }
                }
                val recovered = lostItems.map { it.copy(parentId = filingTarget) }
                items = items + (filingTarget to (items[filingTarget].orEmpty() + recovered)
                    .distinctBy { it.id }.sortedBy { it.name.lowercase() })
            }
            st.copy(
                folders = st.folders + carriedCategories.associateBy { it.id },
                items = items,
                loaded = if (lostOnly) st.loaded else st.loaded + filedItems.keys,
            )
        }
        if (lostItems.isNotEmpty()) {
            _orphanedItems.update { (it + lostItems).distinctBy { d -> d.id } }
            if (filingTarget != null) {
                // The wire half of the move only: the state filing
                // above already placed the records under the
                // target, and the session's moveInventoryItem
                // would file them a second time (its local update
                // assumes the item still sits under its old parent).
                val repo = inventoryRepository()
                for (item in lostItems) repo.moveItem(item.id, filingTarget)
            }
        }
        if (carriedCategories.isNotEmpty()) {
            val now = _inventory.value
            val seenIds = HashSet<Uuid>(carriedCategories.size)
            val candidates = ArrayList<InventoryFolder>(carriedCategories.size)
            for (c in carriedCategories) {
                if (seenIds.add(c.id)) {
                    now.folders[c.id]?.let { candidates.add(it) }
                }
            }
            val orphans = InventoryOrphans.findOrphanedFolders(now.folders, now.rootId, candidates)
            applyFolderRecovery(orphans)
        }
    }

    /**
     * Re-file orphaned [orphans] (records as detected, with
     * their broken parents) by the viewer's filing rule —
     * [InventoryOrphans.filingFor] — recording them in
     * [orphanedFolders] and telling the grid with
     * MoveInventoryFolder. An orphan with nowhere honest to go
     * (no Lost and Found and no root in the model) stays
     * recorded and unmoved.
     */
    private fun applyFolderRecovery(orphans: List<InventoryFolder>) {
        if (orphans.isEmpty()) return
        val st = _inventory.value
        val lostAndFoundId = st.folders.values
            .firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }?.id
        _orphanedFolders.update { (it + orphans).distinctBy { d -> d.id } }
        for (folder in orphans) {
            when (val filing = InventoryOrphans.filingFor(folder, lostAndFoundId, st.rootId)) {
                is InventoryOrphans.Filing.MoveTo -> moveInventoryFolder(folder.id, filing.parentId)
                InventoryOrphans.Filing.NullParent ->
                    _inventory.update { s -> s.copy(folders = s.folders + (folder.id to folder.copy(parentId = null))) }
                null -> Unit
            }
        }
    }

    private var orphanRecoveryDone = false

    /**
     * The login-time orphan pass (U-23), run once per
     * connection after the capabilities settle — the viewer's
     * order: `loadSkeleton`'s lost-category filing over the
     * login skeleton, then `findLostItems()` (llstartup's
     * DEV-17797 step) for the items only the service knows are
     * parentless. Best-effort by design: a failure here must
     * never cost the session its login, and [fetchLostItems]
     * stays available for a shell to retry.
     */
    private suspend fun recoverOrphansAtLogin() {
        if (orphanRecoveryDone) return
        orphanRecoveryDone = true
        // Bounded wait, as in retrieveOfflineMessages: a region
        // whose capability fetch never settles still gets its
        // skeleton pass rather than none.
        withTimeoutOrNull(20_000) { capsSettled.await() }
        if (_state.value != ConnectionState.CONNECTED) return
        try {
            val st = _inventory.value
            applyFolderRecovery(InventoryOrphans.findOrphanedFolders(st.folders, st.rootId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The skeleton pass is best-effort; see the KDoc.
        }
        try {
            fetchLostItems()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The lost-items fetch is best-effort; see the KDoc.
        }
    }

    /**
     * Fetch the items the inventory service itself holds as
     * parentless and recover them into Lost and Found — the
     * viewer's `findLostItems()`: a GET on the AIS3 cap's
     * `/orphans` resource where the region offers
     * InventoryAPIv3, otherwise a FetchInventoryDescendents2
     * request for the null folder (items only, no folders —
     * the viewer's DEV-17797 request shape). Runs automatically
     * once per login (see [recoverOrphansAtLogin]); a shell may
     * call it again at any time. Recovered items are recorded
     * in [orphanedItems]. Returns how many items this call
     * recovered; 0 when the region offers no inventory fetch
     * path at all.
     */
    suspend fun fetchLostItems(): Int {
        requireConnected()
        val caps = _capabilities.value
        val aisCap = caps["InventoryAPIv3"]
        if (aisCap != null) {
            val r = http.get("$aisCap/orphans", mapOf("Accept" to "application/llsd+xml"), 60_000)
            if (!r.ok) throw HttpException("Orphan service answered HTTP ${r.status}", r.status)
            val embedded = Llsd.parseXml(r.body).asLlsdMap()?.get("_embedded").asLlsdMap() ?: return 0
            val categories = embeddedEntries(embedded["categories"]).mapNotNull { cm ->
                val id = (cm["category_id"] as? Uuid) ?: (cm["id"] as? Uuid) ?: return@mapNotNull null
                InventoryFolder(id, (cm["parent_id"] as? Uuid) ?: Uuid.ZERO, cm["name"]?.toString() ?: "", (cm["type_default"] as? Number)?.toInt() ?: -1, (cm["version"] as? Number)?.toInt() ?: 0)
            }
            val items = embeddedEntries(embedded["items"]).mapNotNull { im ->
                val item = parseFetchedItem(im, Uuid.ZERO) ?: return@mapNotNull null
                // An AIS link's target rides in linked_id rather
                // than asset_id; the record's asset id is its target.
                val linked = (im["linked_id"] as? Uuid)
                if (item.assetId == null && linked != null) item.copy(assetId = linked) else item
            }
            // The orphans answer is the service's parentless set:
            // judge each item against the known tree (the
            // viewer's AIS parse files the null-parent ones as
            // lost and routes the rest through the normal add
            // path, which lostOnly deliberately does not merge),
            // and hand the lost ones over as the null group.
            val knownNow = _inventory.value.folders.keys + categories.map { it.id } +
                listOfNotNull(_inventory.value.rootId)
            val lost = items.filter { it.parentId == Uuid.ZERO || it.parentId !in knownNow }
            val beforeCount = _orphanedItems.value.size
            applyFetchReply(listOf(FetchedFolderGroup(Uuid.ZERO, categories, lost)), lostOnly = true)
            return _orphanedItems.value.size - beforeCount
        }
        val cap = caps["FetchInventoryDescendents2"] ?: return 0
        val request = Llsd.toXml(mapOf("folders" to listOf(mapOf("folder_id" to Uuid.ZERO, "owner_id" to agentId, "fetch_folders" to false, "fetch_items" to true, "sort_order" to 1))))
        val r = http.post(cap, request.encodeToByteArray(), "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 60_000)
        if (!r.ok) throw HttpException("Inventory service answered HTTP ${r.status}", r.status)
        val beforeCount = _orphanedItems.value.size
        applyFetchReply(parseFetchGroups(Llsd.parseXml(r.body)), lostOnly = true)
        return _orphanedItems.value.size - beforeCount
    }

    /** The entry maps of an AIS `_embedded` collection: a map keyed by id, or a list. */
    private fun embeddedEntries(value: Any?): List<Map<String, Any?>> = when (value) {
        is Map<*, *> -> value.values.mapNotNull { it.asLlsdMap() }
        is List<*> -> value.mapNotNull { it.asLlsdMap() }
        else -> emptyList()
    }

    /**
     * Request the task inventory (contents) of an in-world object by [localId]
     * (`RequestTaskInventory`, Low 289). Results arrive in [taskInventories]
     * once `ReplyTaskInventory` + Xfer download completes.
     */
    fun requestTaskInventory(localId: Long): Boolean {
        if (_state.value != ConnectionState.CONNECTED) return false
        val c = circuit ?: return false
        c.send(Messages.requestTaskInventory(agentId, sessionId, localId))
        return true
    }

    /**
     * Copy (or move if no-copy) a task-inventory item from an in-world object
     * into an agent inventory folder (`MoveTaskInventory`, Low 288).
     */
    fun copyTaskInventoryToFolder(localId: Long, itemId: Uuid, folderId: Uuid): Boolean {
        if (_state.value != ConnectionState.CONNECTED) return false
        val c = circuit ?: return false
        c.send(Messages.moveTaskInventory(agentId, sessionId, localId, folderId, itemId))
        return true
    }

    /**
     * Delete an in-world object by [localId] (`ObjectDelete`, Low 89).
     */
    fun deleteObject(localId: Long, force: Boolean = false): Boolean {
        if (_state.value != ConnectionState.CONNECTED) return false
        val c = circuit ?: return false
        c.send(Messages.objectDelete(agentId, sessionId, listOf(localId), force))
        return true
    }

    /**
     * Upload updated plain-text body for an existing notecard via the
     * `UpdateNotecardAgentInventory` two-step LLSD capability using the
     * canonical BC-1 [NotecardParser.encodeLindenNotecard] codec (no CR
     * normalization). Returns the simulator-assigned new asset UUID.
     */
    suspend fun saveNotecardText(itemId: Uuid, bodyText: String): Uuid {
        requireConnected()
        val cap = _capabilities.value["UpdateNotecardAgentInventory"]
            ?: throw IllegalStateException("This region does not offer the UpdateNotecardAgentInventory capability.")
        val encoded = NotecardParser.encodeLindenNotecard(bodyText)
        val initBody = Llsd.toXml(mapOf("item_id" to itemId)).encodeToByteArray()
        val initResp = http.post(cap, initBody, "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 30_000)
        if (!initResp.ok) {
            throw IllegalStateException("UpdateNotecardAgentInventory request failed (HTTP ${initResp.status}).")
        }
        val initMap = Llsd.parseXml(initResp.body).asLlsdMap()
            ?: throw IllegalStateException("UpdateNotecardAgentInventory returned an unreadable response.")
        val uploaderUrl = (initMap["uploader"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException(
                (initMap["message"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "UpdateNotecardAgentInventory did not provide an uploader URL.",
            )
        val uploadResp = http.post(uploaderUrl, encoded, "application/octet-stream", mapOf("Accept" to "application/llsd+xml"), 60_000)
        if (!uploadResp.ok) {
            throw IllegalStateException("Notecard upload failed (HTTP ${uploadResp.status}).")
        }
        val uploadMap = Llsd.parseXml(uploadResp.body).asLlsdMap()
            ?: throw IllegalStateException("Notecard upload returned an unreadable response.")
        val state = uploadMap["state"] as? String
        if (state != null && state != "complete") {
            val errMsg = (uploadMap["message"] as? String)?.takeIf { it.isNotBlank() }
                ?: "Notecard upload failed ($state)."
            throw IllegalStateException(errMsg)
        }
        val newAssetId = (uploadMap["new_asset"] as? Uuid)
            ?: (uploadMap["new_asset"] as? String)?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
            ?: Uuid.ZERO
        if (newAssetId != Uuid.ZERO) {
            findItem(itemId)?.let { existing ->
                replaceLocalItem(existing.copy(assetId = newAssetId))
            }
        }
        return newAssetId
    }

    /**
     * Create a new notecard in [folderId] via `CreateInventoryItem`, await the
     * simulator-assigned item ID in `UpdateCreateInventoryItem`, and upload
     * [bodyText] via [saveNotecardText] (`UpdateNotecardAgentInventory`).
     */
    suspend fun createNotecardAsync(
        folderId: Uuid,
        name: String,
        bodyText: String,
        description: String = "",
    ): InventoryItem {
        requireConnected()
        val trimmed = name.trim()
        val cleanedName = (if (trimmed.isEmpty()) "New Note" else trimmed).take(63)
        val c = circuit ?: throw IllegalStateException("Not connected to a simulator.")
        val txId = Uuid.random()
        val waiter = CompletableDeferred<InventoryItem>()
        createItemWaiters[txId] = waiter
        try {
            c.send(
                Messages.createInventoryItem(
                    agentId = agentId,
                    sessionId = sessionId,
                    folderId = folderId,
                    transactionId = txId,
                    nextOwnerMask = 0x7FFFFFFF,
                    type = 7, // AT_NOTECARD
                    invType = 7, // IT_NOTECARD
                    wearableType = 0,
                    name = cleanedName,
                    description = description,
                ),
            )
            val created = withTimeoutOrNull(15_000L) { waiter.await() }
                ?: run {
                    fetchInventoryFolder(folderId)
                    _inventory.value.items[folderId]
                        ?.filter { it.assetType == 7 && it.name == cleanedName }
                        ?.maxByOrNull { it.creationDate }
                }
                ?: throw IllegalStateException("Simulator did not confirm creation of \"$cleanedName\".")
            val newAssetId = saveNotecardText(created.id, bodyText)
            val finalItem = if (newAssetId != Uuid.ZERO) created.copy(assetId = newAssetId) else created
            replaceLocalItem(finalItem)
            return finalItem
        } finally {
            createItemWaiters.remove(txId)
        }
    }

    /**
     * Offer an inventory item to another resident via `ImprovedInstantMessage`
     * dialog 4 (`IM_INVENTORY_OFFERED`) with the 17-byte binary bucket
     * (`[assetType: 1B] + [itemId: 16B]`).
     *
     * Blocks links, non-transferable items, trashed items, null/self recipients.
     * Removes the local copy of a no-copy item only after the send succeeds.
     */
    fun giveInventoryItem(itemId: Uuid, recipientId: Uuid): Boolean {
        if (_state.value != ConnectionState.CONNECTED) return false
        val c = circuit ?: return false
        if (recipientId == Uuid.ZERO || recipientId == agentId) return false
        val inv = _inventory.value
        val item = inv.findItem(itemId) ?: return false
        if (item.isLink) return false
        val canTransfer = (item.ownerMask and 0x2000) != 0
        if (!canTransfer) return false
        val trashId = inv.trashFolderId()
        if (trashId != null && item.parentId in inv.subtreeFolderIds(trashId)) return false
        val bucket = Messages.inventoryOfferBucket(item.assetType, item.id)
        val fromName = login?.fullName ?: ""
        c.send(
            Messages.instantMessage(
                agentId = agentId,
                sessionId = sessionId,
                fromName = fromName,
                toId = recipientId,
                text = item.name,
                dialog = ImDialog.INVENTORY_OFFERED,
                sessionIdForIm = item.id,
                fromGroup = false,
                binaryBucket = bucket,
            ),
        )
        val isNoCopy = (item.ownerMask and 0x8000) == 0
        if (isNoCopy) {
            removeLocalItem(item.id)
        }
        return true
    }

    /** Merge live folders and items from `UpdateCreateInventoryItem` / `BulkUpdateInventory` into [_inventory]. */
    private fun mergeLiveInventoryUpdate(folders: List<InventoryFolder>, items: List<InventoryItem>) {
        if (folders.isEmpty() && items.isEmpty()) return
        _inventory.update { st ->
            var nextFolders = st.folders
            for (folder in folders) {
                if (folder.id == Uuid.ZERO) continue
                val prior = nextFolders[folder.id]
                val merged = if (prior != null) {
                    InventoryFolder(
                        id = folder.id,
                        parentId = folder.parentId ?: prior.parentId,
                        name = folder.name.ifBlank { prior.name },
                        typeDefault = if (folder.typeDefault == -1) prior.typeDefault else folder.typeDefault,
                        version = if (folder.version == 0) prior.version else folder.version,
                    )
                } else {
                    folder
                }
                nextFolders = nextFolders + (folder.id to merged)
            }
            var nextItems = st.items
            for (item in items) {
                if (item.id == Uuid.ZERO || item.parentId == Uuid.ZERO) continue
                // Remove prior occurrence from any folder if item moved or updated.
                val cleaned = nextItems.mapValues { (_, list) -> list.filterNot { it.id == item.id } }
                val destList = (cleaned[item.parentId] ?: emptyList()) + item
                nextItems = cleaned + (item.parentId to destList)
            }
            st.copy(folders = nextFolders, items = nextItems)
        }
    }


    // ---- inventory mutations (U-22) ------------------------------------------------------------
    //
    // The session surface over InventoryRepository: AIS3 first
    // where the region offers the InventoryAPIv3 capability, UDP
    // otherwise, under the fallback policy recorded on the
    // repository (Lumiya's, design §8). Local-state rules, chosen
    // to match the reference implementations and recorded here
    // because §14 asks for the choice in writing:
    //  - An AIS3 success is a service confirmation, so the local
    //    model is updated from the confirmed change.
    //  - UDP mutations have no acknowledgement; both reference
    //    implementations apply them to the local model at send
    //    time (LibreMetaverse's store updates in MoveItem /
    //    MoveFolder; the viewer's updateParentOnServer
    //    re-parents immediately), and deletes, renames and
    //    updates follow the same rule here.
    //  - An AIS3 failure changes nothing locally — with one
    //    exception: a 410 on delete is reconciled the way both
    //    references do it (the item's local copy goes and its
    //    parent is refetched; the folder's parent is refetched).
    //    Any other non-idempotent AIS3 failure additionally
    //    refetches the affected parent before the error
    //    propagates, since the service may have applied the
    //    change before failing to say so.

    /** The session-bound UDP inventory path: packets ride the current circuit under the current ids. */
    private val udpInventory = UdpInventoryDataSource(
        send = { circuit?.send(it) },
        agentId = { agentId },
        sessionId = { sessionId },
    )

    /** A repository bound to this region's AIS3 cap, or to UDP only when the region offers none. */
    private fun inventoryRepository(): InventoryRepository {
        val capUrl = _capabilities.value["InventoryAPIv3"]
        return InventoryRepository(
            if (capUrl != null) AisClient(HttpAisTransport(http), capUrl) else null,
            udpInventory,
        )
    }

    /** The known local record for [itemId], or null when its folder was never fetched. */
    private fun findItem(itemId: Uuid): InventoryItem? =
        _inventory.value.items.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.id == itemId } }

    /** Refetch [folderId]'s contents when it is known locally (the fetch reports its own failures). */
    private suspend fun refetchIfKnown(folderId: Uuid?) {
        if (folderId != null && _inventory.value.folders.containsKey(folderId)) fetchInventoryFolder(folderId)
    }

    private fun removeLocalItem(itemId: Uuid) {
        _inventory.update { st ->
            val parent = st.items.entries.firstOrNull { (_, list) -> list.any { it.id == itemId } }?.key ?: return@update st
            st.copy(items = st.items + (parent to st.items.getValue(parent).filterNot { it.id == itemId }))
        }
    }

    private fun replaceLocalItem(item: InventoryItem) {
        _inventory.update { st ->
            val parent = st.items.entries.firstOrNull { (_, list) -> list.any { it.id == item.id } }?.key ?: return@update st
            st.copy(items = st.items + (parent to st.items.getValue(parent).map { if (it.id == item.id) item else it }))
        }
    }

    private fun replaceLocalFolder(folder: InventoryFolder) {
        _inventory.update { st ->
            if (st.folders.containsKey(folder.id)) st.copy(folders = st.folders + (folder.id to folder)) else st
        }
    }

    /** Remove a folder, its known descendant folders and their items from the local model. */
    private fun removeLocalFolderTree(folderId: Uuid) {
        _inventory.update { st ->
            val doomed = mutableSetOf(folderId)
            var grew = true
            while (grew) {
                grew = false
                for ((id, f) in st.folders) {
                    if (f.parentId != null && f.parentId in doomed && doomed.add(id)) grew = true
                }
            }
            st.copy(folders = st.folders - doomed, items = st.items - doomed, loaded = st.loaded - doomed)
        }
    }

    /**
     * Create a folder under [parentId]; returns the new folder's
     * id (server-assigned over AIS3, client-generated over UDP)
     * and records the folder in the local model.
     * [typeDefault] is the folder's preferred type (-1 = none).
     */
    suspend fun createInventoryFolder(parentId: Uuid, name: String, typeDefault: Int = -1): Uuid {
        requireConnected()
        val id = try {
            inventoryRepository().createFolder(parentId, name, typeDefault)
        } catch (e: AisHttpException) {
            refetchIfKnown(parentId)
            throw e
        }
        _inventory.update { st -> st.copy(folders = st.folders + (id to InventoryFolder(id, parentId, name, typeDefault, 1))) }
        return id
    }

    /**
     * Delete an item. On success its local copy is removed. A 410
     * (already gone) is reconciled, not an error: the local copy
     * is removed, the parent refetched, and the call returns
     * normally — both reference implementations treat 410 that
     * way. Any other AIS3 failure leaves the local model
     * untouched, refetches the parent, and propagates.
     */
    suspend fun deleteInventoryItem(itemId: Uuid) {
        requireConnected()
        val parentId = findItem(itemId)?.parentId
        try {
            inventoryRepository().deleteItem(itemId)
        } catch (e: AisAlreadyGoneException) {
            removeLocalItem(itemId)
            refetchIfKnown(parentId)
            return
        } catch (e: AisHttpException) {
            refetchIfKnown(parentId)
            throw e
        }
        removeLocalItem(itemId)
    }

    /**
     * Delete a folder and everything the local model knows is
     * inside it. A 410 is reconciled as in [deleteInventoryItem]
     * — with one implementation-driven difference, recorded
     * honestly: the viewer reconciles a folder by refetching its
     * parent and letting the wholesale answer drop the folder,
     * but this core's fetch merges, so the local copy is removed
     * directly (the 410 already proves it is gone) and the
     * parent refetched on top.
     */
    suspend fun deleteInventoryFolder(folderId: Uuid) {
        requireConnected()
        val parentId = _inventory.value.folders[folderId]?.parentId
        try {
            inventoryRepository().deleteFolder(folderId)
        } catch (e: AisAlreadyGoneException) {
            removeLocalFolderTree(folderId)
            refetchIfKnown(parentId)
            return
        } catch (e: AisHttpException) {
            refetchIfKnown(parentId)
            throw e
        }
        removeLocalFolderTree(folderId)
    }

    /**
     * Rename an item. When the item is in the local model the
     * rename goes through the repository (AIS3 PATCH, or the
     * full-record UDP update on fallback) and the local record
     * takes the new name on success. An item that was never
     * fetched can still be renamed where the region offers AIS3
     * (the PATCH needs no record); without AIS3 there is no
     * honest packet to send — the UDP update writes the full
     * record — so the call throws instead of inventing one.
     */
    suspend fun renameInventoryItem(itemId: Uuid, newName: String) {
        requireConnected()
        val known = findItem(itemId)
        val repo = inventoryRepository()
        if (known != null) {
            repo.renameItem(known, newName)
            replaceLocalItem(known.copy(name = newName))
        } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
            repo.updateItemById(itemId, mapOf("name" to newName))
        } else {
            throw IllegalArgumentException("Item $itemId is not in the local inventory model — fetch its folder before renaming it")
        }
    }

    /** Rename a folder; the same local-record rule as [renameInventoryItem]. */
    suspend fun renameInventoryFolder(folderId: Uuid, newName: String) {
        requireConnected()
        val known = _inventory.value.folders[folderId]
        val repo = inventoryRepository()
        if (known != null) {
            repo.renameFolder(known, newName)
            replaceLocalFolder(known.copy(name = newName))
        } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
            repo.updateCategoryById(folderId, mapOf("name" to newName))
        } else {
            throw IllegalArgumentException("Folder $folderId is not in the local inventory model — fetch its parent before renaming it")
        }
    }

    /**
     * Update an item's name and/or description (either may be
     * null to leave it). The same local-record rule as
     * [renameInventoryItem]; on success the local record carries
     * the new values.
     */
    suspend fun updateInventoryItem(itemId: Uuid, name: String? = null, description: String? = null) {
        requireConnected()
        val updates = mutableMapOf<String, Any?>()
        if (name != null) updates["name"] = name
        if (description != null) updates["desc"] = description
        if (updates.isEmpty()) return
        val known = findItem(itemId)
        val repo = inventoryRepository()
        if (known != null) {
            repo.updateItem(known, updates)
            replaceLocalItem(known.copy(name = name ?: known.name, description = description ?: known.description))
        } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
            repo.updateItemById(itemId, updates)
        } else {
            throw IllegalArgumentException("Item $itemId is not in the local inventory model — fetch its folder before updating it")
        }
    }

    /**
     * Update a folder's name and/or preferred type ([typeDefault],
     * -1 = none). The same local-record rule as
     * [renameInventoryFolder].
     */
    suspend fun updateInventoryFolder(folderId: Uuid, name: String? = null, typeDefault: Int? = null) {
        requireConnected()
        val updates = mutableMapOf<String, Any?>()
        if (name != null) updates["name"] = name
        if (typeDefault != null) updates["type"] = typeDefault
        if (updates.isEmpty()) return
        val known = _inventory.value.folders[folderId]
        val repo = inventoryRepository()
        if (known != null) {
            repo.updateFolder(known, updates)
            replaceLocalFolder(known.copy(name = name ?: known.name, typeDefault = typeDefault ?: known.typeDefault))
        } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
            repo.updateCategoryById(folderId, updates)
        } else {
            throw IllegalArgumentException("Folder $folderId is not in the local inventory model — fetch its parent before updating it")
        }
    }

    /**
     * Move an item into another folder (UDP MoveInventoryItem —
     * moves are never AIS3; see the repository). The local model
     * is updated at send time, matching both reference
     * implementations. A non-empty [newName] renames the item in
     * the same message. An item outside the local model still
     * moves on the wire; only the local bookkeeping is skipped.
     */
    fun moveInventoryItem(itemId: Uuid, targetFolderId: Uuid, newName: String = "") {
        requireConnected()
        inventoryRepository().moveItem(itemId, targetFolderId, newName)
        val known = findItem(itemId) ?: return
        val moved = known.copy(parentId = targetFolderId, name = if (newName.isNotEmpty()) newName else known.name)
        _inventory.update { st ->
            val from = st.items[known.parentId].orEmpty().filterNot { it.id == itemId }
            val into = (st.items[targetFolderId].orEmpty() + moved).sortedBy { it.name.lowercase() }
            st.copy(items = st.items + (known.parentId to from) + (targetFolderId to into))
        }
    }

    /** Move a folder under a new parent (UDP MoveInventoryFolder); the local model follows at send time. */
    fun moveInventoryFolder(folderId: Uuid, targetParentId: Uuid) {
        requireConnected()
        inventoryRepository().moveFolder(folderId, targetParentId)
        val known = _inventory.value.folders[folderId] ?: return
        replaceLocalFolder(known.copy(parentId = targetParentId))
    }

    /**
     * Create a link in [destFolderId] pointing at [targetId].
     * [isFolderTarget] selects the link shape every viewer
     * codebase agrees on: a folder target links with asset type
     * 25 and inventory type 8 (the target's id is the folder's);
     * an item target with asset type 24 and the target's own
     * inventory type ([targetInvType], ignored for folder
     * targets). Returns the new link's id over AIS3, or null
     * over UDP (the id arrives with the destination's next
     * fetch). When the id is known the link joins the local
     * model at once — a link's asset id is its target.
     */
    suspend fun createInventoryLink(
        destFolderId: Uuid, targetId: Uuid, isFolderTarget: Boolean,
        targetInvType: Int = -1, name: String, description: String = "",
    ): Uuid? {
        requireConnected()
        val type = if (isFolderTarget) 25 else 24
        val invType = if (isFolderTarget) 8 else targetInvType
        val id = try {
            inventoryRepository().createLink(destFolderId, targetId, type, invType, name, description)
        } catch (e: AisHttpException) {
            refetchIfKnown(destFolderId)
            throw e
        }
        if (id != null) {
            val link = InventoryItem(id, destFolderId, name, type, invType, description, targetId)
            _inventory.update { st ->
                st.copy(items = st.items + (destFolderId to (st.items[destFolderId].orEmpty() + link).sortedBy { it.name.lowercase() }))
            }
        }
        return id
    }

    /**
     * Copy an item into another folder (UDP CopyInventoryItem —
     * the viewer's path). The copy's id is simulator-assigned;
     * when the destination folder's contents are loaded locally
     * they are refetched so the copy appears.
     */
    suspend fun copyInventoryItem(itemId: Uuid, targetFolderId: Uuid, newName: String = "") {
        requireConnected()
        inventoryRepository().copyItem(itemId, targetFolderId, newName)
        if (_inventory.value.loaded.contains(targetFolderId)) fetchInventoryFolder(targetFolderId)
    }

    /**
     * Create an item from an asset transaction (UDP
     * CreateInventoryItem — the viewer's path). Returns the
     * transaction id used. The item's own id is
     * simulator-assigned and arrives in UpdateCreateInventoryItem
     * — which this session does not parse yet — or with the
     * folder's next fetch, so no local record is invented in the
     * meantime.
     */
    fun createInventoryItem(
        folderId: Uuid, name: String, description: String,
        assetType: Int, invType: Int, nextOwnerMask: Int = 0x7FFFFFFF, wearableType: Int = 0,
    ): Uuid {
        requireConnected()
        return inventoryRepository().createItem(folderId, name, description, assetType, invType, nextOwnerMask, wearableType)
    }

    /** The model record for one AvatarPropertiesReply (a null partner id reads as no partner). */
    private fun profilePropertiesOf(p: Incoming.AvatarProperties): AvatarProfile = AvatarProfile(
        p.avatarId, p.aboutText, p.bornOn, p.partnerId.takeIf { it != Uuid.ZERO },
        p.profileUrl, p.flags, p.imageId, p.flImageId, p.flAboutText, p.captionIndex, p.captionText,
    )

    /**
     * Ask the grid for a resident's profile properties; null if it
     * does not answer in time. The full assembled record (this plus
     * interests, groups, picks and notes as they land) is in
     * [profileStore].
     *
     * Mechanism precedence, the official viewer's (U-26, recorded
     * the way U-17 recorded its own): when the region offers the
     * `AgentProfile` capability the profile comes from one GET on
     * it — the current viewer sends properties requests no other
     * way, and the answer also carries the groups, picks and notes
     * sections. Where there is no capability (OpenSim grids, older
     * simulators) the UDP family carries it: one
     * AvatarPropertiesRequest, answered by the properties, interests
     * and groups replies in one burst. A capability answer that
     * fails or does not parse falls back to the UDP family — the
     * name resolver's rule; the viewer itself would show no profile
     * in that case, and the divergence is deliberate: the UDP path
     * is live protocol on every grid that lacks the cap.
     */
    suspend fun requestProfile(avatarId: Uuid): AvatarProfile? {
        requireConnected()
        val cap = _capabilities.value["AgentProfile"]
        if (cap != null) {
            val fetched = fetchAgentProfile(cap, avatarId)
            if (fetched != null) return fetched.properties
        }
        return requestProfileUdp(avatarId)
    }

    /** One AgentProfile capability GET, parsed and stored; null on any failure. */
    private suspend fun fetchAgentProfile(capUrl: String, avatarId: Uuid): app.linkpoint.core.profile.AgentProfile? {
        val r = try {
            http.get(capUrl.trimEnd('/') + "/" + avatarId, mapOf("Accept" to "application/llsd+xml"), 30_000)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (!r.ok) return null
        val parsed = app.linkpoint.core.profile.ProfileProtocol.parseAgentProfile(Llsd.parseXml(r.body), avatarId) ?: return null
        profileStore.put(parsed)
        return parsed
    }

    /** The UDP profile fetch: one request, the properties/interests/groups reply burst. */
    private suspend fun requestProfileUdp(avatarId: Uuid): AvatarProfile? {
        val propsWait = profileWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarProperties>()
            profileWaits.putIfAbsent(avatarId, d) ?: d
        }
        val interestsWait = interestsWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarInterests>()
            interestsWaits.putIfAbsent(avatarId, d) ?: d
        }
        val groupsWait = profileGroupsWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarGroups>()
            profileGroupsWaits.putIfAbsent(avatarId, d) ?: d
        }
        circuit!!.send(Messages.avatarPropertiesRequest(agentId, sessionId, avatarId))
        val p = withTimeoutOrNull(15_000) { propsWait.await() } ?: run {
            profileWaits.remove(avatarId); interestsWaits.remove(avatarId); profileGroupsWaits.remove(avatarId)
            return null
        }
        // Interests and groups are sent in the same burst (OpenSim
        // and the dataserver both answer all three back to back);
        // give them a short grace rather than failing the profile
        // when a grid sends properties alone. Their sections land
        // in the store from the dispatch arms either way.
        withTimeoutOrNull(2_000) { interestsWait.await() }
        withTimeoutOrNull(2_000) { groupsWait.await() }
        interestsWaits.remove(avatarId); profileGroupsWaits.remove(avatarId)
        return profilePropertiesOf(p)
    }

    /**
     * A resident's interests, or null when the grid has none on
     * record / does not answer. Interests have no request of their
     * own: they ride the UDP properties request, so an uncached ask
     * runs a profile fetch. The capability generation of the
     * protocol dropped interests entirely (the viewer's interests
     * handler is a no-op stub), so on AgentProfile grids this is
     * whatever a previous UDP fetch cached — normally null.
     */
    suspend fun requestInterests(avatarId: Uuid): app.linkpoint.core.profile.AvatarInterests? {
        requireConnected()
        profileStore.profileOf(avatarId)?.interests?.let { return it }
        if (_capabilities.value["AgentProfile"] != null) return null
        requestProfile(avatarId)
        return profileStore.profileOf(avatarId)?.interests
    }

    /**
     * The picks a resident lists in their profile; null if the grid
     * does not answer in time. On AgentProfile grids the picks ride
     * the profile GET (a stored answer is served, else the GET
     * runs); elsewhere a GenericMessage "avatarpicksrequest" is
     * answered by AvatarPicksReply. The list also lands in
     * [profileStore].
     */
    suspend fun requestPicks(avatarId: Uuid): List<app.linkpoint.core.profile.ProfilePick>? {
        requireConnected()
        val cap = _capabilities.value["AgentProfile"]
        if (cap != null) {
            profileStore.profileOf(avatarId)?.picks?.let { return it }
            fetchAgentProfile(cap, avatarId) ?: return null
            return profileStore.profileOf(avatarId)?.picks
        }
        val wait = picksWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarPicks>()
            picksWaits.putIfAbsent(avatarId, d) ?: d
        }
        circuit!!.send(Messages.avatarPicksRequest(agentId, sessionId, avatarId))
        val reply = withTimeoutOrNull(15_000) { wait.await() } ?: run { picksWaits.remove(avatarId); return null }
        return reply.picks.map { app.linkpoint.core.profile.ProfilePick(it.pickId, it.pickName) }
    }

    /**
     * One pick in full (GenericMessage "pickinforequest", answered
     * by PickInfoReply); null if the grid does not answer in time.
     * The pick is asked for under its creator's id, as both
     * references ask — the pick database is keyed that way.
     */
    suspend fun requestPickDetail(creatorId: Uuid, pickId: Uuid): app.linkpoint.core.profile.ProfilePickDetail? {
        requireConnected()
        val wait = pickInfoWaits[pickId] ?: run {
            val d = CompletableDeferred<Incoming.PickInfo>()
            pickInfoWaits.putIfAbsent(pickId, d) ?: d
        }
        circuit!!.send(Messages.pickInfoRequest(agentId, sessionId, creatorId, pickId))
        val m = withTimeoutOrNull(15_000) { wait.await() } ?: run { pickInfoWaits.remove(pickId); return null }
        return app.linkpoint.core.profile.ProfilePickDetail(
            m.pickId, m.creatorId, m.topPick, m.parcelId, m.name, m.desc, m.snapshotId,
            m.userName, m.originalName, m.simName,
            app.linkpoint.core.profile.Vec3d(m.posGlobal[0], m.posGlobal[1], m.posGlobal[2]),
            m.sortOrder, m.enabled,
        )
    }

    /**
     * The classifieds a resident lists in their profile
     * (GenericMessage "avatarclassifiedsrequest", answered by
     * AvatarClassifiedReply); null if the grid does not answer in
     * time. The list also lands in [profileStore]. No capability
     * carries classifieds in either reference.
     */
    suspend fun requestClassifieds(avatarId: Uuid): List<app.linkpoint.core.profile.ClassifiedSummary>? {
        requireConnected()
        val wait = classifiedsWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarClassifieds>()
            classifiedsWaits.putIfAbsent(avatarId, d) ?: d
        }
        circuit!!.send(Messages.avatarClassifiedsRequest(agentId, sessionId, avatarId))
        val reply = withTimeoutOrNull(15_000) { wait.await() } ?: run { classifiedsWaits.remove(avatarId); return null }
        return reply.classifieds.map { app.linkpoint.core.profile.ClassifiedSummary(it.classifiedId, it.name) }
    }

    /**
     * One classified in full (ClassifiedInfoRequest, answered by
     * ClassifiedInfoReply); null if the grid does not answer in
     * time.
     */
    suspend fun requestClassifiedDetail(classifiedId: Uuid): app.linkpoint.core.profile.ClassifiedDetail? {
        requireConnected()
        val wait = classifiedInfoWaits[classifiedId] ?: run {
            val d = CompletableDeferred<Incoming.ClassifiedInfo>()
            classifiedInfoWaits.putIfAbsent(classifiedId, d) ?: d
        }
        circuit!!.send(Messages.classifiedInfoRequest(agentId, sessionId, classifiedId))
        val m = withTimeoutOrNull(15_000) { wait.await() } ?: run { classifiedInfoWaits.remove(classifiedId); return null }
        return app.linkpoint.core.profile.ClassifiedDetail(
            m.classifiedId, m.creatorId, m.creationDate, m.expirationDate, m.category, m.name, m.desc,
            m.parcelId, m.parentEstate, m.snapshotId, m.simName,
            app.linkpoint.core.profile.Vec3d(m.posGlobal[0], m.posGlobal[1], m.posGlobal[2]),
            m.parcelName, m.classifiedFlags, m.priceForListing,
        )
    }

    /**
     * Our private notes on a resident; null if the grid does not
     * answer in time. On AgentProfile grids the notes ride the
     * profile GET (a stored answer is served, else the GET runs);
     * elsewhere a GenericMessage "avatarnotesrequest" is answered
     * by AvatarNotesReply. The answer also lands in [profileStore].
     */
    suspend fun requestNotes(avatarId: Uuid): String? {
        requireConnected()
        val cap = _capabilities.value["AgentProfile"]
        if (cap != null) {
            profileStore.profileOf(avatarId)?.notes?.let { return it }
            fetchAgentProfile(cap, avatarId) ?: return null
            return profileStore.profileOf(avatarId)?.notes
        }
        val wait = notesWaits[avatarId] ?: run {
            val d = CompletableDeferred<Incoming.AvatarNotes>()
            notesWaits.putIfAbsent(avatarId, d) ?: d
        }
        circuit!!.send(Messages.avatarNotesRequest(agentId, sessionId, avatarId))
        val reply = withTimeoutOrNull(15_000) { wait.await() } ?: run { notesWaits.remove(avatarId); return null }
        return reply.notes
    }

    /** Store our notes on a resident (AvatarNotesUpdate); the stored copy updates at once, as the viewer's does. */
    fun updateNotes(avatarId: Uuid, notes: String) {
        requireConnected()
        circuit!!.send(Messages.avatarNotesUpdate(agentId, sessionId, avatarId, notes))
        profileStore.putNotes(avatarId, notes.take(65534))
    }

    /**
     * Answer a pending offer with yes (U-24). Each kind sends the
     * reply its protocol defines — see [declineOffer] for the mirror
     * image, and the per-kind helpers below for the shapes. The offer
     * leaves the list either way: offer transaction ids are
     * single-use, exactly as the viewer's offer records are.
     */
    fun acceptOffer(offer: PendingOffer) {
        requireConnected()
        when (offer) {
            is PendingOffer.Lure -> {
                val lure = offer.id
                startTeleportSession(offer.fromName.ifBlank { t(StringKeys.SESSION_TELEPORT_DESTINATION) })
                scope.launch { settleChildren(); sendTeleportRequest(Messages.teleportLureRequest(agentId, sessionId, lure)) }
            }
            is PendingOffer.Friend -> {
                val inv = _inventory.value
                val cards = inv.folders.values.firstOrNull { it.typeDefault == 2 }?.id ?: inv.rootId ?: Uuid.ZERO
                circuit!!.send(Messages.acceptFriendship(agentId, sessionId, offer.id, cards))
            }
            is PendingOffer.Inventory -> acceptInventoryOffer(offer)
            is PendingOffer.GroupInvite -> respondToGroupInvite(offer, accept = true)
            is PendingOffer.ScriptDialog -> respondToScriptDialog(offer, 0)
            is PendingOffer.ScriptPermissions ->
                circuit!!.send(Messages.scriptAnswerYes(agentId, sessionId, offer.taskId, offer.itemId, offer.questions))
            is PendingOffer.LoadUrl -> Unit // no wire reply exists; the shell opens the URL
        }
        _offers.update { list -> list.filterNot { it.id == offer.id } }
    }

    /**
     * Answer a pending offer with no (U-24). Most kinds have a real
     * wire form: a friendship decline, a lure decline (IM dialog 24 —
     * the viewer and LibreMetaverse both send it; this core used to
     * drop the offer locally only), an inventory decline (dialog +2,
     * empty bucket), a group-invitation decline, and a permission
     * denial (ScriptAnswerYes carrying no permissions — denial is a
     * reply, not silence). Script dialogs and load-URL offers have
     * no decline on the wire: dismissing them is local only.
     */
    fun declineOffer(offer: PendingOffer) {
        requireConnected()
        when (offer) {
            is PendingOffer.Friend -> circuit!!.send(Messages.declineFriendship(agentId, sessionId, offer.id))
            is PendingOffer.Lure -> circuit!!.send(Messages.instantMessage(
                agentId, sessionId, login!!.fullName, offer.fromId, "",
                dialog = ImDialog.DENY_TELEPORT, sessionIdForIm = offer.id,
            ))
            is PendingOffer.Inventory -> sendInventoryOfferResponse(offer, accept = false, destinationFolderId = null)
            is PendingOffer.GroupInvite -> respondToGroupInvite(offer, accept = false)
            is PendingOffer.ScriptPermissions ->
                circuit!!.send(Messages.scriptAnswerYes(agentId, sessionId, offer.taskId, offer.itemId, ScriptPermission.NONE))
            is PendingOffer.ScriptDialog -> Unit // dismissing a dialog sends nothing (the viewer's ignore path)
            is PendingOffer.LoadUrl -> Unit
        }
        _offers.update { list -> list.filterNot { it.id == offer.id } }
    }

    /**
     * Choose one button of a script dialog offer (U-24): sends
     * ScriptDialogReply with the button's index and label, and the
     * offer leaves the list. An out-of-range index answers nothing.
     */
    fun respondToScriptDialog(offer: PendingOffer.ScriptDialog, buttonIndex: Int) {
        requireConnected()
        val label = offer.buttons.getOrNull(buttonIndex) ?: return
        circuit!!.send(Messages.scriptDialogReply(agentId, sessionId, offer.objectId, offer.chatChannel, buttonIndex, label))
        _offers.update { list -> list.filterNot { it.id == offer.id } }
    }

    /**
     * Answer a group notice's inventory attachment (U-24): the same
     * reply shape as an inventory offer, under the notice's own
     * transaction id — dialog 33 on accept with the destination
     * folder's id in the bucket, 34 with an empty bucket on decline.
     * (The viewer's sendReceiveResponse maps a requested notice,
     * dialog 37, onto the pushed-notice codes, so one path serves
     * both.) The reply is addressed to the notice's sender id, which
     * is how the base's notice model keys it ([GroupNotice.groupId]).
     * A notice without an attachment answers nothing.
     */
    fun respondToGroupNoticeAttachment(notice: GroupNotice, accept: Boolean) {
        requireConnected()
        val attachment = notice.attachment ?: return
        val destination = if (accept) destinationFolderId(_inventory.value, attachment.assetType) else null
        val bucket = if (accept && destination != null) destination.toRawBytes() else ByteArray(0)
        circuit!!.send(Messages.instantMessage(
            agentId, sessionId, login!!.fullName, notice.groupId, "",
            dialog = offerResponseDialog(ImDialog.GROUP_NOTICE, accept),
            sessionIdForIm = notice.id, binaryBucket = bucket,
        ))
        if (accept && destination != null && destination != Uuid.ZERO) {
            scope.launch { runCatching { fetchInventoryFolder(destination) } }
        }
    }

    /**
     * Accept an inventory offer (U-24): answer with the accept dialog
     * and the destination folder's id in the bucket, then fetch that
     * folder so the item joins the local model — for an agent's offer
     * the grid has already placed the item; for an object's, the
     * accept is what creates it.
     */
    private fun acceptInventoryOffer(offer: PendingOffer.Inventory) {
        val destination = destinationFolderId(_inventory.value, offer.assetType) ?: Uuid.ZERO
        sendInventoryOfferResponse(offer, accept = true, destinationFolderId = destination)
        if (destination != Uuid.ZERO) scope.launch { runCatching { fetchInventoryFolder(destination) } }
    }

    /**
     * The one inventory-offer reply shape (the viewer's
     * `LLOfferInfo::sendReceiveResponse`; LibreMetaverse's Self_IM
     * answer is the same): an IM to the offerer under the offer's
     * transaction id, dialog = the offer's dialog + 1 on accept or
     * + 2 on decline, the bucket the destination folder's raw id on
     * accept and empty on decline.
     */
    private fun sendInventoryOfferResponse(offer: PendingOffer.Inventory, accept: Boolean, destinationFolderId: Uuid?) {
        val offerDialog = if (offer.fromTask) ImDialog.TASK_INVENTORY_OFFERED else ImDialog.INVENTORY_OFFERED
        val bucket = if (accept && destinationFolderId != null) destinationFolderId.toRawBytes() else ByteArray(0)
        circuit!!.send(Messages.instantMessage(
            agentId, sessionId, login!!.fullName, offer.fromId, "",
            dialog = offerResponseDialog(offerDialog, accept),
            sessionIdForIm = offer.id, binaryBucket = bucket,
        ))
    }

    /**
     * Answer a group invitation (U-24). An online invitation is
     * answered with an IM to the group (dialog 35 accept / 36
     * decline) — the viewer sends the literal from-name "name" and
     * text "message", a quirk LibreMetaverse's handler copies, so we
     * keep it. An invitation that arrived offline has no transaction
     * id to answer: the viewer posts `{group}` to the
     * AcceptGroupInvite / DeclineGroupInvite capability instead, and
     * can do nothing when the region offers neither — the failure is
     * surfaced as a notice, not hidden.
     */
    private fun respondToGroupInvite(offer: PendingOffer.GroupInvite, accept: Boolean) {
        val transactionId = offer.transactionId
        if (transactionId != null || !offer.offline) {
            circuit!!.send(Messages.instantMessage(
                agentId, sessionId, "name", offer.fromId, "message",
                dialog = if (accept) ImDialog.GROUP_INVITATION_ACCEPT else ImDialog.GROUP_INVITATION_DECLINE,
                sessionIdForIm = transactionId ?: Uuid.ZERO,
            ))
            return
        }
        val cap = _capabilities.value[if (accept) "AcceptGroupInvite" else "DeclineGroupInvite"]
        if (cap == null) {
            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GROUP_INVITE_NO_CAP)))
            return
        }
        scope.launch {
            try {
                val body = Llsd.toXml(mapOf("group" to offer.fromId))
                val r = http.post(cap, body.encodeToByteArray(), "application/llsd+xml", mapOf("Accept" to "application/llsd+xml"), 30_000)
                val result = if (r.ok) runCatching { Llsd.parseXml(r.body) as? Map<*, *> }.getOrNull() else null
                if (!r.ok || result?.get("success") == false) {
                    _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GROUP_INVITE_REFUSED, mapOf("status" to r.status.toString()))))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GROUP_INVITE_FAILED, mapOf("reason" to (e.message ?: "")))))
            }
        }
    }

    fun refreshBalance() { requireConnected(); circuit!!.send(Messages.moneyBalanceRequest(agentId, sessionId)) }

    // ---- money (U-20) -------------------------------------------------------------------------------

    /**
     * Pay [amount] L$ to the resident [residentId] as a gift, with an
     * optional [description] (the memo the recipient's transaction
     * history shows). See [transferMoney] for the safety contract
     * every payment in this core follows.
     */
    fun payResident(residentId: Uuid, amount: Int, description: String = "") =
        transferMoney(residentId, amount, MoneyTransactionType.GIFT.code, TransactionFlags.NONE, description)

    /**
     * Pay [amount] L$ to the group [groupId]. A group gift is a gift
     * whose only wire difference is the destination-group flag (the
     * official viewer's `give_money` packs it that way, and
     * LibreMetaverse's GiveGroupMoney agrees).
     */
    fun payGroup(groupId: Uuid, amount: Int, description: String = "") =
        transferMoney(groupId, amount, MoneyTransactionType.GIFT.code, TransactionFlags.DEST_GROUP, description)

    /**
     * Pay [amount] L$ to the object [objectId]; [objectName] — the
     * object's root name — travels as the description, exactly as
     * the official viewer's pay floater sends it. The simulator
     * routes the money to the object's owner and runs its
     * money() event.
     */
    fun payObject(objectId: Uuid, amount: Int, objectName: String) =
        transferMoney(objectId, amount, MoneyTransactionType.PAY_OBJECT.code, TransactionFlags.NONE, objectName)

    /**
     * The one payment primitive (MoneyTransferRequest, Low 311):
     * move [amount] L$ to [destId] under [transactionType] (a
     * [MoneyTransactionType] code) and [flags] (a [TransactionFlags]
     * bit set), described by [description].
     *
     * MONEY SAFETY — payments are irreversible, so this surface is
     * deliberately unforgiving:
     * - Destination and amount are explicit at every call site;
     *   there are no defaults that could pay the wrong party.
     * - [amount] must be positive and [destId] must not be the null
     *   id; anything else throws before a byte is sent. (The
     *   official viewer's `give_money` silently takes abs(amount)
     *   and refuses only 0 — that is *not* mirrored: in a core API a
     *   negative amount is a caller bug, and quietly flipping its
     *   sign would hide it.) Paying yourself is not refused — the
     *   protocol allows it and the grid just moves the money back.
     * - The request is sent exactly once. The core never retries a
     *   payment — not on timeout, not on reconnect — because a retry
     *   cannot tell a lost request from a lost confirmation, and
     *   guessing wrong pays twice.
     * - The cached [balance] is *not* pre-checked: it can be stale,
     *   and the grid is the authority. (The viewer's
     *   can_afford_transaction check is a UI affordance that opens
     *   the buy-currency floater; shells may do the same with
     *   [balance].) A refusal arrives as a [MoneyTransaction] with
     *   success = false on [moneyTransactions], the balance
     *   unchanged.
     *
     * Confirmation is asynchronous: the grid answers with a
     * MoneyBalanceReply whose TransactionInfo block lands on
     * [moneyTransactions] and whose balance updates [balance].
     */
    fun transferMoney(destId: Uuid, amount: Int, transactionType: Int, flags: Int, description: String) {
        requireConnected()
        require(amount > 0) { "Payment amount must be positive, was $amount" }
        require(destId != Uuid.ZERO) { "Payment destination must not be the null id" }
        circuit!!.send(Messages.moneyTransferRequest(agentId, sessionId, destId, amount, transactionType, flags, description))
    }

    /** Teleport to a region by name. Looks the region up on the grid map first; throws if it is unknown. */
    suspend fun teleport(regionName: String, x: Float = 128f, y: Float = 128f, z: Float = 30f) {
        requireConnected()
        startTeleportSession(regionName.trim())
        val wait = CompletableDeferred<List<MapBlockInfo>>().also { mapReply = it }
        circuit!!.send(Messages.mapNameRequest(agentId, sessionId, regionName.trim()))
        val blocks = try {
            withTimeoutOrNull(15_000) { wait.await() } ?: throw HttpException("The grid did not answer the region lookup")
        } catch (e: Exception) {
            failTeleportSession(e.message ?: "The grid did not answer the region lookup")
            throw e
        }
        val block = blocks.firstOrNull { it.name.equals(regionName.trim(), true) }
        if (block == null) {
            val err = IllegalArgumentException("No region named \"$regionName\"")
            failTeleportSession(err.message ?: "No region named \"$regionName\"")
            throw err
        }
        val handle = ((block.x * 256L) shl 32) or (block.y * 256L)
        settleChildren()
        sendTeleportRequest(Messages.teleportLocationRequest(agentId, sessionId, handle, x, y, z))
    }

    fun teleportHome() {
        requireConnected()
        startTeleportSession("Home")
        scope.launch { settleChildren(); sendTeleportRequest(Messages.teleportHome(agentId, sessionId)) }
    }

    suspend fun logout() {
        if (_state.value == ConnectionState.DISCONNECTED) return
        val wasRecovering = _state.value == ConnectionState.RECOVERING
        intentionalLogout = true
        _state.value = ConnectionState.LOGGING_OUT
        errorRecoveryManager.cancelPendingTasks(clearExhausted = true)
        val done = CompletableDeferred<Unit>().also { logoutDone = it }
        circuit?.send(Messages.logoutRequest(agentId, sessionId))
        if (!wasRecovering && circuit != null) {
            withTimeoutOrNull(5_000) { done.await() }
        }
        teardown()
    }

    private suspend fun teardown(preserveRecoveryFailure: Boolean = false) {
        val currentJob = currentCoroutineContext()[Job]
        errorRecoveryManager.cancelPendingTasks(
            clearExhausted = !preserveRecoveryFailure,
            excludeJob = if (preserveRecoveryFailure) currentJob else null,
        )
        if (!preserveRecoveryFailure) {
            errorRecoveryManager.clearActiveError()
            _recoveryState.value = SessionRecoveryState(isOnline = networkMonitor.isOnline.value)
        }
        appearances.clear()
        groupStore.clear()
        nameStore.clear()
        directoryStore.clear()
        requestedNames.clear()
        animationPlayer.clear()
        animationAssets.clear()
        centralBake.onDisconnected()
        ownAppearance.onDisconnected()
        voice.onDisconnected()
        gameControl.clear(); _gameControlEnabled.value = false; _gameControlActions.value = GameControlActions()
        renderInfoLoop?.stop(); renderInfoLoop = null
        cancelComplexityWorker()
        _avatarComplexity.value = emptyMap(); _controlAvatarComplexity.value = emptyMap(); _reportedComplexity.value = emptyMap(); _renderInfoRegion.value = null; avatarRenderTimes.clear()
        _loginFirstLogin.value = null // U-56: per-login; the mode state itself survives (per-account preference).
        jobs.forEach { it.cancel() }; jobs.clear()
        directorTicker?.cancel(); directorTicker = null; directorMachine.reset(); _directorTrack.value = null; _directorState.value = app.linkpoint.core.scene.DirectorPlaybackState.IDLE
        chatHistoryRefreshJobs.values.forEach { it.cancel() }; chatHistoryRefreshJobs.clear()
        capsJob?.cancel()
        eventQueueJob?.cancel()
        circuitJobs.forEach { it.cancel() }; circuitJobs.clear()
        cancelComplexityWorker()
        circuit?.close(); circuit = null
        closeChildren()
        _nearby.value = emptyList()
        _teleportSession.value = null
        lastTeleportRequest = null
        _state.value = ConnectionState.DISCONNECTED
    }

    @Volatile private var controlFlags = 0L
    /** The keyboard's share of [controlFlags] (setMovement); the controller's share is [controllerControlFlags]. */
    @Volatile private var keyboardControlFlags = 0L
    /** Whether the keyboard is running (fast + forward) — the keyboard's share of the run state. */
    @Volatile private var keyboardRunning = false
    /** The game controller's share of [controlFlags] (from [GameControlEngine.lastActions]). */
    @Volatile private var controllerControlFlags = 0L
    @Volatile private var bodyYaw = 0f
    /** The way the avatar faces, in radians (0 faces east); the audio listener faces the same way. */
    val bodyYawRadians: Float get() = bodyYaw

    /**
     * Merges the keyboard flags, the controller flags and the run state into
     * [controlFlags]. Run is FAST_AT only (there is no ALWAYS_RUN flag —
     * U-55, F295.1): it is set when the keyboard is running, or when the
     * controller's analog run hysteresis is engaged, and only while a
     * movement flag (forward/back/strafe) is present — the viewer's keyboard
     * rule (fast only with forward != 0) generalised to strafe.
     */
    private fun recomputeControlFlags() {
        var f = keyboardControlFlags or controllerControlFlags
        val moving = f and (AgentControl.AT_POS or AgentControl.AT_NEG or AgentControl.LEFT_POS or AgentControl.LEFT_NEG) != 0L
        if (moving && (keyboardRunning || gameControl.lastActions.isRunning)) f = f or AgentControl.FAST_AT
        controlFlags = f
    }

    /**
     * Walk the avatar. [forward] and [strafe] are -1, 0 or 1 (strafe positive = left), [up] is 1 to
     * rise or -1 to descend when flying, and [yaw] is the heading in radians (0 faces +X, east).
     * The keyboard flags are also fed to the game-control engine, so keyboard
     * movement is mirrored into outgoing GameControlData exactly as the
     * viewer's setExternalInput does (U-55) — a keyboard-only user still
     * produces meaningful ModeAxes for scripts.
     */
    fun setMovement(forward: Int, strafe: Int, up: Int = 0, yaw: Float = bodyYaw, fly: Boolean = false, fast: Boolean = true) {
        var f = 0L
        if (forward > 0) f = f or AgentControl.AT_POS else if (forward < 0) f = f or AgentControl.AT_NEG
        if (strafe > 0) f = f or AgentControl.LEFT_POS else if (strafe < 0) f = f or AgentControl.LEFT_NEG
        if (up > 0) f = f or AgentControl.UP_POS else if (up < 0) f = f or AgentControl.UP_NEG
        if (fly) f = f or AgentControl.FLY
        keyboardControlFlags = f
        keyboardRunning = fast && forward != 0
        gameControl.feedKeyboard(f, keyboardRunning)
        recomputeControlFlags()
        bodyYaw = yaw
        if (_state.value == ConnectionState.CONNECTED) sendAgentUpdate()
    }

    /**
     * Game controller input (U-55). [axes] are the six normalised canonical
     * axes in [-1, 1], SDL convention (stick up/left negative, triggers
     * one-sided [0, 1]), in LEFTX/LEFTY/RIGHTX/RIGHTY/L_TRIG/R_TRIG order;
     * [buttons] the pressed canonical buttons. The engine calibrates
     * (multiplier / dead zone / offset), translates the input into
     * AgentUpdate flags (merged with the keyboard flags) and GameControlData
     * for scripts, and publishes the amplitudes on [gameControlActions] for
     * shells. Sends an AgentUpdate immediately when connected, plus a
     * GameControlData when one is due and the region gate is open.
     */
    fun feedGameControlInput(axes: List<Float>, buttons: Set<GameControlButton>) {
        gameControl.feedNormalized(axes, buttons)
        controllerControlFlags = gameControl.lastActions.controlFlags
        _gameControlActions.value = gameControl.lastActions
        recomputeControlFlags()
        if (_state.value == ConnectionState.CONNECTED) {
            sendAgentUpdate()
            maybeSendGameControlData()
        }
    }

    /** Sets the game-control mode (U-55). The mode is shell-set; the core never auto-derives CAPTIVE. */
    fun setGameControlMode(mode: GameControlMode) {
        gameControl.setMode(mode)
        maybeSendGameControlData()
    }

    /**
     * Applies a viewer-mode change (U-56). The mode stays until the user
     * flips it again — changing mode never touches the first-run flag.
     * When connected, an AgentUpdate goes out immediately so the
     * simulator re-streams at the new mode's draw distance at once
     * (D56.6); the shell persists the new state with [viewerModeText].
     */
    fun setViewerMode(mode: ViewerMode) {
        applyViewerMode(_viewerMode.value.copy(mode = mode))
    }

    /**
     * Loads the mode state from the shell's per-account file (U-56).
     * `null` means no stored preference (fresh install) — the fresh
     * default, Simplified with first run pending. A stored text parses
     * per [ViewerModeState.parse] (fail-open to Extended on a corrupt
     * file). Call before login; safe to call while connected (the far
     * update goes out, as in [setViewerMode]).
     */
    fun loadViewerMode(text: String?) {
        applyViewerMode(if (text == null) ViewerModeState.fresh() else ViewerModeState.parse(text))
    }

    /** Serializes the current mode state for the shell's per-account file (U-56). */
    fun viewerModeText(): String = _viewerMode.value.serialize()

    // ---- U-57 render-others-as ----

    /** Replace the render settings (the shell persists them; the core owns the shape and the defaults). */
    fun setRenderSettings(settings: RenderSettings) {
        _renderSettings.value = settings
    }

    /** Set one avatar's per-avatar render setting (DO_NOT_RENDER / ALWAYS_RENDER; NORMALLY clears it). */
    fun setAvatarRenderSetting(id: Uuid, setting: VisualMuteSettings) {
        _renderExceptions.value = _renderExceptions.value.with(id, setting)
    }

    /** Clear one avatar's per-avatar render setting. */
    fun clearAvatarRenderSetting(id: Uuid) {
        _renderExceptions.value = _renderExceptions.value.without(id)
    }

    /** Load the per-avatar render settings from the shell's per-account file text (null/blank = none). */
    fun loadRenderExceptions(text: String?) {
        _renderExceptions.value = RenderExceptions.parse(text)
    }

    /** The per-avatar render settings as the shell's per-account file text. */
    fun renderExceptionsText(): String = _renderExceptions.value.serialize()

    /**
     * Feed one avatar's GPU render time in ms from the shell's
     * renderer (O298.4 — the ART feed); null clears it. The feed
     * drives the too-slow half of the render decision.
     */
    fun setAvatarRenderTime(id: Uuid, ms: Float?) {
        if (ms == null) avatarRenderTimes.remove(id) else avatarRenderTimes[id] = ms
    }

    /** This avatar's ARC total, or null when it has not been computed yet. An animesh root's own total answers here too (U-58 — the control-avatar map is the fallback). */
    fun complexityFor(id: Uuid): Long? = _avatarComplexity.value[id] ?: _controlAvatarComplexity.value[id]

    /** This animesh root's own ARC total (U-58), or null when it has not been computed yet. */
    fun controlAvatarComplexityFor(id: Uuid): Long? = _controlAvatarComplexity.value[id]

    /** The region's reported complexity for this avatar, or null when the region has not reported it. */
    fun reportedComplexityFor(id: Uuid): Int? = _reportedComplexity.value[id]

    /**
     * Signal the conflated background worker to recompute avatar and control-avatar
     * complexity off the UDP message-collection coroutine. Non-blocking.
     */
    private fun scheduleComplexityRecompute() {
        complexityTrigger.trySend(Unit)
        synchronized(complexityWorkerLock) {
            if (complexityWorkerJob?.isActive != true) {
                complexityWorkerJob = scope.launch(complexityDispatcher) {
                    complexityRecomputeLoop()
                }
            }
        }
    }

    /** Cancel any pending debounced complexity recomputation and drain stale signals. */
    private fun cancelComplexityWorker() {
        val job = synchronized(complexityWorkerLock) {
            complexityWorkerJob.also { complexityWorkerJob = null }
        }
        job?.cancel()
        complexityTrigger.tryReceive()
    }

    private suspend fun complexityRecomputeLoop() {
        val debounceMs = complexityDebounceMs.coerceAtLeast(0L)
        val maxWaitMs = complexityMaxWaitMs.coerceAtLeast(debounceMs)
        while (currentCoroutineContext().isActive) {
            complexityTrigger.receive()
            if (debounceMs > 0L) {
                val deadline = clock() + maxWaitMs
                while (true) {
                    val remaining = deadline - clock()
                    if (remaining <= 0L) break
                    val waitMs = minOf(debounceMs, remaining)
                    val gotMore = withTimeoutOrNull(waitMs) { complexityTrigger.receive() }
                    if (gotMore == null) break
                }
            }
            recomputeAvatarComplexity()
        }
    }

    /**
     * Recompute every avatar's ARC total from the scene + appearance
     * stores. Automatic triggers from incoming packets are debounced on
     * a background worker via [scheduleComplexityRecompute]; direct calls
     * execute synchronously and populate [avatarComplexity] and
     * [controlAvatarComplexity] before returning.
     */
    fun recomputeAvatarComplexity() {
        val index = complexityGatherer.snapshotIndex()
        val ids = LinkedHashSet<Uuid>()
        for (obj in index.objects) if (obj.isAvatar) obj.fullId?.let { ids += it }
        if (::agentId.isInitialized) ids += agentId
        _avatarComplexity.value = complexityGatherer.gatherAll(ids, complexityProviders, index)
            .mapValues { it.value.total }
        // U-58: one cost per known animesh root (attached or in-world),
        // so the control avatar's own render decision reads its own
        // complexity; attached roots additionally join their owner's
        // total through the gatherer's control-avatar component.
        _controlAvatarComplexity.value = animesh.snapshot().associate { record ->
            val root = index.byLocalId[record.rootLocalId]
            record.objectId to (root?.let { complexityGatherer.controlAvatarCost(it, complexityProviders, index).toLong() } ?: 0L)
        }
        _complexityRecomputeCount.incrementAndGet()
    }

    /** The pure render decision for one avatar at a shell-supplied visibility rank (self = 1; see [decideRender]). */
    fun renderDecisionFor(id: Uuid, visibilityRank: Int): RenderDecision =
        decideRender(renderDecisionInputs(id), _renderSettings.value, visibilityRank)

    /** The AvatarRenderInfo POST entries for this region (D57.3 — see [renderInfoEntries]). */
    fun renderInfoEntries(): List<RenderInfoEntry> {
        val settings = _renderSettings.value
        return _avatarComplexity.value.entries.mapNotNull { (id, weight) ->
            if (weight <= 0) return@mapNotNull null
            RenderInfoEntry(id, weight, isTooComplex(renderDecisionInputs(id), settings))
        }
    }

    private fun renderDecisionInputs(id: Uuid): RenderDecisionInputs {
        val settings = _renderSettings.value
        val isSelf = ::agentId.isInitialized && id == agentId
        val setting = _renderExceptions.value.settingFor(id)
        val isFriend = _friends.value.any { it.id == id }
        val base = RenderDecisionInputs(
            isSelf = isSelf,
            setting = setting,
            isMuted = muteStore.isMutedAny(id, null),
            isFriend = isFriend,
            isException = setting == VisualMuteSettings.ALWAYS_RENDER ||
                (settings.friendsAlwaysFull && isFriend) ||
                (settings.nearbyExceptions && isNearbyAvatar(id, settings.nearbyRangeMeters)),
            // Control avatars (U-58): the id is the animesh root's full id, and the
            // U-57 hiding modes exempt it (RenderAvatarFriendsOnly "does not affect
            // inworld control avatars (animeshes), nor self").
            isControlAvatar = animesh.isAnimesh(id),
            // An animesh reads its own control-avatar cost here (U-58):
            // complexityFor falls back to the control map.
            complexity = complexityFor(id) ?: 0,
            tooSlow = false,
        )
        val renderTime = avatarRenderTimes[id]
        val tooSlow = if (renderTime != null) computeTooSlow(renderTime, settings, base).first else false
        return base.copy(tooSlow = tooSlow)
    }

    /** True when the avatar is within [rangeMeters] of self (Catznip "nearby avatars" exception); false when either avatar object is absent. */
    private fun isNearbyAvatar(id: Uuid, rangeMeters: Float): Boolean {
        if (!::agentId.isInitialized) return false
        val selfObj = scene.findByFullId(agentId)?.takeIf { it.isAvatar } ?: return false
        val other = scene.findByFullId(id)?.takeIf { it.isAvatar } ?: return false
        val dx = selfObj.position.x - other.position.x
        val dy = selfObj.position.y - other.position.y
        val dz = selfObj.position.z - other.position.z
        return dx * dx + dy * dy + dz * dz <= rangeMeters * rangeMeters
    }

    // ---- U-58 animesh ----

    /** Replace the animesh settings (the shell persists them; the core owns the shape and the defaults). */
    fun setAnimeshSettings(settings: AnimeshSettings) {
        _animeshSettings.value = settings
    }

    /**
     * The blended joint pose of one animesh root (U-58): the subject-generic
     * [posedPose] with the root's full id as the subject — the ObjectAnimation
     * feed drives it, the poser overrides apply to it like any avatar's.
     */
    fun animeshPose(rootId: Uuid, now: Double = animationNow()): Map<String, JointPose> =
        posedPose(rootId, now)

    /**
     * The exact pose-aware bound of an animesh root's rigged mesh (U-58):
     * the root's decoded mesh deformed by the current pose, in the
     * animesh's local space — the U-31 `riggedAttachmentBounds` shape,
     * with the animesh record in place of the attachment record. Null
     * while the mesh has not arrived or the rig is unresolved: the shell
     * draws the animesh unculled until then.
     */
    fun animeshBounds(rootId: Uuid, now: Double = animationNow()): app.linkpoint.core.scene.Aabb? {
        val record = animesh.objectFor(rootId) ?: return null
        val rig = record.rig ?: return null
        val rootObj = scene.get(record.rootLocalId) ?: return null
        val meshId = rootObj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return null
        return computeSkinnedBounds(rootId, meshId, rig, now)
    }

    /**
     * Resolve one animesh root's rig (U-58): fetch the root mesh asset and
     * resolve its skin against the avatar skeleton, mirroring
     * [requestAttachmentRig]. [localId] may name the root or any of its
     * children — the linkset root is resolved first. Returns false when
     * the object is unknown, not part of a known animesh, not a mesh, or
     * its rig is already resolved. A skinless mesh or a failed fetch
     * settles the record without a binding (see
     * [app.linkpoint.core.scene.AnimeshStore.markRigResolved]).
     */
    fun requestAnimeshRig(localId: Long): Boolean {
        val obj = scene.get(localId) ?: return false
        val rootObj = scene.linkRoot(obj) ?: return false
        val objectId = rootObj.fullId ?: return false
        if (animesh.objectFor(objectId) == null) return false
        val meshId = rootObj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return false
        if (animesh.objectFor(objectId)?.rigResolved == true) return false
        return launchRigResolution(
            meshId = meshId,
            onUnresolved = { animesh.markRigResolved(objectId) },
            onResolved = { rig ->
                // The root's full id is stable while the object lives; use the
                // captured id, not a re-read (a child id would miss the record).
                animesh.setRig(objectId, rig)
            },
        )
    }

    // ---- User-driven macros (U-59, design §14) ----

    /** Replaces the macro settings (per-account preference; the shell persists them). */
    fun updateMacroSettings(settings: MacroSettings) {
        _macroSettings.value = settings
    }

    /** Installs the RLVa enforcement gate (D59.2) — U-42 plugs the real gate here later. */
    fun setMacroEnforcement(enforcement: MacroEnforcement) {
        macroEnforcement = enforcement
    }

    /**
     * Runs macro [text] to completion from [source] (D59.8): the
     * automation script file (LOCAL_FILE), the `/lua` console
     * (CONSOLE), a chat-bar line (CHAT_LINE), or a shell UI action
     * (UI_CALLBACK). Parse errors, budget exhaustion, denials, and
     * action failures all come back in the result — nothing throws
     * out of here except a cancelled scope.
     */
    suspend fun runMacro(text: String, source: MacroSource = MacroSource.CONSOLE): MacroRunResult =
        macros.executeText(text, source, macroActions, _macroSettings.value, macroEnforcement)

    /**
     * Runs one `/lua ...` line from [source] — the console, the
     * chat bar, or an in-world object via `llOwnerSay` (LSL). The
     * configured command prefix is stripped when present; the rest is
     * one command or one `on` registration. LSL lines are refused
     * while the channel is OFF (D59.3).
     */
    suspend fun runMacroCommand(line: String, source: MacroSource): MacroRunResult {
        val settings = _macroSettings.value
        val prefix = if (source == MacroSource.LSL) settings.lslCommandPrefix else settings.commandPrefix
        val body = line.trim().removePrefix(prefix).trim()
        return macros.executeText(body, source, macroActions, settings, macroEnforcement)
    }

    // ---- Omnifilter (U-65, design §14) ----

    /** Replaces the Omnifilter settings (per-account preference; the shell persists them). */
    fun updateOmnifilterSettings(settings: OmnifilterSettings) {
        _omnifilterSettings.value = settings
    }

    /** Loads the Omnifilter settings from the shell's per-account file text (null = defaults, OFF). */
    fun loadOmnifilterSettings(text: String?) {
        _omnifilterSettings.value = if (text == null) OmnifilterSettings.DEFAULT else OmnifilterSettings.parse(text)
    }

    /** The Omnifilter settings as the shell's per-account file text. */
    fun omnifilterSettingsText(): String = _omnifilterSettings.value.serialize()

    /**
     * Imports one Firestorm notecard body as a rule set named [name]
     * (D65.12): the body is parsed by [OmnifilterNotecard], the set is
     * stored under the name given here (the body's own name is
     * ignored — Firestorm imports under a user-chosen name the same
     * way), and a duplicate name is rejected.
     */
    fun importOmnifilterRuleSet(name: String, body: String): OmnifilterImportResult {
        val parsed = OmnifilterNotecard.parse(body)
            ?: return OmnifilterImportResult.Rejected("Not an Omnifilter notecard (bad header or version)")
        if (_omnifilterSettings.value.ruleSets.any { it.name == name }) {
            return OmnifilterImportResult.Rejected("A rule set named '$name' already exists")
        }
        val set = OmnifilterRuleSet(name, parsed.rules)
        updateOmnifilterSettings(_omnifilterSettings.value.withRuleSet(set))
        return OmnifilterImportResult.Imported(set)
    }

    /** Exports one rule set as a Firestorm notecard body, or null when no set has that name. */
    fun exportOmnifilterRuleSet(name: String): String? =
        _omnifilterSettings.value.ruleSets.firstOrNull { it.name == name }?.let { OmnifilterNotecard.serialize(it) }

    /** Clears the visible filter log. */
    fun clearFilterLog() {
        _filterLog.value = emptyList()
    }

    /** The first matching enabled rule for [haystack], or null when the filter is off or nothing matches. */
    private fun matchingRule(haystack: MessageHaystack): MessageRule? {
        val settings = _omnifilterSettings.value
        if (!settings.enabled) return null
        return MessageRuleEngine.match(settings.selectedRules(), haystack)
    }

    /** Records one filter action in the visible log (U-65 scope guard), capped at 200 rows. */
    private fun logFilter(ruleName: String, action: String) {
        _filterLog.update { (it + FilterLogEntry(clock(), ruleName, action)).takeLast(200) }
    }

    /**
     * The RLVa gate for Omnifilter auto-replies (D65.8): the same
     * enforcement point the macros use (U-59's MacroEnforcement,
     * action "omnifilter-reply") — when RLVa lands, an auto-reply that
     * would violate an active restriction must not fire. Until then
     * the gate is allow-all; the check sits beside the match, not in
     * the UI. A denial is logged and the message/offer surfaces
     * normally — the gate blocks the automation, never the message.
     */
    private fun omnifilterReplyAllowed(rule: MessageRule): Boolean {
        return when (val decision = macroEnforcement.check("omnifilter-reply")) {
            EnforcementDecision.Allow -> true
            is EnforcementDecision.Deny -> {
                logFilter(rule.name, "Reply blocked by enforcement: ${decision.reason}")
                false
            }
        }
    }

    /**
     * The chat/IM replace-or-drop hook (U-65): a matching rule rewrites
     * the line as `Omnifilter Replacement: [...]`, or drops it when
     * the replacement is empty. Returns null for a dropped line — the
     * caller must not deliver, note, or history it (D65.3).
     */
    private fun filterInboundChat(entry: ChatEntry, haystack: MessageHaystack): ChatEntry? {
        val rule = matchingRule(haystack) ?: return entry
        return if (rule.chatReplace.isEmpty()) {
            logFilter(rule.name, "Dropped ${haystack.type} from ${haystack.sender}")
            null
        } else {
            logFilter(rule.name, "Replaced ${haystack.type} from ${haystack.sender}")
            entry.copy(text = "Omnifilter Replacement: [${rule.chatReplace}]")
        }
    }

    /**
     * Schedules a matched auto-answer (U-65): immediately when the
     * rule's delay is 0, else after the delay (capped at 3 s by the
     * model) — and only while still connected, so a disconnect
     * between match and fire answers nothing. The action is logged at
     * match time, like Firestorm's reply-delay path.
     */
    private fun scheduleAutoAnswer(rule: MessageRule, actionDescription: String, answer: () -> Unit) {
        logFilter(rule.name, actionDescription)
        if (rule.replyDelayMs <= 0) {
            answer()
        } else {
            scope.launch {
                delay(rule.replyDelayMs.toLong())
                if (_state.value == ConnectionState.CONNECTED) runCatching { answer() }
            }
        }
    }

    /**
     * Auto-answers an offer kind whose notification carries Accept /
     * Decline buttons (inventory, group invite, lure, friendship):
     * the rule's button reply must name one of them (case-insensitive);
     * anything else — or an empty reply — leaves the offer to surface
     * normally. Returns true when the offer was answered (or is being
     * answered after its delay) and must not surface.
     */
    private fun maybeAutoAnswerOffer(offer: PendingOffer, haystack: MessageHaystack): Boolean {
        val rule = matchingRule(haystack) ?: return false
        val reply = rule.buttonReply
        if (reply.isBlank()) return false
        val accept = when {
            reply.equals("Accept", ignoreCase = true) -> true
            reply.equals("Decline", ignoreCase = true) -> false
            else -> return false
        }
        if (!omnifilterReplyAllowed(rule)) return false
        scheduleAutoAnswer(rule, "Auto-answered ${haystack.type} from ${haystack.sender}: ${if (accept) "Accept" else "Decline"}") {
            if (accept) acceptOffer(offer) else declineOffer(offer)
        }
        return true
    }

    /**
     * Auto-answers a script dialog (U-65): a textbox dialog (zero
     * buttons — the llTextBox shape) is answered with the textbox
     * reply as chat on the dialog's channel (empty submits a blank,
     * "true"); a button dialog is answered by label, case-insensitively
     * after an exact match. A label that names no button, or an empty
     * button reply, leaves the dialog to surface normally. Returns
     * true when the dialog was answered and must not surface.
     */
    private fun maybeAutoAnswerScriptDialog(offer: PendingOffer.ScriptDialog): Boolean {
        val haystack = MessageHaystack.forDialog(offer.fromName, offer.text, offer.buttons, _region.value?.name, offer.ownerId)
        val rule = matchingRule(haystack) ?: return false
        if (offer.buttons.isEmpty()) {
            if (!omnifilterReplyAllowed(rule)) return false
            val reply = if (rule.textBoxReply.isEmpty()) "true" else rule.textBoxReply
            scheduleAutoAnswer(rule, "Auto-answered textbox dialog from ${offer.fromName} on channel ${offer.chatChannel}") {
                sendChat(reply, chatType = 1, channel = offer.chatChannel)
            }
            return true
        }
        val label = rule.buttonReply
        if (label.isBlank()) return false
        val index = offer.buttons.indexOfFirst { it == label }
            .takeIf { it >= 0 }
            ?: offer.buttons.indexOfFirst { it.equals(label, ignoreCase = true) }
        if (index < 0) {
            logFilter(rule.name, "No button '$label' on dialog from ${offer.fromName}; dialog shown")
            return false
        }
        if (!omnifilterReplyAllowed(rule)) return false
        scheduleAutoAnswer(rule, "Auto-answered dialog from ${offer.fromName} with '$label'") {
            respondToScriptDialog(offer, index)
        }
        return true
    }

    /**
     * Suppresses a LoadURL offer (U-65): a matching rule answers
     * nothing — there is no reply to send for a LoadURL — and the
     * offer never surfaces. Returns true when suppressed.
     */
    private fun maybeAutoAnswerLoadUrl(offer: PendingOffer.LoadUrl, haystack: MessageHaystack): Boolean {
        val rule = matchingRule(haystack) ?: return false
        logFilter(rule.name, "Suppressed LoadURL offer from ${haystack.sender}")
        return true
    }

    /**
     * Auto-answers a group notice's inventory attachment (U-65,
     * D65.6): the notice itself always lands in the store — only the
     * attachment is auto-answered, and only when the rule's button
     * reply is Accept or Decline.
     */
    private fun maybeAutoAnswerGroupNotice(notice: GroupNotice, senderName: String) {
        if (notice.attachment == null) return
        val haystack = MessageHaystack(senderName, notice.subject, _region.value?.name, notice.groupId, MessageSourceType.NOTICE)
        val rule = matchingRule(haystack) ?: return
        val accept = when {
            rule.buttonReply.equals("Accept", ignoreCase = true) -> true
            rule.buttonReply.equals("Decline", ignoreCase = true) -> false
            else -> return
        }
        if (!omnifilterReplyAllowed(rule)) return
        scheduleAutoAnswer(rule, "Auto-answered group notice attachment from $senderName: ${if (accept) "Accept" else "Decline"}") {
            respondToGroupNoticeAttachment(notice, accept)
        }
    }

    // ---- CmdLine (U-65, design §14) ----

    /** Replaces the CmdLine settings (per-account preference; the shell persists them). */
    fun updateCmdLineSettings(settings: CmdLineSettings) {
        _cmdLineSettings.value = settings
    }

    /** Loads the CmdLine settings from the shell's per-account file text (null = defaults, ON). */
    fun loadCmdLineSettings(text: String?) {
        _cmdLineSettings.value = if (text == null) CmdLineSettings.DEFAULT else CmdLineSettings.parse(text)
    }

    /** The CmdLine settings as the shell's per-account file text. */
    fun cmdLineSettingsText(): String = _cmdLineSettings.value.serialize()

    /** The effective draw distance in metres: the `dd` override, else the viewer-mode default. */
    fun drawDistanceMeters(): Float = drawDistanceOverrideMeters ?: _viewerMode.value.defaults.drawDistanceMeters

    /**
     * Sets the per-login draw-distance override (U-65 `dd`, clamped
     * 16..1024 m — D65.10) and pushes it live on the next AgentUpdate.
     * Cleared on disconnect.
     */
    fun setDrawDistance(meters: Float): Float {
        val clamped = meters.coerceIn(16f, 1024f)
        drawDistanceOverrideMeters = clamped
        if (_state.value == ConnectionState.CONNECTED) sendAgentUpdate()
        return clamped
    }

    /** The bandwidth target in KBPS (U-65 `bw`). */
    fun bandwidthKbps(): Int = bandwidthKbps

    /**
     * Sets the bandwidth target in KBPS (U-65 `bw`, clamped 50..3000
     * — D65.11) and pushes a rescaled AgentThrottle live. Cleared on
     * disconnect; the next region entry re-sends the current target.
     */
    fun setBandwidthKbps(kbps: Int): Int {
        val clamped = kbps.coerceIn(50, 3000)
        bandwidthKbps = clamped
        if (_state.value == ConnectionState.CONNECTED) {
            circuit?.send(Messages.agentThrottle(agentId, sessionId, login!!.circuitCode, throttleList()))
        }
        return clamped
    }

    /** Clears the chat transcript (U-65 `clrchat`). */
    fun clearChat() {
        _chat.value = emptyList()
    }

    /** The default bandwidth target: the sum of [Messages.DEFAULT_THROTTLE], in KBPS. */
    private fun defaultBandwidthKbps(): Int = (Messages.DEFAULT_THROTTLE.sum() / 1024f).toInt()

    /** The AgentThrottle list, [Messages.DEFAULT_THROTTLE] rescaled to the current bandwidth target. */
    private fun throttleList(): List<Float> {
        val factor = (bandwidthKbps * 1024f) / Messages.DEFAULT_THROTTLE.sum()
        return Messages.DEFAULT_THROTTLE.map { it * factor }
    }

    /** Our current position, or null before the first AgentMovementComplete. */
    private fun currentPosition(): Vec3? =
        _region.value?.position?.let { Vec3(it[0], it[1], it[2]) }

    /** Our current region name, or null before the first handshake. */
    private fun currentRegionName(): String? = _region.value?.name

    /** A nearby avatar whose name contains [partial] (case-insensitive), first in radar order, or null. */
    private fun findNearbyByPartialName(partial: String): NearbyAvatar? {
        if (partial.isBlank()) return null
        return _nearby.value.firstOrNull { it.name?.contains(partial, ignoreCase = true) == true }
    }

    /** Teleports to [x]/[y]/[z] in the current region, reporting the outcome as a CmdLine result. */
    private suspend fun teleportHere(x: Float, y: Float, z: Float, successReport: String): CmdLineResult {
        val region = currentRegionName() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_REGION))
        return runCatching { teleport(region, x, y, z) }.fold(
            onSuccess = { CmdLineResult.Consumed(successReport) },
            onFailure = { CmdLineResult.Consumed(t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to (it.message ?: "")))) },
        )
    }

    /**
     * Sends a channel-0 chat line through the CmdLine interceptor
     * (U-65): a command word is consumed — its report goes out as a
     * local system line — and anything else is sent as chat. Returns
     * true when the line was consumed. Non-zero channels bypass
     * CmdLine entirely (D65.15).
     */
    suspend fun sendChatLine(text: String, chatType: Int = 1, channel: Int = 0): Boolean {
        if (channel != 0) {
            sendChat(text, chatType, channel)
            return false
        }
        return when (val result = runChatCommand(text)) {
            is CmdLineResult.Consumed -> {
                system(result.report)
                true
            }
            CmdLineResult.NotACommand, CmdLineResult.Disabled -> {
                sendChat(text, chatType, channel)
                false
            }
        }
    }

    /**
     * Runs one chat-bar line as a CmdLine command (U-65): after the
     * shell's gesture expansion and trim (Firestorm's order — core
     * trims defensively), the first word is matched against the
     * configured words. A line whose first word is no command is not
     * a command. Grid verbs report "Not connected" while offline;
     * local verbs (calc, rolld, clrchat, cpcampos) work offline.
     * A malformed command is consumed with a usage report — it is
     * never sent as chat.
     */
    suspend fun runChatCommand(line: String): CmdLineResult {
        val settings = _cmdLineSettings.value
        if (!settings.enabled) return CmdLineResult.Disabled
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return CmdLineResult.NotACommand
        val word = CmdLine.firstWord(trimmed)
        val command = settings.commandForWord(word) ?: return CmdLineResult.NotACommand
        val args = CmdLine.argsAfter(trimmed)
        val connected = _state.value == ConnectionState.CONNECTED
        fun notConnected(): CmdLineResult = CmdLineResult.Consumed(t(StringKeys.CMD_NOT_CONNECTED))
        return when (command) {
            CmdLine.Command.TELEPORT_POSITION -> {
                if (!connected) return notConnected()
                val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                val parsed = CmdLine.parsePosition(args) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_TP_POS, mapOf("word" to word)))
                val z = if (parsed.third.isNaN()) pos.z else parsed.third
                teleportHere(
                    parsed.first, parsed.second, z,
                    t(
                        StringKeys.CMD_TELEPORTING_TO_COORDS,
                        mapOf(
                            "region" to (currentRegionName() ?: ""),
                            "x" to parsed.first.toString(),
                            "y" to parsed.second.toString(),
                            "z" to z.toString(),
                        ),
                    ),
                )
            }
            CmdLine.Command.TELEPORT_HEIGHT -> {
                if (!connected) return notConnected()
                val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                val z = args.toFloatOrNull() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_TP_HEIGHT, mapOf("word" to word)))
                teleportHere(pos.x, pos.y, z, t(StringKeys.CMD_TELEPORTING_TO_HEIGHT, mapOf("z" to z.toString())))
            }
            CmdLine.Command.TELEPORT_GROUND -> {
                if (!connected) return notConnected()
                val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                val ground = heightmap.at(pos.x, pos.y) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_GROUND_HEIGHT_UNKNOWN))
                teleportHere(pos.x, pos.y, ground, t(StringKeys.CMD_TELEPORTING_TO_GROUND, mapOf("z" to ground.toString())))
            }
            CmdLine.Command.TELEPORT_HOME -> {
                if (!connected) return notConnected()
                runCatching { teleportHome() }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TELEPORTING_HOME)) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
            CmdLine.Command.TELEPORT_REGION -> {
                if (!connected) return notConnected()
                if (args.isBlank()) return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_TP_REGION, mapOf("word" to word)))
                runCatching { teleport(args) }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TELEPORTING_TO_REGION, mapOf("region" to args))) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
            CmdLine.Command.DRAW_DISTANCE -> {
                if (args.isBlank()) return CmdLineResult.Consumed(t(StringKeys.CMD_DRAW_DISTANCE, mapOf("meters" to drawDistanceMeters().toString())))
                val value = args.toFloatOrNull() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_DRAW_DISTANCE, mapOf("word" to word)))
                val target = if (args.startsWith("+") || args.startsWith("-")) drawDistanceMeters() + value else value
                CmdLineResult.Consumed(t(StringKeys.CMD_DRAW_DISTANCE, mapOf("meters" to setDrawDistance(target).toString())))
            }
            CmdLine.Command.UUID_TO_NAME -> {
                if (!connected) return notConnected()
                val id = runCatching { Uuid.fromString(args) }.getOrNull()
                    ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_UUID, mapOf("word" to word)))
                val name = resolveNames(listOf(id))[id]
                    ?.let { "${it.firstName} ${it.lastName}".trim() }
                    ?.takeIf { it.isNotEmpty() }
                CmdLineResult.Consumed(name ?: t(StringKeys.CMD_NO_NAME_FOR_ID, mapOf("id" to id.toString())))
            }
            CmdLine.Command.OFFER_TELEPORT -> {
                if (!connected) return notConnected()
                val target = findNearbyByPartialName(args) ?: return CmdLineResult.Consumed(
                    if (args.isBlank()) t(StringKeys.CMD_USAGE_PARTIAL_NAME, mapOf("word" to word))
                    else t(StringKeys.CMD_NO_ONE_NEARBY, mapOf("name" to args)),
                )
                runCatching { offerTeleportInternal(target.id, "Join me", report = false) }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TELEPORT_OFFER_SENT_TO, mapOf("target" to (target.name ?: target.id.toString())))) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.CMD_TELEPORT_OFFER_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
            CmdLine.Command.CALC -> {
                val value = CmdLine.evaluateCalc(args) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_CANNOT_CALCULATE, mapOf("expr" to args)))
                CmdLineResult.Consumed(t(StringKeys.CMD_CALC_RESULT, mapOf("expr" to args, "value" to CmdLine.formatNumber(value))))
            }
            CmdLine.Command.CAMERA_COPY -> {
                val state = _cameraState.value
                CmdLineResult.Consumed(CmdLine.formatCameraSpec(
                    Triple(state.position.x, state.position.y, state.position.z),
                    Triple(state.focus.x, state.focus.y, state.focus.z), state.rollRadians(),
                ))
            }
            CmdLine.Command.CAMERA_PASTE -> {
                val spec = CmdLine.parseCameraSpec(args) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_CAMERA_PASTE, mapOf("word" to word)))
                val avatarPos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                // Invert U-61's resolve: focus offset = yaw^-1 * (focus - avatar),
                // camera offset = yaw^-1 * (position - focus), at zoom 1 / scale 1.
                // Roll is applied onto the resolved preset (U-66, D66.15 —
                // the D65.9 "recorded, not applied" note is superseded:
                // the preset carries no roll, the live state does).
                val inverse = Quat.aroundZ(bodyYaw).inversed()
                val focusVec = Vec3(spec.focus.first, spec.focus.second, spec.focus.third)
                val positionVec = Vec3(spec.position.first, spec.position.second, spec.position.third)
                val focusOffset = inverse.rotate(focusVec - avatarPos)
                val cameraOffset = inverse.rotate(positionVec - focusVec)
                val preset = app.linkpoint.core.scene.CameraPreset(
                    name = "CmdLine",
                    cameraOffset = CameraOffset(cameraOffset.x, cameraOffset.y, cameraOffset.z),
                    focusOffset = CameraOffset(focusOffset.x, focusOffset.y, focusOffset.z),
                    fovRadians = _cameraState.value.fovRadians,
                    offsetScale = 1f,
                    zoomFraction = 1f,
                )
                saveCameraPreset(preset)
                applyCameraPreset("CmdLine")
                if (spec.roll != 0f) _cameraState.value = _cameraState.value.withRoll(spec.roll)
                CmdLineResult.Consumed(t(StringKeys.CMD_CAMERA_SET, mapOf("spec" to args)))
            }
            CmdLine.Command.DICE -> {
                val (dice, faces) = CmdLine.parseDice(args) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_DICE, mapOf("word" to word)))
                val rolls = List(dice) { kotlin.random.Random.Default.nextInt(1, faces + 1) }
                CmdLineResult.Consumed(
                    t(
                        StringKeys.CMD_ROLLED_DICE,
                        mapOf(
                            "dice" to dice.toString(),
                            "faces" to faces.toString(),
                            "rolls" to rolls.joinToString(" + "),
                            "total" to rolls.sum().toString(),
                        ),
                    ),
                )
            }
            CmdLine.Command.BANDWIDTH -> {
                if (args.isBlank()) return CmdLineResult.Consumed(t(StringKeys.CMD_BANDWIDTH, mapOf("kbps" to bandwidthKbps().toString())))
                val kbps = args.toIntOrNull() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_BANDWIDTH, mapOf("word" to word)))
                CmdLineResult.Consumed(t(StringKeys.CMD_BANDWIDTH, mapOf("kbps" to setBandwidthKbps(kbps).toString())))
            }
            CmdLine.Command.ANIMATION_OVERRIDE -> {
                when (args.lowercase()) {
                    "on" -> {
                        setAnimationOverrideEnabled(true)
                        CmdLineResult.Consumed(t(StringKeys.CMD_AO_ON))
                    }
                    "off" -> {
                        setAnimationOverrideEnabled(false)
                        CmdLineResult.Consumed(t(StringKeys.CMD_AO_OFF))
                    }
                    "sit" -> CmdLineResult.Consumed(t(StringKeys.CMD_AO_SIT_UNAVAILABLE))
                    else -> CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_AO, mapOf("word" to word)))
                }
            }
            CmdLine.Command.CLEAR_CHAT -> {
                clearChat()
                CmdLineResult.Consumed(t(StringKeys.CMD_CHAT_CLEARED))
            }
            CmdLine.Command.TELEPORT_TO_CAMERA -> {
                if (!connected) return notConnected()
                val cam = _cameraState.value.position
                teleportHere(
                    cam.x, cam.y, cam.z,
                    t(
                        StringKeys.CMD_TELEPORTING_TO_CAMERA,
                        mapOf("x" to cam.x.toString(), "y" to cam.y.toString(), "z" to cam.z.toString()),
                    ),
                )
            }
            CmdLine.Command.TELEPORT_TO_PERSON -> {
                if (!connected) return notConnected()
                val target = findNearbyByPartialName(args) ?: return CmdLineResult.Consumed(
                    if (args.isBlank()) t(StringKeys.CMD_USAGE_PARTIAL_NAME, mapOf("word" to word))
                    else t(StringKeys.CMD_NO_ONE_NEARBY, mapOf("name" to args)),
                )
                teleportHere(
                    target.x.toFloat(), target.y.toFloat(), target.z.toFloat(),
                    t(StringKeys.CMD_TELEPORTING_TO_PERSON, mapOf("target" to (target.name ?: target.id.toString()))),
                )
            }
            CmdLine.Command.TOUCH -> {
                if (!connected) return notConnected()
                val id = runCatching { Uuid.fromString(args) }.getOrNull()
                    ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_UUID, mapOf("word" to word)))
                val obj = scene.findByFullId(id) ?: return CmdLineResult.Consumed(t(StringKeys.CMD_NO_OBJECT_IN_VIEW, mapOf("id" to id.toString())))
                runCatching { touchObject(obj.localId) }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TOUCHED, mapOf("id" to id.toString()))) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.CMD_TOUCH_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
            CmdLine.Command.SIT_ON -> {
                if (!connected) return notConnected()
                runCatching { sitOnGround() }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_SITTING_ON_GROUND)) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.CMD_SIT_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
            CmdLine.Command.STAND_UP -> {
                if (!connected) return notConnected()
                runCatching { standUp() }.fold(
                    onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_STANDING_UP)) },
                    onFailure = { CmdLineResult.Consumed(t(StringKeys.CMD_STAND_FAILED, mapOf("reason" to (it.message ?: "")))) },
                )
            }
        }
    }

    private fun applyViewerMode(state: ViewerModeState) {
        val changed = state.mode != _viewerMode.value.mode
        _viewerMode.value = state
        if (changed && _state.value == ConnectionState.CONNECTED) sendAgentUpdate()
    }

    /** Feeds the shell's on-screen cursor position for Cursor mode (U-55). */
    fun setGameControlCursorPosition(pixelX: Int, pixelY: Int, rectWidth: Int, rectHeight: Int) {
        gameControl.setCursorPosition(pixelX, pixelY, rectWidth, rectHeight)
        maybeSendGameControlData()
    }

    /** Feeds the hardware mouse buttons for Cursor mode (U-55). */
    fun setGameControlCursorButtons(leftDown: Boolean, rightDown: Boolean) {
        gameControl.setCursorButtons(leftDown, rightDown)
        maybeSendGameControlData()
    }

    /**
     * Sits the avatar on the ground (U-55): one AgentUpdate carrying
     * SIT_ON_GROUND. The simulator latches the state transition on receipt;
     * the bit rides exactly one AgentUpdate (a lost unreliable packet means
     * the sit did not happen — the shell retries). Standing is [standUp].
     */
    fun sitOnGround() {
        requireConnected()
        sendAgentUpdate(AgentControl.SIT_ON_GROUND)
    }

    /** Stands the avatar up (U-55): one AgentUpdate carrying STAND_UP — same one-pulse rule as [sitOnGround]. */
    fun standUp() {
        requireConnected()
        sendAgentUpdate(AgentControl.STAND_UP)
    }

    /** Asks to sit on a specific object (U-55, AgentRequestSit High 6). [offset] is the sit offset from the object's position. */
    fun requestSitOnObject(targetId: Uuid, offset: FloatArray? = null) {
        requireConnected()
        val o = offset ?: floatArrayOf(0f, 0f, 0f)
        circuit?.send(Messages.agentRequestSit(agentId, sessionId, targetId, o.getOrElse(0) { 0f }, o.getOrElse(1) { 0f }, o.getOrElse(2) { 0f }))
    }

    /**
     * Sends a GameControlData when one is due (U-55): only when connected,
     * only when the region gate ([gameControlEnabled]) is open — the gate
     * check happens BEFORE the engine's send poll, so while unsupported the
     * resend deadline is left untouched and the first frame after the feature
     * appears sends immediately (the viewer's doFrame rule).
     */
    private fun maybeSendGameControlData() {
        if (_state.value != ConnectionState.CONNECTED) return
        if (!_gameControlEnabled.value) return
        val state = gameControl.pollSend(clock()) ?: return
        val packet = gameControl.nextPacket()
        circuit?.send(Messages.gameControlData(agentId, sessionId, packet, state.mode.wire, state.axes, state.buttons, state.semanticAxes, state.semanticButtons))
    }

    /** Keep the camera at our avatar so the simulator streams the objects around us. */
    private fun sendAgentUpdate(extraFlags: Long = 0L) {
        val p = _region.value?.position
        // U-66 (D66.9): while the Director plays, the camera centre follows
        // the playback camera (the official viewer's AgentUpdate behaviour —
        // the sim streams objects around the view, so a far-flung keyframe
        // still streams); otherwise the avatar position, unchanged.
        val cam = if (directorMachine.isActive) _cameraState.value.position else null
        val x = cam?.x ?: p?.get(0) ?: 128f; val y = cam?.y ?: p?.get(1) ?: 128f; val z = cam?.z ?: p?.get(2) ?: 30f
        // U-56: the far value is the active mode's draw distance — the
        // sim streams against it, so a simplified short draw distance
        // must flow through here or the sim keeps sending the full set.
        circuit?.send(Messages.agentUpdate(agentId, sessionId, x, y, z, farMeters = drawDistanceMeters(), controlFlags = controlFlags or extraFlags, bodyYaw = bodyYaw))
    }

    /** The simulator tells us where our avatar is through ordinary object updates; follow it (not while seated on something). */
    private fun followOwnAvatar() {
        val me = scene.findByFullId(agentId)?.takeIf { it.parentId == 0L } ?: return
        val p = _region.value?.position
        val x = me.position.x; val y = me.position.y; val z = me.position.z
        if (p != null && kotlin.math.abs(p[0] - x) < 0.01f && kotlin.math.abs(p[1] - y) < 0.01f && kotlin.math.abs(p[2] - z) < 0.01f) return
        _region.update { it?.copy(position = floatArrayOf(x, y, z)) }
    }

    private suspend fun agentUpdateLoop() {
        while (currentCoroutineContext().isActive) {
            followOwnAvatar()
            sendAgentUpdate()
            // GameControlData resend backstop (U-55): the feed path sends on
            // change; the loop covers the engine's resend schedule while the
            // sticks are held still.
            maybeSendGameControlData()
            delay(if (controlFlags != 0L) 100 else 1_000)
        }
    }

    private suspend fun watchdog() {
        while (currentCoroutineContext().isActive) {
            delay(watchdogIntervalMs)
            // Expire stale typing indications (U-18) even while idle.
            conversationStore.sweepTyping(clock())
            val c = circuit ?: continue
            if (_state.value == ConnectionState.CONNECTED && clock() - c.lastReceivedAt > silenceTimeoutMs) {
                scheduleCircuitRecovery()
            }
        }
    }

    private fun requireConnected() = check(_state.value == ConnectionState.CONNECTED) { "Not connected to Second Life" }
    private fun nextId() = ids.getAndIncrement()
    private fun system(text: String) = addChat(ChatEntry(nextId(), ChatKind.SYSTEM, null, "System", text, 1, null, false, clock()))
    private fun addChat(e: ChatEntry) {
        _chat.update { (it + e).takeLast(1000) }
        // U-59 (D59.7): inbound chat/IM lines fire `on chat` / `on im`
        // macro callbacks. Outbound, SYSTEM, and history rows never
        // fire — a macro must not trigger itself.
        if (e.kind != ChatKind.SYSTEM && !e.outgoing && !e.history) {
            scope.launch { macros.fire(e, macroActions, _macroSettings.value, macroEnforcement) }
        }
    }
}
