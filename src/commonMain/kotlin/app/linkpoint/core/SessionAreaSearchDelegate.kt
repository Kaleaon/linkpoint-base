@file:Suppress(
    "ktlint:standard:max-line-length",
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "MaxLineLength",
    "NestedBlockDepth",
    "ReturnCount",
    "SwallowedException",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.base.systemLanguage
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.i18n.LanguageResolver
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.inventory.InventoryOrphans
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.mode.TextModeSettings
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.scene.AoSet
import app.linkpoint.core.scene.AoSignaled
import app.linkpoint.core.scene.AoState
import app.linkpoint.core.scene.AoStateConfig
import app.linkpoint.core.scene.AoToggle
import app.linkpoint.core.scene.CycleMode
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class SessionAreaSearchDelegate(
    private val ctx: SessionContext,
) {
    suspend fun requestObjectProperties(
        ids: Collection<Uuid>,
        requestFlags: Long = 0,
    ): Map<Uuid, app.linkpoint.core.scene.ObjectProperties> {
        return with(ctx) {
            requireConnected()
            val wanted = ids.distinct().filter { propertiesStore[it] == null }
            if (wanted.isEmpty()) return ids.mapNotNull { id -> propertiesStore[id]?.let { id to it } }.toMap()
            val inFlight = wanted.filter { it in requestedProperties }
            val room = (MAX_PROPERTIES_IN_FLIGHT - propertiesWaits.size).coerceAtLeast(0)
            val toSend = wanted.filter { it !in requestedProperties && requestedProperties.add(it) }.take(room)
            val joining =
                (inFlight + toSend).map { id ->
                    val d = CompletableDeferred<app.linkpoint.core.scene.ObjectProperties>()
                    propertiesWaits.putIfAbsent(id, d) ?: d
                }
            toSend.forEach { id ->
                circuit!!.send(Messages.requestObjectPropertiesFamily(agentId, sessionId, requestFlags, id))
            }
            withTimeoutOrNull(PROPERTIES_TIMEOUT_MS) { joining.forEach { it.await() } }
            for ((id, d) in (inFlight + toSend).zip(joining)) {
                if (!d.isCompleted) {
                    propertiesWaits.remove(id, d)
                    if (propertiesStore[id] == null) requestedProperties.remove(id)
                }
            }
            return ids.mapNotNull { id -> propertiesStore[id]?.let { id to it } }.toMap()
        }
    }

    suspend fun searchArea(query: app.linkpoint.core.scene.AreaQuery): List<app.linkpoint.core.scene.AreaHit> {
        return with(ctx) {
            requireConnected()
            val snapshot = scene.snapshot()
            val candidates =
                snapshot.filter {
                    app.linkpoint.core.scene
                        .isAreaCandidate(it, query, scene::isAttachment)
                }
            val needsProperties =
                query.name != null || query.ownerId != null || query.ownerName != null || query.description != null
            if (needsProperties) {
                requestObjectProperties(candidates.mapNotNull { it.fullId })
                // Warm the owner names of the candidates that answered, so the owner-name filter and the hits' ownerName resolve.
                val owners = candidates.mapNotNull { it.fullId }.mapNotNull { propertiesStore[it]?.ownerId }.distinct()
                if (owners.isNotEmpty()) social.resolveNames(owners)
            }
            val self =
                _region.value?.position?.let {
                    app.linkpoint.core.scene
                        .Vec3(it[0], it[1], it[2])
                }
            return app.linkpoint.core.scene.searchArea(
                snapshot,
                propertiesStore,
                self,
                query,
                worldPositionOf = { scene.worldTransform(it)?.first },
                ownerNameOf = { social.nameOf(it) },
                isAttachment = scene::isAttachment,
            )
        }
    }

    fun derender(fullId: Uuid) =
        with(ctx) {
            derenderStore.derender(fullId)
        }

    fun underender(fullId: Uuid) =
        with(ctx) {
            derenderStore.underender(fullId)
        }

    fun isDerendered(fullId: Uuid): Boolean =
        with(ctx) {
            derenderStore.isDerendered(fullId)
        }

    fun blacklistAsset(assetId: Uuid) =
        with(ctx) {
            assetBlacklist.add(assetId)
        }

    fun unblacklistAsset(assetId: Uuid) =
        with(ctx) {
            assetBlacklist.remove(assetId)
        }

    fun isBlacklisted(assetId: Uuid): Boolean =
        with(ctx) {
            assetBlacklist.isBlacklisted(assetId)
        }

    fun isHidden(obj: app.linkpoint.core.scene.SimObject): Boolean =
        with(ctx) {
            (obj.fullId?.let { isDerendered(it) } ?: false) ||
                app.linkpoint.core.scene
                    .candidateAssets(obj)
                    .any { isBlacklisted(it) }
        }

    fun loadAssetBlacklist(text: String) {
        with(ctx) {
            assetBlacklist.loadFrom(
                app.linkpoint.core.scene.AssetBlacklist
                    .deserialize(text)
                    .snapshot(),
            )
        }
    }

    fun assetBlacklistText(): String =
        with(ctx) {
            assetBlacklist.serialize()
        }

    fun blacklistedAssets(): List<Uuid> =
        with(ctx) {
            assetBlacklist.snapshot()

            // ------------------------------------------------------------------
            // Animation override (U-52) — the session surface shells consume.
        }

    fun aoCurrentState(): AoState? =
        with(ctx) {
            animationOverride.currentState
        }

    fun aoPlaying(): Set<Uuid> =
        with(ctx) {
            animationOverride.playing
        }

    fun setAnimationOverrideEnabled(enabled: Boolean) {
        with(ctx) {
            sendOwnAnimations(if (enabled) animationOverride.enable() else animationOverride.disable())
        }
    }

    fun selectAoSet(set: AoSet?) {
        with(ctx) {
            sendOwnAnimations(animationOverride.selectSet(set))
        }
    }

    fun updateAoState(
        state: AoState,
        config: AoStateConfig,
    ) {
        with(ctx) {
            sendOwnAnimations(animationOverride.updateAoState(state, config))
        }
    }

    fun cycleAoStateNext() {
        with(ctx) {
            sendOwnAnimations(animationOverride.cycle(CycleMode.NEXT))
        }
    }

    fun cycleAoStatePrevious() {
        with(ctx) {
            sendOwnAnimations(animationOverride.cycle(CycleMode.PREVIOUS))
        }
    }

    fun reassertAlwaysAnimations() {
        with(ctx) {
            sendOwnAnimations(animationOverride.reassertAlways(animationOverride.signaledIds, onlyIfMissing = false))
        }
    }

    fun sendOwnAnimations(toggles: List<AoToggle>) {
        with(ctx) {
            if (toggles.isEmpty()) return
            circuit?.send(Messages.agentAnimation(agentId, sessionId, toggles.map { it.animationId to it.start }))
        }
    }

    fun updateTextModeSettings(settings: TextModeSettings) {
        with(ctx) {
            _textModeSettings.value = settings
        }
    }

    fun updateCameraPresetSettings(settings: app.linkpoint.core.scene.CameraPresetSettings) {
        with(ctx) {
            _cameraPresetSettings.value = settings
        }
    }

    fun loadCameraPresetSettings(text: String?) {
        with(ctx) {
            _cameraPresetSettings.value =
                if (text.isNullOrBlank()) {
                    app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
                } else {
                    app.linkpoint.core.scene.CameraPresetSettings
                        .parse(text)
                }
        }
    }

    fun cameraPresetSettingsText(): String =
        with(ctx) {
            _cameraPresetSettings.value.serialize()

            // ------------------------------------------------------------------
            // Parcel/group voice moderation + AI noise suppression (U-62) —
            // the session verbs a shell needs: the voice-processing settings,
            // the moderation eligibility context, and the client-side trust
            // rank. The shells themselves (Conversations-floater moderation
            // menu, nameplate badges) are shell-side; the core owns the cap
            // POSTs, the eligibility predicate, the settings format, and the
            // rank model. The engine owns the audio processing.
        }

    fun updateVoiceProcessingSettings(settings: app.linkpoint.core.voice.VoiceProcessingSettings) {
        with(ctx) {
            _voiceProcessingSettings.value = settings
            voice.applyVoiceProcessing(settings)
        }
    }

    fun loadVoiceProcessingSettings(text: String?) {
        with(ctx) {
            _voiceProcessingSettings.value =
                if (text.isNullOrBlank()) {
                    app.linkpoint.core.voice.VoiceProcessingSettings.DEFAULT
                } else {
                    app.linkpoint.core.voice.VoiceProcessingSettings
                        .parse(text)
                }
        }
    }

    fun voiceProcessingSettingsText(): String =
        with(ctx) {
            _voiceProcessingSettings.value.serialize()

            // ------------------------------------------------------------------
            // i18n — English / French / Japanese UI (U-63) — the session verbs
            // a shell needs: the language preference, the resolved catalogue
            // code, and the agent-language cap POST. The shells themselves
            // (Preferences language picker, xcstrings / values-xx / .resw / .ts
            // catalogues generated from StringKeys) are shell-side; the core
            // owns the preference format, the resolve ladder, the grid code,
            // the cap POST, and the locale seam.
        }

    fun updateLanguagePreference(preference: LanguagePreference) {
        with(ctx) {
            val oldPreference = _languagePreference.value
            val oldResolved = resolvedLanguage()
            val newResolved = LanguageResolver.resolve(preference.language, systemLanguage())
            val languageChanged = newResolved != oldResolved
            val publicChanged = preference.languageIsPublic != oldPreference.languageIsPublic
            _languagePreference.value =
                if (languageChanged) {
                    preference.copy(purgeCacheOnNextStartup = true)
                } else {
                    preference
                }
            if (languageChanged || publicChanged) scope.launch { updateAgentLanguage() }
        }
    }

    fun loadLanguagePreference(text: String?) {
        with(ctx) {
            _languagePreference.value =
                if (text.isNullOrBlank()) {
                    LanguagePreference.DEFAULT
                } else {
                    LanguagePreference.parse(text)
                }
        }
    }

    fun languagePreferenceText(): String =
        with(ctx) {
            _languagePreference.value.serialize()
        }

    fun markLanguageCachePurged() {
        with(ctx) {
            _languagePreference.value = _languagePreference.value.copy(purgeCacheOnNextStartup = false)
        }
    }

    suspend fun updateAgentLanguage(): Boolean {
        return with(ctx) {
            val cap = _capabilities.value["UpdateAgentLanguage"] ?: return false
            val pref = _languagePreference.value
            val body =
                mapOf<String, Any?>(
                    "language" to LanguageResolver.gridCode(resolvedLanguage()),
                    "language_is_public" to pref.languageIsPublic,
                )
            return try {
                val r =
                    http.post(
                        cap,
                        Llsd.toXml(body).encodeToByteArray(),
                        "application/llsd+xml",
                        mapOf("Accept" to "application/llsd+xml"),
                        30_000,
                    )
                r.ok
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    fun moderationContext(): app.linkpoint.core.voice.VoiceModeration.Context? {
        return with(ctx) {
            val self = selfId ?: return null
            val region = _region.value
            return app.linkpoint.core.voice.VoiceModeration.Context(
                regionWebRtcEnabled = voice.availability.value is app.linkpoint.core.voice.VoiceAvailability.WebRtc,
                isSpatialChannel = voice.isSpatialChannel.value,
                voiceConnected = voice.state.value == app.linkpoint.core.voice.VoiceSessionState.CONNECTED,
                parcel =
                    app.linkpoint.core.voice.VoiceModeration.ParcelView
                        .from(_parcel.value),
                isGodlike = false,
                isEstateManager = region?.isEstateManager ?: false,
                regionOwnerId = region?.simOwner,
                localAgentId = self,
                hasGroupPower = { groupId, power ->
                    _groups.value
                        .firstOrNull { it.id == groupId }
                        ?.powers
                        ?.and(power) != 0L
                },
            )
        }
    }

    fun trustRankFor(
        agentId: Uuid,
        ageDays: Long?,
        avatarGroupIds: List<Uuid> = emptyList(),
    ): app.linkpoint.core.voice.TrustRank {
        return with(ctx) {
            val isFriend = _friends.value.any { it.id == agentId }
            val shared = avatarGroupIds.count { gid -> _groups.value.any { it.id == gid } }
            val blockedOrMuted = muteStore.isMutedAny(agentId, null)
            return app.linkpoint.core.voice.TrustRank
                .forAvatar(ageDays, isFriend, shared, blockedOrMuted)
        }
    }

    fun applyCameraPreset(name: String): Boolean {
        return with(ctx) {
            val preset =
                _cameraPresetSettings.value.presetByName(name)
                    ?: run {
                        _notices.tryEmit(
                            ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_NOT_FOUND, mapOf("name" to name))),
                        )
                        return false
                    }
            val p = _region.value?.position
            val avatarPosition =
                app.linkpoint.core.scene.Vec3(
                    p?.get(0) ?: 128f,
                    p?.get(1) ?: 128f,
                    p?.get(2) ?: 30f,
                )
            _cameraState.value =
                preset.resolve(
                    avatarPosition,
                    app.linkpoint.core.scene.Quat
                        .aroundZ(bodyYaw),
                )
            _cameraPresetSettings.value = _cameraPresetSettings.value.copy(activeName = preset.name)
            return true
        }
    }

    fun saveCameraPreset(preset: app.linkpoint.core.scene.CameraPreset): Boolean {
        return with(ctx) {
            if (preset.name.isBlank()) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_NEEDS_NAME)))
                return false
            }
            _cameraPresetSettings.value = _cameraPresetSettings.value.withCustom(preset)
            return true
        }
    }

    fun deleteCameraPreset(name: String): Boolean {
        return with(ctx) {
            val settings = _cameraPresetSettings.value
            if (settings.customs.none { it.name == name }) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.CAMERA_PRESET_BUILTIN_LOCKED)))
                return false
            }
            val next = settings.withoutCustom(name)
            _cameraPresetSettings.value =
                if (next.activeName ==
                    name
                ) {
                    next.copy(activeName = app.linkpoint.core.scene.CameraPreset.DEFAULT_ACTIVE_NAME)
                } else {
                    next
                }
            return true
        }
    }

    fun resetCameraPresets() {
        with(ctx) {
            _cameraPresetSettings.value = app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
            val p = _region.value?.position
            val avatarPosition =
                app.linkpoint.core.scene.Vec3(
                    p?.get(0) ?: 128f,
                    p?.get(1) ?: 128f,
                    p?.get(2) ?: 30f,
                )
            _cameraState.value =
                app.linkpoint.core.scene.CameraPresetSettings.DEFAULT
                    .resolve(
                        avatarPosition,
                        app.linkpoint.core.scene.Quat
                            .aroundZ(bodyYaw),
                    )
        }
    }

    fun updateCameraState(state: app.linkpoint.core.scene.CameraState) {
        with(ctx) {
            _cameraState.value = state
        }
    }

    fun leapCameraReply(): Map<String, Any?> =
        with(ctx) {
            app.linkpoint.core.scene.LeapCameraApi
                .getCameraReply(_cameraState.value)
        }

    fun dispatchLeapCamera(
        api: String,
        op: String,
    ): Map<String, Any?>? =
        with(ctx) {
            app.linkpoint.core.scene.LeapCameraApi
                .dispatch(api, op, _cameraState.value)
        }

    fun touchObject(
        localId: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) {
        with(ctx) {
            requireConnected()
            scope.launch {
                circuit?.send(Messages.objectGrab(agentId, sessionId, localId, surface = surface))
                delay(50)
                circuit?.send(Messages.objectDeGrab(agentId, sessionId, localId, surface))
            }
        }
    }

    fun grabObject(
        localId: Long,
        grabOffset: FloatArray? = null,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) {
        with(ctx) {
            requireConnected()
            circuit?.send(
                Messages.objectGrab(agentId, sessionId, localId, grabOffset ?: floatArrayOf(0f, 0f, 0f), surface),
            )
        }
    }

    fun moveGrabbedObject(
        objectId: Uuid,
        grabOffsetInitial: FloatArray,
        grabPosition: FloatArray,
        timeSinceLastMs: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) {
        with(ctx) {
            requireConnected()
            circuit?.send(
                Messages.objectGrabUpdate(
                    agentId,
                    sessionId,
                    objectId,
                    grabOffsetInitial,
                    grabPosition,
                    timeSinceLastMs,
                    surface,
                ),
            )
        }
    }

    fun releaseGrab(
        localId: Long,
        surface: Messages.GrabSurfaceInfo? = Messages.GrabSurfaceInfo.ZERO,
    ) {
        with(ctx) {
            requireConnected()
            circuit?.send(Messages.objectDeGrab(agentId, sessionId, localId, surface))
        }
    }

    fun landmarksFolderId(): Uuid? =
        with(ctx) {
            _inventory.value.folders.values
                .firstOrNull { it.typeDefault == InventoryOrphans.FT_LANDMARK }
                ?.id
        }

    fun createLandmark(
        name: String,
        description: String = "",
    ): Boolean {
        return with(ctx) {
            requireConnected()
            val folder =
                landmarksFolderId() ?: run {
                    _notices.tryEmit(ViewerNotice.Error(t(StringKeys.INVENTORY_LANDMARKS_UNKNOWN)))
                    return false
                }
            val n = name.trim()
            if (n.isEmpty()) return false
            circuit?.send(
                Messages.createInventoryItem(
                    agentId,
                    sessionId,
                    folder,
                    Uuid.ZERO,
                    0x7FFFFFFF,
                    3,
                    3,
                    0,
                    n,
                    description,
                ),
            )
            return true
        }
    }

    fun landmarks(): List<InventoryItem> {
        return with(ctx) {
            val folder = landmarksFolderId() ?: return emptyList()
            return _inventory.value.items[folder].orEmpty()
        }
    }

    fun teleportToLandmark(landmarkId: Uuid) {
        ctx.teleport.teleportToLandmark(landmarkId)
    }

    fun startAnimation(animId: Uuid) {
        with(ctx) {
            requireConnected()
            ownAnimations.putIfAbsent(animId, Unit)
            sendOwnAnimations(listOf(AoToggle(animId, true)))
        }
    }

    fun stopAnimation(animId: Uuid) {
        with(ctx) {
            requireConnected()
            ownAnimations.remove(animId)
            sendOwnAnimations(listOf(AoToggle(animId, false)))
        }
    }

    fun stopAllAnimations() {
        with(ctx) {
            requireConnected()
            val ids = (ownAnimations.keysSnapshot() + animationOverride.playing + animationOverride.signaledIds).toSet()
            if (ids.isEmpty()) return
            sendOwnAnimations(ids.map { AoToggle(it, false) })
            ownAnimations.clear()
        }
    }

    fun playGesture(itemId: Uuid): Boolean {
        return with(ctx) {
            requireConnected()
            val item =
                _inventory.value.items.values
                    .flatten()
                    .firstOrNull { it.id == itemId }
                    ?: run {
                        _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NOT_IN_INVENTORY)))
                        return false
                    }
            val assetId =
                item.assetId ?: run {
                    _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NO_ASSET)))
                    return false
                }
            cacheGestureTriggerMetadata(itemId, assetId)
            return playGestureAsset(assetId)
        }
    }

    fun setGestureActive(
        itemId: Uuid,
        active: Boolean,
    ): Boolean {
        return with(ctx) {
            requireConnected()
            val c = circuit ?: return false
            if (active) {
                val item =
                    _inventory.value.items.values
                        .flatten()
                        .firstOrNull { it.id == itemId }
                        ?: run {
                            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NOT_IN_INVENTORY)))
                            return false
                        }
                val assetId =
                    item.assetId ?: run {
                        _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GESTURE_NO_ASSET)))
                        return false
                    }
                c.send(Messages.activateGestures(agentId, sessionId, listOf(itemId to assetId)))
                _activeGestureIds.value = _activeGestureIds.value + itemId
                cacheGestureTriggerMetadata(itemId, assetId)
            } else {
                c.send(Messages.deactivateGestures(agentId, sessionId, listOf(itemId)))
                _activeGestureIds.value = _activeGestureIds.value - itemId
                _activeGestureTriggers.value = _activeGestureTriggers.value.filterNot { it.itemId == itemId }
            }
            return true
        }
    }

    /**
     * Scans loaded inventory gestures (asset type 21) and asynchronously
     * populates [SessionContext.activeGestureTriggers] with any non-blank
     * trigger/replaceWith metadata when asset fetch is allowed. Never blocks
     * chat sending.
     */
    fun refreshActiveGestureTriggers() {
        with(ctx) {
            if (!isSessionIdInitialized || _textModeSettings.value.noAssetFetch) return
            val items =
                _inventory.value.items.values
                    .flatten()
                    .filter { it.assetType == 21 }
            for (item in items) {
                val assetId = item.assetId ?: continue
                cacheGestureTriggerMetadata(item.id, assetId)
            }
        }
    }

    private fun cacheGestureTriggerMetadata(
        itemId: Uuid,
        assetId: Uuid,
    ) {
        with(ctx) {
            val deferred = gestureFetcher.request(assetId) ?: return
            scope.launch {
                val gesture = runCatching { deferred.await().getOrNull() }.getOrNull() ?: return@launch
                val trigger = gesture.trigger.trim()
                if (trigger.isEmpty()) return@launch
                val entry =
                    ActiveGestureTrigger(
                        itemId = itemId,
                        assetId = assetId,
                        trigger = trigger,
                        replaceWith = gesture.replaceWith.trim(),
                    )
                val current = _activeGestureTriggers.value.filterNot { it.itemId == itemId }
                _activeGestureTriggers.value = current + entry
            }
        }
    }

    /**
     * Sends an outbound [Msg.SoundTrigger] UDP packet so nearby avatars hear a
     * triggered sound (such as a gesture sound step). Returns false when not
     * connected.
     */
    fun sendSoundTrigger(
        soundId: Uuid,
        gain: Float = 1f,
        position: FloatArray? = null,
        objectId: Uuid? = null,
        parentId: Uuid = Uuid.ZERO,
    ): Boolean {
        return with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            val pos =
                position?.takeIf { it.size == 3 }
                    ?: _region.value?.position?.takeIf { it.size == 3 }
                    ?: floatArrayOf(0f, 0f, 0f)
            val regionHandle = _region.value?.handle ?: 0L
            c.send(
                Messages.soundTrigger(
                    soundId = soundId,
                    ownerId = agentId,
                    objectId = objectId ?: agentId,
                    parentId = parentId,
                    regionHandle = regionHandle,
                    position = pos,
                    gain = gain.coerceIn(0f, 1f),
                ),
            )
            return true
        }
    }

    fun playGestureAsset(assetId: Uuid): Boolean {
        return with(ctx) {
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
                    _notices.tryEmit(
                        ViewerNotice.Error(
                            t(
                                StringKeys.GESTURE_PLAY_FAILED,
                                mapOf(
                                    "reason" to (e.message ?: ""),
                                ),
                            ),
                        ),
                    )
                }
            }
            return true
        }
    }

    internal fun applyOwnAnimations(m: Incoming.AvatarAnimation) {
        with(ctx) {
            val signaled =
                m.animations.mapIndexed { i, ref ->
                    AoSignaled(ref.animId, ref.sequenceId, m.sourceObjects.getOrNull(i))
                }
            val (foreign, onPrim) = foreignAnimationsFor(signaled)
            animationOverride.foreignAnimations = foreign
            animationOverride.sittingOnPrim = onPrim
            sendOwnAnimations(animationOverride.onSignaled(signaled))
            animationPlayer.setAnimations(m.agentId, animationOverride.effectivePlaylist(signaled))
        }
    }

    internal fun foreignAnimationsFor(signaled: List<AoSignaled>): Pair<Boolean, Boolean> {
        return with(ctx) {
            val selfObj = scene.findByFullId(agentId) ?: return false to false
            val seat = scene.root(selfObj) ?: return false to false
            val onPrim = seat.fullId != agentId
            if (!onPrim) return false to false
            val foreign =
                signaled.any { s ->
                    val source = s.sourceId ?: return@any false
                    if (source == agentId) return@any false
                    val obj = scene.findByFullId(source) ?: return@any false
                    if (scene.isAttachment(obj)) return@any false
                    scene.root(obj)?.fullId == seat.fullId
                }
            return foreign to onPrim
        }
    }

    internal suspend fun animationOverrideTickLoop() {
        with(ctx) {
            while (true) {
                delay(100)
                sendOwnAnimations(animationOverride.tick(inventoryDelegate.animationNow()))
            }
        }
    }
}
