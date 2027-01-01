package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.TeleportPhase
import app.linkpoint.core.model.TeleportSessionState
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.MapBlockInfo
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Outgoing
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

internal const val TELEPORT_LOOKUP_TIMEOUT_MS = 15_000L
internal const val TELEPORT_OVERALL_TIMEOUT_MS = 60_000L
internal const val TELEPORT_COMPLETION_CLEAR_DELAY_MS = 500L
internal const val TELEPORT_STALE_RETRY_DELAY_MS = 1_000L

private const val STEP_INITIATING = 15
private const val STEP_CONTACTING = 40
private const val STEP_PREPARING = 65
private const val STEP_ARRIVING = 90
private const val STEP_COMPLETED = 100
private const val REGION_GRID_METERS = 256L
private const val REGION_HANDLE_SHIFT = 32

/** Typed destination for a single coordinated teleport attempt. */
internal sealed class TeleportTarget {
    abstract val destination: String

    data class Region(
        val regionName: String,
        val x: Float = 128f,
        val y: Float = 128f,
        val z: Float = 30f,
    ) : TeleportTarget() {
        override val destination: String get() = regionName
    }

    data class Home(
        override val destination: String = "Home",
    ) : TeleportTarget()

    data class Landmark(
        val landmarkId: Uuid,
        override val destination: String,
    ) : TeleportTarget()

    data class Lure(
        val lureId: Uuid,
        override val destination: String,
    ) : TeleportTarget()

    data class Manual(
        override val destination: String,
    ) : TeleportTarget()
}

/**
 * Coordinates the full teleport lifecycle with monotonic attempt IDs, typed targets,
 * lookup binding, overall timeout enforcement, cancellation transmission, and
 * OpenSim stale-presence retry handling.
 */
@Suppress("TooManyFunctions")
internal class TeleportCoordinator(
    private val ctx: SessionContext,
) {
    private val attemptCounter = atomic(0L)

    @Volatile internal var lookupTimeoutMs: Long = TELEPORT_LOOKUP_TIMEOUT_MS

    @Volatile internal var overallTimeoutMs: Long = TELEPORT_OVERALL_TIMEOUT_MS

    @Volatile internal var completionClearDelayMs: Long = TELEPORT_COMPLETION_CLEAR_DELAY_MS

    @Volatile internal var activeAttemptId: Long = 0L
        private set

    @Volatile internal var currentTarget: TeleportTarget? = null
        private set

    @Volatile private var activeLookupAttemptId: Long = 0L

    @Volatile private var activeLookupDeferred: CompletableDeferred<List<MapBlockInfo>>? = null

    @Volatile private var pendingRequestJob: Job? = null

    @Volatile private var overallTimeoutJob: Job? = null

    @Volatile private var completionClearJob: Job? = null

    @Volatile internal var lastTeleportRequest: Outgoing? = null
        private set

    @Volatile private var teleportRetriesLeft: Int = 0

    @Volatile private var retriedAt: Long = -STALE_FAILURE_WINDOW_MS

    @Volatile private var awaitingRetryStart: Boolean = false

    @Volatile private var teleportAskedAt: Long = 0L

    internal val isInFlight: Boolean
        get() = teleportAskedAt != 0L && ctx.clock() - teleportAskedAt < overallTimeoutMs

    internal val hasPendingAutoRetry: Boolean
        get() = lastTeleportRequest != null && teleportRetriesLeft > 0

    fun startTeleportSession(destination: String): TeleportSessionState =
        startAttempt(TeleportTarget.Manual(destination)).second

    fun updateTeleportProgress(
        phase: TeleportPhase,
        stepPercent: Int,
        statusText: String,
        regionName: String? = null,
    ) {
        val cur = ctx._teleportSession.value
        val validPercent = stepPercent.coerceIn(0, STEP_COMPLETED)
        ctx._teleportSession.value =
            if (cur == null) {
                TeleportSessionState(
                    active = true,
                    destination = regionName ?: ctx.t(StringKeys.SESSION_TELEPORT_DESTINATION),
                    regionName = regionName,
                    phase = phase,
                    stepPercent = validPercent,
                    statusText = statusText,
                    startedAt = ctx.clock(),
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

    fun failTeleportSession(
        reason: String,
        expectedAttemptId: Long? = null,
    ) {
        if (expectedAttemptId != null && activeAttemptId != expectedAttemptId) return
        cancelTimersAndLookup()
        clearInFlightRequest()
        val cur = ctx._teleportSession.value
        ctx._teleportSession.value =
            if (cur == null) {
                TeleportSessionState(
                    active = true,
                    destination = ctx.t(StringKeys.SESSION_TELEPORT_DESTINATION),
                    phase = TeleportPhase.FAILED,
                    stepPercent = 0,
                    statusText = ctx.t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                    error = reason,
                    startedAt = ctx.clock(),
                )
            } else {
                cur.copy(
                    phase = TeleportPhase.FAILED,
                    statusText = ctx.t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                    error = reason,
                )
            }
    }

    fun completeTeleportSession(regionName: String? = null) {
        val cur = ctx._teleportSession.value ?: return
        val completedAttemptId = activeAttemptId
        cancelTimersAndLookup()
        clearInFlightRequest()
        ctx._teleportSession.value =
            cur.copy(
                phase = TeleportPhase.COMPLETED,
                stepPercent = STEP_COMPLETED,
                statusText = ctx.t(StringKeys.SESSION_TELEPORT_ARRIVED),
                regionName = regionName ?: cur.regionName,
                completedAt = ctx.clock(),
            )
        completionClearJob?.cancel()
        completionClearJob =
            ctx.scope.launch {
                delay(completionClearDelayMs)
                if (activeAttemptId == completedAttemptId) {
                    ctx._teleportSession.value = null
                }
            }
    }

    fun cancelTeleportSession() {
        val current = ctx._teleportSession.value
        val shouldTransmitCancel =
            isInFlight ||
                (
                    current != null &&
                        current.active &&
                        current.phase != TeleportPhase.COMPLETED &&
                        current.phase != TeleportPhase.FAILED &&
                        current.phase != TeleportPhase.CANCELLED
                )
        if (shouldTransmitCancel && ctx.selfId != null) {
            ctx.circuit?.send(Messages.teleportCancel(ctx.agentId, ctx.sessionId))
        }
        activeAttemptId = attemptCounter.incrementAndGet()
        cancelTimersAndLookup()
        completionClearJob?.cancel()
        completionClearJob = null
        clearInFlightRequest()
        currentTarget = null
        ctx._teleportSession.value = null
        ctx.connection.processPendingChildren()
    }

    fun retryTeleport() {
        val current = ctx._teleportSession.value
        val target = currentTarget ?: current?.destination?.let { TeleportTarget.Manual(it) } ?: return
        when (target) {
            is TeleportTarget.Home -> teleportHome()
            is TeleportTarget.Landmark -> teleportToLandmark(target.landmarkId)
            is TeleportTarget.Lure -> teleportToLure(target.lureId, target.destination)
            is TeleportTarget.Region -> launchRegionRetry(target)
            is TeleportTarget.Manual -> retryManualTarget(target)
        }
    }

    suspend fun teleport(
        regionName: String,
        x: Float = 128f,
        y: Float = 128f,
        z: Float = 30f,
    ) {
        ctx.requireConnected()
        val trimmed = regionName.trim()
        val target = TeleportTarget.Region(trimmed, x, y, z)
        val (attemptId, _) = startAttempt(target, excludeJob = currentCoroutineContext()[Job])
        val wait = CompletableDeferred<List<MapBlockInfo>>()
        activeLookupAttemptId = attemptId
        activeLookupDeferred = wait
        ctx.circuit!!.send(Messages.mapNameRequest(ctx.agentId, ctx.sessionId, trimmed))
        val blocks =
            try {
                withTimeoutOrNull(lookupTimeoutMs) { wait.await() }
            } finally {
                if (activeLookupAttemptId == attemptId) {
                    activeLookupDeferred = null
                }
            }
        if (activeAttemptId != attemptId) return
        if (blocks == null) {
            val err = HttpException("The grid did not answer the region lookup")
            failTeleportSession(err.message ?: "The grid did not answer the region lookup", attemptId)
            throw err
        }
        val block = blocks.firstOrNull { it.name.equals(trimmed, true) }
        if (block == null) {
            val err = IllegalArgumentException("No region named \"$regionName\"")
            failTeleportSession(err.message ?: "No region named \"$regionName\"", attemptId)
            throw err
        }
        val handle = ((block.x * REGION_GRID_METERS) shl REGION_HANDLE_SHIFT) or (block.y * REGION_GRID_METERS)
        ctx.connection.settleChildren()
        if (activeAttemptId != attemptId) return
        sendTeleportRequest(
            attemptId,
            Messages.teleportLocationRequest(ctx.agentId, ctx.sessionId, handle, x, y, z),
        )
    }

    fun teleportHome() {
        ctx.requireConnected()
        val (attemptId, _) = startAttempt(TeleportTarget.Home())
        launchPreparedRequest(attemptId) {
            Messages.teleportHome(ctx.agentId, ctx.sessionId)
        }
    }

    fun teleportToLandmark(landmarkId: Uuid) {
        ctx.requireConnected()
        val label = resolveLandmarkLabel(landmarkId)
        val (attemptId, _) = startAttempt(TeleportTarget.Landmark(landmarkId, label))
        launchPreparedRequest(attemptId) {
            Messages.teleportLandmark(ctx.agentId, ctx.sessionId, landmarkId)
        }
    }

    internal fun teleportToLure(
        lureId: Uuid,
        destination: String,
    ) {
        ctx.requireConnected()
        val label = destination.ifBlank { ctx.t(StringKeys.SESSION_TELEPORT_DESTINATION) }
        val (attemptId, _) = startAttempt(TeleportTarget.Lure(lureId, label))
        launchPreparedRequest(attemptId) {
            Messages.teleportLureRequest(ctx.agentId, ctx.sessionId, lureId)
        }
    }

    internal fun onMapBlocks(blocks: List<MapBlockInfo>) {
        val lookupAttempt = activeLookupAttemptId
        val deferred = activeLookupDeferred ?: return
        if (lookupAttempt != activeAttemptId) {
            activeLookupDeferred = null
            return
        }
        activeLookupDeferred = null
        deferred.complete(blocks)
    }

    internal fun onTeleportStart() {
        awaitingRetryStart = false
        updateTeleportProgress(
            TeleportPhase.CONTACTING,
            STEP_CONTACTING,
            ctx.t(StringKeys.SESSION_TELEPORT_CONTACTING),
        )
        ctx._notices.tryEmit(ViewerNotice.Teleport(ctx.t(StringKeys.SESSION_TELEPORT_STARTED)))
    }

    internal fun onTeleportProgress(message: String) {
        val currentPct = ctx._teleportSession.value?.stepPercent ?: STEP_CONTACTING
        val nextPct = if (currentPct < STEP_PREPARING) STEP_PREPARING else currentPct
        val msg = message.ifBlank { "Preparing avatar transfer..." }
        updateTeleportProgress(TeleportPhase.PREPARING, nextPct, msg)
        ctx._notices.tryEmit(
            ViewerNotice.Teleport(message.ifBlank { ctx.t(StringKeys.SESSION_TELEPORT_TELEPORTING) }),
        )
    }

    internal fun onTeleportFailed(reason: String) {
        if (awaitingRetryStart && ctx.clock() - retriedAt < STALE_FAILURE_WINDOW_MS) {
            // OpenSim reports the abandoned first attempt as failed before it starts the one we re-requested
            // (it handles the new request only once the old transfer has timed out).
            awaitingRetryStart = false
            updateTeleportProgress(
                TeleportPhase.CONTACTING,
                STEP_CONTACTING,
                ctx.t(StringKeys.SESSION_TELEPORT_CONTINUING),
            )
            ctx._notices.tryEmit(ViewerNotice.Teleport(ctx.t(StringKeys.SESSION_TELEPORT_CONTINUING)))
        } else {
            failTeleportSession(reason)
            ctx._notices.tryEmit(
                ViewerNotice.Error(
                    ctx.t(
                        StringKeys.SESSION_TELEPORT_FAILED,
                        mapOf("reason" to reason),
                    ),
                ),
            )
            ctx.connection.processPendingChildren()
        }
    }

    internal fun onTeleportLocal(position: FloatArray) {
        // Same region, new spot: our position (which is also the camera we report) must follow.
        cancelTimersAndLookup()
        clearInFlightRequest()
        ctx._region.update { it?.copy(position = position) }
        ctx.connection.sendAgentUpdate()
        if (ctx._teleportSession.value != null) {
            completeTeleportSession()
        }
        ctx._notices.tryEmit(ViewerNotice.Teleport(ctx.t(StringKeys.SESSION_TELEPORT_WITHIN_REGION)))
        ctx.connection.processPendingChildren()
    }

    @Suppress("TooGenericExceptionCaught")
    internal suspend fun onTeleportFinish(
        ip: String,
        port: Int,
        seed: String,
        code: Int,
    ) {
        val attemptId = activeAttemptId
        overallTimeoutJob?.cancel()
        overallTimeoutJob = null
        ctx._notices.tryEmit(ViewerNotice.Teleport(ctx.t(StringKeys.SESSION_TELEPORT_ARRIVING)))
        updateTeleportProgress(
            TeleportPhase.ARRIVING,
            STEP_ARRIVING,
            ctx.t(StringKeys.SESSION_TELEPORT_ARRIVING_PROGRESS),
        )
        val retry = lastTeleportRequest?.takeIf { teleportRetriesLeft > 0 }
        try {
            // With a retry available, do not wait the full handshake budget on a connection that is not going to work.
            val timeout =
                if (retry != null) {
                    minOf(ctx.handshakeTimeoutMs, TELEPORT_ARRIVAL_TIMEOUT_MS)
                } else {
                    ctx.handshakeTimeoutMs
                }
            ctx.connection.enterSimulator(ip, port, seed, timeout, circuitCode = code)
            lastTeleportRequest = null
            teleportRetriesLeft = 0
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            if (retry != null && teleportRetriesLeft > 0 && activeAttemptId == attemptId) {
                teleportRetriesLeft--
                ctx._notices.tryEmit(ViewerNotice.Teleport(ctx.t(StringKeys.SESSION_TELEPORT_RETRYING)))
                updateTeleportProgress(
                    TeleportPhase.CONTACTING,
                    STEP_CONTACTING,
                    ctx.t(StringKeys.SESSION_TELEPORT_RETRYING),
                )
                delay(TELEPORT_STALE_RETRY_DELAY_MS)
                if (activeAttemptId != attemptId) return
                teleportAskedAt = ctx.clock()
                retriedAt = ctx.clock()
                awaitingRetryStart = true
                armOverallTimeout(attemptId)
                ctx.circuit?.send(retry)
            } else {
                val reason = (ex as? HttpException)?.localized?.let { ctx.t(it) } ?: ex.message
                failTeleportSession(reason ?: ctx.t(StringKeys.SESSION_TELEPORT_FAILED_GENERIC))
                ctx._notices.tryEmit(
                    ViewerNotice.Error(
                        ctx.t(
                            StringKeys.SESSION_TELEPORT_FAILED,
                            mapOf("reason" to (reason ?: "")),
                        ),
                    ),
                )
            }
        }
    }

    internal fun onSimulatorEntered() {
        teleportAskedAt = 0L
    }

    internal fun resetOnTeardown() {
        activeAttemptId = attemptCounter.incrementAndGet()
        cancelTimersAndLookup()
        completionClearJob?.cancel()
        completionClearJob = null
        clearInFlightRequest()
        currentTarget = null
        ctx._teleportSession.value = null
    }

    private fun startAttempt(
        target: TeleportTarget,
        excludeJob: Job? = null,
    ): Pair<Long, TeleportSessionState> {
        val attemptId = attemptCounter.incrementAndGet()
        activeAttemptId = attemptId
        currentTarget = target
        cancelTimersAndLookup(excludeJob)
        completionClearJob?.cancel()
        completionClearJob = null
        clearInFlightRequest()
        // U-66 (D66.1): a teleport ends Director playback — positions are
        // global, and the camera returns to its pre-play view.
        ctx.directorPoser.endDirectorPlayback()
        val state =
            TeleportSessionState(
                active = true,
                destination = target.destination,
                phase = TeleportPhase.INITIATING,
                stepPercent = STEP_INITIATING,
                statusText = ctx.t(StringKeys.SESSION_TELEPORT_RESOLVING, mapOf("destination" to target.destination)),
                startedAt = ctx.clock(),
            )
        ctx._teleportSession.value = state
        return attemptId to state
    }

    private fun launchPreparedRequest(
        attemptId: Long,
        buildMessage: () -> Outgoing,
    ) {
        pendingRequestJob?.cancel()
        pendingRequestJob =
            ctx.scope.launch {
                ctx.connection.settleChildren()
                if (activeAttemptId != attemptId) return@launch
                sendTeleportRequest(attemptId, buildMessage())
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchRegionRetry(target: TeleportTarget.Region) {
        pendingRequestJob?.cancel()
        pendingRequestJob =
            ctx.scope.launch {
                try {
                    teleport(target.regionName, target.x, target.y, target.z)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failTeleportSession(e.message ?: "Teleport failed")
                }
            }
    }

    private fun retryManualTarget(target: TeleportTarget.Manual) {
        if (target.destination.equals("home", ignoreCase = true) && ctx._state.value == ConnectionState.CONNECTED) {
            teleportHome()
            return
        }
        startAttempt(target)
        if (ctx._state.value == ConnectionState.CONNECTED) {
            launchRegionRetry(TeleportTarget.Region(target.destination))
        }
    }

    private fun sendTeleportRequest(
        attemptId: Long,
        msg: Outgoing,
    ) {
        if (activeAttemptId != attemptId) return
        ctx.connection.setMovement(0, 0, 0, fly = false)
        lastTeleportRequest = msg
        teleportRetriesLeft = 1
        teleportAskedAt = ctx.clock()
        armOverallTimeout(attemptId)
        ctx.circuit?.send(msg)
    }

    private fun armOverallTimeout(attemptId: Long) {
        overallTimeoutJob?.cancel()
        overallTimeoutJob =
            ctx.scope.launch {
                delay(overallTimeoutMs)
                onOverallTimeout(attemptId)
            }
    }

    private fun onOverallTimeout(attemptId: Long) {
        val phase = ctx._teleportSession.value?.phase
        val isActiveAttempt =
            activeAttemptId == attemptId &&
                phase != null &&
                phase != TeleportPhase.COMPLETED &&
                phase != TeleportPhase.FAILED &&
                phase != TeleportPhase.CANCELLED
        if (isActiveAttempt) {
            val reason = "Teleport timed out"
            failTeleportSession(reason, attemptId)
            ctx._notices.tryEmit(
                ViewerNotice.Error(
                    ctx.t(StringKeys.SESSION_TELEPORT_FAILED, mapOf("reason" to reason)),
                ),
            )
            ctx.connection.processPendingChildren()
        }
    }

    private fun cancelTimersAndLookup(excludeJob: Job? = null) {
        val pending = pendingRequestJob
        if (pending != null && pending != excludeJob) {
            pending.cancel()
            pendingRequestJob = null
        } else if (pending == null) {
            pendingRequestJob = null
        }
        overallTimeoutJob?.cancel()
        overallTimeoutJob = null
        activeLookupDeferred?.cancel()
        activeLookupDeferred = null
    }

    private fun clearInFlightRequest() {
        teleportAskedAt = 0L
        lastTeleportRequest = null
        teleportRetriesLeft = 0
        awaitingRetryStart = false
    }

    private fun resolveLandmarkLabel(landmarkId: Uuid): String =
        ctx._inventory.value.items.values
            .asSequence()
            .flatten()
            .firstOrNull { it.assetId == landmarkId || it.id == landmarkId }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?: ctx.t(StringKeys.SESSION_TELEPORT_DESTINATION)
}
