package app.linkpoint.core.input

import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.Caps
import app.linkpoint.core.net.Http
import kotlin.math.abs
import kotlinx.datetime.Clock

/**
 * Game controller / joystick support — the core input abstraction (U-55).
 *
 * Everything in this file is pinned to the official viewer @ cf586871
 * (post-26.5-release): `llgamecontrol.h` / `llgamecontrol.cpp`,
 * `message_template-26.5.msg` (GameControlData, High 33), `indra_constants.h`
 * (the AGENT_CONTROL_* table), and `llappviewer.cpp` (`sendGameControlData`,
 * the per-frame send gate). The Apple-loop session-295 survey is the
 * secondary record; where this file and the survey disagree, this file's
 * KDoc cites the primary source and wins.
 *
 * Shape of the model (the viewer's, SDL-neutral so every shell can feed it):
 * a device normalises hardware to the six canonical axes + 32 canonical
 * buttons; the per-mode mapping binds those to logical actions; one
 * canonical input state feeds BOTH the local avatar control (AgentUpdate
 * control flags, via [computeActions]) AND the scripted-object wire state
 * (GameControlData, via [computeServerState]) — the two must never diverge
 * (survey F295.4), so both translate from the same state.
 *
 * Conventions, all from the viewer:
 * - Canonical axis values are S16 in SDL convention: stick up/left is
 *   NEGATIVE, stick down/right is POSITIVE; triggers are one-sided [0, 32767].
 *   Half-axes split by sign; a deflection is positive-half minus negative-half,
 *   so stick-up LEFTY has deflection −32767 and the default per-action invert
 *   (true for Strafe/Advance/Turn) flips it to +32767 → AT_POS. Stick up =
 *   forward, end to end (F55.1).
 * - A "Fly up/down" action bound to the trigger pair means the left trigger
 *   feeds the action's negative side and the right trigger its positive side.
 * - Action labels are the viewer's exact strings (they are the keys of the
 *   ModeMappings tables); do not rename them.
 * - The LSL half (`game_control` event, PERMISSION_GAME_CONTROL,
 *   llGetGameControlMode/Axes/Buttons) is server-side: no viewer code exists
 *   for it. The core's half is the GameControlData send + mode state that
 *   drives the event.
 * - Per-platform adapters (iOS GameController framework, Android gamepad APIs,
 *   PC XInput-or-SDL) are shell-side. This file is the seam they feed:
 *   canonical axes in SDL convention + canonical buttons.
 * - There is a camera model in core (`scene/Camera.kt`, U-61), so turn/look amplitudes and the flycam
 *   channels are EXPOSED (on [GameControlActions] / the session surface) for
 *   shells to consume; the server-side turn comes from the YAW/PITCH control
 *   flags. bodyYaw is not integrated from yaw amplitude here — that needs a
 *   turn-rate constant no source pins (F55.4, a U-61 follow-up).
 * - The mode is shell-set. The core does not auto-derive CAPTIVE from the
 *   avatar's parent (sitting) — the viewer derives it from agent state the
 *   core does not model (F55.5).
 */

/** Shared constants of the game-control model (llgamecontrol.h/.cpp). */
object GameControl {
    const val AXIS_COUNT = 6
    const val BUTTON_COUNT = 32
    /** Full deflection of a canonical axis. */
    const val MAX_AXIS_VALUE = 32767
    const val MIN_AXIS_VALUE = -32768
    /** Analog→digital threshold in computeAgentActions: 32768/8. */
    const val AXIS_THRESHOLD = 4096
    /** Default per-axis dead zone (llgamecontrol.h DEFAULT_AXIS_DEAD_ZONE). */
    const val DEFAULT_DEAD_ZONE = 2048
    const val MAX_DEAD_ZONE = 16384
    const val MAX_AXIS_OFFSET = 16384
    /** Run hysteresis (llgamecontrol.cpp:2383): engage past 90%, release below 70%. */
    const val RUN_ENGAGE_FRACTION = 0.9f
    const val RUN_RELEASE_FRACTION = 0.7f
    /** Server frame rate the GameControlData send is throttled to (default 45 Hz, clamp [1, 45]). */
    const val DEFAULT_SERVER_FRAME_RATE_HZ = 45f
    const val MIN_SERVER_FRAME_RATE_HZ = 1f
    /** Resend backoff (llgamecontrol.cpp:550): first resend after 100 ms, ×4 per resend. */
    const val FIRST_RESEND_PERIOD_MS = 100L
    const val RESEND_EXPANSION_RATE = 4L
}

/**
 * The viewer's game-control mode (llgamecontrol.h AgentControlMode).
 * [wire] is the GameControlData ActionMode; NONE has no wire value and is
 * never sent.
 */
enum class GameControlMode(val wire: Int) {
    AVATAR(0),
    MOUSELOOK(1),
    FLYCAM(2),
    CAPTIVE(3),
    CURSOR(4),
    NONE(-1),
}

/** Number of ModeAxes slots packed for [mode] (numSemanticAxesForMode). */
fun numSemanticAxesForMode(mode: GameControlMode): Int = when (mode) {
    GameControlMode.AVATAR, GameControlMode.MOUSELOOK, GameControlMode.CAPTIVE -> 5
    GameControlMode.FLYCAM -> 7
    GameControlMode.CURSOR -> 6
    GameControlMode.NONE -> 0
}

/** The six canonical axes (llgamecontrol.h Axis; message_template GameControlData doc). */
enum class GameControlAxis(val index: Int) {
    LEFT_X(0),
    LEFT_Y(1),
    RIGHT_X(2),
    RIGHT_Y(3),
    LEFT_TRIGGER(4),
    RIGHT_TRIGGER(5),
}

/** The 32 canonical buttons, SDL naming (message_template GameControlData doc). */
enum class GameControlButton(val bit: Int) {
    SOUTH(0),
    EAST(1),
    WEST(2),
    NORTH(3),
    SELECT(4),
    HOME(5),
    START(6),
    LEFT_STICK(7),
    RIGHT_STICK(8),
    LEFT_SHOULDER(9),
    RIGHT_SHOULDER(10),
    DPAD_UP(11),
    DPAD_DOWN(12),
    DPAD_LEFT(13),
    DPAD_RIGHT(14),
    MISC1(15),
    PADDLE1(16),
    PADDLE2(17),
    PADDLE3(18),
    PADDLE4(19),
    TOUCHPAD(20),
    BUTTON_21(21),
    BUTTON_22(22),
    BUTTON_23(23),
    BUTTON_24(24),
    BUTTON_25(25),
    BUTTON_26(26),
    BUTTON_27(27),
    BUTTON_28(28),
    BUTTON_29(29),
    BUTTON_30(30),
    BUTTON_31(31),
}

/** Semantic axis slot indices, per mode (message_template GameControlData doc). */
object GameControlSemantic {
    // Avatar / Mouselook / Captive.
    const val STRAFE = 0
    const val ADVANCE = 1
    const val TURN = 2
    const val LOOK = 3
    const val RISE = 4
    // Flycam.
    const val TRUCK = 0
    const val DOLLY = 1
    const val PAN = 2
    const val TILT = 3
    const val BOOM = 4
    const val ROLL = 5
    const val ZOOM = 6
    // Cursor.
    const val CURSOR_DX = 0
    const val CURSOR_DY = 1
    const val CURSOR_PX = 2
    const val CURSOR_PY = 3
    const val CURSOR_NX = 4
    const val CURSOR_NY = 5
}

/**
 * Per-axis device options (llgamecontrol.h Options::AxisOptions):
 * multiplier (default 1; −1 inverts), dead zone (default 2048 of 32767,
 * max 16384), offset (default 0, max 16384).
 */
data class GameControlAxisOptions(
    val multiplier: Int = 1,
    val deadZone: Int = GameControl.DEFAULT_DEAD_ZONE,
    val offset: Int = 0,
) {
    init {
        require(deadZone in 0..GameControl.MAX_DEAD_ZONE) { "dead zone $deadZone outside 0..${GameControl.MAX_DEAD_ZONE}" }
        require(offset in -GameControl.MAX_AXIS_OFFSET..GameControl.MAX_AXIS_OFFSET) { "offset $offset outside ±${GameControl.MAX_AXIS_OFFSET}" }
    }

    /** computeModifiedValue: clamp((raw + offset) * multiplier), then zero inside the dead zone. */
    fun calibrate(raw: Int): Int {
        val v = ((raw.toLong() + offset) * multiplier).coerceIn(GameControl.MIN_AXIS_VALUE.toLong(), GameControl.MAX_AXIS_VALUE.toLong()).toInt()
        return if (abs(v) < deadZone) 0 else v
    }
}

/**
 * Fans one bidirectional axis value across the canonical trigger pair
 * (routeAxisValue/storeTriggerPairFanout): the negative part drives the
 * left trigger, the positive part the right trigger. Returns
 * (leftTrigger, rightTrigger), each in [0, 32767].
 */
fun fanOutTriggerPair(value: Int): Pair<Int, Int> =
    if (value < 0) Pair((-value).coerceIn(0, GameControl.MAX_AXIS_VALUE), 0)
    else Pair(0, value.coerceIn(0, GameControl.MAX_AXIS_VALUE))

/**
 * The trigger pair merged back into one bidirectional value: right minus
 * left. This is the DEVICE-ROUTING inverse of [fanOutTriggerPair] (a shell
 * merging two physical trigger readings into one bidirectional axis before
 * routing) — it is NOT how the semantic slots combine the pair: in
 * [computeServerState] the two halves are separate bindings and the slot
 * takes the strongest (max-wins), so LT 10000 + RT 25000 gives RISE +25000,
 * not +15000 (F55.6).
 */
fun mergeTriggers(leftTrigger: Int, rightTrigger: Int): Int =
    (rightTrigger - leftTrigger).coerceIn(GameControl.MIN_AXIS_VALUE, GameControl.MAX_AXIS_VALUE)

/** What a mode action is bound to: one canonical axis, the trigger pair, or nothing. */
sealed interface GameControlInput {
    data class Axis(val axis: GameControlAxis) : GameControlInput
    data object Triggers : GameControlInput
    data object None : GameControlInput
}

/**
 * One mode's action mapping (a ModeMappings entry: axes + buttons + invert
 * + speed factor + enable flag). Action labels are the viewer's exact
 * strings — they are the mapping keys; a shell that persists mappings must
 * keep them verbatim. [speedFactor] ([0.5, 2.0], default 1.0) is a
 * camera-side multiplier (Flycam move/turn speed, Mouselook/Avatar turn
 * speed — LLFlycam::mSpeedFactor); the core carries it and does NOT apply
 * it to the amplitudes, because its consumer is the shell's camera.
 * [flycamRollAllowed]/[flycamCrosshair]/[flycamHideCursor] are Flycam-only
 * (defaults false/false/true).
 */
data class GameControlModeMapping(
    val axes: Map<String, GameControlInput>,
    val buttons: Map<String, GameControlButton?>,
    val invert: Set<String> = emptySet(),
    val speedFactor: Float = 1f,
    val enabled: Boolean = true,
    val flycamRollAllowed: Boolean = false,
    val flycamCrosshair: Boolean = false,
    val flycamHideCursor: Boolean = true,
) {
    init {
        require(speedFactor in 0.5f..2.0f) { "speed factor $speedFactor outside 0.5..2.0" }
    }
}

/** The viewer's action labels, exactly as in buildDefaultModeMappings. */
object GameControlAction {
    const val STRAFE = "Strafe left/right"
    const val ADVANCE = "Advance forward/back"
    const val TURN = "Turn left/right"
    const val LOOK = "Look up/down"
    const val FLY = "Fly up/down"
    const val ZOOM_AXIS = "Zoom +/-"
    const val SCROLL_AXIS = "Scroll +/-"
    const val JUMP = "Jump"
    const val CROUCH = "Crouch"
    const val TOGGLE_SIT = "Toggle sit"
    const val TOGGLE_MOUSE_CURSOR = "Toggle mouse cursor"
    const val TOGGLE_SPEAK = "Toggle speak"
    const val TOGGLE_MOUSELOOK = "Toggle mouselook"
    const val TOGGLE_FLYCAM = "Toggle flycam"
    const val TOGGLE_FLY = "Toggle fly"
    const val ADVANCE_FORWARD = "Advance forward"
    const val ADVANCE_BACK = "Advance back"
    const val STRAFE_LEFT = "Strafe left"
    const val STRAFE_RIGHT = "Strafe right"
    const val TURN_LEFT = "Turn left"
    const val TURN_RIGHT = "Turn right"
    const val LOOK_UP = "Look up"
    const val LOOK_DOWN = "Look down"
    const val FLY_UP = "Fly up"
    const val FLY_DOWN = "Fly down"
    const val MOUSE_CLICK_LEFT = "Mouse click left"
    const val MOUSE_CLICK_RIGHT = "Mouse click right"
    const val ESC = "ESC"
    const val SCROLL_PLUS = "Scroll +"
    const val SCROLL_MINUS = "Scroll -"
    const val ZOOM_PLUS = "Zoom +"
    const val ZOOM_MINUS = "Zoom -"
    const val MOUSE_LEFT_RIGHT = "Mouse left/right"
    const val MOUSE_UP_DOWN = "Mouse up/down"
    const val CURSOR_UP = "Cursor up"
    const val CURSOR_DOWN = "Cursor down"
    const val CURSOR_LEFT = "Cursor left"
    const val CURSOR_RIGHT = "Cursor right"
    const val TRUCK = "Truck left/right"
    const val DOLLY = "Dolly forward/back"
    const val PAN = "Pan left/right"
    const val TILT = "Tilt up/down"
    const val BOOM = "Boom up/down"
    const val ROLL_AXIS = "Roll CCW/CW"
    const val ZOOM_IN_OUT = "Zoom in/out"
    const val ZOOM_OUT = "Zoom out"
    const val ZOOM_IN = "Zoom in"
    const val PAN_LEFT = "Pan left"
    const val PAN_RIGHT = "Pan right"
    const val TOGGLE_ALT_ZOOM = "Toggle AltZoom"
    const val TOGGLE_FOLLOW = "Toggle follow"
    const val RESET = "Reset"
    const val UNROLL = "Unroll"
    const val ROLL_CCW = "Roll CCW"
    const val ROLL_CW = "Roll CW"
    const val ORBIT = "Orbit"
    const val TRUCK_LEFT = "Truck left"
    const val TRUCK_RIGHT = "Truck right"
    const val DOLLY_FORWARD = "Dolly forward"
    const val DOLLY_BACK = "Dolly back"
    const val TILT_UP = "Tilt up"
    const val TILT_DOWN = "Tilt down"
    const val BOOM_UP = "Boom up"
    const val BOOM_DOWN = "Boom down"
    const val SIT_DOWN = "Sit down"
    const val STAND_UP = "Stand up"
}

/**
 * The built-in default mappings, verbatim from
 * LLGameControllerManager::buildDefaultModeMappings (llgamecontrol.cpp:713–885).
 * Captive reuses Avatar's mapping (the viewer's own makeMode call).
 */
fun defaultGameControlMappings(): Map<GameControlMode, GameControlModeMapping> {
    val avatarAxes = mapOf<String, GameControlInput>(
        GameControlAction.STRAFE to GameControlInput.Axis(GameControlAxis.LEFT_X),
        GameControlAction.ADVANCE to GameControlInput.Axis(GameControlAxis.LEFT_Y),
        GameControlAction.TURN to GameControlInput.Axis(GameControlAxis.RIGHT_X),
        GameControlAction.LOOK to GameControlInput.Axis(GameControlAxis.RIGHT_Y),
        GameControlAction.FLY to GameControlInput.Triggers,
        GameControlAction.ZOOM_AXIS to GameControlInput.None,
        GameControlAction.SCROLL_AXIS to GameControlInput.None,
    )
    val avatarButtons = mapOf<String, GameControlButton?>(
        GameControlAction.JUMP to GameControlButton.SOUTH,
        GameControlAction.CROUCH to GameControlButton.EAST,
        GameControlAction.TOGGLE_SIT to GameControlButton.WEST,
        GameControlAction.TOGGLE_MOUSE_CURSOR to GameControlButton.SELECT,
        GameControlAction.TOGGLE_SPEAK to GameControlButton.HOME,
        GameControlAction.TOGGLE_MOUSELOOK to GameControlButton.START,
        GameControlAction.TOGGLE_FLYCAM to GameControlButton.RIGHT_STICK,
        GameControlAction.ADVANCE_FORWARD to GameControlButton.DPAD_UP,
        GameControlAction.ADVANCE_BACK to GameControlButton.DPAD_DOWN,
        GameControlAction.STRAFE_LEFT to GameControlButton.DPAD_LEFT,
        GameControlAction.STRAFE_RIGHT to GameControlButton.DPAD_RIGHT,
        GameControlAction.SCROLL_PLUS to null,
        GameControlAction.SCROLL_MINUS to null,
    )
    val avatarInvert = setOf(GameControlAction.STRAFE, GameControlAction.ADVANCE, GameControlAction.TURN)
    val avatar = GameControlModeMapping(avatarAxes, avatarButtons, avatarInvert)
    val mouselookButtons = avatarButtons.toMutableMap().apply {
        put(GameControlAction.MOUSE_CLICK_LEFT, GameControlButton.LEFT_SHOULDER)
        put(GameControlAction.MOUSE_CLICK_RIGHT, GameControlButton.RIGHT_SHOULDER)
        put(GameControlAction.ESC, null)
    }
    val mouselook = GameControlModeMapping(avatarAxes, mouselookButtons, avatarInvert)
    val cursorAxes = mapOf<String, GameControlInput>(
        GameControlAction.MOUSE_LEFT_RIGHT to GameControlInput.Axis(GameControlAxis.LEFT_X),
        GameControlAction.MOUSE_UP_DOWN to GameControlInput.Axis(GameControlAxis.LEFT_Y),
        GameControlAction.TURN to GameControlInput.Axis(GameControlAxis.RIGHT_X),
        GameControlAction.LOOK to GameControlInput.Axis(GameControlAxis.RIGHT_Y),
        GameControlAction.FLY to GameControlInput.Triggers,
    )
    val cursorButtons = avatarButtons.toMutableMap().apply {
        put(GameControlAction.MOUSE_CLICK_LEFT, GameControlButton.LEFT_SHOULDER)
        put(GameControlAction.MOUSE_CLICK_RIGHT, GameControlButton.RIGHT_SHOULDER)
        put(GameControlAction.ESC, null)
    }
    val cursor = GameControlModeMapping(cursorAxes, cursorButtons, avatarInvert)
    val flycamAxes = mapOf<String, GameControlInput>(
        GameControlAction.TRUCK to GameControlInput.Axis(GameControlAxis.LEFT_X),
        GameControlAction.DOLLY to GameControlInput.Axis(GameControlAxis.LEFT_Y),
        GameControlAction.PAN to GameControlInput.Axis(GameControlAxis.RIGHT_X),
        GameControlAction.TILT to GameControlInput.Axis(GameControlAxis.RIGHT_Y),
        GameControlAction.BOOM to GameControlInput.Triggers,
        GameControlAction.ROLL_AXIS to GameControlInput.None,
    )
    val flycamButtons = mapOf<String, GameControlButton?>(
        GameControlAction.ZOOM_OUT to GameControlButton.SOUTH,
        GameControlAction.ZOOM_IN to GameControlButton.NORTH,
        GameControlAction.TOGGLE_MOUSE_CURSOR to GameControlButton.SELECT,
        GameControlAction.TOGGLE_FLYCAM to GameControlButton.RIGHT_STICK,
        GameControlAction.UNROLL to null,
        GameControlAction.ROLL_CCW to null,
        GameControlAction.ROLL_CW to null,
        GameControlAction.ORBIT to GameControlButton.RIGHT_SHOULDER,
        GameControlAction.ESC to null,
    )
    val flycamInvert = setOf(GameControlAction.TRUCK, GameControlAction.DOLLY, GameControlAction.PAN)
    val flycam = GameControlModeMapping(flycamAxes, flycamButtons, flycamInvert)
    return mapOf(
        GameControlMode.AVATAR to avatar,
        GameControlMode.MOUSELOOK to mouselook,
        GameControlMode.FLYCAM to flycam,
        GameControlMode.CAPTIVE to avatar,
        GameControlMode.CURSOR to cursor,
    )
}

/**
 * The per-mode ModeButtons slot table (getDefaultButtonSemanticSlots): action
 * label → the canonical button index the DEFAULT mapping assigns it. Derived
 * mechanically from [defaultGameControlMappings], so it stays fixed no matter
 * how the user remaps buttons. NOTE (F55.2): the template doc's Flycam table
 * names bit 4 "Toggle AltZoom" and bit 10 "Roll CW", but the code binds
 * SELECT→"Toggle mouse cursor" and R_SHOULDER→"Orbit" (Roll CCW/CW are
 * unbound by default). The slot INDEX is what scripts see; this table follows
 * the code.
 */
fun defaultButtonSlots(mode: GameControlMode): Map<String, Int> {
    val mapping = defaultGameControlMappings()[mode] ?: return emptyMap()
    return mapping.buttons.mapNotNull { (label, button) -> button?.let { label to it.bit } }.toMap()
}

// ---------------------------------------------------------------------------
// Bridges (llgamecontrol.cpp, anonymous namespace). Each mirrors one of the
// viewer's bridge tables; keep them in sync by hand, as the viewer does.
// ---------------------------------------------------------------------------

/** Axis action → (posFlag, negFlag) (avatarAxisBridge). */
private val avatarAxisBridge: Map<String, Pair<Long, Long>> = mapOf(
    GameControlAction.STRAFE to (AgentControl.LEFT_POS to AgentControl.LEFT_NEG),
    GameControlAction.ADVANCE to (AgentControl.AT_POS to AgentControl.AT_NEG),
    GameControlAction.TURN to (AgentControl.YAW_POS to AgentControl.YAW_NEG),
    GameControlAction.LOOK to (AgentControl.PITCH_POS to AgentControl.PITCH_NEG),
    GameControlAction.FLY to (AgentControl.UP_POS to AgentControl.UP_NEG),
)

/** Button action → AGENT_CONTROL_* bit (avatarButtonBridge). "Sit down" / "Stand up" are NOT here: the viewer leaves them commented out (HACK bits consumed by LLAgent only when gated on avatar state); sit/stand go through the misc "Toggle sit" + the session's sitOnGround/standUp verbs. */
private val avatarButtonBridge: Map<String, Long> = mapOf(
    GameControlAction.JUMP to AgentControl.UP_POS,
    GameControlAction.CROUCH to AgentControl.UP_NEG,
    GameControlAction.FLY_UP to AgentControl.UP_POS,
    GameControlAction.FLY_DOWN to AgentControl.UP_NEG,
    GameControlAction.ADVANCE_FORWARD to AgentControl.AT_POS,
    GameControlAction.ADVANCE_BACK to AgentControl.AT_NEG,
    GameControlAction.STRAFE_LEFT to AgentControl.LEFT_POS,
    GameControlAction.STRAFE_RIGHT to AgentControl.LEFT_NEG,
    GameControlAction.TURN_LEFT to AgentControl.YAW_POS,
    GameControlAction.TURN_RIGHT to AgentControl.YAW_NEG,
    GameControlAction.LOOK_UP to AgentControl.PITCH_POS,
    GameControlAction.LOOK_DOWN to AgentControl.PITCH_NEG,
)

/** One-shot button action → AVATAR_ACTION_* bit (avatarMiscButtonBridge, edge-triggered). */
object GameControlMiscAction {
    const val TOGGLE_FLY = 1
    const val TOGGLE_SIT = 2
    const val TOGGLE_SPEAK = 4
    const val TOGGLE_FLYCAM = 8
    const val TOGGLE_MOUSELOOK = 16
    const val TOGGLE_MOUSE_CURSOR = 32
    const val ESCAPE = 64
}

private val avatarMiscButtonBridge: Map<String, Int> = mapOf(
    GameControlAction.TOGGLE_FLY to GameControlMiscAction.TOGGLE_FLY,
    GameControlAction.TOGGLE_SIT to GameControlMiscAction.TOGGLE_SIT,
    GameControlAction.TOGGLE_SPEAK to GameControlMiscAction.TOGGLE_SPEAK,
    GameControlAction.TOGGLE_FLYCAM to GameControlMiscAction.TOGGLE_FLYCAM,
    GameControlAction.TOGGLE_MOUSELOOK to GameControlMiscAction.TOGGLE_MOUSELOOK,
    GameControlAction.TOGGLE_MOUSE_CURSOR to GameControlMiscAction.TOGGLE_MOUSE_CURSOR,
    GameControlAction.ESC to GameControlMiscAction.ESCAPE,
)

/** Mouse-button action → AVATAR_MOUSE_BUTTON_* bit (avatarMouseButtonBridge, level-triggered). */
object GameControlMouseButton {
    const val LEFT = 1
    const val RIGHT = 2
}

private val avatarMouseButtonBridge: Map<String, Int> = mapOf(
    GameControlAction.MOUSE_CLICK_LEFT to GameControlMouseButton.LEFT,
    GameControlAction.MOUSE_CLICK_RIGHT to GameControlMouseButton.RIGHT,
)

/** Zoom/scroll button action → full-deflection sign (avatarZoomButtonBridge / avatarScrollButtonBridge). */
private val avatarZoomButtonBridge: Map<String, Float> = mapOf(
    GameControlAction.ZOOM_PLUS to 1f,
    GameControlAction.ZOOM_MINUS to -1f,
)
private val avatarScrollButtonBridge: Map<String, Float> = mapOf(
    GameControlAction.SCROLL_PLUS to 1f,
    GameControlAction.SCROLL_MINUS to -1f,
)

/** Cursor-mode digital cursor-move action → (isX, sign) (mouseCursorButtonBridge). */
private val mouseCursorButtonBridge: Map<String, Pair<Boolean, Float>> = mapOf(
    GameControlAction.CURSOR_UP to (false to 1f),
    GameControlAction.CURSOR_DOWN to (false to -1f),
    GameControlAction.CURSOR_LEFT to (true to -1f),
    GameControlAction.CURSOR_RIGHT to (true to 1f),
)

/** Axis action → semantic slot (avatarSemanticAxisSlots). */
private val avatarSemanticAxisSlots: Map<String, Int> = mapOf(
    GameControlAction.STRAFE to GameControlSemantic.STRAFE,
    GameControlAction.ADVANCE to GameControlSemantic.ADVANCE,
    GameControlAction.TURN to GameControlSemantic.TURN,
    GameControlAction.LOOK to GameControlSemantic.LOOK,
    GameControlAction.FLY to GameControlSemantic.RISE,
)

/** Cursor-mode axis action → semantic slot (cursorSemanticAxisSlots). */
private val cursorSemanticAxisSlots: Map<String, Int> = mapOf(
    GameControlAction.MOUSE_LEFT_RIGHT to GameControlSemantic.STRAFE,
    GameControlAction.MOUSE_UP_DOWN to GameControlSemantic.ADVANCE,
)

/** Button action → (semantic slot, sign): full-deflection fold-in (avatarSemanticButtonAxisSlots). */
private val avatarSemanticButtonAxisSlots: Map<String, Pair<Int, Float>> = mapOf(
    GameControlAction.STRAFE_LEFT to (GameControlSemantic.STRAFE to 1f),
    GameControlAction.STRAFE_RIGHT to (GameControlSemantic.STRAFE to -1f),
    GameControlAction.ADVANCE_FORWARD to (GameControlSemantic.ADVANCE to 1f),
    GameControlAction.ADVANCE_BACK to (GameControlSemantic.ADVANCE to -1f),
    GameControlAction.TURN_LEFT to (GameControlSemantic.TURN to 1f),
    GameControlAction.TURN_RIGHT to (GameControlSemantic.TURN to -1f),
    GameControlAction.LOOK_UP to (GameControlSemantic.LOOK to 1f),
    GameControlAction.LOOK_DOWN to (GameControlSemantic.LOOK to -1f),
    GameControlAction.JUMP to (GameControlSemantic.RISE to 1f),
    GameControlAction.CROUCH to (GameControlSemantic.RISE to -1f),
    GameControlAction.FLY_UP to (GameControlSemantic.RISE to 1f),
    GameControlAction.FLY_DOWN to (GameControlSemantic.RISE to -1f),
)

/** Flycam axis action → (channel, polarity) (flycamAxisBridge). */
private val flycamAxisBridge: Map<String, Pair<Int, Float>> = mapOf(
    GameControlAction.TRUCK to (GameControlSemantic.TRUCK to 1f),
    GameControlAction.DOLLY to (GameControlSemantic.DOLLY to 1f),
    GameControlAction.TILT to (GameControlSemantic.TILT to 1f),
    GameControlAction.PAN to (GameControlSemantic.PAN to 1f),
    GameControlAction.BOOM to (GameControlSemantic.BOOM to 1f),
    GameControlAction.ROLL_AXIS to (GameControlSemantic.ROLL to 1f),
    GameControlAction.ZOOM_IN_OUT to (GameControlSemantic.ZOOM to 1f),
)

/** Flycam button action → (channel, polarity) (flycamButtonBridge). */
private val flycamButtonBridge: Map<String, Pair<Int, Float>> = mapOf(
    GameControlAction.TRUCK_LEFT to (GameControlSemantic.TRUCK to 1f),
    GameControlAction.TRUCK_RIGHT to (GameControlSemantic.TRUCK to -1f),
    GameControlAction.DOLLY_FORWARD to (GameControlSemantic.DOLLY to 1f),
    GameControlAction.DOLLY_BACK to (GameControlSemantic.DOLLY to -1f),
    GameControlAction.PAN_LEFT to (GameControlSemantic.PAN to 1f),
    GameControlAction.PAN_RIGHT to (GameControlSemantic.PAN to -1f),
    GameControlAction.TILT_UP to (GameControlSemantic.TILT to 1f),
    GameControlAction.TILT_DOWN to (GameControlSemantic.TILT to -1f),
    GameControlAction.BOOM_UP to (GameControlSemantic.BOOM to 1f),
    GameControlAction.BOOM_DOWN to (GameControlSemantic.BOOM to -1f),
    GameControlAction.ROLL_CCW to (GameControlSemantic.ROLL to -1f),
    GameControlAction.ROLL_CW to (GameControlSemantic.ROLL to 1f),
    GameControlAction.ZOOM_IN to (GameControlSemantic.ZOOM to 1f),
    GameControlAction.ZOOM_OUT to (GameControlSemantic.ZOOM to -1f),
)

/** Flycam one-shot action → FLYCAM_ACTION_* bit (flycamMiscButtonBridge, edge-triggered). */
object GameControlFlycamMiscAction {
    const val UNROLL = 1
    const val ESCAPE = 2
}

private val flycamMiscButtonBridge: Map<String, Int> = mapOf(
    GameControlAction.UNROLL to GameControlFlycamMiscAction.UNROLL,
    GameControlAction.ESC to GameControlFlycamMiscAction.ESCAPE,
)

/** Flycam level-triggered modifier → FLYCAM_MODIFIER_* bit (flycamModifierButtonBridge). */
object GameControlFlycamModifier {
    const val ORBIT = 1
}

private val flycamModifierButtonBridge: Map<String, Int> = mapOf(
    GameControlAction.ORBIT to GameControlFlycamModifier.ORBIT,
)

// ---------------------------------------------------------------------------
// Input state
// ---------------------------------------------------------------------------

/**
 * One snapshot of canonical controller input, after device calibration:
 * [axes] are the six S16 values in SDL convention (stick up/left negative,
 * triggers one-sided [0, 32767]), [buttons] the pressed canonical buttons.
 * Cursor-mode extras: the shell-fed on-screen cursor position ([cursorX],
 * [cursorY] in pixels from the upper-left of the [cursorRectWidth]×
 * [cursorRectHeight] rect — the module has no notion of window geometry,
 * so the shell feeds it via setMouseCursorPosition) and the hardware mouse
 * buttons, which count as "Mouse click left/right" in Cursor mode.
 */
data class GameControlInputState(
    val axes: List<Int> = List(GameControl.AXIS_COUNT) { 0 },
    val buttons: Set<GameControlButton> = emptySet(),
    val cursorX: Int = 0,
    val cursorY: Int = 0,
    val cursorRectWidth: Int = 0,
    val cursorRectHeight: Int = 0,
    val cursorLeftDown: Boolean = false,
    val cursorRightDown: Boolean = false,
) {
    init {
        require(axes.size == GameControl.AXIS_COUNT) { "canonical axes must have ${GameControl.AXIS_COUNT} values" }
    }

    /** Canonical button mask (U32 over the 32 button bits). */
    val buttonMask: Long get() {
        var m = 0L
        for (b in buttons) m = m or (1L shl b.bit)
        return m
    }
}

/**
 * The keyboard translation (setExternalInput): the AGENT_CONTROL_* bits that
 * map directly onto a canonical axis, at half (walk) / full (run) magnitude,
 * plus the buttons reverse-looked-up through the live mapping (a pressed
 * control flag yields a "pressed" button for whichever button is currently
 * bound to the action that produces that flag). [actionFlags] is kept raw
 * for the semantic keyboard fold-in.
 */
data class KeyboardGameControl(
    val axes: List<Int>,
    val buttons: Long,
    val actionFlags: Long,
    val isRunning: Boolean,
)

/** setExternalInput's AXIS_BITS: (posFlag, negFlag, canonical axis). */
private val keyboardAxisBits: List<Triple<Long, Long, GameControlAxis>> = listOf(
    Triple(AgentControl.LEFT_POS, AgentControl.LEFT_NEG, GameControlAxis.LEFT_X),
    Triple(AgentControl.AT_POS, AgentControl.AT_NEG, GameControlAxis.LEFT_Y),
    Triple(AgentControl.YAW_POS, AgentControl.YAW_NEG, GameControlAxis.RIGHT_X),
    Triple(AgentControl.PITCH_POS, AgentControl.PITCH_NEG, GameControlAxis.RIGHT_Y),
    Triple(AgentControl.UP_POS, AgentControl.UP_NEG, GameControlAxis.LEFT_TRIGGER),
)

/**
 * Translates keyboard control flags into canonical GameControl input
 * (LLGameControllerManager::setExternalInput). A keyboard "walk" looks like
 * a half-deflected axis (16383), a "run" like a fully-deflected one (32767) —
 * the flat 50% approximation of the 0.9/0.7 analog hysteresis. Other
 * AGENT_CONTROL_* bits (Stop, fast-movement modifiers, sit, etc.) have no
 * direct GameControl axis/button equivalent and are left untranslated.
 * Example the survey pins: keyboard C (crouch = UP_NEG) yields
 * LEFT_TRIGGER −16383 plus BUTTON_EAST pressed (Crouch's default binding).
 */
fun translateKeyboard(actionFlags: Long, isRunning: Boolean, mapping: GameControlModeMapping): KeyboardGameControl {
    val magnitude = if (isRunning) GameControl.MAX_AXIS_VALUE else GameControl.MAX_AXIS_VALUE / 2
    val axes = MutableList(GameControl.AXIS_COUNT) { 0 }
    for ((pos, neg, axis) in keyboardAxisBits) {
        var value = 0
        if (actionFlags and pos != 0L) value += magnitude
        if (actionFlags and neg != 0L) value -= magnitude
        axes[axis.index] = value.coerceIn(GameControl.MIN_AXIS_VALUE, GameControl.MAX_AXIS_VALUE)
    }
    // Reverse lookup: a pressed control flag marks whichever button is
    // currently bound to the action that produces that flag. Only
    // avatarButtonBridge labels have a persistent flag to test; one-shot
    // misc labels are skipped (the viewer does the same).
    val buttonForLabel = mapping.buttons.entries.mapNotNull { (label, button) -> button?.let { label to it } }.toMap()
    var buttons = 0L
    for ((label, flag) in avatarButtonBridge) {
        if (actionFlags and flag == 0L) continue
        val button = buttonForLabel[label] ?: continue
        buttons = buttons or (1L shl button.bit)
    }
    return KeyboardGameControl(axes, buttons, actionFlags, isRunning)
}

// ---------------------------------------------------------------------------
// Server state (the GameControlData wire state)
// ---------------------------------------------------------------------------

/**
 * The GameControlData wire state for one frame (LLGameControl::ServerState,
 * minus the resend bookkeeping, which lives in [GameControlEngine]):
 * the mode, the canonical axes/buttons (controller + keyboard summed,
 * clamped), and the semantic axes/buttons in the mode's slot order.
 */
data class GameControlServerState(
    val mode: GameControlMode,
    val axes: List<Int>,
    val buttons: Long,
    val semanticAxes: List<Int>,
    val semanticButtons: Long,
) {
    companion object {
        fun empty(mode: GameControlMode): GameControlServerState =
            GameControlServerState(mode, List(GameControl.AXIS_COUNT) { 0 }, 0L, List(numSemanticAxesForMode(mode)) { 0 }, 0L)
    }
}

/** One canonical axis' signed deflection (positive half minus negative half). For signed S16 input this is the value itself; triggers are one-sided, so theirs is the press magnitude. */
private fun deflection(value: Int): Int = value

/** Resolves a mode mapping into per-canonical-axis action bindings: (action label, half, invert). A TRIGGERS binding fans out to both trigger axes (left = negative half, right = positive half). */
private enum class AxisHalf { FULL, NEGATIVE, POSITIVE }

private data class AxisBinding(val label: String, val half: AxisHalf, val invert: Boolean)

private fun axisBindings(mapping: GameControlModeMapping): Map<GameControlAxis, AxisBinding> {
    val out = mutableMapOf<GameControlAxis, AxisBinding>()
    for ((action, input) in mapping.axes) {
        val invert = action in mapping.invert
        when (input) {
            is GameControlInput.Axis -> out[input.axis] = AxisBinding(action, AxisHalf.FULL, invert)
            is GameControlInput.Triggers -> {
                out[GameControlAxis.LEFT_TRIGGER] = AxisBinding(action, AxisHalf.NEGATIVE, invert)
                out[GameControlAxis.RIGHT_TRIGGER] = AxisBinding(action, AxisHalf.POSITIVE, invert)
            }
            is GameControlInput.None -> Unit
        }
    }
    return out
}

/** Inverts a mode mapping into button → action label (last write wins on collision, as in the viewer). */
private fun buttonLabels(mapping: GameControlModeMapping): Map<GameControlButton, String> {
    val out = mutableMapOf<GameControlButton, String>()
    for ((label, button) in mapping.buttons) {
        if (button != null) out[button] = label
    }
    return out
}

private fun strongest(current: Int, candidate: Int): Int =
    if (abs(candidate) > abs(current)) candidate else current

/**
 * Fills the semantic axes/buttons from controller + keyboard state
 * (LLGameControllerManager::computeSemanticState). The caller passes the
 * already-calibrated canonical controller axes/buttons and the keyboard
 * translation (or null when no keyboard input is active); the canonical Axes
 * block is the controller + keyboard sum (clamped), the canonical Buttons
 * block their OR.
 *
 * Rules, per mode family:
 * - Avatar/Mouselook/Captive/Cursor: each bound axis contributes its signed
 *   deflection (per-action invert applied) to its semantic slot, strongest
 *   wins; pressed movement buttons fold in at full ±32767 AND set their
 *   ModeButtons bit (analog tilt only ever shows in ModeAxes); keyboard
 *   flags fold in on top at half/full magnitude (YAW→TURN, PITCH→LOOK,
 *   UP→RISE, LEFT→STRAFE, AT→ADVANCE). Cursor mode skips the button and
 *   keyboard fold-ins (D-pad moves the avatar locally, not in ModeAxes)
 *   and fills slots 2–5 from the shell-fed cursor position (PX/PY pixels,
 *   NX/NY [0,1] → [0,32767]).
 * - Flycam: same axis/button fold-in through the flycam bridges (channel +
 *   polarity); no keyboard path exists.
 * - NONE: everything zero.
 * - ModeButtons: every pressed button (controller OR keyboard-simulated)
 *   sets the bit for whichever action is CURRENTLY bound to it, looked up
 *   against the mode's DEFAULT mapping — not the bit matching the button's
 *   own canonical index. In Cursor mode the hardware mouse buttons also
 *   count as "Mouse click left/right".
 */
fun computeServerState(
    mode: GameControlMode,
    mapping: GameControlModeMapping,
    controller: GameControlInputState,
    keyboard: KeyboardGameControl?,
): GameControlServerState {
    if (mode == GameControlMode.NONE) return GameControlServerState.empty(mode)
    val slotCount = numSemanticAxesForMode(mode)
    val semantic = MutableList(slotCount) { 0 }
    val kbAxes = keyboard?.axes ?: List(GameControl.AXIS_COUNT) { 0 }
    val axes = List(GameControl.AXIS_COUNT) { i ->
        (controller.axes[i] + kbAxes[i]).coerceIn(GameControl.MIN_AXIS_VALUE, GameControl.MAX_AXIS_VALUE)
    }
    val buttons = controller.buttonMask or (keyboard?.buttons ?: 0L)
    val labels = buttonLabels(mapping)
    val bindings = axisBindings(mapping)

    if (mode == GameControlMode.FLYCAM) {
        for ((axis, binding) in bindings) {
            val effect = flycamAxisBridge[binding.label] ?: continue
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(controller.axes[axis.index])
                else -> deflection(controller.axes[axis.index])
            }
            if (binding.invert) value = -value
            val signed = (effect.second * value).toInt()
            semantic[effect.first] = strongest(semantic[effect.first], signed)
        }
        // Movement buttons, controller only — the keyboard's contribution to
        // these same actions is folded in below via the keyboard flags.
        for (bit in 0 until GameControl.BUTTON_COUNT) {
            if (controller.buttonMask and (1L shl bit) == 0L) continue
            val button = GameControlButton.entries[bit]
            val label = labels[button] ?: continue
            val effect = flycamButtonBridge[label] ?: continue
            val full = (effect.second * GameControl.MAX_AXIS_VALUE).toInt()
            semantic[effect.first] = strongest(semantic[effect.first], full)
        }
    } else {
        val isCursor = mode == GameControlMode.CURSOR
        val axisSlots = if (isCursor) cursorSemanticAxisSlots else avatarSemanticAxisSlots
        for ((axis, binding) in bindings) {
            val slot = axisSlots[binding.label] ?: continue
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(controller.axes[axis.index])
                else -> deflection(controller.axes[axis.index])
            }
            if (binding.invert) value = -value
            semantic[slot] = strongest(semantic[slot], value)
        }
        if (!isCursor) {
            // Movement buttons, controller only — the keyboard's contribution
            // to these same actions is folded in below via the keyboard flags.
            for (bit in 0 until GameControl.BUTTON_COUNT) {
                if (controller.buttonMask and (1L shl bit) == 0L) continue
                val button = GameControlButton.entries[bit]
                val label = labels[button] ?: continue
                val effect = avatarSemanticButtonAxisSlots[label] ?: continue
                val full = (effect.second * GameControl.MAX_AXIS_VALUE).toInt()
                semantic[effect.first] = strongest(semantic[effect.first], full)
            }
            // Keyboard-only contribution, summed on top of the controller value.
            val kbFlags = keyboard?.actionFlags ?: 0L
            val kbMagnitude = if (keyboard?.isRunning == true) GameControl.MAX_AXIS_VALUE else GameControl.MAX_AXIS_VALUE / 2
            val keyAxisBits = listOf(
                Triple(AgentControl.YAW_POS, AgentControl.YAW_NEG, GameControlSemantic.TURN),
                Triple(AgentControl.PITCH_POS, AgentControl.PITCH_NEG, GameControlSemantic.LOOK),
                Triple(AgentControl.UP_POS, AgentControl.UP_NEG, GameControlSemantic.RISE),
                Triple(AgentControl.LEFT_POS, AgentControl.LEFT_NEG, GameControlSemantic.STRAFE),
                Triple(AgentControl.AT_POS, AgentControl.AT_NEG, GameControlSemantic.ADVANCE),
            )
            for ((pos, neg, slot) in keyAxisBits) {
                var kbValue = 0
                if (kbFlags and pos != 0L) kbValue += kbMagnitude
                if (kbFlags and neg != 0L) kbValue -= kbMagnitude
                semantic[slot] += kbValue
            }
        } else {
            val px = controller.cursorX.coerceIn(0, controller.cursorRectWidth)
            val py = controller.cursorY.coerceIn(0, controller.cursorRectHeight)
            semantic[GameControlSemantic.CURSOR_PX] = px
            semantic[GameControlSemantic.CURSOR_PY] = py
            semantic[GameControlSemantic.CURSOR_NX] = if (controller.cursorRectWidth > 0) {
                ((px * GameControl.MAX_AXIS_VALUE + controller.cursorRectWidth / 2) / controller.cursorRectWidth)
                    .coerceIn(0, GameControl.MAX_AXIS_VALUE)
            } else 0
            semantic[GameControlSemantic.CURSOR_NY] = if (controller.cursorRectHeight > 0) {
                ((py * GameControl.MAX_AXIS_VALUE + controller.cursorRectHeight / 2) / controller.cursorRectHeight)
                    .coerceIn(0, GameControl.MAX_AXIS_VALUE)
            } else 0
        }
    }

    val clamped = semantic.map { it.coerceIn(GameControl.MIN_AXIS_VALUE, GameControl.MAX_AXIS_VALUE) }
    // ModeButtons: pressed button → the slot its CURRENT action owns in the DEFAULT mapping.
    val defaultSlots = defaultButtonSlots(mode)
    var semanticButtons = 0L
    for (bit in 0 until GameControl.BUTTON_COUNT) {
        if (buttons and (1L shl bit) == 0L) continue
        val button = GameControlButton.entries[bit]
        val label = labels[button] ?: continue
        val slot = defaultSlots[label] ?: continue
        semanticButtons = semanticButtons or (1L shl slot)
    }
    if (mode == GameControlMode.CURSOR) {
        if (controller.cursorLeftDown) {
            defaultSlots[GameControlAction.MOUSE_CLICK_LEFT]?.let { semanticButtons = semanticButtons or (1L shl it) }
        }
        if (controller.cursorRightDown) {
            defaultSlots[GameControlAction.MOUSE_CLICK_RIGHT]?.let { semanticButtons = semanticButtons or (1L shl it) }
        }
    }
    return GameControlServerState(mode, axes, buttons, clamped, semanticButtons)
}

// ---------------------------------------------------------------------------
// Local avatar actions (the AgentUpdate side)
// ---------------------------------------------------------------------------

/**
 * The local-avatar translation of controller input
 * (LLGameControl::AgentActions): the AGENT_CONTROL_* flags for the next
 * AgentUpdate, the analog run state, the turn/look amplitudes in [-1, 1]
 * (which modulate turn speeds — the shell's camera owns the application,
 * there is no camera model in core), the cursor/zoom/scroll amplitudes, the
 * one-shot toggle bits, the held mouse-button bits, and — Flycam mode only —
 * the seven flycam channels in [-1, 1] plus its one-shot misc bits and the
 * level-triggered orbit modifier. FAST_AT is NOT set here: the session adds
 * it when [isRunning] (run on the wire is just FAST_AT; there is no
 * ALWAYS_RUN flag).
 *
 * This merges the viewer's computeAgentActions (avatar modes) and
 * getFlycamInputs (flycam channels/misc/modifiers) into one call: both read
 * the same bindings from the same state, so one call gives the session
 * everything it applies per frame.
 */
data class GameControlActions(
    val controlFlags: Long = 0L,
    val isRunning: Boolean = false,
    val yawAmplitude: Float = 0f,
    val pitchAmplitude: Float = 0f,
    val mouseDx: Float = 0f,
    val mouseDy: Float = 0f,
    val zoomAmplitude: Float = 0f,
    val scrollAmplitude: Float = 0f,
    val miscBits: Int = 0,
    val mouseButtonBits: Int = 0,
    val flycamChannels: List<Float> = List(7) { 0f },
    val flycamMiscBits: Int = 0,
    val flycamOrbit: Boolean = false,
)

/** Analog run hysteresis (computeAgentActions): engage past 90%, release below 70%. */
class RunState {
    var isRunning: Boolean = false
        private set

    /** [movementMagnitude] is the largest |Strafe/Advance| deflection this frame (0..32767). */
    fun update(movementMagnitude: Int): Boolean {
        val fraction = movementMagnitude.toFloat() / GameControl.MAX_AXIS_VALUE
        if (fraction > GameControl.RUN_ENGAGE_FRACTION) isRunning = true
        else if (fraction < GameControl.RUN_RELEASE_FRACTION) isRunning = false
        return isRunning
    }

    fun reset() {
        isRunning = false
    }
}

private fun clampAmplitude(value: Int): Float =
    (value.toFloat() / GameControl.MAX_AXIS_VALUE).coerceIn(-1f, 1f)

/**
 * Translates controller input into local avatar actions
 * (computeAgentActions + getFlycamInputs). [prevButtons] is the pressed mask
 * from the previous call — one-shot misc actions fire only on the
 * not-pressed → pressed edge, per physical button. [runState] carries the
 * 0.9/0.7 hysteresis across calls; pass the engine's instance, not a fresh
 * one, or run flickers at the boundary. Keyboard input is NOT folded in
 * here: the session ORs the keyboard flags (from setMovement) with these —
 * in the viewer the keyboard sets the agent's flags directly and the
 * controller path only adds its own.
 */
fun computeActions(
    mode: GameControlMode,
    mapping: GameControlModeMapping,
    input: GameControlInputState,
    prevButtons: Long,
    runState: RunState,
): GameControlActions {
    if (mode == GameControlMode.NONE || !mapping.enabled) return GameControlActions()
    val labels = buttonLabels(mapping)
    val bindings = axisBindings(mapping)
    var controlFlags = 0L
    var yawValue = 0
    var pitchValue = 0
    var mouseDx = 0
    var mouseDy = 0
    var zoomValue = 0
    var scrollValue = 0
    var movementMagnitude = 0
    val flycam = MutableList(7) { 0 }

    if (mode == GameControlMode.FLYCAM) {
        for ((axis, binding) in bindings) {
            val effect = flycamAxisBridge[binding.label] ?: continue
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
                else -> deflection(input.axes[axis.index])
            }
            if (binding.invert) value = -value
            val signed = (effect.second * value).toInt()
            flycam[effect.first] = strongest(flycam[effect.first], signed)
        }
        var miscBits = 0
        var orbit = false
        for (bit in 0 until GameControl.BUTTON_COUNT) {
            val button = GameControlButton.entries[bit]
            val pressed = input.buttonMask and (1L shl bit) != 0L
            if (!pressed) continue
            val label = labels[button] ?: continue
            val effect = flycamButtonBridge[label]
            if (effect != null) {
                val full = (effect.second * GameControl.MAX_AXIS_VALUE).toInt()
                flycam[effect.first] = strongest(flycam[effect.first], full)
                continue
            }
            val misc = flycamMiscButtonBridge[label]
            if (misc != null && prevButtons and (1L shl bit) == 0L) miscBits = miscBits or misc
            val modifier = flycamModifierButtonBridge[label]
            if (modifier != null) orbit = true
        }
        return GameControlActions(
            flycamChannels = flycam.map { clampAmplitude(it) },
            flycamMiscBits = miscBits,
            flycamOrbit = orbit,
        )
    }

    val isCursor = mode == GameControlMode.CURSOR
    for ((axis, binding) in bindings) {
        // "Zoom +/-" drives the camera FOV rate and "Scroll +/-" the camera
        // distance — captured separately, they set no control flag.
        if (binding.label == GameControlAction.ZOOM_AXIS) {
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
                else -> deflection(input.axes[axis.index])
            }
            if (binding.invert) value = -value
            zoomValue = strongest(zoomValue, value)
            continue
        }
        if (binding.label == GameControlAction.SCROLL_AXIS) {
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
                else -> deflection(input.axes[axis.index])
            }
            if (binding.invert) value = -value
            scrollValue = strongest(scrollValue, value)
            continue
        }
        if (isCursor && binding.label == GameControlAction.MOUSE_LEFT_RIGHT) {
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
                else -> deflection(input.axes[axis.index])
            }
            if (binding.invert) value = -value
            mouseDx = strongest(mouseDx, value)
            continue
        }
        if (isCursor && binding.label == GameControlAction.MOUSE_UP_DOWN) {
            var value = when (binding.half) {
                AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
                else -> deflection(input.axes[axis.index])
            }
            if (binding.invert) value = -value
            mouseDy = strongest(mouseDy, value)
            continue
        }
        val bridge = avatarAxisBridge[binding.label] ?: continue
        var value = when (binding.half) {
            AxisHalf.NEGATIVE -> -deflection(input.axes[axis.index])
            else -> deflection(input.axes[axis.index])
        }
        if (binding.invert) value = -value
        if (value > GameControl.AXIS_THRESHOLD) controlFlags = controlFlags or bridge.first
        if (value < -GameControl.AXIS_THRESHOLD) controlFlags = controlFlags or bridge.second
        if (binding.label == GameControlAction.STRAFE || binding.label == GameControlAction.ADVANCE) {
            movementMagnitude = maxOf(movementMagnitude, abs(value))
        } else if (binding.label == GameControlAction.TURN) {
            if (abs(value) > abs(yawValue)) yawValue = value
        } else if (binding.label == GameControlAction.LOOK) {
            if (abs(value) > abs(pitchValue)) pitchValue = value
        }
    }

    var miscBits = 0
    var mouseButtonBits = 0
    for (bit in 0 until GameControl.BUTTON_COUNT) {
        val button = GameControlButton.entries[bit]
        val pressed = input.buttonMask and (1L shl bit) != 0L
        if (!pressed) continue
        val label = labels[button] ?: continue
        val flag = avatarButtonBridge[label]
        if (flag != null) {
            controlFlags = controlFlags or flag
            // Button input modulates the turn/look amplitudes at full deflection.
            if (label == GameControlAction.TURN_LEFT && GameControl.MAX_AXIS_VALUE > abs(yawValue)) yawValue = GameControl.MAX_AXIS_VALUE
            else if (label == GameControlAction.TURN_RIGHT && GameControl.MAX_AXIS_VALUE > abs(yawValue)) yawValue = -GameControl.MAX_AXIS_VALUE
            else if (label == GameControlAction.LOOK_UP && GameControl.MAX_AXIS_VALUE > abs(pitchValue)) pitchValue = GameControl.MAX_AXIS_VALUE
            else if (label == GameControlAction.LOOK_DOWN && GameControl.MAX_AXIS_VALUE > abs(pitchValue)) pitchValue = -GameControl.MAX_AXIS_VALUE
            continue
        }
        val mouse = avatarMouseButtonBridge[label]
        if (mouse != null) {
            mouseButtonBits = mouseButtonBits or mouse
            continue
        }
        val cursorEffect = mouseCursorButtonBridge[label]
        if (cursorEffect != null) {
            val full = (cursorEffect.second * GameControl.MAX_AXIS_VALUE).toInt()
            if (cursorEffect.first) mouseDx = strongest(mouseDx, full) else mouseDy = strongest(mouseDy, full)
            continue
        }
        val zoom = avatarZoomButtonBridge[label]
        if (zoom != null) {
            val full = (zoom * GameControl.MAX_AXIS_VALUE).toInt()
            zoomValue = strongest(zoomValue, full)
            continue
        }
        val scroll = avatarScrollButtonBridge[label]
        if (scroll != null) {
            val full = (scroll * GameControl.MAX_AXIS_VALUE).toInt()
            scrollValue = strongest(scrollValue, full)
            continue
        }
        val misc = avatarMiscButtonBridge[label]
        if (misc != null && prevButtons and (1L shl bit) == 0L) miscBits = miscBits or misc
    }

    return GameControlActions(
        controlFlags = controlFlags,
        isRunning = runState.update(movementMagnitude),
        yawAmplitude = clampAmplitude(yawValue),
        pitchAmplitude = clampAmplitude(pitchValue),
        mouseDx = clampAmplitude(mouseDx),
        mouseDy = clampAmplitude(mouseDy),
        zoomAmplitude = clampAmplitude(zoomValue),
        scrollAmplitude = clampAmplitude(scrollValue),
        miscBits = miscBits,
        mouseButtonBits = mouseButtonBits,
    )
}

// ---------------------------------------------------------------------------
// Engine: stateful per-frame driver (LLGameControllerManager, core half)
// ---------------------------------------------------------------------------

/**
 * The stateful game-control driver: holds the mode, the mappings, the
 * calibrated canonical input, the keyboard translation, the run hysteresis
 * and the send schedule, and answers the two questions the session asks per
 * frame — "what do I do locally?" ([lastActions]) and "what do I send to the
 * simulator?" ([pollSend]).
 *
 * Send scheduling is the viewer's, in milliseconds: a state change pulls the
 * next-send deadline up to at most now + the minimum send period (never
 * earlier than the already-pending deadline); after a send the deadline
 * moves to now + max(resend period, minimum period), with the resend period
 * starting at 100 ms and ×4 per resend. The minimum send period is
 * max(1/serverFrameRate, 1/45 Hz). The deadline is checked by [pollSend];
 * the REGION GATE is the session's job — it must only call [pollSend] when
 * the region advertises GameControlEnabled, so that while unsupported the
 * deadline is left untouched and the first frame after the feature appears
 * sends immediately (doFrame, llappviewer.cpp).
 *
 * [packet] sequence: the per-message U8 sequence, wrapping after 255.
 * [clear] resets the input state (disconnect); the packet sequence keeps
 * running across regions, as in the viewer.
 */
class GameControlEngine(
    var mappings: Map<GameControlMode, GameControlModeMapping> = defaultGameControlMappings(),
    var axisOptions: List<GameControlAxisOptions> = List(GameControl.AXIS_COUNT) { GameControlAxisOptions() },
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    var mode: GameControlMode = GameControlMode.AVATAR
        private set
    /** The "Send GameControl Data to Server" preference (default true). */
    var sendToServer: Boolean = true
    private var serverFrameRateHz: Float = GameControl.DEFAULT_SERVER_FRAME_RATE_HZ

    private var input: GameControlInputState = GameControlInputState()
    private var keyboard: KeyboardGameControl? = null
    private var prevButtons: Long = 0L
    private val runState = RunState()
    private var packetNum: Int = 0
    private var lastServerState: GameControlServerState = GameControlServerState.empty(GameControlMode.AVATAR)
    private var lastSentState: GameControlServerState? = null
    private var nextSendMs: Long = 0L
    private var nextResendPeriodMs: Long = 0L

    /** The latest wire state (mode + canonical + semantic), recomputed on every feed. */
    val serverState: GameControlServerState get() = lastServerState
    /** The latest local-avatar actions, recomputed on every feed. */
    var lastActions: GameControlActions = GameControlActions()
        private set

    /** setServerFrameRate: clamp to [1, 45]; ≤ 0 restores the 45 Hz default. */
    fun setServerFrameRate(fps: Float) {
        serverFrameRateHz = if (fps <= 0f) GameControl.DEFAULT_SERVER_FRAME_RATE_HZ
        else fps.coerceIn(GameControl.MIN_SERVER_FRAME_RATE_HZ, GameControl.DEFAULT_SERVER_FRAME_RATE_HZ)
    }

    fun minSendPeriodMs(): Long =
        maxOf((1000f / serverFrameRateHz).toLong(), (1000f / GameControl.DEFAULT_SERVER_FRAME_RATE_HZ).toLong())

    fun setMode(newMode: GameControlMode) {
        if (newMode == mode) return
        mode = newMode
        recompute()
    }

    /**
     * Feeds raw canonical axes (S16, SDL convention) + pressed buttons.
     * Each axis is calibrated through its [GameControlAxisOptions] first
     * (multiplier / dead zone / offset).
     */
    fun feedCanonical(axes: List<Int>, buttons: Set<GameControlButton>) {
        require(axes.size == GameControl.AXIS_COUNT) { "canonical axes must have ${GameControl.AXIS_COUNT} values" }
        val calibrated = axes.mapIndexed { i, v -> axisOptions[i].calibrate(v) }
        input = input.copy(axes = calibrated, buttons = buttons)
        recompute()
    }

    /** Feeds normalised axes in [-1, 1] (SDL convention: stick up/left negative) + pressed buttons. */
    fun feedNormalized(axes: List<Float>, buttons: Set<GameControlButton>) {
        require(axes.size == GameControl.AXIS_COUNT) { "canonical axes must have ${GameControl.AXIS_COUNT} values" }
        val raw = axes.map { (it * GameControl.MAX_AXIS_VALUE).toInt().coerceIn(GameControl.MIN_AXIS_VALUE, GameControl.MAX_AXIS_VALUE) }
        feedCanonical(raw, buttons)
    }

    /** Feeds keyboard control flags (setExternalInput); [isRunning] is the keyboard's run state. */
    fun feedKeyboard(actionFlags: Long, isRunning: Boolean) {
        val mapping = mappings[mode] ?: defaultGameControlMappings()[mode] ?: GameControlModeMapping(emptyMap(), emptyMap())
        keyboard = translateKeyboard(actionFlags, isRunning, mapping)
        recompute()
    }

    /** Feeds the shell's on-screen cursor position (Cursor mode's PX/PY/NX/NY slots). */
    fun setCursorPosition(pixelX: Int, pixelY: Int, rectWidth: Int, rectHeight: Int) {
        input = input.copy(cursorX = pixelX, cursorY = pixelY, cursorRectWidth = rectWidth, cursorRectHeight = rectHeight)
        recompute()
    }

    /** Feeds the hardware mouse buttons (Cursor mode's "Mouse click left/right"). */
    fun setCursorButtons(leftDown: Boolean, rightDown: Boolean) {
        input = input.copy(cursorLeftDown = leftDown, cursorRightDown = rightDown)
        recompute()
    }

    /** The next GameControlData packet sequence number (wraps after 255). */
    fun nextPacket(): Int {
        val p = packetNum
        packetNum = (packetNum + 1) and 0xFF
        return p
    }

    /**
     * Returns the state to send when a GameControlData is due (the deadline
     * has passed), and advances the resend schedule as if sent. Returns null
     * when nothing is due, when [sendToServer] is off, or when the mode is
     * NONE — in all three cases the deadline is left untouched. The caller
     * (the session) applies the region gate BEFORE calling this.
     */
    fun pollSend(nowMs: Long = clock()): GameControlServerState? {
        if (!sendToServer || mode == GameControlMode.NONE) return null
        if (nowMs <= nextSendMs) return null
        val state = lastServerState
        lastSentState = state
        nextResendPeriodMs = if (nextResendPeriodMs == 0L) {
            maxOf(GameControl.FIRST_RESEND_PERIOD_MS, minSendPeriodMs())
        } else {
            nextResendPeriodMs * GameControl.RESEND_EXPANSION_RATE
        }
        nextSendMs = nowMs + maxOf(nextResendPeriodMs, minSendPeriodMs())
        return state
    }

    /** Resets the input state (disconnect). The packet sequence keeps running. */
    fun clear() {
        input = GameControlInputState()
        keyboard = null
        prevButtons = 0L
        runState.reset()
        lastServerState = GameControlServerState.empty(mode)
        lastSentState = null
        nextSendMs = 0L
        nextResendPeriodMs = 0L
        lastActions = GameControlActions()
    }

    private fun recompute() {
        val mapping = mappings[mode] ?: defaultGameControlMappings()[mode] ?: GameControlModeMapping(emptyMap(), emptyMap())
        val prev = prevButtons
        val actions = computeActions(mode, mapping, input, prev, runState)
        prevButtons = input.buttonMask
        lastActions = actions
        val state = computeServerState(mode, mapping, input, keyboard)
        if (state != lastServerState) {
            lastServerState = state
            // scheduleImmediateResend: restart the resend backoff and pull the
            // deadline up to at most now + the minimum send period (never later).
            nextResendPeriodMs = 0L
            nextSendMs = minOf(nextSendMs, clock() + minSendPeriodMs())
        } else {
            lastServerState = state
        }
    }
}

// ---------------------------------------------------------------------------
// Region gate (llviewerregion.cpp gameControlEnabled)
// ---------------------------------------------------------------------------

/**
 * The GameControlEnabled region gate: reads the region's SimulatorFeatures
 * and answers whether it advertises `GameControlEnabled`. Fails closed
 * (false) when the region does not answer, does not carry the key, or the
 * fetch fails. The mechanism is the official viewer's, pinned to
 * `llviewerregion.cpp` (`LLViewerRegion::requestSimulatorFeatures` +
 * `LLViewerRegionImpl::requestSimulatorFeatureCoro`, `LLViewerRegion::
 * gameControlEnabled`): resolve the SimulatorFeatures *capability URL*
 * from the seed, then GET that URL — the returned map IS the feature map.
 * A seed POST alone does NOT return the features; it returns the cap URL
 * (the U-55 live leg against OpenSim proved this: the seed answers
 * `{"SimulatorFeatures": "http://127.0.0.1:9000/<uuid>"}`). The first
 * draft of this gate made the one-step mistake — POSTing the seed and
 * treating the answer as the feature map — which would have read false
 * forever on a grid that does offer the feature; the live leg caught it
 * before landing. (VoiceSignaling.simulatorFeatures has the same one-step
 * shape — a pre-existing voice-side item, not fixed in this chunk.)
 * The region's SimulatorFeatures are fetched per region entry, like the
 * voice gate.
 */
object GameControlGate {
    suspend fun fetch(http: Http, seedUrl: String): Boolean {
        return try {
            val url = Caps.fetch(http, seedUrl, listOf("SimulatorFeatures"))["SimulatorFeatures"] ?: return false
            val r = http.get(url, mapOf("Accept" to "application/llsd+xml"), 30_000)
            if (!r.ok) return false
            val root = try {
                Llsd.parseXml(r.body).asLlsdMap()
            } catch (e: Exception) {
                null
            } ?: return false
            val features = root["SimulatorFeatures"].asLlsdMap() ?: root
            features["GameControlEnabled"] as? Boolean == true
        } catch (e: Exception) {
            false
        }
    }
}
