package app.linkpoint.core.input

import app.linkpoint.core.FakeHttp
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-55 vectors, ported 1:1 from the official viewer @ cf586871
 * (llgamecontrol.h/.cpp, message_template-26.5.msg, indra_constants.h)
 * via the session-295 survey + the landing chunk's own re-read
 * (~/workspace/linkpoint-u55/DESIGN.md).
 */
class GameControlTest {
    private fun avatarMapping() = defaultGameControlMappings()[GameControlMode.AVATAR]!!
    private fun axes(vararg values: Int) = List(GameControl.AXIS_COUNT) { values.getOrElse(it) { 0 } }
    private fun state(axes: List<Int> = axes(), buttons: Set<GameControlButton> = emptySet()) =
        GameControlInputState(axes, buttons)

    @Test fun agentControlTableIsComplete() {
        assertEquals(0x1L, AgentControl.AT_POS)
        assertEquals(0x2L, AgentControl.AT_NEG)
        assertEquals(0x40L, AgentControl.PITCH_POS)
        assertEquals(0x80L, AgentControl.PITCH_NEG)
        assertEquals(0x100L, AgentControl.YAW_POS)
        assertEquals(0x200L, AgentControl.YAW_NEG)
        assertEquals(0x400L, AgentControl.FAST_AT)
        assertEquals(0x4000L, AgentControl.STOP)
        assertEquals(0x10000L, AgentControl.STAND_UP)
        assertEquals(0x20000L, AgentControl.SIT_ON_GROUND)
        assertEquals(0x40000L, AgentControl.MOUSELOOK)
        // Bit 19 is NUDGE_AT_POS — there is no ALWAYS_RUN flag (F295.1).
        assertEquals(0x80000L, AgentControl.NUDGE_AT_POS)
        assertEquals(0x2000000L, AgentControl.TURN_LEFT)
        assertEquals(0x4000000L, AgentControl.TURN_RIGHT)
        assertEquals(0x10000000L, AgentControl.LBUTTON_DOWN)
        assertEquals(0x20000000L, AgentControl.LBUTTON_UP)
        assertEquals(0x40000000L, AgentControl.ML_LBUTTON_DOWN)
        assertEquals(0x80000000L, AgentControl.ML_LBUTTON_UP)
    }

    @Test fun defaultMappingsMatchViewer() {
        val maps = defaultGameControlMappings()
        val avatar = maps[GameControlMode.AVATAR]!!
        assertEquals(GameControlInput.Axis(GameControlAxis.LEFT_X), avatar.axes[GameControlAction.STRAFE])
        assertEquals(GameControlInput.Axis(GameControlAxis.LEFT_Y), avatar.axes[GameControlAction.ADVANCE])
        assertEquals(GameControlInput.Axis(GameControlAxis.RIGHT_X), avatar.axes[GameControlAction.TURN])
        assertEquals(GameControlInput.Axis(GameControlAxis.RIGHT_Y), avatar.axes[GameControlAction.LOOK])
        assertEquals(GameControlInput.Triggers, avatar.axes[GameControlAction.FLY])
        assertEquals(GameControlInput.None, avatar.axes[GameControlAction.ZOOM_AXIS])
        assertEquals(GameControlButton.SOUTH, avatar.buttons[GameControlAction.JUMP])
        assertEquals(GameControlButton.EAST, avatar.buttons[GameControlAction.CROUCH])
        assertEquals(GameControlButton.WEST, avatar.buttons[GameControlAction.TOGGLE_SIT])
        assertEquals(GameControlButton.START, avatar.buttons[GameControlAction.TOGGLE_MOUSELOOK])
        assertEquals(GameControlButton.RIGHT_STICK, avatar.buttons[GameControlAction.TOGGLE_FLYCAM])
        assertEquals(GameControlButton.DPAD_UP, avatar.buttons[GameControlAction.ADVANCE_FORWARD])
        assertEquals(GameControlButton.DPAD_RIGHT, avatar.buttons[GameControlAction.STRAFE_RIGHT])
        assertEquals(setOf(GameControlAction.STRAFE, GameControlAction.ADVANCE, GameControlAction.TURN), avatar.invert)
        // Captive reuses Avatar's mapping verbatim.
        assertEquals(avatar, maps[GameControlMode.CAPTIVE])
        val mouselook = maps[GameControlMode.MOUSELOOK]!!
        assertEquals(GameControlButton.LEFT_SHOULDER, mouselook.buttons[GameControlAction.MOUSE_CLICK_LEFT])
        assertEquals(GameControlButton.RIGHT_SHOULDER, mouselook.buttons[GameControlAction.MOUSE_CLICK_RIGHT])
        val cursor = maps[GameControlMode.CURSOR]!!
        assertEquals(GameControlInput.Axis(GameControlAxis.LEFT_X), cursor.axes[GameControlAction.MOUSE_LEFT_RIGHT])
        assertEquals(GameControlInput.Axis(GameControlAxis.LEFT_Y), cursor.axes[GameControlAction.MOUSE_UP_DOWN])
        val flycam = maps[GameControlMode.FLYCAM]!!
        assertEquals(GameControlInput.Axis(GameControlAxis.LEFT_X), flycam.axes[GameControlAction.TRUCK])
        assertEquals(GameControlInput.Triggers, flycam.axes[GameControlAction.BOOM])
        assertEquals(GameControlInput.None, flycam.axes[GameControlAction.ROLL_AXIS])
        assertEquals(GameControlButton.SOUTH, flycam.buttons[GameControlAction.ZOOM_OUT])
        assertEquals(GameControlButton.NORTH, flycam.buttons[GameControlAction.ZOOM_IN])
        assertEquals(GameControlButton.RIGHT_SHOULDER, flycam.buttons[GameControlAction.ORBIT])
        assertEquals(null, flycam.buttons[GameControlAction.ROLL_CCW])
        assertEquals(setOf(GameControlAction.TRUCK, GameControlAction.DOLLY, GameControlAction.PAN), flycam.invert)
        assertEquals(5, numSemanticAxesForMode(GameControlMode.AVATAR))
        assertEquals(7, numSemanticAxesForMode(GameControlMode.FLYCAM))
        assertEquals(6, numSemanticAxesForMode(GameControlMode.CURSOR))
        assertEquals(0, numSemanticAxesForMode(GameControlMode.NONE))
    }

    @Test fun calibrationDeadZoneMultiplierOffset() {
        val o = GameControlAxisOptions()
        assertEquals(0, o.calibrate(1000))
        assertEquals(0, o.calibrate(2047))
        assertEquals(2048, o.calibrate(2048))
        assertEquals(3000, o.calibrate(3000))
        assertEquals(-3000, o.calibrate(-3000))
        assertEquals(0, GameControlAxisOptions(offset = 1000).calibrate(1000))
        assertEquals(3000, GameControlAxisOptions(offset = 1000).calibrate(2000))
        assertEquals(-5000, GameControlAxisOptions(multiplier = -1).calibrate(5000))
        assertEquals(32767, GameControlAxisOptions(multiplier = 2).calibrate(32767))
        assertEquals(-32768, GameControlAxisOptions(multiplier = 2).calibrate(-32768))
        assertEquals(1, GameControlAxisOptions(deadZone = 0).calibrate(1))
    }

    @Test fun triggerPairFanOutAndMerge() {
        assertEquals(20000 to 0, fanOutTriggerPair(-20000))
        assertEquals(0 to 20000, fanOutTriggerPair(20000))
        assertEquals(0 to 0, fanOutTriggerPair(0))
        assertEquals(15000, mergeTriggers(10000, 25000))
        assertEquals(-10000, mergeTriggers(10000, 0))
    }

    @Test fun semanticAvatarStickUpIsForward() {
        val mapping = avatarMapping()
        // Stick up (LEFTY −32767): deflection −32767, invert → +32767 ADVANCE.
        var s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, -32767)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.ADVANCE])
        assertEquals(-32767, s.axes[1])
        // Stick left (LEFTX −32767) → STRAFE +32767.
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(-32767)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.STRAFE])
        // Right stick right (RIGHTX +32767): deflection +32767, invert → TURN −32767.
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, 0, 32767)), null)
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.TURN])
        // Right stick up (RIGHTY −32767): Look has no default invert → LOOK −32767.
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, 0, 0, -32767)), null)
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.LOOK])
        // Right trigger full → RISE +32767; left trigger full → RISE −32767.
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, 0, 0, 0, 0, 32767)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.RISE])
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, 0, 0, 0, 32767, 0)), null)
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.RISE])
        // Both triggers at once: the semantic loop takes the STRONGEST half
        // (max-wins per slot, computeSemanticState), it does NOT sum them —
        // LT 10000 + RT 25000 → RISE +25000, not +15000 (F55.6: the earlier
        // draft vector summed the pair; the viewer code takes the max).
        s = computeServerState(GameControlMode.AVATAR, mapping, state(axes(0, 0, 0, 0, 10000, 25000)), null)
        assertEquals(25000, s.semanticAxes[GameControlSemantic.RISE])
        // ...while the wire Axes block still carries both raw values.
        assertEquals(10000, s.axes[4])
        assertEquals(25000, s.axes[5])
    }

    @Test fun dpadFoldsIntoModeAxesAndButtons() {
        val mapping = avatarMapping()
        val s = computeServerState(GameControlMode.AVATAR, mapping, state(buttons = setOf(GameControlButton.DPAD_UP)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.ADVANCE])
        assertTrue(s.semanticButtons and (1L shl 11) != 0L)
        val s2 = computeServerState(GameControlMode.AVATAR, mapping, state(buttons = setOf(GameControlButton.DPAD_LEFT)), null)
        assertEquals(32767, s2.semanticAxes[GameControlSemantic.STRAFE])
        assertTrue(s2.semanticButtons and (1L shl 13) != 0L)
    }

    @Test fun modeButtonsFollowDefaultSlotOnRemap() {
        // Crouch remapped SOUTH→WEST, Jump remapped SOUTH→NORTH: the bits
        // must still be Crouch→1 and Jump→0 (the default slots).
        val remapped = avatarMapping().copy(
            buttons = avatarMapping().buttons.toMutableMap().apply {
                put(GameControlAction.CROUCH, GameControlButton.WEST)
                put(GameControlAction.JUMP, GameControlButton.NORTH)
                put(GameControlAction.TOGGLE_SIT, null)
            },
        )
        val s = computeServerState(GameControlMode.AVATAR, remapped, state(buttons = setOf(GameControlButton.WEST, GameControlButton.NORTH)), null)
        assertEquals((1L shl 1) or (1L shl 0), s.semanticButtons)
        // And the RISE fold-in still follows the action, not the button:
        // WEST now means Crouch → RISE −32767.
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.RISE])
    }

    @Test fun cursorNormalizedPosition() {
        val mapping = defaultGameControlMappings()[GameControlMode.CURSOR]!!
        val atHalf = GameControlInputState(axes(), emptySet(), cursorX = 400, cursorY = 300, cursorRectWidth = 800, cursorRectHeight = 600)
        val s = computeServerState(GameControlMode.CURSOR, mapping, atHalf, null)
        assertEquals(400, s.semanticAxes[GameControlSemantic.CURSOR_PX])
        assertEquals(300, s.semanticAxes[GameControlSemantic.CURSOR_PY])
        assertEquals(16384, s.semanticAxes[GameControlSemantic.CURSOR_NX])
        assertEquals(16384, s.semanticAxes[GameControlSemantic.CURSOR_NY])
        val atFull = atHalf.copy(cursorX = 800, cursorY = 600)
        val s2 = computeServerState(GameControlMode.CURSOR, mapping, atFull, null)
        assertEquals(32767, s2.semanticAxes[GameControlSemantic.CURSOR_NX])
        assertEquals(32767, s2.semanticAxes[GameControlSemantic.CURSOR_NY])
        // Hardware mouse click counts as "Mouse click left" (bit 9).
        val click = atHalf.copy(cursorLeftDown = true)
        val s3 = computeServerState(GameControlMode.CURSOR, mapping, click, null)
        assertTrue(s3.semanticButtons and (1L shl 9) != 0L)
    }

    @Test fun flycamSemanticSlots() {
        val mapping = defaultGameControlMappings()[GameControlMode.FLYCAM]!!
        // Stick left: Truck inverted → +32767.
        var s = computeServerState(GameControlMode.FLYCAM, mapping, state(axes(-32767)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.TRUCK])
        // Stick up: Dolly inverted → +32767.
        s = computeServerState(GameControlMode.FLYCAM, mapping, state(axes(0, -32767)), null)
        assertEquals(32767, s.semanticAxes[GameControlSemantic.DOLLY])
        // Right stick up: Tilt NOT inverted → −32767.
        s = computeServerState(GameControlMode.FLYCAM, mapping, state(axes(0, 0, 0, -32767)), null)
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.TILT])
        // SOUTH = Zoom out → ZOOM −32767 + ModeButtons bit 0.
        s = computeServerState(GameControlMode.FLYCAM, mapping, state(buttons = setOf(GameControlButton.SOUTH)), null)
        assertEquals(-32767, s.semanticAxes[GameControlSemantic.ZOOM])
        assertEquals(1L, s.semanticButtons)
        // R_SHOULDER = Orbit (F55.2: the template doc calls bit 10 "Roll CW",
        // the code binds it to Orbit) → ModeButtons bit 10, no channel.
        s = computeServerState(GameControlMode.FLYCAM, mapping, state(buttons = setOf(GameControlButton.RIGHT_SHOULDER)), null)
        assertEquals(1L shl 10, s.semanticButtons)
        assertEquals(0, s.semanticAxes[GameControlSemantic.ROLL])
    }

    @Test fun keyboardTranslation() {
        val mapping = avatarMapping()
        // W walking: LEFTY +16383 (half deflection). Note the sign: the
        // keyboard translation writes control-flag polarity directly (pos
        // adds, neg subtracts), so keyboard forward is + on the canonical
        // axis while stick-up forward is − in SDL convention — the
        // semantic fold-in agrees (+16383 ADVANCE either way).
        var kb = translateKeyboard(AgentControl.AT_POS, false, mapping)
        assertEquals(16383, kb.axes[1])
        // AT_POS also yields a "pressed" DPAD_UP: the reverse lookup marks
        // whichever button is currently bound to "Advance forward".
        assertEquals(1L shl GameControlButton.DPAD_UP.bit, kb.buttons)
        // W running: LEFTY +32767 (full deflection).
        kb = translateKeyboard(AgentControl.AT_POS, true, mapping)
        assertEquals(32767, kb.axes[1])
        // C (crouch = UP_NEG): LEFT_TRIGGER −16383 + EAST pressed.
        kb = translateKeyboard(AgentControl.UP_NEG, false, mapping)
        assertEquals(-16383, kb.axes[4])
        assertEquals(1L shl GameControlButton.EAST.bit, kb.buttons)
        // Space (jump = UP_POS): LEFT_TRIGGER +16383 + SOUTH pressed.
        kb = translateKeyboard(AgentControl.UP_POS, false, mapping)
        assertEquals(16383, kb.axes[4])
        assertEquals(1L shl GameControlButton.SOUTH.bit, kb.buttons)
        // Opposite flags cancel.
        kb = translateKeyboard(AgentControl.AT_POS or AgentControl.AT_NEG, false, mapping)
        assertEquals(0, kb.axes[1])
    }

    @Test fun keyboardFoldsIntoServerState() {
        val mapping = avatarMapping()
        val engine = GameControlEngine()
        engine.feedKeyboard(AgentControl.AT_POS, false)
        assertEquals(16383, engine.serverState.axes[1])
        assertEquals(16383, engine.serverState.semanticAxes[GameControlSemantic.ADVANCE])
        engine.feedKeyboard(0L, false)
        assertEquals(0, engine.serverState.axes[1])
        assertEquals(0, engine.serverState.semanticAxes[GameControlSemantic.ADVANCE])
    }

    @Test fun runHysteresis() {
        val run = RunState()
        assertFalse(run.update(0))
        assertFalse(run.update(28000)) // 0.855 < 0.9: still walking
        assertTrue(run.update(31000)) // 0.946 > 0.9: running
        assertTrue(run.update(25000)) // 0.763 > 0.7: stays running
        assertTrue(run.update(23000)) // 0.702 > 0.7: stays running
        assertFalse(run.update(22000)) // 0.671 < 0.7: walking again
    }

    @Test fun axisThresholdAndAmplitudes() {
        val mapping = avatarMapping()
        // 4000 < 4096: no flag.
        var a = computeActions(GameControlMode.AVATAR, mapping, state(axes(0, -4000)), 0L, RunState())
        assertEquals(0L, a.controlFlags)
        assertFalse(a.isRunning)
        // 5000 > 4096: AT_POS.
        a = computeActions(GameControlMode.AVATAR, mapping, state(axes(0, -5000)), 0L, RunState())
        assertTrue(a.controlFlags and AgentControl.AT_POS != 0L)
        // Turn amplitude: right stick right → YAW_NEG + amplitude −1.
        a = computeActions(GameControlMode.AVATAR, mapping, state(axes(0, 0, 32767)), 0L, RunState())
        assertTrue(a.controlFlags and AgentControl.YAW_NEG != 0L)
        assertEquals(-1f, a.yawAmplitude)
        // Jump button → UP_POS + RISE is not an amplitude; Crouch → UP_NEG.
        a = computeActions(GameControlMode.AVATAR, mapping, state(buttons = setOf(GameControlButton.SOUTH)), 0L, RunState())
        assertTrue(a.controlFlags and AgentControl.UP_POS != 0L)
        a = computeActions(GameControlMode.AVATAR, mapping, state(buttons = setOf(GameControlButton.EAST)), 0L, RunState())
        assertTrue(a.controlFlags and AgentControl.UP_NEG != 0L)
        // Full stick forward runs.
        a = computeActions(GameControlMode.AVATAR, mapping, state(axes(0, -32767)), 0L, RunState())
        assertTrue(a.isRunning)
        assertTrue(a.controlFlags and AgentControl.AT_POS != 0L)
    }

    @Test fun miscActionsEdgeTriggered() {
        val mapping = avatarMapping()
        val run = RunState()
        val start = setOf(GameControlButton.START)
        var a = computeActions(GameControlMode.AVATAR, mapping, state(buttons = start), 0L, run)
        assertEquals(GameControlMiscAction.TOGGLE_MOUSELOOK, a.miscBits)
        // Held: no repeat.
        a = computeActions(GameControlMode.AVATAR, mapping, state(buttons = start), 1L shl GameControlButton.START.bit, run)
        assertEquals(0, a.miscBits)
        // Release and press again: fires again.
        a = computeActions(GameControlMode.AVATAR, mapping, state(buttons = start), 0L, run)
        assertEquals(GameControlMiscAction.TOGGLE_MOUSELOOK, a.miscBits)
        // Mouse click is level-triggered, not edge-triggered.
        val mouselook = defaultGameControlMappings()[GameControlMode.MOUSELOOK]!!
        a = computeActions(GameControlMode.MOUSELOOK, mouselook, state(buttons = setOf(GameControlButton.LEFT_SHOULDER)), 0L, run)
        assertEquals(GameControlMouseButton.LEFT, a.mouseButtonBits)
        a = computeActions(GameControlMode.MOUSELOOK, mouselook, state(buttons = setOf(GameControlButton.LEFT_SHOULDER)), 1L shl GameControlButton.LEFT_SHOULDER.bit, run)
        assertEquals(GameControlMouseButton.LEFT, a.mouseButtonBits)
    }

    @Test fun flycamActions() {
        val mapping = defaultGameControlMappings()[GameControlMode.FLYCAM]!!
        val run = RunState()
        // Left stick left → TRUCK +1.
        var a = computeActions(GameControlMode.FLYCAM, mapping, state(axes(-32767)), 0L, run)
        assertEquals(1f, a.flycamChannels[GameControlSemantic.TRUCK])
        // SOUTH (Zoom out) → ZOOM channel −1.
        a = computeActions(GameControlMode.FLYCAM, mapping, state(buttons = setOf(GameControlButton.SOUTH)), 0L, run)
        assertEquals(-1f, a.flycamChannels[GameControlSemantic.ZOOM])
        // R_SHOULDER (Orbit) is level-triggered.
        a = computeActions(GameControlMode.FLYCAM, mapping, state(buttons = setOf(GameControlButton.RIGHT_SHOULDER)), 0L, run)
        assertTrue(a.flycamOrbit)
        // No avatar flags in Flycam mode.
        assertEquals(0L, a.controlFlags)
        assertFalse(a.isRunning)
    }

    @Test fun wirePacking() {
        val agent = app.linkpoint.base.Uuid(1L, 2L)
        val session = app.linkpoint.base.Uuid(3L, 4L)
        // All zero: AgentData (34) + four zero counts = 38 bytes.
        var out = Messages.gameControlData(agent, session, 0, 0, axes(), 0L, List(5) { 0 }, 0L)
        assertEquals(Msg.GameControlData, out.id)
        assertFalse(out.reliable)
        assertEquals(38, out.body.size)
        // One axis value: count 1 + S16 LE.
        out = Messages.gameControlData(agent, session, 7, 0, axes(100), 0L, List(5) { 0 }, 0L)
        var r = WireReader(out.body)
        r.uuid(); r.uuid()
        assertEquals(7, r.u8())
        assertEquals(0, r.u8())
        assertEquals(1, r.u8())
        assertEquals(100, r.s16())
        assertEquals(0, r.u8()) // Buttons count 0
        assertEquals(0, r.u8()) // ModeAxes count 0
        assertEquals(0, r.u8()) // ModeButtons count 0
        assertEquals(0, r.remaining)
        // Trailing zero axes truncated; buttons present.
        out = Messages.gameControlData(agent, session, 255, 2, axes(0, -32767, 0, 0, 0, 0), 1L shl GameControlButton.SOUTH.bit, listOf(0, 0, 5), 1L)
        r = WireReader(out.body)
        r.uuid(); r.uuid()
        assertEquals(255, r.u8())
        assertEquals(2, r.u8())
        assertEquals(2, r.u8())
        assertEquals(0, r.s16())
        assertEquals(-32767, r.s16())
        assertEquals(1, r.u8())
        assertEquals(1L, r.u32())
        assertEquals(3, r.u8())
        assertEquals(0, r.s16())
        assertEquals(0, r.s16())
        assertEquals(5, r.s16())
        assertEquals(1, r.u8())
        assertEquals(1L, r.u32())
        assertEquals(0, r.remaining)
    }

    @Test fun enginePacketWraps() {
        val engine = GameControlEngine()
        repeat(255) { engine.nextPacket() }
        assertEquals(255, engine.nextPacket())
        assertEquals(0, engine.nextPacket())
        assertEquals(1, engine.nextPacket())
    }

    @Test fun engineSendSchedule() {
        var now = 0L
        val engine = GameControlEngine(clock = { now })
        // Nothing fed yet: state is all-zero; the initial deadline (0) is
        // not yet passed at now == 0.
        assertEquals(null, engine.pollSend(0L))
        // At now > 0 the idle state is due once (the viewer sends the first
        // frame), then the resend backoff holds it: min period 22 ms, first
        // resend 100 ms.
        val first = engine.pollSend(1L)
        assertTrue(first != null)
        assertEquals(null, engine.pollSend(50L))
        val resend = engine.pollSend(102L)
        assertTrue(resend != null)
        // A state change pulls the deadline up to at most now + 22 ms.
        now = 200L
        engine.feedNormalized(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
        assertEquals(null, engine.pollSend(210L))
        val changed = engine.pollSend(223L)
        assertTrue(changed != null)
        assertEquals(-32767, changed!!.axes[1])
        // sendToServer off: nothing is ever due.
        engine.sendToServer = false
        engine.feedNormalized(listOf(0f, 0f, 0f, 0f, 0f, 0f), emptySet())
        assertEquals(null, engine.pollSend(10_000L))
        engine.sendToServer = true
        // NONE mode: nothing is ever due.
        engine.setMode(GameControlMode.NONE)
        assertEquals(null, engine.pollSend(10_000L))
    }

    @Test fun gateFetch() = runBlocking {
        // The real two-step (llviewerregion.cpp): the seed POST answers the
        // SimulatorFeatures *capability URL*; the GET of that URL answers
        // the feature map.
        fun ok(features: Map<String, Any?>?) = FakeHttp { url, _ ->
            if (url == "http://features") {
                HttpResponse(200, Llsd.toXml(features ?: emptyMap<String, Any?>()).encodeToByteArray())
            } else {
                HttpResponse(200, Llsd.toXml(mapOf("SimulatorFeatures" to "http://features")).encodeToByteArray())
            }
        }
        assertTrue(GameControlGate.fetch(ok(mapOf("GameControlEnabled" to true)), "http://seed"))
        assertFalse(GameControlGate.fetch(ok(mapOf("GameControlEnabled" to false)), "http://seed"))
        assertFalse(GameControlGate.fetch(ok(emptyMap()), "http://seed"))
        assertFalse(GameControlGate.fetch(ok(null), "http://seed"))
        // A seed that answers the feature map directly (no cap URL) must
        // NOT open the gate: the seed answer is a URL, never features.
        val directMap = FakeHttp { _, _ ->
            HttpResponse(200, Llsd.toXml(mapOf("SimulatorFeatures" to mapOf("GameControlEnabled" to true))).encodeToByteArray())
        }
        assertFalse(GameControlGate.fetch(directMap, "http://seed"))
        // No SimulatorFeatures cap at all: closed.
        val noCap = FakeHttp { _, _ -> HttpResponse(200, Llsd.toXml(emptyMap<String, Any?>()).encodeToByteArray()) }
        assertFalse(GameControlGate.fetch(noCap, "http://seed"))
        val failing = FakeHttp { _, _ -> HttpResponse(500, ByteArray(0)) }
        assertFalse(GameControlGate.fetch(failing, "http://seed"))
    }
}
