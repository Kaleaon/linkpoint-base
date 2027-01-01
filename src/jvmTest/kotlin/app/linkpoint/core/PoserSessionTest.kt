package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.scene.DepthOfFieldSettings
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.ShadowDistanceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * U-53 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): the poser verbs drive the session's poser, the legacy
 * pose animation goes out as batched AgentAnimation toggles on the wire,
 * and the photo settings flow updates. The poser itself sends no wire
 * traffic — only the legacy pose path does (Firestorm's `FSPose`).
 */
class PoserSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val poseAnim = Uuid(2001L, 1L)
    private val poseAnim2 = Uuid(2002L, 1L)

    /** Every (animation, start) toggle the session sent, in send order. */
    private fun sentToggles(socket: ScriptedSocket): List<Pair<Uuid, Boolean>> {
        val out = mutableListOf<Pair<Uuid, Boolean>>()
        for (bytes in socket.sent) {
            val decoded = PacketCodec.decode(bytes)
            if (decoded.messageId != Msg.AgentAnimation) continue
            val r = WireReader(decoded.body)
            r.uuid()
            r.uuid()
            val count = r.u8()
            repeat(count) { out += r.uuid() to r.bool() }
        }
        return out
    }

    /** The number of AgentAnimation messages the session sent. */
    private fun sentAnimationMessages(socket: ScriptedSocket): Int =
        socket.sent.count { PacketCodec.decode(it).messageId == Msg.AgentAnimation }

    private fun awaitToggle(
        what: String,
        socket: ScriptedSocket,
        toggle: Pair<Uuid, Boolean>,
    ) = await(what) { sentToggles(socket).contains(toggle) }

    private fun rotZ(degrees: Float): Quat {
        val half = degrees * (3.14159265f / 180f) / 2f
        return Quat(0f, 0f, kotlin.math.sin(half), kotlin.math.cos(half))
    }

    private fun close(
        a: Quat,
        b: Quat,
        eps: Float = 1e-5f,
    ): Boolean = abs(a.x - b.x) < eps && abs(a.y - b.y) < eps && abs(a.z - b.z) < eps && abs(a.w - b.w) < eps

    @Test fun legacyPoseAnimationSendsBatchedToggles() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                // Set a pose animation: one START toggle, one message.
                session.setLegacyPoseAnimation(poseAnim)
                awaitToggle("START(poseAnim)", socket, poseAnim to true)
                assertEquals(1, sentAnimationMessages(socket))
                assertEquals(poseAnim, session.legacyPoseAnimation())
                // Setting the same pose again sends nothing.
                session.setLegacyPoseAnimation(poseAnim)
                Thread.sleep(100)
                assertEquals(1, sentAnimationMessages(socket))
                // Changing pose: STOP(old) + START(new) in ONE batched message (FSPose::setPose).
                session.setLegacyPoseAnimation(poseAnim2)
                awaitToggle("STOP(poseAnim) on change", socket, poseAnim to false)
                assertTrue(sentToggles(socket).contains(poseAnim2 to true))
                assertEquals(2, sentAnimationMessages(socket))
                // Clearing: one STOP, then nothing more.
                session.setLegacyPoseAnimation(null)
                awaitToggle("STOP(poseAnim2) on clear", socket, poseAnim2 to false)
                assertEquals(3, sentAnimationMessages(socket))
                assertEquals(null, session.legacyPoseAnimation())
            } finally {
                scope.cancel()
            }
        }

    @Test fun posedPoseThroughTheSession() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                assertTrue(session.posedPose(agent).isEmpty())
                assertFalse(session.isPosing(agent))
                session.startPosing(agent)
                assertTrue(session.isPosing(agent))
                assertTrue(session.setPoserJointRotation(agent, "mPelvis", rotZ(30f)))
                val posed = session.posedPose(agent)
                assertTrue(close(rotZ(30f), posed["mPelvis"]!!.rotation))
                // Unknown joints are refused at the session layer too.
                assertFalse(session.setPoserJointRotation(agent, "not-a-joint", rotZ(30f)))
                assertFalse(session.setPoserJointPosition(agent, "not-a-joint", null))
                // Undo through the session: the override is gone (the rendered
                // joint is still interpolating back — that is Firestorm's 0.25 s
                // decay, not a stuck override). Stop: the pose is the player's again.
                assertTrue(session.undoPoserChange(agent))
                assertTrue(
                    session.poser
                        .session(agent)
                        .overrides
                        .isEmpty(),
                )
                session.stopPosing(agent)
                assertFalse(session.isPosing(agent))
                assertTrue(session.posedPose(agent).isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test fun saveLoadPoseThroughTheSession() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                session.startPosing(agent)
                session.setPoserJointRotation(agent, "mPelvis", rotZ(25f))
                val xml = session.savePose(agent)
                assertTrue(xml.contains("linkpoint-pose"))
                session.clearPoserJoints(agent)
                assertTrue(session.posedPose(agent)["mPelvis"] == null)
                assertTrue(session.loadPose(agent, xml))
                // The restored override drives the joint back toward 25 degrees
                // on Firestorm's 0.25 s decay — await the convergence.
                await("posed joint converges on loaded pose") {
                    session.posedPose(agent)["mPelvis"]?.let { close(rotZ(25f), it.rotation) } ?: false
                }
                assertFalse(session.loadPose(agent, "not llsd at all"))
                assertFalse(
                    session.loadPose(
                        agent,
                        """<?xml version="1.0" encoding="UTF-8"?>""" +
                            """<llsd><map><key>format</key><string>other</string></map></llsd>""",
                    ),
                )
                // The failed loads left the good pose in place.
                await("loaded pose survives failed loads") {
                    session.posedPose(agent)["mPelvis"]?.let { close(rotZ(25f), it.rotation) } ?: false
                }
            } finally {
                scope.cancel()
            }
        }

    @Test fun presetsRoundTripThroughTheSession() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                session.startPosing(agent)
                session.setPoserJointRotation(agent, "mChest", rotZ(12f))
                session.savePoserPreset("lean", agent)
                assertEquals(setOf("lean"), session.poserPresets())
                session.clearPoserJoints(agent)
                assertTrue(session.loadPoserPreset("lean", agent))
                assertTrue(close(rotZ(12f), session.posedPose(agent)["mChest"]!!.rotation))
                assertFalse(session.loadPoserPreset("missing", agent))
                assertTrue(session.deletePoserPreset("lean"))
                assertFalse(session.deletePoserPreset("lean"))
                assertTrue(session.poserPresets().isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test fun photoSettingsFlowUpdates() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                assertEquals(PhotoSettings.DEFAULT, session.photoSettings.value)
                session.setPhotoSettings(
                    PhotoSettings(
                        depthOfField = DepthOfFieldSettings(enabled = true, focusDistance = 3.5f),
                        shadowDistance =
                            ShadowDistanceSettings(
                                shadowFar = 200f,
                                cascadeSplitPositions = listOf(0.05f, 0.15f, 0.4f),
                            ),
                    ),
                )
                val updated = session.photoSettings.value
                assertTrue(updated.depthOfField.enabled)
                assertEquals(3.5f, updated.depthOfField.focusDistance)
                assertEquals(200f, updated.shadowDistance.shadowFar)
                session.updatePhotoSettings { it.copy(depthOfField = it.depthOfField.copy(enabled = false)) }
                assertFalse(session.photoSettings.value.depthOfField.enabled)
            } finally {
                scope.cancel()
            }
        }

    @Test fun boundsUnchangedWhileIdle() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                val before = session.avatarSpatialExtents(agent)
                session.startPosing(agent)
                // A posing session with no overrides changes nothing.
                assertEquals(before, session.avatarSpatialExtents(agent))
                session.stopPosing(agent)
                assertEquals(before, session.avatarSpatialExtents(agent))
            } finally {
                scope.cancel()
            }
        }

    @Test fun poseMotionStatesCaptureAndStart() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                session.startPosing(agent)
                // Nothing playing: capture is empty and starting sends nothing.
                session.capturePoseMotionStates(agent)
                assertTrue(session.poseMotionStates(agent).isEmpty())
                session.startPoseAnimations(agent)
                Thread.sleep(100)
                assertEquals(0, sentAnimationMessages(socket))
            } finally {
                scope.cancel()
            }
        }
}
