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
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.scene.AoToggle
import app.linkpoint.core.scene.JointPose
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class SessionDirectorPoserDelegate(
    private val ctx: SessionContext,
) {
    fun setDirectorTrack(track: app.linkpoint.core.scene.DirectorTrack): Boolean {
        return with(ctx) {
            if (!track.isValid()) {
                _notices.tryEmit(ViewerNotice.Error("Director track is not valid: ${track.validate().firstOrNull()}"))
                return false
            }
            directorMachine.setTrack(track)?.let { _cameraState.value = it }
            _directorTrack.value = track
            _directorState.value = directorMachine.state
            return true
        }
    }

    fun captureDirectorKeyframe(
        timeSeconds: Double,
        durationSeconds: Double = app.linkpoint.core.scene.DirectorKeyframe.DEFAULT_SEGMENT_SECONDS,
    ): Boolean {
        return with(ctx) {
            val track =
                _directorTrack.value ?: run {
                    _notices.tryEmit(ViewerNotice.Error("No Director track"))
                    return false
                }
            val keyframe =
                app.linkpoint.core.scene.DirectorKeyframe.fromCameraState(
                    _cameraState.value,
                    timeSeconds,
                    durationSeconds,
                )
            val next = track.addKeyframe(keyframe, timeSeconds)
            if (!next.isValid()) {
                _notices.tryEmit(
                    ViewerNotice.Error("Keyframe at $timeSeconds s is not valid: ${next.validate().firstOrNull()}"),
                )
                return false
            }
            return setDirectorTrack(next)
        }
    }

    fun playDirectorTrack(
        loop: Boolean = false,
        startDelayMs: Long = app.linkpoint.core.scene.DirectorPlaybackMachine.DEFAULT_START_DELAY_MS,
    ): Boolean {
        return with(ctx) {
            val track =
                _directorTrack.value ?: run {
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
    }

    fun stopDirectorPlayback() {
        with(ctx) {
            directorMachine.stop()?.let { _cameraState.value = it }
            _directorState.value = directorMachine.state
        }
    }

    fun scrubDirectorTo(timeSeconds: Double): Boolean {
        return with(ctx) {
            if (directorMachine.track == null) {
                val track = _directorTrack.value ?: return false
                directorMachine.setTrack(track)
            }
            val frame =
                directorMachine.scrubTo(timeSeconds, _cameraState.value) ?: run {
                    directorMachine.lastDenial?.let { _notices.tryEmit(ViewerNotice.Error(it)) }
                    return false
                }
            _cameraState.value = frame
            _directorState.value = directorMachine.state
            ensureDirectorTicker()
            return true
        }
    }

    fun resumeDirectorPlayback(): Boolean {
        return with(ctx) {
            if (!directorMachine.resume()) return false
            _directorState.value = directorMachine.state
            ensureDirectorTicker()
            return true
        }
    }

    fun setDirectorLiveLock(target: app.linkpoint.core.scene.DirectorLockTarget?): Boolean {
        return with(ctx) {
            if (!directorMachine.setLiveLock(target)) {
                directorMachine.lastDenial?.let { _notices.tryEmit(ViewerNotice.Error(it)) }
                return false
            }
            _directorState.value = directorMachine.state
            if (target != null) ensureDirectorTicker()
            return true
        }
    }

    fun directorFrameIndexAt(
        nowMs: Long,
        fps: Int,
    ): Long =
        with(ctx) {
            directorMachine.frameIndexAt(nowMs, fps)
        }

    internal fun endDirectorPlayback() {
        with(ctx) {
            directorMachine.endForTeleport()?.let { _cameraState.value = it }
            _directorState.value = directorMachine.state
        }
    }

    internal fun ensureDirectorTicker() {
        with(ctx) {
            if (directorTicker?.isActive == true) return
            directorTicker =
                scope.launch {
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
    }

    internal fun avatarRootPosition(id: Uuid): app.linkpoint.core.scene.Vec3? {
        return with(ctx) {
            if (id == agentId) {
                val p = _region.value?.position ?: return null
                return app.linkpoint.core.scene
                    .Vec3(p[0], p[1], p[2])
            }
            val n = _nearby.value.firstOrNull { it.id == id } ?: return null
            return app.linkpoint.core.scene
                .Vec3(n.x.toFloat(), n.y.toFloat(), n.z.toFloat())
        }
    }

    fun posedPose(
        subjectId: Uuid,
        now: Double = ctx.inventoryDelegate.animationNow(),
    ): Map<String, JointPose> =
        with(ctx) {
            poser.posedPose(subjectId, animationPlayer.pose(subjectId, now), now)
        }

    fun startPosing(subjectId: Uuid = ctx.agentId) {
        with(ctx) {
            poser.session(subjectId)
        }
    }

    fun stopPosing(subjectId: Uuid = ctx.agentId) {
        with(ctx) {
            poser.remove(subjectId)
        }
    }

    fun isPosing(subjectId: Uuid = ctx.agentId): Boolean =
        with(ctx) {
            poser.sessionOrNull(subjectId) != null
        }

    fun setPoserJointRotation(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Quat,
        zeroBase: Boolean = false,
    ): Boolean =
        with(ctx) {
            poser.setJointRotation(subjectId, jointName, delta, zeroBase)
        }

    fun setPoserJointPosition(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Vec3?,
    ): Boolean =
        with(ctx) {
            poser.setJointPosition(subjectId, jointName, delta)
        }

    fun setPoserJointScale(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
        delta: Vec3?,
    ): Boolean =
        with(ctx) {
            poser.setJointScale(subjectId, jointName, delta)
        }

    fun clearPoserJoint(
        subjectId: Uuid = ctx.agentId,
        jointName: String,
    ): Boolean =
        with(ctx) {
            poser.clearJoint(subjectId, jointName)
        }

    fun clearPoserJoints(subjectId: Uuid = ctx.agentId) =
        with(ctx) {
            poser.clearJoints(subjectId)
        }

    fun mirrorPoserJointTo(
        subjectId: Uuid = ctx.agentId,
        fromJoint: String,
        toJoint: String,
    ): Boolean =
        with(ctx) {
            poser.mirrorJointTo(
                subjectId,
                fromJoint,
                toJoint,
                animationPlayer.pose(subjectId, inventoryDelegate.animationNow()),
            )
        }

    fun clonePoserJointTo(
        subjectId: Uuid = ctx.agentId,
        fromJoint: String,
        toJoint: String,
    ): Boolean =
        with(ctx) {
            poser.cloneJointTo(
                subjectId,
                fromJoint,
                toJoint,
                animationPlayer.pose(subjectId, inventoryDelegate.animationNow()),
            )
        }

    fun swapPoserJoints(
        subjectId: Uuid = ctx.agentId,
        aJoint: String,
        bJoint: String,
    ): Boolean =
        with(ctx) {
            poser.swapJoints(
                subjectId,
                aJoint,
                bJoint,
                animationPlayer.pose(subjectId, inventoryDelegate.animationNow()),
            )
        }

    fun undoPoserChange(subjectId: Uuid = ctx.agentId): Boolean =
        with(ctx) {
            poser.sessionOrNull(subjectId)?.undo() ?: false
        }

    fun redoPoserChange(subjectId: Uuid = ctx.agentId): Boolean =
        with(ctx) {
            poser.sessionOrNull(subjectId)?.redo() ?: false
        }

    fun poserToRest(subjectId: Uuid = ctx.agentId) =
        with(ctx) {
            poser.toRest(subjectId, animationPlayer.pose(subjectId, inventoryDelegate.animationNow()))
        }

    fun capturePoseMotionStates(subjectId: Uuid = ctx.agentId) =
        with(ctx) {
            poser.captureMotionStates(
                subjectId,
                animationPlayer.playingStartedAt(subjectId),
                inventoryDelegate.animationNow(),
            )
        }

    fun poseMotionStates(subjectId: Uuid = ctx.agentId) =
        with(ctx) {
            poser.sessionOrNull(subjectId)?.motionStates ?: emptyList()
        }

    fun savePose(subjectId: Uuid = ctx.agentId): String =
        with(ctx) {
            Llsd.toXml(poser.savePose(subjectId))
        }

    fun loadPose(
        subjectId: Uuid = ctx.agentId,
        xml: String,
    ): Boolean {
        return with(ctx) {
            val record = runCatching { Llsd.parseXml(xml) as? Map<String, Any?> }.getOrNull() ?: return false
            return poser.loadPose(subjectId, record, animationPlayer.pose(subjectId, inventoryDelegate.animationNow()))
        }
    }

    fun startPoseAnimations(subjectId: Uuid = ctx.agentId) {
        with(ctx) {
            if (subjectId != agentId) return // only self can ask the sim to start animations
            val states = poser.sessionOrNull(subjectId)?.motionStates ?: return
            if (states.isEmpty()) return
            areaSearch.sendOwnAnimations(
                states.map {
                    app.linkpoint.core.scene
                        .AoToggle(it.motionId, true)
                },
            )
        }
    }

    fun setLegacyPoseAnimation(id: Uuid?) {
        with(ctx) {
            if (id == legacyPoseAnimation) return
            val toggles = ArrayList<app.linkpoint.core.scene.AoToggle>()
            legacyPoseAnimation?.let {
                toggles +=
                    app.linkpoint.core.scene
                        .AoToggle(it, false)
            }
            id?.let {
                toggles +=
                    app.linkpoint.core.scene
                        .AoToggle(it, true)
            }
            legacyPoseAnimation = id
            areaSearch.sendOwnAnimations(toggles)
        }
    }

    fun legacyPoseAnimation(): Uuid? =
        with(ctx) {
            legacyPoseAnimation
        }

    fun savePoserPreset(
        name: String,
        subjectId: Uuid = ctx.agentId,
    ) {
        with(ctx) {
            require(name.isNotBlank()) { "preset name must not be blank" }
            poserPresets[name] = poser.savePose(subjectId)
        }
    }

    fun loadPoserPreset(
        name: String,
        subjectId: Uuid = ctx.agentId,
    ): Boolean {
        return with(ctx) {
            val record = poserPresets[name] ?: return false
            return poser.loadPose(subjectId, record, animationPlayer.pose(subjectId, inventoryDelegate.animationNow()))
        }
    }

    fun deletePoserPreset(name: String): Boolean =
        with(ctx) {
            poserPresets.remove(name) != null
        }

    fun poserPresets(): Set<String> =
        with(ctx) {
            poserPresets.keys.toSet()
        }

    fun setPhotoSettings(settings: PhotoSettings) {
        with(ctx) {
            _photoSettings.value = settings
        }
    }

    fun updatePhotoSettings(transform: (PhotoSettings) -> PhotoSettings) {
        with(ctx) {
            _photoSettings.value = transform(_photoSettings.value)
        }
    }

    suspend fun findUuidByName(fullName: String): Uuid? {
        return with(ctx) {
            nameStore.findByName(fullName)?.let { return it.id }
            val hits = social.searchPeople(fullName) ?: return null
            return hits.firstOrNull { it.fullName.equals(fullName.trim(), ignoreCase = true) }?.id
        }
    }
}
