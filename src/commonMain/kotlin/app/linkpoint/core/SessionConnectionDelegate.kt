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
    "ThrowsCount",
    "ReturnCount",
    "SwallowedException",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import app.linkpoint.core.env.RegionEnvironment
import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.input.GameControlActions
import app.linkpoint.core.input.GameControlButton
import app.linkpoint.core.input.GameControlGate
import app.linkpoint.core.input.GameControlMode
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mode.ViewerMode
import app.linkpoint.core.mode.ViewerModeState
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.Friend
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.model.MediaPlayback
import app.linkpoint.core.model.RecoveryPhase
import app.linkpoint.core.model.SessionRecoveryState
import app.linkpoint.core.model.TeleportPhase
import app.linkpoint.core.model.TeleportSessionState
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.Caps
import app.linkpoint.core.net.DiagnosticError
import app.linkpoint.core.net.ErrorRecoveryManager
import app.linkpoint.core.net.EventQueue
import app.linkpoint.core.net.EventQueueExit
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.MapBlockInfo
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.render.AvatarRenderInfoClient
import app.linkpoint.core.render.AvatarRenderInfoLoop
import app.linkpoint.core.render.RenderInfoRegionReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal class SessionConnectionDelegate(
    private val ctx: SessionContext,
) {
    suspend fun connect(result: LoginResult) {
        with(ctx) {
            check(_state.value == ConnectionState.DISCONNECTED) { "Already connected" }
            intentionalLogout = false
            errorRecoveryManager.cancelPendingTasks(clearExhausted = true)
            errorRecoveryManager.clearActiveError()
            _recoveryState.value = SessionRecoveryState(isOnline = networkMonitor.isOnline.value)
            _state.value = ConnectionState.CONNECTING
            directorTicker?.cancel()
            directorTicker = null
            economyRender.cancelComplexityWorker()
            chatHistoryRefreshJobs.values.forEach { it.cancel() }
            chatHistoryRefreshJobs.clear()
            cancelWaiters(createItemWaiters)
            clearSessionState()
            try {
                login = result
                val parsedAgentId = Uuid.fromString(result.agentId)
                val parsedSessionId = Uuid.fromString(result.sessionId)
                _agentId = parsedAgentId
                _sessionId = parsedSessionId
                // U-62: the voice session needs our id to recognise a
                // moderator-mute aimed at us, and the current
                // voice-processing settings to hand the engine at join.
                voice.localAgentId = parsedAgentId
                voice.voiceProcessingSettings = { _voiceProcessingSettings.value }
                nameStore.put(
                    app.linkpoint.core.names
                        .AgentName(agentId, result.firstName, result.lastName),
                )
                _inventory.value =
                    InventoryState(
                        rootId = result.inventoryRootId?.let { runCatching { Uuid.fromString(it) }.getOrNull() },
                        folders = result.inventorySkeleton.associateBy { it.id },
                    )
                _friends.value =
                    result.buddies.mapNotNull { b ->
                        runCatching {
                            Friend(
                                Uuid.fromString(b.id),
                                null,
                                null,
                                b.rightsGiven,
                                b.rightsHas,
                            )
                        }.getOrNull()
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
                jobs += scope.launch { areaSearch.animationOverrideTickLoop() }
                jobs +=
                    scope.launch {
                        networkMonitor.isOnline.collect { online ->
                            _recoveryState.update { cur ->
                                val msg =
                                    if (!online &&
                                        (cur.phase == RecoveryPhase.DETECTING || cur.phase == RecoveryPhase.RECONNECTING)
                                    ) {
                                        t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK)
                                    } else {
                                        cur.message
                                    }
                                cur.copy(isOnline = online, message = msg)
                            }
                        }
                    }
                social.requestNames(_friends.value.map { it.id })
                circuit?.send(Messages.moneyBalanceRequest(agentId, sessionId))
                circuit?.send(Messages.muteListRequest(agentId, sessionId))
                jobs += scope.launch { social.retrieveOfflineMessages() }
                jobs += scope.launch { social.syncChatHistoryAtLogin() }
                jobs += scope.launch { inventoryDelegate.recoverOrphansAtLogin() }
            } catch (e: Throwable) {
                teardown()
                throw e
            }
        }
    }

    internal fun sendTeleportRequest(msg: Outgoing) {
        with(ctx) {
            setMovement(0, 0, 0, fly = false)
            lastTeleportRequest = msg
            teleportRetriesLeft = 1
            teleportAskedAt = clock()
            circuit?.send(msg)
        }
    }

    fun startTeleportSession(destination: String): TeleportSessionState {
        return with(ctx) {
            // U-66 (D66.1): a teleport ends Director playback — positions are
            // global, and the camera returns to its pre-play view.
            directorPoser.endDirectorPlayback()
            val state =
                TeleportSessionState(
                    active = true,
                    destination = destination,
                    phase = TeleportPhase.INITIATING,
                    stepPercent = 15,
                    statusText = t(StringKeys.SESSION_TELEPORT_RESOLVING, mapOf("destination" to destination)),
                    startedAt = clock(),
                )
            _teleportSession.value = state
            return state
        }
    }

    fun updateTeleportProgress(
        phase: TeleportPhase,
        stepPercent: Int,
        statusText: String,
        regionName: String? = null,
    ) {
        with(ctx) {
            val cur = _teleportSession.value
            val validPercent = stepPercent.coerceIn(0, 100)
            _teleportSession.value =
                if (cur == null) {
                    TeleportSessionState(
                        active = true,
                        destination = regionName ?: t(StringKeys.SESSION_TELEPORT_DESTINATION),
                        regionName = regionName,
                        phase = phase,
                        stepPercent = validPercent,
                        statusText = statusText,
                        startedAt = clock(),
                    )
                } else {
                    cur.copy(
                        phase = phase,
                        stepPercent = validPercent,
                        statusText = statusText.ifBlank { cur.statusText },
                        regionName = regionName ?: cur.regionName,
                    )
                }
        }
    }

    fun failTeleportSession(reason: String) {
        with(ctx) {
            val cur = _teleportSession.value
            _teleportSession.value =
                if (cur == null) {
                    TeleportSessionState(
                        active = true,
                        destination = t(StringKeys.SESSION_TELEPORT_DESTINATION),
                        phase = TeleportPhase.FAILED,
                        stepPercent = 0,
                        statusText = t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                        error = reason,
                        startedAt = clock(),
                    )
                } else {
                    cur.copy(
                        phase = TeleportPhase.FAILED,
                        statusText = t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                        error = reason,
                    )
                }
        }
    }

    fun completeTeleportSession(regionName: String? = null) {
        with(ctx) {
            val cur = _teleportSession.value ?: return
            _teleportSession.value =
                cur.copy(
                    phase = TeleportPhase.COMPLETED,
                    stepPercent = 100,
                    statusText = t(StringKeys.SESSION_TELEPORT_ARRIVED),
                    regionName = regionName ?: cur.regionName,
                    completedAt = clock(),
                )
            scope.launch {
                delay(500)
                _teleportSession.value = null
            }
        }
    }

    fun cancelTeleportSession() {
        with(ctx) {
            teleportAskedAt = 0
            lastTeleportRequest = null
            awaitingRetryStart = false
            _teleportSession.value = null
        }
    }

    fun retryTeleport() {
        with(ctx) {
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
    }

    internal fun enableChild(
        ip: String,
        port: Int,
        circuitCode: Int = ctx.login!!.circuitCode,
    ) {
        with(ctx) {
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
            lateinit var child: SessionContext.Child
            c.start()
            val job =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    c.messages.collect { rx ->
                        child.heard = true
                        if (rx.id == Msg.RegionHandshake) {
                            child.handshake = rx
                            c.send(Messages.regionHandshakeReply(agentId, sessionId))
                            c.send(Messages.agentThrottle(agentId, sessionId, circuitCode, automation.throttleList()))
                        }
                    }
                }
            child = SessionContext.Child(c, job, clock(), null)
            children[key] = child
            c.send(Messages.useCircuitCode(circuitCode, sessionId, agentId))
        }
    }

    internal fun processPendingChildren() {
        with(ctx) {
            if (teleportInFlight) return
            val pending = pendingChildren.entriesSnapshot().associate { it.first to it.second }
            for ((key, code) in pending) {
                val ip = key.substringBeforeLast(":")
                val portStr = key.substringAfterLast(":")
                val port = portStr.toIntOrNull() ?: continue
                enableChild(ip, port, code)
            }
        }
    }

    internal suspend fun settleChildren(maxWaitMs: Long = 3_000) {
        with(ctx) {
            val startWait = clock()
            while (teleportInFlight && clock() - startWait < 30_000) delay(50)
            // Right after arriving, the new region's event queue has usually not announced its neighbours yet; if we sent the
            // request now they would be announced (and connected) in the middle of the teleport. Let that happen first.
            val grace = arrivedAt + ARRIVAL_GRACE_MS - clock()
            if (arrivedAt != 0L && grace > 0) delay(grace)
            val end = clock() + maxWaitMs
            while (clock() < end &&
                children.valuesSnapshot().any { !it.heard && clock() - it.openedAt < maxWaitMs }
            ) {
                delay(50)
            }
            if (children.size > 0) delay(500) // the neighbour answered; let its presence finish setting up
        }
    }

    internal fun closeChildren() {
        with(ctx) {
            pendingChildren.clear()
            for (k in children.keysSnapshot()) {
                children.remove(k)?.let {
                    it.job.cancel()
                    it.circuit.close()
                }
            }
        }
    }

    internal suspend fun enterSimulator(
        ip: String,
        port: Int,
        seedCapability: String,
        timeoutMs: Long = ctx.handshakeTimeoutMs,
        initialPosition: FloatArray? = null,
        circuitCode: Int = ctx.login!!.circuitCode,
    ) = with(ctx) {
        switchLock.withLock {
            val code = circuitCode
            val previous = circuit
            val previousJobs = circuitJobs
            // Stop listening to the old simulator and forget its region *before* the new circuit starts: the new
            // simulator begins streaming terrain and objects as soon as it accepts us, and those must not be wiped.
            previousJobs.forEach { it.cancel() }
            economyRender.cancelComplexityWorker()
            scene.clear()
            particleScene.clear()
            grassScene.clear()
            heightmap.clear()
            _nearby.value = emptyList()
            _parcel.value = null
            _parcelMedia.value = null
            _mediaPlayback.value = MediaPlayback() // the old parcel's stream must not follow us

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
            circuitJobs +=
                scope.launch(start = CoroutineStart.UNDISPATCHED) { fresh.messages.collect { dispatch.onMessage(it) } }
            if (promoted == null) fresh.start()
            circuitJobs +=
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    fresh.lost.collect {
                        if (it == Msg.UseCircuitCode &&
                            !(lastTeleportRequest != null && teleportRetriesLeft > 0)
                        ) {
                            _notices.tryEmit(ViewerNotice.Error(t(StringKeys.SESSION_CIRCUIT_NO_ANSWER)))
                        }
                    }
                }
            // The region handshake may already have arrived while this simulator was only a neighbour: process it now.
            promoted?.handshake?.let { dispatch.onMessage(it) }
            if (promoted == null) fresh.send(Messages.useCircuitCode(code, sessionId, agentId))
            fresh.send(Messages.completeAgentMovement(agentId, sessionId, code))
            sendAgentUpdate()
            try {
                withTimeout(timeoutMs) { done.await() }
            } catch (e: TimeoutCancellationException) {
                fresh.close()
                circuitJobs.forEach { it.cancel() }
                // Go back to listening to the old simulator, if there was one.
                circuit = previous
                circuitJobs =
                    if (previous !=
                        null
                    ) {
                        mutableListOf(
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                previous.messages.collect { dispatch.onMessage(it) }
                            },
                        )
                    } else {
                        mutableListOf()
                    }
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
            areaSearch.reassertAlwaysAnimations()
            // The grid announces the new neighbours (including the region we just left) once we are in.
            closeChildren()
            processPendingChildren()
            startCaps(seedCapability)
        }
    }

    internal fun startCaps(seed: String) {
        with(ctx) {
            capsJob?.cancel()
            eventQueueJob?.cancel()
            currentSeedCapability = seed
            if (seed.isBlank()) {
                capsSettled.complete(Unit)
                return
            }
            capsJob =
                scope.launch {
                    try {
                        val seedResult = Caps.fetchWithFeatures(http, seed)
                        applyFetchedCapsAndRunEventQueue(seed, seedResult)
                    } catch (e: CancellationException) {
                        capsSettled.complete(Unit)
                        throw e
                    } catch (e: Exception) {
                        capsSettled.complete(Unit)
                        val reason =
                            (e as? HttpException)?.localized?.let { t(it) }
                                ?: (e.message ?: "")
                        _notices.tryEmit(
                            ViewerNotice.Error(
                                t(
                                    StringKeys.SESSION_CAPS_UNREACHABLE,
                                    mapOf(
                                        "reason" to reason,
                                    ),
                                ),
                            ),
                        )
                    }
                }
        }
    }

    internal fun restartCapsWithFetched(
        seed: String,
        seedResult: Caps.SeedResult,
    ) {
        with(ctx) {
            currentSeedCapability = seed
            val caps = seedResult.caps
            _capabilities.value = caps
            capsSettled.complete(Unit)
            val eq = caps["EventQueueGet"] ?: return
            startEventQueueLoop(seed, eq)
        }
    }

    internal fun startEventQueueLoop(
        seed: String,
        eq: String,
    ) {
        with(ctx) {
            eventQueueJob?.cancel()
            eventQueueJob =
                scope.launch {
                    val exit =
                        EventQueue(http, eq).run(
                            scope = this,
                            onEvent = dispatch::onEvent,
                            onHealthy = {
                                consecutiveEventQueueRecoveries = 0
                                if (_state.value == ConnectionState.RECOVERING) {
                                    _state.value = ConnectionState.CONNECTED
                                }
                                if (_recoveryState.value.phase == RecoveryPhase.DETECTING ||
                                    _recoveryState.value.phase == RecoveryPhase.RECONNECTING
                                ) {
                                    _recoveryState.value =
                                        SessionRecoveryState(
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
    }

    internal suspend fun CoroutineScope.applyFetchedCapsAndRunEventQueue(
        seed: String,
        seedResult: Caps.SeedResult,
    ) {
        with(ctx) {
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
            launch { areaSearch.updateAgentLanguage() }
            // AvatarRenderInfo loop (U-57): the region reports avatar
            // weights (GET every 15 s) and this viewer reports its
            // own (POST every 60 s + 2 s per avatar). Only when the
            // region offers the cap — OpenSim 0.9.3.0 does not, so
            // the loop never starts there. A region change cancels
            // the caps job, which cancels the loop with it.
            caps["AvatarRenderInfo"]?.let { url ->
                val client = AvatarRenderInfoClient(http, url)
                val loop =
                    AvatarRenderInfoLoop(client, economyRender::renderInfoEntries) { result ->
                        _reportedComplexity.value = result.reported
                        val reporting = result.reportingLimit
                        val over = result.overlimit
                        if (reporting != null &&
                            over != null
                        ) {
                            _renderInfoRegion.value = RenderInfoRegionReport(reporting, over)
                        }
                    }
                renderInfoLoop = loop
                loop.start(this@applyFetchedCapsAndRunEventQueue)
            }
            caps["ExtEnvironment"]?.let { url ->
                launch {
                    try {
                        val r = http.get("$url?parcelid=-1", mapOf("Accept" to "application/llsd+xml"), 30_000)
                        if (r.ok) {
                            RegionEnvironment.fromLlsd(Llsd.parseXml(r.body).asLlsdMap())?.let {
                                _environment.value =
                                    it
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // keep the estimated sky
                    }
                }
            }
            val eq = caps["EventQueueGet"] ?: return
            startEventQueueLoop(seed, eq)
        }
    }

    internal suspend fun handleEventQueueExit(
        seed: String,
        exit: EventQueueExit,
    ) {
        with(ctx) {
            if (exit is EventQueueExit.Cancelled) return
            val (exitMessage, exitError) =
                when (exit) {
                    is EventQueueExit.Expired -> exit.message to exit.error
                    is EventQueueExit.TransientFailure -> exit.message to exit.error
                    EventQueueExit.Cancelled -> return
                }
            _notices.tryEmit(ViewerNotice.Error(t(exitError.localized)))
            if (intentionalLogout ||
                _state.value == ConnectionState.LOGGING_OUT ||
                _state.value == ConnectionState.DISCONNECTED
            ) {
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
                val err =
                    DiagnosticError(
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
    }

    internal fun scheduleCapsRecovery(seed: String) {
        with(ctx) {
            if (intentionalLogout ||
                _state.value == ConnectionState.LOGGING_OUT ||
                _state.value == ConnectionState.DISCONNECTED
            ) {
                return
            }
            _state.value = ConnectionState.RECOVERING
            val online = networkMonitor.isOnline.value
            _recoveryState.value =
                SessionRecoveryState(
                    phase = RecoveryPhase.DETECTING,
                    attempts = 0,
                    maxRetries = CAPS_RECOVERY_MAX_RETRIES,
                    isOnline = online,
                    message =
                        if (online) {
                            t(
                                StringKeys.SESSION_RECONNECTING,
                            )
                        } else {
                            t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK)
                        },
                )
            errorRecoveryManager.enqueueRetryAsync(
                category = "caps",
                code = "EVENT_QUEUE_RECOVERY",
                description = "Refetch simulator capabilities and restart event queue",
                maxRetries = CAPS_RECOVERY_MAX_RETRIES,
                onAttempt = { attempt, max ->
                    if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                        _recoveryState.value =
                            SessionRecoveryState(
                                phase = RecoveryPhase.RECONNECTING,
                                attempts = attempt,
                                maxRetries = max,
                                isOnline = networkMonitor.isOnline.value,
                                message =
                                    t(
                                        StringKeys.SESSION_RECONNECTING_ATTEMPT,
                                        mapOf(
                                            "attempt" to attempt.toString(),
                                            "max" to max.toString(),
                                        ),
                                    ),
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
                _recoveryState.value =
                    SessionRecoveryState(
                        phase = RecoveryPhase.RECOVERED,
                        isOnline = networkMonitor.isOnline.value,
                        message = t(StringKeys.SESSION_RECOVERED),
                    )
                restartCapsWithFetched(seed, freshSeedResult)
            }
        }
    }

    internal fun scheduleCircuitRecovery() {
        with(ctx) {
            if (intentionalLogout ||
                _state.value == ConnectionState.LOGGING_OUT ||
                _state.value == ConnectionState.DISCONNECTED
            ) {
                return
            }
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
            _recoveryState.value =
                SessionRecoveryState(
                    phase = RecoveryPhase.DETECTING,
                    attempts = 0,
                    maxRetries = CIRCUIT_RECOVERY_MAX_RETRIES,
                    isOnline = online,
                    message =
                        if (online) {
                            t(
                                StringKeys.SESSION_RECONNECTING,
                            )
                        } else {
                            t(StringKeys.SESSION_RECOVERY_WAITING_NETWORK)
                        },
                )
            val recoveryTimeoutMs = minOf(handshakeTimeoutMs, maxOf(silenceTimeoutMs, 500L))
            errorRecoveryManager.enqueueRetryAsync(
                category = "circuit",
                code = "CIRCUIT_RECOVERY",
                description = "Re-establish simulator circuit to $ip:$port",
                maxRetries = CIRCUIT_RECOVERY_MAX_RETRIES,
                onAttempt = { attempt, max ->
                    if (!intentionalLogout && _state.value != ConnectionState.LOGGING_OUT) {
                        _recoveryState.value =
                            SessionRecoveryState(
                                phase = RecoveryPhase.RECONNECTING,
                                attempts = attempt,
                                maxRetries = max,
                                isOnline = networkMonitor.isOnline.value,
                                message =
                                    t(
                                        StringKeys.SESSION_RECONNECTING_ATTEMPT,
                                        mapOf(
                                            "attempt" to attempt.toString(),
                                            "max" to max.toString(),
                                        ),
                                    ),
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
                _recoveryState.value =
                    SessionRecoveryState(
                        phase = RecoveryPhase.RECOVERED,
                        isOnline = networkMonitor.isOnline.value,
                        message = t(StringKeys.SESSION_RECOVERED),
                    )
            }
        }
    }

    internal suspend fun failSessionRecovery(
        error: DiagnosticError,
        disconnectReason: String,
    ) {
        with(ctx) {
            _recoveryState.value =
                SessionRecoveryState(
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
    }

    suspend fun retryRecovery(): Int {
        return with(ctx) {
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
    }

    suspend fun teleport(
        regionName: String,
        x: Float = 128f,
        y: Float = 128f,
        z: Float = 30f,
    ) {
        with(ctx) {
            requireConnected()
            startTeleportSession(regionName.trim())
            val wait = CompletableDeferred<List<MapBlockInfo>>().also { mapReply = it }
            circuit!!.send(Messages.mapNameRequest(agentId, sessionId, regionName.trim()))
            val blocks =
                try {
                    withTimeoutOrNull(15_000) { wait.await() }
                        ?: throw HttpException("The grid did not answer the region lookup")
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
    }

    fun teleportHome() {
        with(ctx) {
            requireConnected()
            startTeleportSession("Home")
            scope.launch {
                settleChildren()
                sendTeleportRequest(Messages.teleportHome(agentId, sessionId))
            }
        }
    }

    suspend fun logout() {
        with(ctx) {
            if (_state.value == ConnectionState.DISCONNECTED) return
            val wasRecovering = _state.value == ConnectionState.RECOVERING
            intentionalLogout = true
            _state.value = ConnectionState.LOGGING_OUT
            errorRecoveryManager.cancelPendingTasks(clearExhausted = true)
            val done = CompletableDeferred<Unit>().also { logoutDone = it }
            val currentAgentId = _agentId
            val currentSessionId = _sessionId
            if (currentAgentId != null && currentSessionId != null) {
                circuit?.send(Messages.logoutRequest(currentAgentId, currentSessionId))
            }
            if (!wasRecovering && circuit != null && currentAgentId != null && currentSessionId != null) {
                try {
                    withTimeoutOrNull(5_000) { done.await() }
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                }
            }
            teardown()
        }
    }

    private fun <T> cancelWaiters(map: SynchronizedMap<Uuid, CompletableDeferred<T>>) {
        for ((key, _) in map.entriesSnapshot()) {
            map.remove(key)?.cancel()
        }
    }

    private fun clearSessionState() {
        with(ctx) {
            // Private resident flows
            _chat.value = emptyList()
            _friends.value = emptyList()
            _inventory.value = InventoryState()
            _balance.value = null
            _groups.value = emptyList()
            _offers.value = emptyList()
            _region.value = null
            _parcel.value = null
            _parcelMedia.value = null
            _mediaPlayback.value = MediaPlayback()
            _orphanedItems.value = emptyList()
            _orphanedFolders.value = emptyList()
            _activeConversation.value = null
            _capabilities.value = emptyMap()
            _nearby.value = emptyList()
            _teleportSession.value = null
            _taskInventories.value = emptyMap()
            _objectProperties.value = emptyMap()
            _materialUpdatesPending.value = 0
            _materialFlushNeeded.value = false
            _gameControlEnabled.value = false
            _gameControlActions.value = GameControlActions()
            _directorTrack.value = null
            _directorState.value = app.linkpoint.core.scene.DirectorPlaybackState.IDLE
            _avatarComplexity.value = emptyMap()
            _controlAvatarComplexity.value = emptyMap()
            _reportedComplexity.value = emptyMap()
            _renderInfoRegion.value = null
            _loginFirstLogin.value = null // U-56: per-login; the mode state itself survives (per-account preference).

            // Private resident stores
            transactionHistory.clear()
            conversationStore.clear()
            chatHistoryStore.clear()
            muteStore.clear()
            profileStore.clear()
            groupStore.clear()
            nameStore.clear()
            directoryStore.clear()

            // Per-login scene, fetcher, and override state
            scene.clear()
            particleScene.clear()
            grassScene.clear()
            heightmap.clear()
            appearances.clear()
            attachments.clear()
            animesh.clear()
            macros.clear()
            animationPlayer.clear()
            poser.clear()
            legacyPoseAnimation = null
            animationAssets.clear()
            materialFetcher.clear()
            meshFetcher.clear()
            gestureFetcher.clear()
            ownAnimations.clear()
            materialWriter.clear()
            propertiesStore.clear()
            derenderStore.clear()
            xfer.clear()
            _environment.value = RegionEnvironment.FALLBACK
            _filterLog.value = emptyList()
            drawDistanceOverrideMeters = null
            bandwidthKbps = defaultBandwidthKbps()
            _cameraState.value = app.linkpoint.core.scene.CameraPresetSettings.DEFAULT_STATE
            unknownStreamingMethodsSeen = 0
            ownAppearance.onDisconnected()
            gameControl.clear()
            directorMachine.reset()
            avatarRenderTimes.clear()
            requestedNames.clear()
            requestedProperties.clear()
            coarse = null
            lastTeleportRequest = null
            teleportRetriesLeft = 0
            awaitingRetryStart = false
            teleportAskedAt = 0L
            arrivedAt = 0L
            consecutiveEventQueueRecoveries = 0
            controlFlags = 0L
            keyboardControlFlags = 0L
            keyboardRunning = false
            controllerControlFlags = 0L
            bodyYaw = 0f

            // Per-login identity fields
            login = null
            _agentId = null
            _sessionId = null
            voice.localAgentId = null

            // Per-login flags
            offlineMessagesRequested = false
            chatHistoryRequested = false
            orphanRecoveryDone = false
            capsSettled = CompletableDeferred()
        }
    }

    internal suspend fun teardown(preserveRecoveryFailure: Boolean = false) {
        val currentJob = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            ctx.teardownLock.withLock {
                with(ctx) {
                    if (_state.value == ConnectionState.DISCONNECTED &&
                        circuit == null &&
                        login == null &&
                        _agentId == null
                    ) {
                        return@withLock
                    }
                    errorRecoveryManager.cancelPendingTasks(
                        clearExhausted = !preserveRecoveryFailure,
                        excludeJob = if (preserveRecoveryFailure) currentJob else null,
                    )
                    if (!preserveRecoveryFailure) {
                        errorRecoveryManager.clearActiveError()
                        _recoveryState.value = SessionRecoveryState(isOnline = networkMonitor.isOnline.value)
                    }

                    // Cancel active coroutines and close circuits before clearing stores
                    // so late simulator packets cannot repopulate flows after disconnect.
                    renderInfoLoop?.stop()
                    renderInfoLoop = null
                    val activeJobs = jobs
                    jobs = mutableListOf()
                    for (i in activeJobs.indices) {
                        activeJobs.getOrNull(i)?.cancel()
                    }
                    directorTicker?.cancel()
                    directorTicker = null
                    val activeRefreshJobs = chatHistoryRefreshJobs.values.toList()
                    chatHistoryRefreshJobs.clear()
                    activeRefreshJobs.forEach { it.cancel() }
                    capsJob?.cancel()
                    capsJob = null
                    eventQueueJob?.cancel()
                    eventQueueJob = null
                    val activeCircuitJobs = circuitJobs
                    circuitJobs = mutableListOf()
                    for (i in activeCircuitJobs.indices) {
                        activeCircuitJobs.getOrNull(i)?.cancel()
                    }
                    economyRender.cancelComplexityWorker()
                    circuit?.close()
                    circuit = null
                    closeChildren()

                    centralBake.onDisconnected()
                    voice.onDisconnected()

                    // Cancel and clear all in-flight waiter maps and deferreds
                    cancelWaiters(profileWaits)
                    cancelWaiters(interestsWaits)
                    cancelWaiters(profileGroupsWaits)
                    cancelWaiters(picksWaits)
                    cancelWaiters(pickInfoWaits)
                    cancelWaiters(classifiedsWaits)
                    cancelWaiters(classifiedInfoWaits)
                    cancelWaiters(notesWaits)
                    cancelWaiters(peopleWaits)
                    cancelWaiters(placesWaits)
                    cancelWaiters(eventsWaits)
                    cancelWaiters(propertiesWaits)
                    cancelWaiters(createItemWaiters)
                    movementDone?.cancel()
                    movementDone = null
                    logoutDone?.cancel()
                    logoutDone = null
                    mapReply?.cancel()
                    mapReply = null
                    capsSettled.cancel()

                    clearSessionState()
                    _state.value = ConnectionState.DISCONNECTED
                }
            }
        }
    }

    internal fun recomputeControlFlags() {
        with(ctx) {
            var f = keyboardControlFlags or controllerControlFlags
            val moving =
                f and (AgentControl.AT_POS or AgentControl.AT_NEG or AgentControl.LEFT_POS or AgentControl.LEFT_NEG) !=
                    0L
            if (moving && (keyboardRunning || gameControl.lastActions.isRunning)) f = f or AgentControl.FAST_AT
            controlFlags = f
        }
    }

    fun setMovement(
        forward: Int,
        strafe: Int,
        up: Int = 0,
        yaw: Float = ctx.bodyYaw,
        fly: Boolean = false,
        fast: Boolean = true,
    ) {
        with(ctx) {
            var f = 0L
            if (forward > 0) {
                f = f or AgentControl.AT_POS
            } else if (forward < 0) {
                f = f or AgentControl.AT_NEG
            }
            if (strafe > 0) {
                f = f or AgentControl.LEFT_POS
            } else if (strafe < 0) {
                f = f or AgentControl.LEFT_NEG
            }
            if (up > 0) {
                f = f or AgentControl.UP_POS
            } else if (up < 0) {
                f = f or AgentControl.UP_NEG
            }
            if (fly) f = f or AgentControl.FLY
            keyboardControlFlags = f
            keyboardRunning = fast && forward != 0
            gameControl.feedKeyboard(f, keyboardRunning)
            recomputeControlFlags()
            bodyYaw = yaw
            if (_state.value == ConnectionState.CONNECTED) sendAgentUpdate()
        }
    }

    fun feedGameControlInput(
        axes: List<Float>,
        buttons: Set<GameControlButton>,
    ) {
        with(ctx) {
            gameControl.feedNormalized(axes, buttons)
            controllerControlFlags = gameControl.lastActions.controlFlags
            _gameControlActions.value = gameControl.lastActions
            recomputeControlFlags()
            if (_state.value == ConnectionState.CONNECTED) {
                sendAgentUpdate()
                maybeSendGameControlData()
            }
        }
    }

    fun setGameControlMode(mode: GameControlMode) {
        with(ctx) {
            gameControl.setMode(mode)
            maybeSendGameControlData()
        }
    }

    fun setViewerMode(mode: ViewerMode) {
        with(ctx) {
            applyViewerMode(_viewerMode.value.copy(mode = mode))
        }
    }

    fun loadViewerMode(text: String?) {
        with(ctx) {
            applyViewerMode(if (text == null) ViewerModeState.fresh() else ViewerModeState.parse(text))
        }
    }

    fun viewerModeText(): String =
        with(ctx) {
            _viewerMode.value.serialize()
        }

    internal fun applyViewerMode(state: ViewerModeState) {
        with(ctx) {
            val changed = state.mode != _viewerMode.value.mode
            _viewerMode.value = state
            if (changed && _state.value == ConnectionState.CONNECTED) sendAgentUpdate()
        }
    }

    fun setGameControlCursorPosition(
        pixelX: Int,
        pixelY: Int,
        rectWidth: Int,
        rectHeight: Int,
    ) {
        with(ctx) {
            gameControl.setCursorPosition(pixelX, pixelY, rectWidth, rectHeight)
            maybeSendGameControlData()
        }
    }

    fun setGameControlCursorButtons(
        leftDown: Boolean,
        rightDown: Boolean,
    ) {
        with(ctx) {
            gameControl.setCursorButtons(leftDown, rightDown)
            maybeSendGameControlData()
        }
    }

    fun sitOnGround() {
        with(ctx) {
            requireConnected()
            sendAgentUpdate(AgentControl.SIT_ON_GROUND)
        }
    }

    fun standUp() {
        with(ctx) {
            requireConnected()
            sendAgentUpdate(AgentControl.STAND_UP)
        }
    }

    fun requestSitOnObject(
        targetId: Uuid,
        offset: FloatArray? = null,
    ) {
        with(ctx) {
            requireConnected()
            val o = offset ?: floatArrayOf(0f, 0f, 0f)
            circuit?.send(
                Messages.agentRequestSit(
                    agentId,
                    sessionId,
                    targetId,
                    o.getOrElse(0) {
                        0f
                    },
                    o.getOrElse(1) { 0f },
                    o.getOrElse(2) { 0f },
                ),
            )
        }
    }

    internal fun maybeSendGameControlData() {
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return
            if (!_gameControlEnabled.value) return
            val currentAgentId = _agentId ?: return
            val currentSessionId = _sessionId ?: return
            val state = gameControl.pollSend(clock()) ?: return
            val packet = gameControl.nextPacket()
            circuit?.send(
                Messages.gameControlData(
                    currentAgentId,
                    currentSessionId,
                    packet,
                    state.mode.wire,
                    state.axes,
                    state.buttons,
                    state.semanticAxes,
                    state.semanticButtons,
                ),
            )
        }
    }

    internal fun sendAgentUpdate(extraFlags: Long = 0L) {
        with(ctx) {
            val currentAgentId = _agentId ?: return
            val currentSessionId = _sessionId ?: return
            val p = _region.value?.position
            // U-66 (D66.9): while the Director plays, the camera centre follows
            // the playback camera (the official viewer's AgentUpdate behaviour —
            // the sim streams objects around the view, so a far-flung keyframe
            // still streams); otherwise the avatar position, unchanged.
            val cam = if (directorMachine.isActive) _cameraState.value.position else null
            val x = cam?.x ?: p?.get(0) ?: 128f
            val y = cam?.y ?: p?.get(1) ?: 128f
            val z = cam?.z ?: p?.get(2) ?: 30f
            // U-56: the far value is the active mode's draw distance — the
            // sim streams against it, so a simplified short draw distance
            // must flow through here or the sim keeps sending the full set.
            circuit?.send(
                Messages.agentUpdate(
                    currentAgentId,
                    currentSessionId,
                    x,
                    y,
                    z,
                    farMeters = automation.drawDistanceMeters(),
                    controlFlags =
                        controlFlags or extraFlags,
                    bodyYaw = bodyYaw,
                ),
            )
        }
    }

    internal fun followOwnAvatar() {
        with(ctx) {
            val currentAgentId = _agentId ?: return
            val me = scene.findByFullId(currentAgentId)?.takeIf { it.parentId == 0L } ?: return
            val p = _region.value?.position
            val x = me.position.x
            val y = me.position.y
            val z = me.position.z
            if (p != null &&
                kotlin.math.abs(p[0] - x) < 0.01f &&
                kotlin.math.abs(p[1] - y) < 0.01f &&
                kotlin.math.abs(p[2] - z) < 0.01f
            ) {
                return
            }
            _region.update { it?.copy(position = floatArrayOf(x, y, z)) }
        }
    }

    internal suspend fun agentUpdateLoop() {
        with(ctx) {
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
    }

    internal suspend fun watchdog() {
        with(ctx) {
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
    }
}
