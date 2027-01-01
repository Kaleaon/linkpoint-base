// Public KMP / Obj-C / C ABI compatibility facade: all domain logic lives in internal Session*Delegate classes.
@file:Suppress(
    "LargeClass",
    "LongParameterList",
    "MagicNumber",
    "MaxLineLength",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLineResult
import app.linkpoint.core.cmdline.CmdLineSettings
import app.linkpoint.core.filter.OmnifilterImportResult
import app.linkpoint.core.filter.OmnifilterSettings
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.input.GameControlButton
import app.linkpoint.core.input.GameControlMode
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.macro.MacroRunResult
import app.linkpoint.core.macro.MacroSettings
import app.linkpoint.core.macro.MacroSource
import app.linkpoint.core.mode.TextModeSettings
import app.linkpoint.core.mode.ViewerMode
import app.linkpoint.core.model.AvatarProfile
import app.linkpoint.core.model.BuyObjectResult
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.EstateCovenantInfo
import app.linkpoint.core.model.GroupChatInvite
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.ObjectPayPriceInfo
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.TaskInventoryItem
import app.linkpoint.core.model.TeleportPhase
import app.linkpoint.core.model.TeleportSessionState
import app.linkpoint.core.net.BasicNetworkMonitor
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.ErrorRecoveryManager
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.NetworkMonitor
import app.linkpoint.core.render.ComplexityProviders
import app.linkpoint.core.render.RenderDecision
import app.linkpoint.core.render.RenderInfoEntry
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.render.VisualMuteSettings
import app.linkpoint.core.render.avatarComplexity
import app.linkpoint.core.scene.AnimeshSettings
import app.linkpoint.core.scene.AoSet
import app.linkpoint.core.scene.AoState
import app.linkpoint.core.scene.AoStateConfig
import app.linkpoint.core.scene.AoToggle
import app.linkpoint.core.scene.JointPose
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.time.Clock

/**
 * A live Second Life session: one UDP circuit, the capability event queue, and the state the UI
 * shows. The UI observes the StateFlows and calls the suspend/plain functions; it never touches
 * packets.
 */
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
    internal val ctx =
        SessionContext(
            http = http,
            scope = scope,
            circuitFactory = circuitFactory,
            clock = clock,
            handshakeTimeoutMs = handshakeTimeoutMs,
            silenceTimeoutMs = silenceTimeoutMs,
            watchdogIntervalMs = watchdogIntervalMs,
            complexityDebounceMs = complexityDebounceMs,
            complexityMaxWaitMs = complexityMaxWaitMs,
            complexityDispatcher = complexityDispatcher,
            networkMonitor = networkMonitor,
            errorRecoveryManager = errorRecoveryManager,
        )

    private val connection = SessionConnectionDelegate(ctx)
    private val dispatch = SessionDispatchDelegate(ctx)
    private val social = SessionSocialDelegate(ctx)
    private val areaSearch = SessionAreaSearchDelegate(ctx)
    private val directorPoser = SessionDirectorPoserDelegate(ctx)
    private val group = SessionGroupDelegate(ctx)
    private val inventoryDelegate = SessionInventoryDelegate(ctx)
    private val economyRender = SessionEconomyRenderDelegate(ctx)
    private val automation = SessionAutomationDelegate(ctx)
    private val teleportCoordinator = TeleportCoordinator(ctx)

    init {
        ctx.connection = connection
        ctx.dispatch = dispatch
        ctx.social = social
        ctx.areaSearch = areaSearch
        ctx.directorPoser = directorPoser
        ctx.group = group
        ctx.inventoryDelegate = inventoryDelegate
        ctx.economyRender = economyRender
        ctx.automation = automation
        ctx.teleport = teleportCoordinator
    }

    val state get() = ctx.state
    val recoveryState get() = ctx.recoveryState
    val chat get() = ctx.chat
    val friends get() = ctx.friends
    val nearby get() = ctx.nearby

    val radarPresenceEvents get() = ctx.radarPresenceEvents
    val region get() = ctx.region
    val balance get() = ctx.balance
    val moneyTransactions get() = ctx.moneyTransactions
    val transactionHistory get() = ctx.transactionHistory
    val teleportSession get() = ctx.teleportSession
    val notices get() = ctx.notices
    val rawMessages get() = ctx.rawMessages
    val inventory get() = ctx.inventory
    val orphanedItems get() = ctx.orphanedItems
    val orphanedFolders get() = ctx.orphanedFolders
    val groups get() = ctx.groups
    val parcel get() = ctx.parcel
    val offers get() = ctx.offers
    val profileStore get() = ctx.profileStore
    val environment get() = ctx.environment
    val soundEvents get() = ctx.soundEvents
    val parcelMedia get() = ctx.parcelMedia
    val mediaPlayback get() = ctx.mediaPlayback
    val capabilities get() = ctx.capabilities
    val voice get() = ctx.voice
    val appearances get() = ctx.appearances
    val attachments get() = ctx.attachments
    val animesh get() = ctx.animesh
    val macros get() = ctx.macros
    val groupStore get() = ctx.groupStore
    val muteStore get() = ctx.muteStore
    val nameStore get() = ctx.nameStore
    val directoryStore get() = ctx.directoryStore
    val conversationStore get() = ctx.conversationStore
    val chatHistoryStore get() = ctx.chatHistoryStore
    val activeConversation get() = ctx.activeConversation
    val presenceStatus get() = ctx.presenceStatus
    val presenceAutoResponseConfig get() = ctx.presenceAutoResponseConfig
    val centralBake get() = ctx.centralBake
    val ownAppearance get() = ctx.ownAppearance

    /**
     * Force an avatar texture rebake for the current COF version: asks the
     * simulator to re-push our avatar textures (`avatartexturesrequest`)
     * and requests a forced server bake that bypasses the COF watermark
     * guards while preserving in-flight serialization.
     */
    suspend fun rebakeAvatarTextures(cofVersion: Int? = null): app.linkpoint.core.scene.BakeOutcome {
        val resolvedCof = cofVersion ?: maxOf(ownAppearance.cofVersion, appearances.selfCofVersion ?: -1)
        ownAppearance.sendAvatarTexturesRequest()
        return centralBake.requestBake(resolvedCof, force = true)
    }

    val animationAssets get() = ctx.animationAssets
    val materialFetcher get() = ctx.materialFetcher
    val meshFetcher get() = ctx.meshFetcher
    val gestureFetcher get() = ctx.gestureFetcher
    val activeGestureIds get() = ctx.activeGestureIds
    val activeGestureTriggers get() = ctx.activeGestureTriggers
    val materialWriter get() = ctx.materialWriter
    val materialUpdatesPending get() = ctx.materialUpdatesPending
    val materialFlushNeeded get() = ctx.materialFlushNeeded
    val unknownStreamingMethodsSeen get() = ctx.unknownStreamingMethodsSeen
    val animationPlayer get() = ctx.animationPlayer
    val animationOverride get() = ctx.animationOverride
    val poser get() = ctx.poser
    val photoSettings get() = ctx.photoSettings
    val gameControl get() = ctx.gameControl
    val gameControlEnabled get() = ctx.gameControlEnabled
    val gameControlActions get() = ctx.gameControlActions
    val viewerMode get() = ctx.viewerMode
    val loginFirstLogin get() = ctx.loginFirstLogin
    val renderSettings get() = ctx.renderSettings
    val renderExceptions get() = ctx.renderExceptions
    val avatarComplexity get() = ctx.avatarComplexity
    val controlAvatarComplexity get() = ctx.controlAvatarComplexity
    val animeshSettings get() = ctx.animeshSettings
    val macroSettings get() = ctx.macroSettings
    val textModeSettings get() = ctx.textModeSettings
    val cameraPresetSettings get() = ctx.cameraPresetSettings
    val voiceProcessingSettings get() = ctx.voiceProcessingSettings
    val languagePreference get() = ctx.languagePreference
    val omnifilterSettings get() = ctx.omnifilterSettings
    val cmdLineSettings get() = ctx.cmdLineSettings
    val filterLog get() = ctx.filterLog
    val cameraState get() = ctx.cameraState
    val directorTrack get() = ctx.directorTrack
    val directorState get() = ctx.directorState
    val reportedComplexity get() = ctx.reportedComplexity
    val renderInfoRegion get() = ctx.renderInfoRegion
    internal val complexityRecomputeCount: Long get() = ctx.complexityRecomputeCount
    var complexityProviders: ComplexityProviders
        get() = ctx.complexityProviders
        set(value) {
            ctx.complexityProviders = value
        }
    val scene get() = ctx.scene
    val propertiesStore get() = ctx.propertiesStore
    val objectProperties get() = ctx.objectProperties
    val taskInventories get() = ctx.taskInventories
    val derenderStore get() = ctx.derenderStore
    val assetBlacklist get() = ctx.assetBlacklist
    val particleScene get() = ctx.particleScene
    val grassScene get() = ctx.grassScene
    val heightmap get() = ctx.heightmap
    val selfId get() = ctx.selfId
    val selfName get() = ctx.selfName
    val currentCircuit get() = ctx.currentCircuit
    val totalUnreadCount get() = ctx.totalUnreadCount
    val bodyYawRadians get() = ctx.bodyYawRadians

    fun taskInventoryFor(taskId: Uuid): List<TaskInventoryItem>? = inventoryDelegate.taskInventoryFor(taskId)

    suspend fun connect(result: LoginResult) = connection.connect(result)

    fun startTeleportSession(destination: String): TeleportSessionState =
        teleportCoordinator.startTeleportSession(destination)

    fun updateTeleportProgress(
        phase: TeleportPhase,
        stepPercent: Int,
        statusText: String,
        regionName: String? = null,
    ) = teleportCoordinator.updateTeleportProgress(phase, stepPercent, statusText, regionName)

    fun failTeleportSession(reason: String) = teleportCoordinator.failTeleportSession(reason)

    fun completeTeleportSession(regionName: String? = null) = teleportCoordinator.completeTeleportSession(regionName)

    fun cancelTeleportSession() = teleportCoordinator.cancelTeleportSession()

    fun retryTeleport() = teleportCoordinator.retryTeleport()

    suspend fun retryRecovery(): Int = connection.retryRecovery()

    fun sendFriendRequest(
        toId: Uuid,
        message: String = "Would you like to be my friend?",
    ) = social.sendFriendRequest(toId, message)

    fun removeFriend(friendId: Uuid) = social.removeFriend(friendId)

    fun setFriendRights(
        friendId: Uuid,
        rights: Int,
    ) = social.setFriendRights(friendId, rights)

    fun nameOf(id: Uuid): String? = social.nameOf(id)

    suspend fun resolveNames(ids: Collection<Uuid>): Map<Uuid, app.linkpoint.core.names.AgentName> =
        social.resolveNames(ids)

    suspend fun searchPeople(
        text: String,
        queryStart: Int = 0,
    ): List<app.linkpoint.core.names.PeopleHit>? = social.searchPeople(text, queryStart)

    suspend fun searchPlaces(
        text: String,
        queryStart: Int = 0,
        category: Int = app.linkpoint.core.directory.ParcelCategory.ANY,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.DWELL_SORT or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.PlaceHit>? =
        social.searchPlaces(text, queryStart, category, flags)

    suspend fun searchEvents(
        text: String,
        queryStart: Int = 0,
        day: String = "u",
        category: Int = app.linkpoint.core.directory.EventCategory.ALL,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.DATE_EVENTS or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.EventHit>? =
        social.searchEvents(text, queryStart, day, category, flags)

    suspend fun searchGroups(
        text: String,
        queryStart: Int = 0,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.GROUPS or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.GroupHit>? =
        social.searchGroups(text, queryStart, flags)

    suspend fun searchClassifieds(
        text: String,
        queryStart: Int = 0,
        category: Int = app.linkpoint.core.directory.ClassifiedCategory.ANY,
        flags: Int = app.linkpoint.core.directory.ClassifiedQueryFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.ClassifiedHit>? =
        social.searchClassifieds(text, queryStart, category, flags)

    suspend fun searchLand(
        queryStart: Int = 0,
        searchType: Int = app.linkpoint.core.directory.LandSearchType.ALL,
        price: Int = 0,
        area: Int = 0,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.PRICES_SORT or
                app.linkpoint.core.names.DirFindFlags.SORT_ASC or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.LandHit>? =
        social.searchLand(queryStart, searchType, price, area, flags)

    suspend fun requestParcelInfo(parcelId: Uuid): app.linkpoint.core.directory.DirectoryParcelInfo? =
        social.requestParcelInfo(parcelId)

    suspend fun requestEventInfo(eventId: Long): app.linkpoint.core.directory.DirectoryEventInfo? =
        social.requestEventInfo(eventId)

    suspend fun requestObjectProperties(
        ids: Collection<Uuid>,
        requestFlags: Long = 0,
    ): Map<Uuid, app.linkpoint.core.scene.ObjectProperties> = areaSearch.requestObjectProperties(ids, requestFlags)

    suspend fun searchArea(query: app.linkpoint.core.scene.AreaQuery): List<app.linkpoint.core.scene.AreaHit> =
        areaSearch.searchArea(query)

    fun derender(fullId: Uuid) = areaSearch.derender(fullId)

    fun underender(fullId: Uuid) = areaSearch.underender(fullId)

    fun isDerendered(fullId: Uuid): Boolean = areaSearch.isDerendered(fullId)

    fun blacklistAsset(assetId: Uuid) = areaSearch.blacklistAsset(assetId)

    fun unblacklistAsset(assetId: Uuid) = areaSearch.unblacklistAsset(assetId)

    fun isBlacklisted(assetId: Uuid): Boolean = areaSearch.isBlacklisted(assetId)

    fun isHidden(obj: app.linkpoint.core.scene.SimObject): Boolean = areaSearch.isHidden(obj)

    fun loadAssetBlacklist(text: String) = areaSearch.loadAssetBlacklist(text)

    fun assetBlacklistText(): String = areaSearch.assetBlacklistText()

    fun blacklistedAssets(): List<Uuid> = areaSearch.blacklistedAssets()

    fun aoCurrentState(): AoState? = areaSearch.aoCurrentState()

    fun aoPlaying(): Set<Uuid> = areaSearch.aoPlaying()

    fun setAnimationOverrideEnabled(enabled: Boolean) = areaSearch.setAnimationOverrideEnabled(enabled)

    fun selectAoSet(set: AoSet?) = areaSearch.selectAoSet(set)

    fun updateAoState(
        state: AoState,
        config: AoStateConfig,
    ) = areaSearch.updateAoState(state, config)

    fun cycleAoStateNext() = areaSearch.cycleAoStateNext()

    fun cycleAoStatePrevious() = areaSearch.cycleAoStatePrevious()

    fun reassertAlwaysAnimations() = areaSearch.reassertAlwaysAnimations()

    fun sendOwnAnimations(toggles: List<AoToggle>) = areaSearch.sendOwnAnimations(toggles)

    fun updateTextModeSettings(settings: TextModeSettings) = areaSearch.updateTextModeSettings(settings)

    fun updateCameraPresetSettings(settings: app.linkpoint.core.scene.CameraPresetSettings) =
        areaSearch.updateCameraPresetSettings(settings)

    fun loadCameraPresetSettings(text: String?) = areaSearch.loadCameraPresetSettings(text)

    fun cameraPresetSettingsText(): String = areaSearch.cameraPresetSettingsText()

    fun updateVoiceProcessingSettings(settings: app.linkpoint.core.voice.VoiceProcessingSettings) =
        areaSearch.updateVoiceProcessingSettings(settings)

    fun loadVoiceProcessingSettings(text: String?) = areaSearch.loadVoiceProcessingSettings(text)

    fun voiceProcessingSettingsText(): String = areaSearch.voiceProcessingSettingsText()

    fun resolvedLanguage(): String = ctx.resolvedLanguage()

    fun updateLanguagePreference(preference: LanguagePreference) = areaSearch.updateLanguagePreference(preference)

    fun loadLanguagePreference(text: String?) = areaSearch.loadLanguagePreference(text)

    fun languagePreferenceText(): String = areaSearch.languagePreferenceText()

    fun markLanguageCachePurged() = areaSearch.markLanguageCachePurged()

    suspend fun updateAgentLanguage(): Boolean = areaSearch.updateAgentLanguage()

    fun moderationContext(): app.linkpoint.core.voice.VoiceModeration.Context? = areaSearch.moderationContext()

    fun trustRankFor(
        agentId: Uuid,
        ageDays: Long?,
        avatarGroupIds: List<Uuid> = emptyList(),
    ): app.linkpoint.core.voice.TrustRank = areaSearch.trustRankFor(agentId, ageDays, avatarGroupIds)

    fun applyCameraPreset(name: String): Boolean = areaSearch.applyCameraPreset(name)

    fun saveCameraPreset(preset: app.linkpoint.core.scene.CameraPreset): Boolean = areaSearch.saveCameraPreset(preset)

    fun deleteCameraPreset(name: String): Boolean = areaSearch.deleteCameraPreset(name)

    fun resetCameraPresets() = areaSearch.resetCameraPresets()

    fun updateCameraState(state: app.linkpoint.core.scene.CameraState) = areaSearch.updateCameraState(state)

    fun leapCameraReply(): Map<String, Any?> = areaSearch.leapCameraReply()

    fun dispatchLeapCamera(
        api: String,
        op: String,
    ): Map<String, Any?>? = areaSearch.dispatchLeapCamera(api, op)

    fun setDirectorTrack(track: app.linkpoint.core.scene.DirectorTrack): Boolean = directorPoser.setDirectorTrack(track)

    fun captureDirectorKeyframe(
        timeSeconds: Double,
        durationSeconds: Double = app.linkpoint.core.scene.DirectorKeyframe.DEFAULT_SEGMENT_SECONDS,
    ): Boolean = directorPoser.captureDirectorKeyframe(timeSeconds, durationSeconds)

    fun playDirectorTrack(
        loop: Boolean = false,
        startDelayMs: Long = app.linkpoint.core.scene.DirectorPlaybackMachine.DEFAULT_START_DELAY_MS,
    ): Boolean = directorPoser.playDirectorTrack(loop, startDelayMs)

    fun stopDirectorPlayback() = directorPoser.stopDirectorPlayback()

    fun scrubDirectorTo(timeSeconds: Double): Boolean = directorPoser.scrubDirectorTo(timeSeconds)

    fun resumeDirectorPlayback(): Boolean = directorPoser.resumeDirectorPlayback()

    fun setDirectorLiveLock(target: app.linkpoint.core.scene.DirectorLockTarget?): Boolean =
        directorPoser.setDirectorLiveLock(target)

    fun directorFrameIndexAt(
        nowMs: Long,
        fps: Int,
    ): Long = directorPoser.directorFrameIndexAt(nowMs, fps)

    fun touchObject(
        localId: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) = areaSearch.touchObject(localId, surface)

    fun grabObject(
        localId: Long,
        grabOffset: FloatArray? = null,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) = areaSearch.grabObject(localId, grabOffset, surface)

    fun moveGrabbedObject(
        objectId: Uuid,
        grabOffsetInitial: FloatArray,
        grabPosition: FloatArray,
        timeSinceLastMs: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) = areaSearch.moveGrabbedObject(objectId, grabOffsetInitial, grabPosition, timeSinceLastMs, surface)

    fun releaseGrab(
        localId: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) = areaSearch.releaseGrab(localId, surface)

    fun landmarksFolderId(): Uuid? = areaSearch.landmarksFolderId()

    fun createLandmark(
        name: String,
        description: String = "",
    ): Boolean = areaSearch.createLandmark(name, description)

    fun landmarks(): List<InventoryItem> = areaSearch.landmarks()

    fun teleportToLandmark(landmarkId: Uuid) = teleportCoordinator.teleportToLandmark(landmarkId)

    fun startAnimation(animId: Uuid) = areaSearch.startAnimation(animId)

    fun stopAnimation(animId: Uuid) = areaSearch.stopAnimation(animId)

    fun stopAllAnimations() = areaSearch.stopAllAnimations()

    fun playGesture(itemId: Uuid): Boolean = areaSearch.playGesture(itemId)

    fun playGestureAsset(assetId: Uuid): Boolean = areaSearch.playGestureAsset(assetId)

    fun setGestureActive(
        itemId: Uuid,
        active: Boolean,
    ): Boolean = areaSearch.setGestureActive(itemId, active)

    fun refreshActiveGestureTriggers() = areaSearch.refreshActiveGestureTriggers()

    fun sendSoundTrigger(
        soundId: Uuid,
        gain: Float = 1f,
        position: FloatArray? = null,
        objectId: Uuid? = null,
        parentId: Uuid = Uuid.ZERO,
    ): Boolean = areaSearch.sendSoundTrigger(soundId, gain, position, objectId, parentId)

    fun posedPose(
        subjectId: Uuid,
        now: Double = inventoryDelegate.animationNow(),
    ): Map<String, JointPose> = directorPoser.posedPose(subjectId, now)

    fun startPosing(subjectId: Uuid = ctx.agentId) = directorPoser.startPosing(subjectId)

    fun stopPosing(subjectId: Uuid = ctx.agentId) = directorPoser.stopPosing(subjectId)

    fun isPosing(subjectId: Uuid = ctx.agentId): Boolean = directorPoser.isPosing(subjectId)

    fun setPoserJointRotation(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Quat,
        zeroBase: Boolean = false,
    ): Boolean = directorPoser.setPoserJointRotation(subjectId, jointName, delta, zeroBase)

    fun setPoserJointPosition(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Vec3?,
    ): Boolean = directorPoser.setPoserJointPosition(subjectId, jointName, delta)

    fun setPoserJointScale(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Vec3?,
    ): Boolean = directorPoser.setPoserJointScale(subjectId, jointName, delta)

    fun clearPoserJoint(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
    ): Boolean = directorPoser.clearPoserJoint(subjectId, jointName)

    fun clearPoserJoints(subjectId: Uuid = ctx.agentId) = directorPoser.clearPoserJoints(subjectId)

    fun mirrorPoserJointTo(
        subjectId: Uuid = ctx.agentId,
        fromJoint: String,
        toJoint: String,
    ): Boolean = directorPoser.mirrorPoserJointTo(subjectId, fromJoint, toJoint)

    fun clonePoserJointTo(
        subjectId: Uuid = ctx.agentId,
        fromJoint: String,
        toJoint: String,
    ): Boolean = directorPoser.clonePoserJointTo(subjectId, fromJoint, toJoint)

    fun swapPoserJoints(
        subjectId: Uuid = ctx.agentId,
        aJoint: String,
        bJoint: String,
    ): Boolean = directorPoser.swapPoserJoints(subjectId, aJoint, bJoint)

    fun undoPoserChange(subjectId: Uuid = ctx.agentId): Boolean = directorPoser.undoPoserChange(subjectId)

    fun redoPoserChange(subjectId: Uuid = ctx.agentId): Boolean = directorPoser.redoPoserChange(subjectId)

    fun poserToRest(subjectId: Uuid = ctx.agentId) = directorPoser.poserToRest(subjectId)

    fun capturePoseMotionStates(subjectId: Uuid = ctx.agentId) = directorPoser.capturePoseMotionStates(subjectId)

    fun poseMotionStates(subjectId: Uuid = ctx.agentId) = directorPoser.poseMotionStates(subjectId)

    fun savePose(subjectId: Uuid = ctx.agentId): String = directorPoser.savePose(subjectId)

    fun loadPose(
        subjectId: Uuid = ctx.agentId,
        xml: String,
    ): Boolean = directorPoser.loadPose(subjectId, xml)

    fun startPoseAnimations(subjectId: Uuid = ctx.agentId) = directorPoser.startPoseAnimations(subjectId)

    fun setLegacyPoseAnimation(id: Uuid?) = directorPoser.setLegacyPoseAnimation(id)

    fun legacyPoseAnimation(): Uuid? = directorPoser.legacyPoseAnimation()

    fun savePoserPreset(
        name: String,
        subjectId: Uuid = ctx.agentId,
    ) = directorPoser.savePoserPreset(name, subjectId)

    fun loadPoserPreset(
        name: String,
        subjectId: Uuid = ctx.agentId,
    ): Boolean = directorPoser.loadPoserPreset(name, subjectId)

    fun deletePoserPreset(name: String): Boolean = directorPoser.deletePoserPreset(name)

    fun poserPresets(): Set<String> = directorPoser.poserPresets()

    fun setPhotoSettings(settings: PhotoSettings) = directorPoser.setPhotoSettings(settings)

    fun updatePhotoSettings(transform: (PhotoSettings) -> PhotoSettings) = directorPoser.updatePhotoSettings(transform)

    suspend fun findUuidByName(fullName: String): Uuid? = directorPoser.findUuidByName(fullName)

    suspend fun sendFriendRequestByName(
        fullName: String,
        message: String = "Would you like to be my friend?",
    ): Boolean = social.sendFriendRequestByName(fullName, message)

    fun offerTeleport(
        toId: Uuid,
        message: String = "Join me",
    ) = social.offerTeleport(toId, message)

    fun requestTeleport(
        toId: Uuid,
        message: String = "Please teleport me",
    ) = social.requestTeleport(toId, message)

    fun sendChat(
        text: String,
        chatType: Int = 1,
        channel: Int = 0,
    ) = social.sendChat(text, chatType, channel)

    fun sendInstantMessage(
        toId: Uuid,
        text: String,
    ) = social.sendInstantMessage(toId, text)

    fun requestChatHistory(residentId: Uuid) = social.requestChatHistory(residentId)

    fun chatHistoryEntries(
        residentId: Uuid,
        limit: Int = 200,
    ): List<ChatEntry> = social.chatHistoryEntries(residentId, limit)

    fun unreadCount(conversationKey: Uuid): Int = social.unreadCount(conversationKey)

    fun setActiveConversation(key: Uuid?) = social.setActiveConversation(key)

    fun markConversationRead(key: Uuid) = social.markConversationRead(key)

    fun sendTyping(
        toId: Uuid,
        typing: Boolean,
    ) = social.sendTyping(toId, typing)

    fun sendSessionTyping(
        sessionKey: Uuid,
        typing: Boolean,
    ) = social.sendSessionTyping(sessionKey, typing)

    fun resolveFaceMaterial(
        localId: Long,
        face: Int,
    ): app.linkpoint.core.scene.ResolvedPbr = inventoryDelegate.resolveFaceMaterial(localId, face)

    fun requestFaceMaterial(
        localId: Long,
        face: Int,
    ) = inventoryDelegate.requestFaceMaterial(localId, face)

    fun queueFaceMaterialModify(
        objectId: Uuid,
        side: Int,
        material: app.linkpoint.core.scene.GltfMaterial,
    ): Boolean = inventoryDelegate.queueFaceMaterialModify(objectId, side, material)

    fun queueFaceMaterialClear(
        objectId: Uuid,
        side: Int,
    ): Boolean = inventoryDelegate.queueFaceMaterialClear(objectId, side)

    fun queueFaceMaterialApply(
        objectId: Uuid,
        side: Int,
        assetId: Uuid,
    ): Boolean = inventoryDelegate.queueFaceMaterialApply(objectId, side, assetId)

    suspend fun flushMaterialUpdates(): Boolean = inventoryDelegate.flushMaterialUpdates()

    fun rezAttachment(item: Messages.RezAttachment) = inventoryDelegate.rezAttachment(item)

    fun rezAttachments(
        items: List<Messages.RezAttachment>,
        firstDetachAll: Boolean = false,
    ) = inventoryDelegate.rezAttachments(items, firstDetachAll)

    fun detachAttachment(itemId: Uuid) = inventoryDelegate.detachAttachment(itemId)

    fun attachObject(
        localId: Long,
        point: Int,
        rotation: app.linkpoint.core.scene.Quat = app.linkpoint.core.scene.Quat.IDENTITY,
    ) = inventoryDelegate.attachObject(localId, point, rotation)

    fun detachObject(localId: Long) = inventoryDelegate.detachObject(localId)

    fun dropObject(localId: Long) = inventoryDelegate.dropObject(localId)

    fun createNewOutfitAttachments(
        newFolderId: Uuid,
        items: List<Pair<Uuid, Uuid>>,
    ) = inventoryDelegate.createNewOutfitAttachments(newFolderId, items)

    fun requestAttachmentRig(localId: Long): Boolean = inventoryDelegate.requestAttachmentRig(localId)

    fun avatarSpatialExtents(
        agentId: Uuid,
        now: Double = inventoryDelegate.animationNow(),
        staticAttachmentBoxes: List<app.linkpoint.core.scene.Aabb> = emptyList(),
    ): app.linkpoint.core.scene.Aabb = inventoryDelegate.avatarSpatialExtents(agentId, now, staticAttachmentBoxes)

    fun riggedAttachmentBounds(
        agentId: Uuid,
        point: app.linkpoint.core.scene.AttachmentPoint,
        now: Double = inventoryDelegate.animationNow(),
    ): app.linkpoint.core.scene.Aabb? = inventoryDelegate.riggedAttachmentBounds(agentId, point, now)

    fun openGroupChat(groupId: Uuid) = group.openGroupChat(groupId)

    fun sendGroupChat(
        groupId: Uuid,
        text: String,
    ) = group.sendGroupChat(groupId, text)

    fun leaveGroupChat(groupId: Uuid) = group.leaveGroupChat(groupId)

    fun acceptGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) = group.acceptGroupChatInvite(invite)

    fun dismissGroupChatInvite(invite: app.linkpoint.core.model.GroupChatInvite) = group.dismissGroupChatInvite(invite)

    fun requestGroupNotices(groupId: Uuid) = group.requestGroupNotices(groupId)

    fun requestGroupNotice(noticeId: Uuid) = group.requestGroupNotice(noticeId)

    fun sendGroupNotice(
        groupId: Uuid,
        subject: String,
        body: String,
        attachmentItemId: Uuid? = null,
    ) = group.sendGroupNotice(groupId, subject, body, attachmentItemId)

    fun requestGroupProfile(groupId: Uuid) = group.requestGroupProfile(groupId)

    suspend fun requestGroupProfileAsync(
        groupId: Uuid,
        timeoutMs: Long = 8_000L,
    ): GroupProfile? = group.requestGroupProfileAsync(groupId, timeoutMs)

    fun requestGroupRoles(groupId: Uuid) = group.requestGroupRoles(groupId)

    fun requestGroupTitles(groupId: Uuid) = group.requestGroupTitles(groupId)

    suspend fun requestGroupMembers(groupId: Uuid) = group.requestGroupMembers(groupId)

    fun createGroup(
        name: String,
        charter: String = "",
        showInList: Boolean = true,
        insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0,
        openEnrollment: Boolean = false,
        allowPublish: Boolean = false,
        maturePublish: Boolean = false,
    ) = group.createGroup(
        name,
        charter,
        showInList,
        insigniaId,
        membershipFee,
        openEnrollment,
        allowPublish,
        maturePublish,
    )

    fun joinGroup(groupId: Uuid) = group.joinGroup(groupId)

    suspend fun joinGroupAsync(
        groupId: Uuid,
        timeoutMs: Long = 8_000L,
    ): Boolean? = group.joinGroupAsync(groupId, timeoutMs)

    fun leaveGroup(groupId: Uuid) = group.leaveGroup(groupId)

    fun inviteToGroup(
        groupId: Uuid,
        inviteeId: Uuid,
        roleId: Uuid = Uuid.ZERO,
    ) = group.inviteToGroup(groupId, inviteeId, roleId)

    fun ejectGroupMember(
        groupId: Uuid,
        memberId: Uuid,
    ) = group.ejectGroupMember(groupId, memberId)

    fun updateGroupInfo(
        groupId: Uuid,
        charter: String,
        showInList: Boolean,
        insigniaId: Uuid = Uuid.ZERO,
        membershipFee: Int = 0,
        openEnrollment: Boolean = false,
        allowPublish: Boolean = false,
        maturePublish: Boolean = false,
    ) = group.updateGroupInfo(
        groupId,
        charter,
        showInList,
        insigniaId,
        membershipFee,
        openEnrollment,
        allowPublish,
        maturePublish,
    )

    fun setGroupRoleMembership(
        groupId: Uuid,
        roleId: Uuid,
        memberId: Uuid,
        add: Boolean,
    ) = group.setGroupRoleMembership(groupId, roleId, memberId, add)

    fun activateGroup(groupId: Uuid) = group.activateGroup(groupId)

    fun setGroupTitleRole(
        groupId: Uuid,
        roleId: Uuid,
    ) = group.setGroupTitleRole(groupId, roleId)

    fun setGroupAcceptNotices(
        groupId: Uuid,
        acceptNotices: Boolean,
        listInProfile: Boolean,
    ) = group.setGroupAcceptNotices(groupId, acceptNotices, listInProfile)

    fun requestMuteList() = social.requestMuteList()

    fun addMute(
        type: app.linkpoint.core.mute.MuteType,
        id: Uuid,
        name: String,
        flags: Int = app.linkpoint.core.mute.MuteFlags.ALL,
    ) = social.addMute(type, id, name, flags)

    fun setMuteFlags(
        id: Uuid,
        name: String,
        flags: Int,
    ) = social.setMuteFlags(id, name, flags)

    fun removeMute(
        id: Uuid,
        name: String,
    ) = social.removeMute(id, name)

    suspend fun fetchInventoryFolder(folderId: Uuid) = inventoryDelegate.fetchInventoryFolder(folderId)

    suspend fun fetchLostItems(): Int = inventoryDelegate.fetchLostItems()

    fun requestTaskInventory(localId: Long): Boolean = inventoryDelegate.requestTaskInventory(localId)

    fun copyTaskInventoryToFolder(
        localId: Long,
        itemId: Uuid,
        folderId: Uuid,
    ): Boolean = inventoryDelegate.copyTaskInventoryToFolder(localId, itemId, folderId)

    fun deleteObject(
        localId: Long,
        force: Boolean = false,
    ): Boolean = inventoryDelegate.deleteObject(localId, force)

    suspend fun saveNotecardText(
        itemId: Uuid,
        bodyText: String,
    ): Uuid = inventoryDelegate.saveNotecardText(itemId, bodyText)

    suspend fun createNotecardAsync(
        folderId: Uuid,
        name: String,
        bodyText: String,
        description: String = "",
    ): InventoryItem = inventoryDelegate.createNotecardAsync(folderId, name, bodyText, description)

    suspend fun saveGesture(
        itemId: Uuid,
        gesture: app.linkpoint.core.scene.Gesture,
    ): Uuid = inventoryDelegate.saveGesture(itemId, gesture)

    suspend fun saveGestureData(
        itemId: Uuid,
        encoded: ByteArray,
    ): Uuid = inventoryDelegate.saveGestureData(itemId, encoded)

    suspend fun createGestureAsync(
        folderId: Uuid,
        name: String,
        gesture: app.linkpoint.core.scene.Gesture =
            app.linkpoint.core.scene
                .Gesture(0, 0L, "", "", emptyList()),
        description: String = "",
    ): InventoryItem = inventoryDelegate.createGestureAsync(folderId, name, gesture, description)

    fun giveInventoryItem(
        itemId: Uuid,
        recipientId: Uuid,
    ): Boolean = inventoryDelegate.giveInventoryItem(itemId, recipientId)

    suspend fun createInventoryFolder(
        parentId: Uuid,
        name: String,
        typeDefault: Int = -1,
    ): Uuid = inventoryDelegate.createInventoryFolder(parentId, name, typeDefault)

    suspend fun deleteInventoryItem(itemId: Uuid) = inventoryDelegate.deleteInventoryItem(itemId)

    suspend fun deleteInventoryFolder(folderId: Uuid) = inventoryDelegate.deleteInventoryFolder(folderId)

    suspend fun purgeInventoryFolder(folderId: Uuid) = inventoryDelegate.purgeInventoryFolder(folderId)

    suspend fun renameInventoryItem(
        itemId: Uuid,
        newName: String,
    ) = inventoryDelegate.renameInventoryItem(itemId, newName)

    suspend fun renameInventoryFolder(
        folderId: Uuid,
        newName: String,
    ) = inventoryDelegate.renameInventoryFolder(folderId, newName)

    suspend fun updateInventoryItem(
        itemId: Uuid,
        name: String? = null,
        description: String? = null,
    ) = inventoryDelegate.updateInventoryItem(itemId, name, description)

    suspend fun updateInventoryFolder(
        folderId: Uuid,
        name: String? = null,
        typeDefault: Int? = null,
    ) = inventoryDelegate.updateInventoryFolder(folderId, name, typeDefault)

    fun moveInventoryItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) = inventoryDelegate.moveInventoryItem(itemId, targetFolderId, newName)

    fun moveInventoryFolder(
        folderId: Uuid,
        targetParentId: Uuid,
    ) = inventoryDelegate.moveInventoryFolder(folderId, targetParentId)

    suspend fun createInventoryLink(
        destFolderId: Uuid,
        targetId: Uuid,
        isFolderTarget: Boolean,
        targetInvType: Int = -1,
        name: String,
        description: String = "",
    ): Uuid? =
        inventoryDelegate.createInventoryLink(destFolderId, targetId, isFolderTarget, targetInvType, name, description)

    suspend fun copyInventoryItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) = inventoryDelegate.copyInventoryItem(itemId, targetFolderId, newName)

    fun createInventoryItem(
        folderId: Uuid,
        name: String,
        description: String,
        assetType: Int,
        invType: Int,
        nextOwnerMask: Int = 0x7FFFFFFF,
        wearableType: Int = 0,
    ): Uuid =
        inventoryDelegate.createInventoryItem(
            folderId,
            name,
            description,
            assetType,
            invType,
            nextOwnerMask,
            wearableType,
        )

    suspend fun requestProfile(avatarId: Uuid): AvatarProfile? = social.requestProfile(avatarId)

    suspend fun requestInterests(avatarId: Uuid): app.linkpoint.core.profile.AvatarInterests? =
        social.requestInterests(avatarId)

    suspend fun requestPicks(avatarId: Uuid): List<app.linkpoint.core.profile.ProfilePick>? =
        social.requestPicks(avatarId)

    suspend fun requestPickDetail(
        creatorId: Uuid,
        pickId: Uuid,
    ): app.linkpoint.core.profile.ProfilePickDetail? = social.requestPickDetail(creatorId, pickId)

    suspend fun requestClassifieds(avatarId: Uuid): List<app.linkpoint.core.profile.ClassifiedSummary>? =
        social.requestClassifieds(avatarId)

    suspend fun requestClassifiedDetail(classifiedId: Uuid): app.linkpoint.core.profile.ClassifiedDetail? =
        social.requestClassifiedDetail(classifiedId)

    suspend fun requestNotes(avatarId: Uuid): String? = social.requestNotes(avatarId)

    fun updateNotes(
        avatarId: Uuid,
        notes: String,
    ) = social.updateNotes(avatarId, notes)

    fun acceptOffer(offer: PendingOffer) = social.acceptOffer(offer)

    fun declineOffer(offer: PendingOffer) = social.declineOffer(offer)

    fun respondToScriptDialog(
        offer: PendingOffer.ScriptDialog,
        buttonIndex: Int,
    ) = social.respondToScriptDialog(offer, buttonIndex)

    fun respondToGroupNoticeAttachment(
        notice: GroupNotice,
        accept: Boolean,
    ) = social.respondToGroupNoticeAttachment(notice, accept)

    fun refreshBalance() = economyRender.refreshBalance()

    /** Returns the most recently received PayPriceReply for [objectId], if cached. */
    fun cachedObjectPayPrice(objectId: Uuid): ObjectPayPriceInfo? = economyRender.cachedObjectPayPrice(objectId)

    /** Fires a non-blocking RequestPayPrice (Low 161) to populate [cachedObjectPayPrice]. */
    fun requestObjectPayPriceAsync(objectId: Uuid): Boolean = economyRender.requestObjectPayPriceAsync(objectId)

    /** Sends RequestPayPrice (Low 161) and awaits PayPriceReply (Low 162) up to [timeoutMs]. */
    suspend fun requestObjectPayPrice(
        objectId: Uuid,
        timeoutMs: Long = 5_000L,
    ): ObjectPayPriceInfo? = economyRender.requestObjectPayPrice(objectId, timeoutMs)

    /** Sends a single-shot ObjectBuy (Low 102) purchase request and refreshes L$ balance. */
    suspend fun buyObjectAsync(
        localId: Long,
        saleType: Int,
        salePrice: Int,
        categoryId: Uuid? = null,
    ): BuyObjectResult = economyRender.buyObjectAsync(localId, saleType, salePrice, categoryId)

    fun payResident(
        residentId: Uuid,
        amount: Int,
        description: String = "",
    ) = economyRender.payResident(residentId, amount, description)

    fun payGroup(
        groupId: Uuid,
        amount: Int,
        description: String = "",
    ) = economyRender.payGroup(groupId, amount, description)

    fun payObject(
        objectId: Uuid,
        amount: Int,
        objectName: String,
    ) = economyRender.payObject(objectId, amount, objectName)

    fun transferMoney(
        destId: Uuid,
        amount: Int,
        transactionType: Int,
        flags: Int,
        description: String,
    ) = economyRender.transferMoney(destId, amount, transactionType, flags, description)

    /**
     * Send `ParcelBuy` (Low 213) for [localId] for personal or group ownership.
     * Exported Objective-C selector:
     * `buyParcelLocalId:forGroup:groupId:removeContribution:parcelArea:parcelPrice:`.
     */
    fun buyParcel(
        localId: Int,
        forGroup: Boolean,
        groupId: Uuid?,
        removeContribution: Boolean,
        parcelArea: Int,
        parcelPrice: Int,
    ): Boolean =
        economyRender.buyParcel(
            localId = localId,
            forGroup = forGroup,
            groupId = groupId,
            removeContribution = removeContribution,
            parcelArea = parcelArea,
            parcelPrice = parcelPrice,
        )

    /**
     * Validate local L$ balance and pass eligibility and send `ParcelBuyPass` (Low 206) for [localId].
     * Exported Objective-C selector: `buyParcelPassLocalId:`.
     */
    fun buyParcelPass(localId: Int): Boolean = economyRender.buyParcelPass(localId)

    /**
     * Send `ParcelDeedToGroup` (Low 207) to deed [localId] to [groupId].
     * Exported Objective-C selector: `deedParcelToGroupLocalId:groupId:contributeWithDeed:`.
     */
    fun deedParcelToGroup(
        localId: Int,
        groupId: Uuid,
        contributeWithDeed: Boolean,
    ): Boolean = economyRender.deedParcelToGroup(localId, groupId, contributeWithDeed)

    /**
     * Send `ParcelRelease` (Low 212) to abandon [localId] back to the estate.
     * Exported Objective-C selector: `abandonParcelLocalId:`.
     */
    fun abandonParcel(localId: Int): Boolean = economyRender.abandonParcel(localId)

    /**
     * Request the active region's estate covenant via `EstateCovenantRequest` (Low 203)
     * and await `EstateCovenantReply` (Low 204) up to [timeoutMs].
     * Exported Objective-C selector: `requestEstateCovenantTimeoutMs:completionHandler:`.
     */
    suspend fun requestEstateCovenant(timeoutMs: Long = 8_000L): EstateCovenantInfo? =
        economyRender.requestEstateCovenant(timeoutMs)

    /** Resolve the active grid's LindeX / Buy L$ web portal URL. */
    fun buyCurrencyUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? = economyRender.buyCurrencyUrl(gridLoginUrl, gridKey, configuredUrl)

    /** Resolve the active grid's web transaction history URL. */
    fun transactionHistoryUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? = economyRender.transactionHistoryUrl(gridLoginUrl, gridKey, configuredUrl)

    suspend fun teleport(
        regionName: String,
        x: Float = 128f,
        y: Float = 128f,
        z: Float = 30f,
    ) = teleportCoordinator.teleport(regionName, x, y, z)

    fun teleportHome() = teleportCoordinator.teleportHome()

    suspend fun logout() = connection.logout()

    fun setMovement(
        forward: Int,
        strafe: Int,
        up: Int = 0,
        yaw: Float = ctx.bodyYaw,
        fly: Boolean = false,
        fast: Boolean = true,
    ) = connection.setMovement(forward, strafe, up, yaw, fly, fast)

    fun feedGameControlInput(
        axes: List<Float>,
        buttons: Set<GameControlButton>,
    ) = connection.feedGameControlInput(axes, buttons)

    fun setGameControlMode(mode: GameControlMode) = connection.setGameControlMode(mode)

    fun setViewerMode(mode: ViewerMode) = connection.setViewerMode(mode)

    fun loadViewerMode(text: String?) = connection.loadViewerMode(text)

    fun viewerModeText(): String = connection.viewerModeText()

    fun setRenderSettings(settings: RenderSettings) = economyRender.setRenderSettings(settings)

    fun setAvatarRenderSetting(
        id: Uuid,
        setting: VisualMuteSettings,
    ) = economyRender.setAvatarRenderSetting(id, setting)

    fun clearAvatarRenderSetting(id: Uuid) = economyRender.clearAvatarRenderSetting(id)

    fun loadRenderExceptions(text: String?) = economyRender.loadRenderExceptions(text)

    fun renderExceptionsText(): String = economyRender.renderExceptionsText()

    fun setAvatarRenderTime(
        id: Uuid,
        ms: Float?,
    ) = economyRender.setAvatarRenderTime(id, ms)

    fun complexityFor(id: Uuid): Long? = economyRender.complexityFor(id)

    fun controlAvatarComplexityFor(id: Uuid): Long? = economyRender.controlAvatarComplexityFor(id)

    fun reportedComplexityFor(id: Uuid): Int? = economyRender.reportedComplexityFor(id)

    fun recomputeAvatarComplexity() = economyRender.recomputeAvatarComplexity()

    fun renderDecisionFor(
        id: Uuid,
        visibilityRank: Int,
    ): RenderDecision = economyRender.renderDecisionFor(id, visibilityRank)

    fun renderInfoEntries(): List<RenderInfoEntry> = economyRender.renderInfoEntries()

    fun setAnimeshSettings(settings: AnimeshSettings) = economyRender.setAnimeshSettings(settings)

    fun animeshPose(
        rootId: Uuid,
        now: Double = inventoryDelegate.animationNow(),
    ): Map<String, JointPose> = economyRender.animeshPose(rootId, now)

    fun animeshBounds(
        rootId: Uuid,
        now: Double = inventoryDelegate.animationNow(),
    ): app.linkpoint.core.scene.Aabb? = economyRender.animeshBounds(rootId, now)

    fun requestAnimeshRig(localId: Long): Boolean = economyRender.requestAnimeshRig(localId)

    fun updateMacroSettings(settings: MacroSettings) = automation.updateMacroSettings(settings)

    fun setMacroEnforcement(enforcement: MacroEnforcement) = automation.setMacroEnforcement(enforcement)

    suspend fun runMacro(
        text: String,
        source: MacroSource = MacroSource.CONSOLE,
    ): MacroRunResult = automation.runMacro(text, source)

    suspend fun runMacroCommand(
        line: String,
        source: MacroSource,
    ): MacroRunResult = automation.runMacroCommand(line, source)

    fun updateOmnifilterSettings(settings: OmnifilterSettings) = automation.updateOmnifilterSettings(settings)

    fun loadOmnifilterSettings(text: String?) = automation.loadOmnifilterSettings(text)

    fun omnifilterSettingsText(): String = automation.omnifilterSettingsText()

    fun importOmnifilterRuleSet(
        name: String,
        body: String,
    ): OmnifilterImportResult = automation.importOmnifilterRuleSet(name, body)

    fun exportOmnifilterRuleSet(name: String): String? = automation.exportOmnifilterRuleSet(name)

    fun clearFilterLog() = automation.clearFilterLog()

    fun updateCmdLineSettings(settings: CmdLineSettings) = automation.updateCmdLineSettings(settings)

    fun loadCmdLineSettings(text: String?) = automation.loadCmdLineSettings(text)

    fun cmdLineSettingsText(): String = automation.cmdLineSettingsText()

    fun drawDistanceMeters(): Float = automation.drawDistanceMeters()

    fun setDrawDistance(meters: Float): Float = automation.setDrawDistance(meters)

    fun bandwidthKbps(): Int = automation.bandwidthKbps()

    fun setBandwidthKbps(kbps: Int): Int = automation.setBandwidthKbps(kbps)

    fun clearChat() = automation.clearChat()

    suspend fun sendChatLine(
        text: String,
        chatType: Int = 1,
        channel: Int = 0,
    ): Boolean = automation.sendChatLine(text, chatType, channel)

    suspend fun runChatCommand(line: String): CmdLineResult = automation.runChatCommand(line)

    fun setGameControlCursorPosition(
        pixelX: Int,
        pixelY: Int,
        rectWidth: Int,
        rectHeight: Int,
    ) = connection.setGameControlCursorPosition(pixelX, pixelY, rectWidth, rectHeight)

    fun setGameControlCursorButtons(
        leftDown: Boolean,
        rightDown: Boolean,
    ) = connection.setGameControlCursorButtons(leftDown, rightDown)

    fun sitOnGround() = connection.sitOnGround()

    fun standUp() = connection.standUp()

    fun requestSitOnObject(
        targetId: Uuid,
        offset: FloatArray? = null,
    ) = connection.requestSitOnObject(targetId, offset)

    fun setPresenceStatus(status: app.linkpoint.core.im.PresenceStatus) = connection.setPresenceStatus(status)

    fun updatePresenceAutoResponseConfig(config: app.linkpoint.core.im.PresenceAutoResponseConfig) =
        connection.updatePresenceAutoResponseConfig(config)

    fun sendBusyAutoResponse(
        toId: Uuid,
        text: String,
    ) = social.sendBusyAutoResponse(toId, text)
}
