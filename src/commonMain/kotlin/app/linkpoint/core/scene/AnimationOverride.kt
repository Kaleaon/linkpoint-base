package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Built-in multi-track Animation Override (AO), §14 U-52 — the core side.
 *
 * Firestorm's feature, re-implemented for the base in Kotlin: an AO set maps each of the
 * 26 avatar animation states (plus the Always pseudo-state) to the animations that replace
 * the built-in one, with per-state step cycling and named parallel tracks. The engine
 * watches the avatar's signaled animation list (the sim's AvatarAnimation) and, for the
 * self avatar, starts the mapped replacements and stops the system animations they
 * replace, mirroring Firestorm's `AOEngine::override()` (fs-aoengine.cpp @ 4c731f55).
 *
 * # Why the engine is list-based
 *
 * The base has no per-motion hook: [ViewerSession] feeds [AnimationPlayer.setAnimations]
 * wholesale per AvatarAnimation signal. Firestorm's hook (`LLVOAvatar::startMotion` /
 * `stopMotion` calling `AOEngine::override(id, start)` per motion) therefore becomes a
 * diff here: [AoEngine.onSignaled] diffs the previous signaled list against the new one,
 * emits the batched AgentAnimation toggles for the change, and the session feeds the
 * engine's effective playlist to the player. The per-motion rules below are translated
 * into that list model; where the translation differs from Firestorm's hook, the KDoc
 * says so.
 *
 * # Rules carried over from Firestorm (aoengine.cpp), verified against the source
 *
 * - 26 states, `Standing` = 0 … `AlwaysPlay` = 25 (`AOSTATES_MAX` = 26); the Always
 *   state's remap id is null and it is never picked up by motion mapping.
 * - A built-in re-appearing after absence is a fresh start (the step cycle advances);
 *   a built-in persisting across lists is a no-op; a built-in disappearing stops the
 *   override — except when the engine itself system-stopped it ([ignoreMotionStopOnce]).
 * - `TYPE` is an overlay, never a posture state for cleanup / last-motion purposes:
 *   it never stops the posture state's tracks and never becomes the set motion; on a
 *   TYPE stop the front animation is returned and the previous state's timer is reset.
 * - Transient motions (`SIT_GROUND`, `SIT_GROUND_CONSTRAINED`, `PRE_JUMP`, `STANDUP`,
 *   `LAND`, `MEDIUM_LAND`): all replacement animations start AND the built-in also
 *   starts locally (the viewer needs the Linden animation to know the agent's state);
 *   on stop the replacements stop and the built-in passes through. They are excluded
 *   from the cleanup list. The ground-sit built-in is never stopped (removing it stands
 *   the avatar up); `ANIM_AGENT_WALK` is never stopped (walking-backwards facing
 *   depends on it).
 * - SIT start sends `START(SIT_GENERIC)` as cycle-point cover-up plus the smart-sit
 *   one-shot timer; SIT stop stops `SIT_GENERIC`.
 * - Cycle off-by-one, Firestorm-faithful: `getAnimationsForState` /
 *   `getAnimationForTrack` increment BEFORE returning when cycle is on, so a cycling
 *   track's first play is index 1, not 0 (`mCurrentAnimation` starts 0); with cycle
 *   off the first animation always plays. Random is a uniform pick, repeats allowed
 *   (Slipstream deliberately avoids repeats; this engine does not).
 * - Always (corrected against the survey's F292.4): `startAlwaysAnimations` starts ONE
 *   step's animations — the current step — plus each track's current animation; the
 *   step CYCLES via `cycleAlwaysStep` on its timer. Always is a cycling single step
 *   plus parallel tracks, exactly like a posture state for steps.
 * - Stop-system-animations (narrower than the survey's F292.5 wording): Firestorm
 *   does NOT send STOP for the overridden built-in in the normal `override()` start
 *   path. The built-in is stopped (a) on enable — `sendAnimationRequest(
 *   mLastOverriddenMotion, STOP)` (`enable()`:796), the one place the overridden
 *   built-in itself is stopped; (b) the VARIANTS on enable, because the viewer itself
 *   started them locally while the AO was off (sex-based remap + stand-variant
 *   cycling). The cleanup loop stops leftover REPLACEMENT animations in other states,
 *   not built-ins. The Slipstream "6 times per 10 s" re-stop cap is Slipstream-doc
 *   only, not a line in aoengine.cpp.
 * - The sit-cancel timer is 0.1 s × 10 ticks (~1 s) calling `checkSitCancel`.
 *
 * # Deliberate divergences (the core has no sex-based remap)
 *
 * U-13 plays the signaled list verbatim, so the core performs NO sex-based remap and
 * never starts the stand/walk/run/sit variants locally. The variant UUID lists are
 * exposed as data ([BuiltInAnimations.STAND_VARIANTS] etc.) for a remapping shell,
 * which must stop the variants IT started. The core DOES send Firestorm's enable-time
 * variant STOPs (they are no-ops on the sim unless a sim signals a variant, in which
 * case they correctly clear it). The core DOES stop the overridden built-in on the
 * enable transition, mirroring `enable()`:796. The `STOP` for the built-in is a
 * sim-side cleanup, not a local-playback control: local playback is governed by the
 * effective playlist, which suppresses an overridden built-in outright (Firestorm
 * suppresses it locally by returning early from `startMotion`; other viewers see the
 * replacement because the sim blends by animation priority).
 *
 * # What the core does not do (shell / later chunks)
 *
 * - ZHAO-II notecard import (no notecard reader in the base).
 * - Reading Firestorm sets in place from inventory (needs inventory traversal + link
 *   resolution); the folder layout is defined as constants ([AoInventoryLayout]) and
 *   the core holds the model + its LLSD serial form — shells own the per-account file,
 *   the same settlement as U-51's blacklist.
 * - Underwater transitions (`mTransitionId`): the core has no below-water signal yet,
 *   so swim states are reachable only when [AoEngine.underWater] is set by a caller
 *   that can compute it (region water height vs agent position).
 * - `mAnimationChangedSignal` (the shell's "current animation changed" notification):
 *   the session surface exposes the current state + playing set instead.
 */
object BuiltInAnimations {
    // The built-in animation UUID table, verified value-for-value against the
    // official viewer's llanimationstates.cpp @ cf586871 (the survey's pinned
    // table matches the source on every entry).
    val STAND = Uuid.fromString("2408fe9e-df1d-1d7d-f4ff-1384fa7b350f")
    val STAND_1 = Uuid.fromString("15468e00-3400-bb66-cecc-646d7c14458e")
    val STAND_2 = Uuid.fromString("370f3a20-6ca6-9971-848c-9a01bc42ae3c")
    val STAND_3 = Uuid.fromString("42b46214-4b44-79ae-deb8-0df61424ff4b")
    val STAND_4 = Uuid.fromString("f22fed8b-a5ed-2c93-64d5-bdd8b93c889f")
    val WALK = Uuid.fromString("6ed24bd8-91aa-4b12-ccc7-c97c857ab4e0")
    val WALK_NEW = Uuid.fromString("33339176-7ddc-9397-94a4-bf3403cbc8f5")
    val FEMALE_WALK = Uuid.fromString("f5fc7433-043d-e819-8298-f519a119b688")
    val FEMALE_WALK_NEW = Uuid.fromString("d60c41d2-7c24-7074-d3fa-6101cea22a51")
    val RUN = Uuid.fromString("05ddbff8-aaa9-92a1-2b74-8fe77a29b445")
    val RUN_NEW = Uuid.fromString("1ab1b236-cd08-21e6-0cbc-0d923fc6eca2")
    val FEMALE_RUN_NEW = Uuid.fromString("85995026-eade-5d78-d364-94a64512cb66")
    val SIT = Uuid.fromString("1a5fe8ac-a804-8a5d-7cbd-56bd83184568")
    val SIT_FEMALE = Uuid.fromString("b1709c8d-ecd3-54a1-4f28-d55ac0840782")
    val SIT_GENERIC = Uuid.fromString("245f3c54-f1c0-bf2e-811f-46d8eeb386e7")
    val SIT_GROUND = Uuid.fromString("1c7600d6-661f-b87b-efe2-d7421eb93c86")
    val SIT_GROUND_CONSTRAINED = Uuid.fromString("1a2bd58e-87ff-0df8-0b4c-53e047b0bb6e")
    val SIT_TO_STAND = Uuid.fromString("a8dee56f-2eae-9e7a-05a2-6fb92b97e21e")
    val CROUCH = Uuid.fromString("201f3fdf-cb1f-dbec-201f-7333e328ae7c")
    val CROUCHWALK = Uuid.fromString("47f5f6fb-22e5-ae44-f871-73aaaf4a6022")
    val LAND = Uuid.fromString("7a17b059-12b2-41b1-570a-186368b6aa6f")
    val MEDIUM_LAND = Uuid.fromString("f4f00d6e-b9fe-9292-f4cb-0ae06ea58d57")
    val STANDUP = Uuid.fromString("3da1d753-028a-5446-24f3-9c9b856d9422")
    val FALLDOWN = Uuid.fromString("666307d9-a860-572d-6fd4-c3ab8865c094")
    val FLY = Uuid.fromString("aec4610c-757f-bc4e-c092-c6e9caf18daf")
    val FLYSLOW = Uuid.fromString("2b5a38b2-5e00-3a97-a495-4c826bc443e6")
    val HOVER = Uuid.fromString("4ae8016b-31b9-03bb-c401-b1ea941db41d")
    val HOVER_DOWN = Uuid.fromString("20f063ea-8306-2562-0b07-5c853b37b31e")
    val HOVER_UP = Uuid.fromString("62c5de58-cb33-5743-3d07-9e4cd4352864")
    val JUMP = Uuid.fromString("2305bd75-1ca9-b03b-1faa-b176b8a8c49e")
    val PRE_JUMP = Uuid.fromString("7a4e87fe-de39-6fcb-6223-024b00893244")
    val TURNLEFT = Uuid.fromString("56e0ba0d-4a9f-7f27-6117-32f2ebbf6135")
    val TURNRIGHT = Uuid.fromString("2d6daa51-3192-6794-8e2e-a15f8338ec30")
    val TYPE = Uuid.fromString("c541c47f-e0c0-058b-ad1a-d6ae3a4584d9")
    val AWAY = Uuid.fromString("fd037134-85d4-f241-72c6-4f42164fedee")
    val DO_NOT_DISTURB = Uuid.fromString("efcf670c-2d18-8128-973a-034ebc806b67")
    val SNAPSHOT = Uuid.fromString("eae8905b-271a-99e2-4c0e-31106afd100c")

    /** The stand variants the viewer's sex-based remap / stand-variant cycling starts. */
    val STAND_VARIANTS = listOf(STAND_1, STAND_2, STAND_3, STAND_4)

    /** The walk variants the viewer's sex-based remap starts. */
    val WALK_VARIANTS = listOf(WALK_NEW, FEMALE_WALK, FEMALE_WALK_NEW)

    /** The run variants the viewer's sex-based remap starts. */
    val RUN_VARIANTS = listOf(RUN_NEW, FEMALE_RUN_NEW)

    /** The sit variants, in the order `stopAllSitVariants` stops them. */
    val SIT_VARIANTS = listOf(SIT_FEMALE, SIT_GENERIC, SIT_GROUND, SIT_GROUND_CONSTRAINED)

    /** `AGENT_STAND_ANIMS[]` (llanimationstates.cpp:176-188): STAND + the stand variants. */
    val AGENT_STAND_ANIMS = listOf(STAND, STAND_1, STAND_2, STAND_3, STAND_4)

    /** `AGENT_WALK_ANIMS[]` (llanimationstates.cpp:176-188). */
    val AGENT_WALK_ANIMS = listOf(WALK, RUN, CROUCHWALK, TURNLEFT, TURNRIGHT)

    /**
     * Transient motions (aoengine.cpp): the viewer needs the Linden animation to know
     * the agent's state, so the replacement starts AND the built-in also starts
     * locally; on stop the replacements stop and the built-in passes through.
     */
    val TRANSIENT = setOf(SIT_GROUND, SIT_GROUND_CONSTRAINED, PRE_JUMP, STANDUP, LAND, MEDIUM_LAND)

    /**
     * The states the cleanup loop covers (Firestorm's `stopCurrentAnimations`
     * sweep, aoengine.cpp:989-1040): the posture states whose steps the engine
     * stops when another state starts. Transient states and TYPE are excluded.
     * Both states of a shared remap id are listed (FLOATING and HOVERING share
     * HOVER, etc.), so this is a state set, not a remap-id set.
     *
     * Built lazily, not at object-init time: [AoState]'s entries reference
     * [BuiltInAnimations] in their constructor arguments, so building this set
     * eagerly reads the enum constants before they are assigned (nulls) when
     * [AoState] is the class touched first — and the null entries are then
     * silently skipped by the `isNullOrEmpty()` guard, so the cleanup never
     * runs (caught by the echo-interleaved state-change test, U-52 leg A).
     * By first use both classes are fully initialised.
     */
    val CLEANUP_STATES: Set<AoState> by lazy {
        setOf(
            AoState.STANDING, AoState.WALKING, AoState.RUNNING, AoState.SITTING,
            AoState.SITTING_ON_GROUND, AoState.CROUCHING, AoState.CROUCH_WALKING,
            AoState.FALLING, AoState.FLYING_DOWN, AoState.FLYING_UP, AoState.FLYING,
            AoState.FLYING_SLOW, AoState.HOVERING, AoState.JUMPING,
            AoState.TURNING_RIGHT, AoState.TURNING_LEFT, AoState.FLOATING,
            AoState.SWIMMING_FORWARD, AoState.SWIMMING_UP, AoState.SWIMMING_DOWN,
        )
    }
}

/**
 * The 26 AO states, in Firestorm's enum order (`AOSet` in fs-aoset.h:33-60).
 * [remapId] is the built-in animation the state overrides (`stateUUIDs` in
 * aoset.cpp:52-96); the Always state's remap id is null and it is never picked
 * up by motion mapping. [name] is the first ZHAO-II name; [alternates] are all
 * the folder/notecard name keys for the state, display name first.
 *
 * Note the shared remap ids (the "// needs special treatment" rows in the
 * source): FLOATING shares HOVER with HOVERING, SWIMMING_FORWARD shares FLY
 * with FLYING, SWIMMING_UP shares HOVER_UP with FLYING_UP, SWIMMING_DOWN shares
 * HOVER_DOWN with FLYING_DOWN. [byRemapId] returns the FIRST state with that
 * remap id in enum order, exactly like Firestorm's `getStateByRemapID` loop;
 * the swim states are reached through [AoEngine]'s underwater mapping, not
 * through the remap lookup.
 */
enum class AoState(val remapId: Uuid?, val displayName: String, val alternates: List<String>) {
    STANDING(BuiltInAnimations.STAND, "Standing", listOf("Standing", "Stand.1", "Stand.2", "Stand.3")),
    WALKING(BuiltInAnimations.WALK, "Walking", listOf("Walking", "Walk.N")),
    RUNNING(BuiltInAnimations.RUN, "Running", listOf("Running")),
    SITTING(BuiltInAnimations.SIT, "Sitting", listOf("Sitting", "Sit.N")),
    SITTING_ON_GROUND(BuiltInAnimations.SIT_GROUND_CONSTRAINED, "Sitting On Ground", listOf("Sitting On Ground", "Sit.G")),
    CROUCHING(BuiltInAnimations.CROUCH, "Crouching", listOf("Crouching", "Crouch")),
    CROUCH_WALKING(BuiltInAnimations.CROUCHWALK, "Crouch Walking", listOf("Crouch Walking", "Walk.C")),
    LANDING(BuiltInAnimations.LAND, "Landing", listOf("Landing", "Land.N")),
    SOFT_LANDING(BuiltInAnimations.MEDIUM_LAND, "Soft Landing", listOf("Soft Landing")),
    STANDING_UP(BuiltInAnimations.STANDUP, "Standing Up", listOf("Standing Up", "Stand.U")),
    FALLING(BuiltInAnimations.FALLDOWN, "Falling", listOf("Falling")),
    FLYING_DOWN(BuiltInAnimations.HOVER_DOWN, "Flying Down", listOf("Flying Down", "Hover.D")),
    FLYING_UP(BuiltInAnimations.HOVER_UP, "Flying Up", listOf("Flying Up", "Hover.U")),
    FLYING(BuiltInAnimations.FLY, "Flying", listOf("Flying", "Fly.N")),
    FLYING_SLOW(BuiltInAnimations.FLYSLOW, "Flying Slow", listOf("Flying Slow")),
    HOVERING(BuiltInAnimations.HOVER, "Hovering", listOf("Hovering", "Hover.N")),
    JUMPING(BuiltInAnimations.JUMP, "Jumping", listOf("Jumping", "Jump.N")),
    PRE_JUMPING(BuiltInAnimations.PRE_JUMP, "Pre Jumping", listOf("Pre Jumping", "Jump.P")),
    TURNING_RIGHT(BuiltInAnimations.TURNRIGHT, "Turning Right", listOf("Turning Right", "Turn.R")),
    TURNING_LEFT(BuiltInAnimations.TURNLEFT, "Turning Left", listOf("Turning Left", "Turn.L")),
    TYPING(BuiltInAnimations.TYPE, "Typing", listOf("Typing")),
    FLOATING(BuiltInAnimations.HOVER, "Floating", listOf("Floating", "Swim.H")),
    SWIMMING_FORWARD(BuiltInAnimations.FLY, "Swimming Forward", listOf("Swimming Forward", "Swim.N")),
    SWIMMING_UP(BuiltInAnimations.HOVER_UP, "Swimming Up", listOf("Swimming Up", "Swim.U")),
    SWIMMING_DOWN(BuiltInAnimations.HOVER_DOWN, "Swimming Down", listOf("Swimming Down", "Swim.D")),
    ALWAYS(null, "Always", listOf("Always"));

    companion object {
        /**
         * Firestorm's `getStateByRemapID` (aoset.cpp:155-177): a null id never maps;
         * `SIT_GROUND` is normalised to `SIT_GROUND_CONSTRAINED` first; then the
         * first state in enum order with that remap id wins.
         */
        fun byRemapId(id: Uuid): AoState? {
            if (id == Uuid.ZERO) return null
            val remap = if (id == BuiltInAnimations.SIT_GROUND) BuiltInAnimations.SIT_GROUND_CONSTRAINED else id
            return entries.firstOrNull { it.remapId == remap }
        }

        /** A state by its display name or any ZHAO-II alternate name (case-insensitive). */
        fun byName(name: String): AoState? =
            entries.firstOrNull { s -> s.alternates.any { it.equals(name, ignoreCase = true) } }
    }
}

/**
 * One animation in an AO set (Firestorm's `AOAnimation`): the asset to play, the
 * inventory item it came from (for "find original in inventory"), and the sort
 * order the set folder carries. The asset id is the one the engine plays; a
 * zero asset id means the shell has not resolved the inventory item to an asset
 * yet, and the engine skips it.
 */
data class AoAnimation(
    val name: String,
    val assetId: Uuid,
    val inventoryId: Uuid = Uuid.ZERO,
    val sortOrder: Int = -1,
)

/** One step of a state (Firestorm's `AOAnimationStep`): one animation, or a group playing several simultaneously. */
data class AoStep(
    val name: String,
    val inventoryId: Uuid = Uuid.ZERO,
    val sortOrder: Int = -1,
    val members: List<AoAnimation> = emptyList(),
)

/** One named parallel track of a state (Firestorm's `AOTrack`): its own list, cycle, random and cycle time. */
data class AoTrack(
    val name: String,
    val inventoryId: Uuid = Uuid.ZERO,
    val cycle: Boolean = false,
    val random: Boolean = false,
    val cycleTime: Float = 0f,
    val animations: List<AoAnimation> = emptyList(),
)

/** The configuration of one state in a set: its steps, its tracks, and its cycle behaviour. */
data class AoStateConfig(
    val state: AoState,
    val cycle: Boolean = false,
    val random: Boolean = false,
    val cycleTime: Float = 0f,
    val steps: List<AoStep> = emptyList(),
    val tracks: List<AoTrack> = emptyList(),
)

/**
 * An AO set (Firestorm's `AOSet`): a named set of state configurations plus the
 * set-level options. The runtime cursors (current step / track indices, which
 * animations are playing) live in [AoEngine], not here — this is pure, persisted
 * data, so a set can be copied, serialised and reloaded without losing its place.
 *
 * Set-level options (from the set folder name encoding, see [AoInventoryLayout]):
 * [sitOverride] (`:SO`) — override sits; [smart] (`:SM`) — smart sit (back off
 * when seat-scripted animations play); [mouselookStandDisable] (`:DM`) — do not
 * override stands in mouselook.
 */
data class AoSet(
    val name: String,
    val inventoryId: Uuid = Uuid.ZERO,
    val sitOverride: Boolean = false,
    val smart: Boolean = false,
    val mouselookStandDisable: Boolean = false,
    val states: Map<AoState, AoStateConfig> = emptyMap(),
) {
    /** A copy under a new name, with no inventory folder yet (Firestorm's set cloning). */
    fun clone(newName: String): AoSet = copy(name = newName, inventoryId = Uuid.ZERO)

    /** The set's LLSD-XML serial form (see [AoSetSerial]). Shells own the per-account file; the core holds the model + this form. */
    fun toLlsdXml(): String = AoSetSerial.toXml(this)

    companion object {
        /** Parse the LLSD-XML serial form; unknown keys are ignored, missing keys default. */
        fun fromLlsdXml(xml: String): AoSet = AoSetSerial.fromXml(xml)
    }
}

/**
 * The Firestorm inventory-folder layout for AO sets (aoengine.cpp), as constants
 * for a shell that reads or writes sets in place. The layout is
 * `#Firestorm` (at the inventory root) → `#AO` → `<set>` → `<state>` folders,
 * with steps as animation links inside the state folder, groups as
 * `<name>:OR<sortOrder>` subfolders and tracks as
 * `<name>:TR[:CT<time>][:CY][:RN]` subfolders.
 *
 * Folder-name encodings (aoengine.cpp `getSetFolderName` / `getStateFolderName` /
 * `getTrackFolderName` / `getGroupFolderName`):
 * - set: `<name>[:SO][:SM][:DM]` (`:**` appended for the default set);
 * - state: `<name>[:CT<time>][:CY][:RN]` (`:CT` = cycle time, `:CY` = cycle, `:RN` = random);
 * - track: `<name>:TR[:CT<time>][:CY][:RN]`;
 * - group step: `<name>:OR<sortOrder>`.
 *
 * Reading sets in place from inventory is a follow-up chunk (it needs inventory
 * traversal + link resolution); these constants pin the layout it must read.
 */
object AoInventoryLayout {
    const val ROOT_FOLDER_NAME = "#Firestorm"
    const val AO_FOLDER_NAME = "#AO"
    const val SET_SIT_OVERRIDE_SUFFIX = ":SO"
    const val SET_SMART_SUFFIX = ":SM"
    const val SET_MOUSELOOK_STAND_DISABLE_SUFFIX = ":DM"
    const val SET_DEFAULT_SUFFIX = ":**"
    const val TRACK_SUFFIX = ":TR"
    const val GROUP_SUFFIX = ":OR"

    /** The folder name a set serialises to (without the default-set suffix). */
    fun setFolderName(set: AoSet): String = buildString {
        append(set.name)
        if (set.sitOverride) append(SET_SIT_OVERRIDE_SUFFIX)
        if (set.smart) append(SET_SMART_SUFFIX)
        if (set.mouselookStandDisable) append(SET_MOUSELOOK_STAND_DISABLE_SUFFIX)
    }

    /** The folder name a state configuration serialises to. */
    fun stateFolderName(config: AoStateConfig): String = buildString {
        append(config.state.displayName)
        if (config.cycleTime > 0f) append(":CT").append(formatTwoDecimals(config.cycleTime))
        if (config.cycle) append(":CY")
        if (config.random) append(":RN")
    }

    /** The folder name a track serialises to. */
    fun trackFolderName(track: AoTrack): String = buildString {
        append(track.name)
        append(TRACK_SUFFIX)
        if (track.cycleTime > 0f) append(":CT").append(formatTwoDecimals(track.cycleTime))
        if (track.cycle) append(":CY")
        if (track.random) append(":RN")
    }

    /** Two-decimal formatting (`llformat(":CT%.2f")` in the source) without String.format, which is not common code. */
    fun formatTwoDecimals(value: Float): String {
        val scaled = (value * 100).roundToInt()
        val whole = scaled / 100
        val frac = scaled % 100
        return "$whole.${if (frac < 10) "0$frac" else "$frac"}"
    }

    /** The folder name a group step serialises to. */
    fun groupFolderName(step: AoStep): String = "${step.name}$GROUP_SUFFIX${step.sortOrder}"
}

/** The LLSD-XML serial form for [AoSet] (see [AoSet.toLlsdXml]). */
object AoSetSerial {
    private const val VERSION = 1

    fun toXml(set: AoSet): String {
        val states = linkedMapOf<String, Any?>()
        for (state in AoState.entries) {
            val cfg = set.states[state] ?: continue
            states[state.displayName] = linkedMapOf<String, Any?>(
                "cycle" to cfg.cycle,
                "random" to cfg.random,
                "cycle_time" to cfg.cycleTime.toDouble(),
                "steps" to cfg.steps.map { step ->
                    linkedMapOf<String, Any?>(
                        "name" to step.name,
                        "inventory_id" to step.inventoryId,
                        "sort_order" to step.sortOrder,
                        "members" to step.members.map { it.toLlsd() },
                    )
                },
                "tracks" to cfg.tracks.map { track ->
                    linkedMapOf<String, Any?>(
                        "name" to track.name,
                        "inventory_id" to track.inventoryId,
                        "cycle" to track.cycle,
                        "random" to track.random,
                        "cycle_time" to track.cycleTime.toDouble(),
                        "animations" to track.animations.map { it.toLlsd() },
                    )
                },
            )
        }
        return Llsd.toXml(
            linkedMapOf<String, Any?>(
                "version" to VERSION,
                "name" to set.name,
                "inventory_id" to set.inventoryId,
                "sit_override" to set.sitOverride,
                "smart" to set.smart,
                "mouselook_stand_disable" to set.mouselookStandDisable,
                "states" to states,
            ),
        )
    }

    fun fromXml(xml: String): AoSet {
        val root = Llsd.parseXml(xml).asLlsdMap() ?: return AoSet(name = "")
        val states = linkedMapOf<AoState, AoStateConfig>()
        for ((key, value) in root["states"].asLlsdMap().orEmpty()) {
            val state = AoState.byName(key) ?: continue
            val cfgMap = value.asLlsdMap() ?: continue
            states[state] = AoStateConfig(
                state = state,
                cycle = cfgMap["cycle"] as? Boolean ?: false,
                random = cfgMap["random"] as? Boolean ?: false,
                cycleTime = (cfgMap["cycle_time"] as? Number)?.toFloat() ?: 0f,
                steps = cfgMap["steps"].asLlsdList().orEmpty().mapNotNull { it.asLlsdMap()?.let(::parseStep) },
                tracks = cfgMap["tracks"].asLlsdList().orEmpty().mapNotNull { it.asLlsdMap()?.let(::parseTrack) },
            )
        }
        return AoSet(
            name = root["name"] as? String ?: "",
            inventoryId = root["inventory_id"] as? Uuid ?: Uuid.ZERO,
            sitOverride = root["sit_override"] as? Boolean ?: false,
            smart = root["smart"] as? Boolean ?: false,
            mouselookStandDisable = root["mouselook_stand_disable"] as? Boolean ?: false,
            states = states,
        )
    }

    private fun AoAnimation.toLlsd(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "asset_id" to assetId,
        "inventory_id" to inventoryId,
        "sort_order" to sortOrder,
    )

    private fun parseAnimation(map: Map<String, Any?>): AoAnimation = AoAnimation(
        name = map["name"] as? String ?: "",
        assetId = map["asset_id"] as? Uuid ?: Uuid.ZERO,
        inventoryId = map["inventory_id"] as? Uuid ?: Uuid.ZERO,
        sortOrder = (map["sort_order"] as? Number)?.toInt() ?: -1,
    )

    private fun parseStep(map: Map<String, Any?>): AoStep = AoStep(
        name = map["name"] as? String ?: "",
        inventoryId = map["inventory_id"] as? Uuid ?: Uuid.ZERO,
        sortOrder = (map["sort_order"] as? Number)?.toInt() ?: -1,
        members = map["members"].asLlsdList().orEmpty().mapNotNull { it.asLlsdMap()?.let(::parseAnimation) },
    )

    private fun parseTrack(map: Map<String, Any?>): AoTrack = AoTrack(
        name = map["name"] as? String ?: "",
        inventoryId = map["inventory_id"] as? Uuid ?: Uuid.ZERO,
        cycle = map["cycle"] as? Boolean ?: false,
        random = map["random"] as? Boolean ?: false,
        cycleTime = (map["cycle_time"] as? Number)?.toFloat() ?: 0f,
        animations = map["animations"].asLlsdList().orEmpty().mapNotNull { it.asLlsdMap()?.let(::parseAnimation) },
    )
}

/** One AgentAnimation toggle: start or stop one animation on our own avatar. */
data class AoToggle(val animationId: Uuid, val start: Boolean)

/**
 * One signaled animation for the self avatar: the animation id, its sequence id
 * (for restart detection in the player), and the source object id from the
 * AvatarAnimation message's parallel AnimationSourceList (`null` when the
 * message carried no source for this entry).
 */
data class AoSignaled(val id: Uuid, val sequenceId: Int, val sourceId: Uuid?)

/** The cycle modes (`eCycleMode` in aoengine.cpp). */
enum class CycleMode { ANY, NEXT, PREVIOUS }

/**
 * The animation-override engine: a pure, deterministic state machine over the
 * self avatar's signaled animation list. The session calls [onSignaled] for every
 * AvatarAnimation message for self, sends the returned toggles as one batched
 * AgentAnimation message, and feeds [effectivePlaylist] to the [AnimationPlayer];
 * a session job calls [tick] every 100 ms for the cycle / track / Always-step /
 * sit-cancel timers and the Always missing-reassert.
 *
 * The engine never touches the network or the scene itself. The session supplies
 * the inputs Firestorm reads off the avatar directly:
 * - [foreignAnimations]: whether seat-scripted animations are playing (the session
 *   computes it from the signal's sources + the seat root in the scene);
 * - [sittingOnPrim]: whether the avatar is seated on a prim (the seat root is not
 *   the avatar itself) — used by the sit-variant stops;
 * - [underWater]: whether the avatar is below the water height (no signal in the
 *   core yet; defaults false, which is Firestorm's non-swimming behaviour).
 *
 * @param clock seconds on the session's monotonic animation clock (the same clock
 *   [AnimationPlayer] runs on); the engine reads it only for timer deadlines.
 * @param random the random source for cycling steps / tracks (injectable for tests).
 */
class AoEngine(
    private val clock: () -> Double = { 0.0 },
    private val random: Random = Random.Default,
) {
    /** Whether the AO is enabled (Firestorm's `mEnabled`). */
    var enabled: Boolean = false
        private set

    /** Whether stand overrides are enabled (Firestorm's `mEnabledStands`). */
    var enabledStands: Boolean = true

    /** Whether the avatar is in mouselook (gates the stand override when the set disables it). */
    var inMouselook: Boolean = false

    /** Whether the avatar is below the water height (drives the swim-state mapping). */
    var underWater: Boolean = false

    /** Whether seat-scripted (foreign) animations are playing — set by the session per signal. */
    var foreignAnimations: Boolean = false

    /** Whether the avatar is seated on a prim — set by the session per signal. */
    var sittingOnPrim: Boolean = false

    /** The active set, or null when none is selected. */
    var currentSet: AoSet? = null
        private set

    /** The last built-in motion signaled (Firestorm's `mLastMotion`; TYPE is never recorded). */
    var lastMotion: Uuid = Uuid.ZERO
        private set

    /** The last built-in motion a state with non-empty steps overrode (`mLastOverriddenMotion`; TYPE is never recorded). */
    var lastOverriddenMotion: Uuid = Uuid.ZERO
        private set

    /** The posture state currently driving a step (null when none), from [lastMotion]. */
    val currentState: AoState? get() = stateForMotion(lastMotion)

    /** The animation ids the sim is currently signaling for the self avatar. */
    val signaledIds: Set<Uuid> get() = lastSignaled.map { it.id }.toSet()

    /** Every AO animation the engine currently has started (steps + tracks + Always). */
    val playing: Set<Uuid>
        get() = buildSet {
            for (ids in stepCurrent.values) addAll(ids)
            addAll(trackCurrent.values)
        }

    // --- runtime cursors (Firestorm keeps these on the AOState / AOTrack) ---
    private val stepIndex = mutableMapOf<AoState, Int>()
    private val stepCurrent = mutableMapOf<AoState, List<Uuid>>()
    private val trackIndex = mutableMapOf<Pair<AoState, Int>, Int>()
    private val trackCurrent = mutableMapOf<Pair<AoState, Int>, Uuid>()
    private var activeTrackState: AoState? = null
    private var activeAlwaysState: Boolean = false
    private var activeState: AoState? = null
    private var typingActive: Boolean = false
    private var setMotion: Uuid = Uuid.ZERO
    private var ignoreMotionStopOnce: Uuid = Uuid.ZERO
    private var lastSignaled: List<AoSignaled> = emptyList()

    // --- timers (Firestorm's LLEventTimers, as deadlines on [clock]) ---
    private var stateCycleDueAt: Double? = null
    private val trackDueAt = mutableMapOf<Pair<AoState, Int>, Double>()
    private var alwaysStepDueAt: Double? = null
    private var sitCancelRemaining: Int = 0
    private var sitCancelNextAt: Double = 0.0
    private var lastAlwaysReassertAt: Double = 0.0

    // Synthetic sequence ids for replacement playlist entries, so the player
    // restarts a replacement when its step cycles (the sim's sequence id
    // belongs to the built-in, not to the replacement).
    private var sequenceCounter: Int = 1
    private val replacementSeq = mutableMapOf<Uuid, Int>()

    /**
     * Enable the AO (`AOEngine::enable(true)`): start the Always animations, stop
     * the overridden built-in on the sim (unless it is a sit — stopping a sit
     * built-in stands the avatar up), re-apply the override for [lastMotion],
     * and stop the variants for that motion (stand / walk / run / sit). The
     * variant STOPs are Firestorm-faithful even though the core never starts the
     * variants itself (no sex-based remap): on the sim they are no-ops unless a
     * sim signals a variant, in which case they correctly clear it.
     */
    fun enable(): List<AoToggle> {
        if (enabled) return emptyList()
        enabled = true
        val set = currentSet ?: return emptyList()
        val toggles = mutableListOf<AoToggle>()
        toggles += startAlways()
        val state = stateForMotion(lastMotion) ?: return toggles
        val cfg = set.states[state] ?: return toggles
        if (cfg.steps.isEmpty()) return toggles
        if (lastOverriddenMotion != BuiltInAnimations.SIT_GROUND &&
            lastOverriddenMotion != BuiltInAnimations.SIT_GROUND_CONSTRAINED &&
            lastOverriddenMotion != BuiltInAnimations.SIT &&
            lastOverriddenMotion != Uuid.ZERO
        ) {
            toggles += AoToggle(lastOverriddenMotion, false)
        }
        toggles += onMotionStarted(lastMotion, lastSignaledIds())
        // If the start was gated (stands disabled / sit override off / mouselook /
        // ground-sit on a prim), the step never started — Firestorm's enable()
        // returns early there too, before the variant stops.
        if (stepCurrent[state].isNullOrEmpty()) return toggles
        when (lastMotion) {
            BuiltInAnimations.STAND -> {
                if (!enabledStands) return toggles
                toggles += BuiltInAnimations.STAND_VARIANTS.map { AoToggle(it, false) }
            }
            BuiltInAnimations.WALK -> toggles += BuiltInAnimations.WALK_VARIANTS.map { AoToggle(it, false) }
            BuiltInAnimations.RUN -> toggles += BuiltInAnimations.RUN_VARIANTS.map { AoToggle(it, false) }
            BuiltInAnimations.SIT -> {
                toggles += stopSitVariants()
                toggles += AoToggle(BuiltInAnimations.SIT_GENERIC, true)
            }
            else -> Unit // Firestorm logs "unhandled last motion id" and moves on.
        }
        // Remember to ignore this motion once, so stopping the Linden motion
        // will not trigger a stop of the override animation (enable():~860).
        ignoreMotionStopOnce = lastMotion
        return toggles
    }

    /**
     * Disable the AO (`AOEngine::enable(false)`): stop the sit cover-up, the
     * tracks and the Always animations, stop every leftover state animation,
     * and restore the Linden animation — unless the last overridden motion was
     * a sit and foreign animations are playing (then the seat keeps the pose).
     */
    fun disable(): List<AoToggle> {
        if (!enabled) return emptyList()
        enabled = false
        val set = currentSet ?: return emptyList()
        val toggles = mutableListOf<AoToggle>()
        if (lastOverriddenMotion == BuiltInAnimations.SIT) {
            toggles += AoToggle(BuiltInAnimations.SIT_GENERIC, false)
        }
        toggles += stopTracks()
        toggles += stopAlways()
        for (state in AoState.entries) {
            if (!stepCurrent[state].isNullOrEmpty()) toggles += stopStep(state)
        }
        if (lastOverriddenMotion != BuiltInAnimations.SIT || !foreignAnimations) {
            if (lastMotion != Uuid.ZERO) toggles += AoToggle(lastMotion, true)
        }
        stateCycleDueAt = null
        setMotion = Uuid.ZERO
        activeState = null
        ignoreMotionStopOnce = Uuid.ZERO
        return toggles
    }

    /**
     * Select a set (Firestorm's set switching): stop everything the old set was
     * playing, then — if enabled — start the Always animations and re-apply the
     * override for [lastMotion] under the new set.
     */
    fun selectSet(set: AoSet?): List<AoToggle> {
        val toggles = mutableListOf<AoToggle>()
        toggles += stopTracks()
        toggles += stopAlways()
        for (state in AoState.entries) {
            if (!stepCurrent[state].isNullOrEmpty()) toggles += stopStep(state)
        }
        stateCycleDueAt = null
        setMotion = Uuid.ZERO
        activeState = null
        currentSet = set
        if (!enabled || set == null) return toggles
        toggles += startAlways()
        val state = stateForMotion(lastMotion) ?: return toggles
        val cfg = set.states[state] ?: return toggles
        if (cfg.steps.isEmpty()) return toggles
        toggles += onMotionStarted(lastMotion, lastSignaledIds())
        return toggles
    }

    /**
     * Replace one state's configuration in the active set (the "set state mapping"
     * verb). If that state is currently playing, its step and tracks are stopped
     * and re-started from the current step index (clamped to the new step list),
     * like Firestorm's `syncPlayingStep`. The Always state restarts wholesale.
     */
    fun updateAoState(state: AoState, config: AoStateConfig): List<AoToggle> {
        val set = currentSet ?: return emptyList()
        currentSet = set.copy(states = set.states + (state to config))
        if (!enabled) return emptyList()
        if (state == AoState.ALWAYS) {
            if (!activeAlwaysState) return emptyList()
            val toggles = stopAlways().toMutableList()
            toggles += startAlways()
            return toggles
        }
        val toggles = mutableListOf<AoToggle>()
        val playingStep = stepCurrent[state]
        if (playingStep.isNullOrEmpty() && trackCurrent.keys.none { it.first == state }) return toggles
        if (!playingStep.isNullOrEmpty()) toggles += stopStep(state)
        toggles += stopTracksIf(state)
        // Re-start the state from the current step index (clamped).
        val anims = stepMembers(state)
        if (anims.isNotEmpty()) {
            stepCurrent[state] = anims
            toggles += anims.map { startToggle(it) }
            activeState = state
            if (config.cycleTime > 0f) stateCycleDueAt = clock() + config.cycleTime
        }
        toggles += startTracks(state)
        return toggles
    }

    /**
     * Process a new signaled list for the self avatar (the list-model translation
     * of Firestorm's per-motion `override()` calls): diff the previous list
     * against the new one, process stops before starts (a state change is an old
     * stop plus a new start, and the stop must land first so the cleanup loop
     * does not kill the new state's step), then reassert any Always animations
     * missing from the new list. Returns the AgentAnimation toggles to send.
     *
     * When disabled, the engine still records [lastMotion] / [lastOverriddenMotion]
     * from newly-started built-ins while a set is loaded — exactly what Firestorm's
     * `override()` does in its `!mEnabled` branch (aoengine.cpp:909-923) — so
     * [enable] can stop the right built-in on re-enable. It returns no toggles.
     */
    fun onSignaled(signaled: List<AoSignaled>): List<AoToggle> {
        val prevIds = lastSignaled.map { it.id }.toSet()
        val newIds = signaled.map { it.id }.toSet()
        val started = newIds - prevIds
        val stopped = prevIds - newIds
        lastSignaled = signaled
        val set = currentSet
        if (!enabled || set == null) {
            if (set != null) {
                for (id in started) {
                    val state = stateForMotion(id) ?: continue
                    setLastMotion(id)
                    if (set.states[state]?.steps?.isNotEmpty() == true) setLastOverriddenMotion(id)
                }
            }
            return emptyList()
        }
        val toggles = mutableListOf<AoToggle>()
        for (id in stopped) toggles += onMotionStopped(id)
        for (id in started) toggles += onMotionStarted(id, newIds)
        toggles += reassertAlways(newIds, onlyIfMissing = true)
        return toggles
    }

    /**
     * The playlist the player runs for the self avatar, from the same signaled
     * list [onSignaled] just processed: every signaled animation passes through,
     * except a built-in whose state currently has a replacement playing (the
     * replacement plays instead), and except a replacement the sim has already
     * echoed (it is included once, with the sim's sequence id). Replacements the
     * sim has not echoed yet are appended with synthetic sequence ids. Transient
     * built-ins always pass through — Firestorm returns null for them, so the
     * built-in starts locally alongside the replacements.
     */
    fun effectivePlaylist(signaled: List<AoSignaled>): List<AnimationPlayer.Request> {
        val playingIds = playing
        val signaledIds = signaled.map { it.id }.toSet()
        val out = mutableListOf<AnimationPlayer.Request>()
        for (s in signaled) {
            if (s.id in playingIds) {
                out += AnimationPlayer.Request(s.id, s.sequenceId)
                continue
            }
            val state = stateForMotion(s.id)
            if (state != null &&
                s.id !in BuiltInAnimations.TRANSIENT &&
                !stepCurrent[state].isNullOrEmpty()
            ) {
                continue // overridden: the replacement plays instead
            }
            out += AnimationPlayer.Request(s.id, s.sequenceId)
        }
        for ((id, seq) in replacementSeq) {
            if (id !in signaledIds) out += AnimationPlayer.Request(id, seq)
        }
        return out
    }

    private fun lastSignaledIds(): Set<Uuid> = lastSignaled.map { it.id }.toSet()

    // ------------------------------------------------------------------
    // Motion events (the list-model translation of AOEngine::override)
    // ------------------------------------------------------------------

    /**
     * A built-in motion started (it appeared in the signaled list). Mirrors the
     * `start` branch of `AOEngine::override()` (aoengine.cpp:1044-1155): clean up
     * other states, stop the active tracks, record the last motion, apply the
     * gates (mouselook-stand-disable, stands-disabled, sit-override-off,
     * ground-sit-on-a-prim), record the last overridden motion, remember the
     * set motion, start the step (advancing the cycle) and the tracks. Transient
     * motions start all their replacements and let the built-in play locally
     * too; TYPE is an overlay and does not touch the posture tracks or the set
     * motion. Returns the toggles to send.
     */
    private fun onMotionStarted(motion: Uuid, signaledIds: Set<Uuid>): List<AoToggle> {
        val set = currentSet ?: return emptyList()
        if (motion in playing) return emptyList() // an echo of our own replacement, not a built-in start
        val state = stateForMotion(motion) ?: return emptyList()
        val cfg = set.states[state] ?: AoStateConfig(state)
        val toggles = mutableListOf<AoToggle>()
        if (motion != BuiltInAnimations.TYPE) toggles += cleanupOtherStates(except = state, signaledIds)
        stateCycleDueAt = null // mCurrentSet->stopTimer() at the top of override()
        if (motion != BuiltInAnimations.TYPE) toggles += stopTracks()
        setLastMotion(motion)
        if (set.mouselookStandDisable && motion == BuiltInAnimations.STAND && inMouselook) return toggles
        if (!enabledStands && (motion == BuiltInAnimations.STAND || motion == BuiltInAnimations.TURNRIGHT || motion == BuiltInAnimations.TURNLEFT)) return toggles
        if (!set.sitOverride && motion == BuiltInAnimations.SIT) return toggles
        if ((motion == BuiltInAnimations.SIT_GROUND || motion == BuiltInAnimations.SIT_GROUND_CONSTRAINED) && sittingOnPrim) return toggles
        if (cfg.steps.isNotEmpty()) setLastOverriddenMotion(motion)
        if (motion != BuiltInAnimations.TYPE) setMotion = motion
        if (!stepCurrent[state].isNullOrEmpty()) toggles += stopStep(state)
        val anims = stepAnimations(state)
        stepCurrent[state] = anims
        if (state == AoState.TYPING) typingActive = true else activeState = state
        if (cfg.cycleTime > 0f) stateCycleDueAt = clock() + cfg.cycleTime
        if (motion == BuiltInAnimations.SIT) {
            toggles += AoToggle(BuiltInAnimations.SIT_GENERIC, true)
            if (set.smart) {
                sitCancelRemaining = 10
                sitCancelNextAt = clock() + 0.1
            }
        }
        if (motion in BuiltInAnimations.TRANSIENT) {
            toggles += anims.map { startToggle(it) }
            return toggles
        }
        toggles += anims.map { startToggle(it) }
        if (motion != BuiltInAnimations.TYPE) toggles += startTracks(state)
        return toggles
    }

    /**
     * A built-in motion stopped (it disappeared from the signaled list). Mirrors
     * the `stop` branch of `AOEngine::override()` (aoengine.cpp:1156-1230).
     * The one-shot [ignoreMotionStopOnce] guard consumes the stop the engine
     * itself caused on login / re-enable (and, for a sit, stops the cover-up).
     */
    private fun onMotionStopped(motion: Uuid): List<AoToggle> {
        val set = currentSet ?: return emptyList()
        if (motion in playing) return emptyList() // an echo of our own replacement stopping, not a built-in stop
        val state = stateForMotion(motion) ?: return emptyList()
        if (motion == ignoreMotionStopOnce) {
            ignoreMotionStopOnce = Uuid.ZERO
            if (motion == BuiltInAnimations.SIT) return listOf(AoToggle(BuiltInAnimations.SIT_GENERIC, false))
            return emptyList()
        }
        val toggles = mutableListOf<AoToggle>()
        if (motion == BuiltInAnimations.TYPE) {
            toggles += stopStep(state)
            val prevState = stateForMotion(lastMotion)
            val prevCfg = prevState?.let { set.states[it] }
            if (prevState != null && prevCfg != null && prevCfg.cycleTime > 0f) {
                stateCycleDueAt = clock() + prevCfg.cycleTime
            }
            return toggles
        }
        if (motion == BuiltInAnimations.SIT) toggles += stopSitVariants()
        if (motion != setMotion) {
            toggles += stopStep(state)
            return toggles
        }
        setMotion = Uuid.ZERO
        toggles += stopTracks()
        if (motion in BuiltInAnimations.TRANSIENT) {
            toggles += stopStep(state)
            val cfg = set.states[state]
            if (cfg != null && cfg.cycleTime > 0f) stateCycleDueAt = clock() + cfg.cycleTime
            return toggles
        }
        toggles += stopStep(state)
        stateCycleDueAt = null
        return toggles
    }

    /**
     * The cleanup loop (aoengine.cpp:989-1040): stop leftover replacement
     * animations in other states. In the list model a state is "leftover" when
     * its step is playing but its built-in is NOT in the current signaled list —
     * a state whose built-in is still signaled is active, not stray, and is
     * left alone (Firestorm's hook cannot see that distinction, but the list
     * can, and cleaning an active state would fight the sim's own list).
     */
    private fun cleanupOtherStates(except: AoState, signaledIds: Set<Uuid>): List<AoToggle> {
        val toggles = mutableListOf<AoToggle>()
        for (state in BuiltInAnimations.CLEANUP_STATES) {
            if (state == except) continue
            if (stepCurrent[state].isNullOrEmpty()) continue
            val remap = state.remapId ?: continue
            if (remap in signaledIds) continue
            toggles += stopStep(state)
        }
        return toggles
    }

    /** Stop a state's step animations (Firestorm's `stopCurrentAnimations`). */
    private fun stopStep(state: AoState): List<AoToggle> {
        val current = stepCurrent.remove(state).orEmpty()
        val toggles = current.map { stopToggle(it) }
        if (state == activeState) activeState = null
        if (state == AoState.TYPING) typingActive = false
        return toggles
    }

    /** Stop the sit variants (Firestorm's `stopAllSitVariants`): the female and generic sits, plus the ground sits when not seated on a prim. */
    private fun stopSitVariants(): List<AoToggle> {
        val toggles = mutableListOf<AoToggle>()
        toggles += AoToggle(BuiltInAnimations.SIT_FEMALE, false)
        toggles += AoToggle(BuiltInAnimations.SIT_GENERIC, false)
        if (!sittingOnPrim) {
            toggles += AoToggle(BuiltInAnimations.SIT_GROUND, false)
            toggles += AoToggle(BuiltInAnimations.SIT_GROUND_CONSTRAINED, false)
        }
        return toggles
    }

    // ------------------------------------------------------------------
    // Tracks
    // ------------------------------------------------------------------

    /**
     * Start a state's tracks (Firestorm's `startStateTracks`, aoengine.cpp:307-346):
     * stop the active tracks first, then start every non-empty track's current
     * animation (advancing its index) and arm a repeating timer only when the
     * track cycles, has a cycle time, and has more than one animation.
     */
    private fun startTracks(state: AoState): List<AoToggle> {
        val set = currentSet ?: return emptyList()
        val cfg = set.states[state] ?: return emptyList()
        val toggles = stopTracks().toMutableList()
        for ((i, track) in cfg.tracks.withIndex()) {
            if (track.animations.isEmpty()) continue
            val anim = trackAnimation(state, i) ?: continue
            trackCurrent[state to i] = anim
            toggles += startToggle(anim)
            if (track.cycle && track.cycleTime > 0f && track.animations.size > 1) {
                trackDueAt[state to i] = clock() + track.cycleTime
            }
        }
        activeTrackState = state
        return toggles
    }

    /** Stop the active posture tracks (Firestorm's `stopActiveTracks`). Iterates the live track cursors, not the config's indices, so a set edit that shrank the track list cannot strand a playing track. */
    private fun stopTracks(): List<AoToggle> {
        val state = activeTrackState ?: return emptyList()
        trackDueAt.keys.filter { it.first == state }.forEach { trackDueAt.remove(it) }
        val toggles = mutableListOf<AoToggle>()
        for (key in trackCurrent.keys.filter { it.first == state }) {
            val anim = trackCurrent.remove(key) ?: continue
            toggles += stopToggle(anim)
        }
        activeTrackState = null
        return toggles
    }

    /** Stop the tracks of one state only (used by [updateAoState] when that state is the track state). */
    private fun stopTracksIf(state: AoState): List<AoToggle> =
        if (activeTrackState == state) stopTracks() else emptyList()

    /** A track's timer fired (Firestorm's `trackTimeout`, aoengine.cpp:520-579): advance the track; if the animation did not change, nothing happens; otherwise start the new one, stop the old one, and re-arm the repeating timer. */
    private fun trackTimeout(state: AoState, trackIdx: Int): List<AoToggle> {
        if (!enabled || currentSet == null) return emptyList()
        if (activeTrackState != state && !(state == AoState.ALWAYS && activeAlwaysState)) return emptyList()
        val cfg = currentSet?.states?.get(state) ?: return emptyList()
        val track = cfg.tracks.getOrNull(trackIdx) ?: return emptyList()
        val old = trackCurrent[state to trackIdx]
        val anim = trackAnimation(state, trackIdx)
        if (anim == old) {
            // Re-arm: the timer repeats while the state is active.
            if (track.cycle && track.cycleTime > 0f && track.animations.size > 1) {
                trackDueAt[state to trackIdx] = clock() + track.cycleTime
            }
            return emptyList()
        }
        val toggles = mutableListOf<AoToggle>()
        if (anim != null) {
            trackCurrent[state to trackIdx] = anim
            toggles += startToggle(anim)
        } else {
            trackCurrent.remove(state to trackIdx)
        }
        if (old != null) toggles += stopToggle(old)
        if (track.cycle && track.cycleTime > 0f && track.animations.size > 1) {
            trackDueAt[state to trackIdx] = clock() + track.cycleTime
        }
        return toggles
    }

    // ------------------------------------------------------------------
    // Always
    // ------------------------------------------------------------------

    /**
     * Start the Always animations (Firestorm's `startAlwaysAnimations`,
     * aoengine.cpp:368-400): ONE step's animations — the current step, advanced
     * by the cycle — plus each track's current animation. (The survey's F292.4
     * said the steps all start together; the source says otherwise.)
     */
    private fun startAlways(): List<AoToggle> {
        val set = currentSet ?: return emptyList()
        if (!enabled) return emptyList()
        val state = AoState.ALWAYS
        val cfg = set.states[state] ?: return emptyList()
        if (cfg.steps.isEmpty() && cfg.tracks.isEmpty()) return emptyList()
        if (activeAlwaysState) return emptyList()
        val toggles = stopAlways().toMutableList()
        if (cfg.steps.isNotEmpty()) {
            val anims = stepAnimations(state)
            stepCurrent[state] = anims
            toggles += anims.map { startToggle(it) }
        }
        for ((i, track) in cfg.tracks.withIndex()) {
            if (track.animations.isEmpty()) continue
            val anim = trackAnimation(state, i) ?: continue
            trackCurrent[state to i] = anim
            toggles += startToggle(anim)
            if (track.cycle && track.cycleTime > 0f && track.animations.size > 1) {
                trackDueAt[state to i] = clock() + track.cycleTime
            }
        }
        activeAlwaysState = true
        if (cfg.cycle && cfg.cycleTime > 0f && cfg.steps.size > 1) {
            alwaysStepDueAt = clock() + cfg.cycleTime
        }
        return toggles
    }

    /** Stop the Always animations (Firestorm's `stopAlwaysAnimations`). */
    private fun stopAlways(): List<AoToggle> {
        alwaysStepDueAt = null
        trackDueAt.keys.filter { it.first == AoState.ALWAYS }.forEach { trackDueAt.remove(it) }
        if (!activeAlwaysState) return emptyList()
        val toggles = stopStep(AoState.ALWAYS).toMutableList()
        for (key in trackCurrent.keys.filter { it.first == AoState.ALWAYS }) {
            val anim = trackCurrent.remove(key) ?: continue
            toggles += stopToggle(anim)
        }
        activeAlwaysState = false
        return toggles
    }

    /** Cycle the Always step (Firestorm's `cycleAlwaysStep`, aoengine.cpp:466-477): advance the step, swap the animations (shared ones are not restarted), and re-arm the step timer. */
    private fun cycleAlwaysStep(): List<AoToggle> {
        if (!enabled || currentSet == null || !activeAlwaysState) return emptyList()
        val state = AoState.ALWAYS
        val cfg = currentSet?.states?.get(state) ?: return emptyList()
        if (cfg.steps.isEmpty()) return emptyList()
        val old = stepCurrent[state].orEmpty()
        val anims = stepAnimations(state)
        if (anims == old) return emptyList()
        val toggles = mutableListOf<AoToggle>()
        for (a in anims) if (a !in old) toggles += startToggle(a)
        for (a in old) if (a !in anims) toggles += stopToggle(a)
        stepCurrent[state] = anims
        if (cfg.cycle && cfg.cycleTime > 0f && cfg.steps.size > 1) {
            alwaysStepDueAt = clock() + cfg.cycleTime
        }
        return toggles
    }

    /**
     * Re-assert the Always animations (Firestorm's `reassertAlwaysAnimations`,
     * aoengine.cpp:483-515; called from llvoavatar.cpp:7138 on every avatar
     * update and from llagent.cpp:5719 on teleport / region change). With
     * [onlyIfMissing], only animations the sim is not currently signaling are
     * re-sent; with false, all of them are re-sent. The session calls this with
     * `onlyIfMissing = true` on every signal and from [tick] every 2 s, and with
     * false on region change.
     */
    fun reassertAlways(signaledIds: Set<Uuid>, onlyIfMissing: Boolean): List<AoToggle> {
        if (!enabled || !activeAlwaysState) return emptyList()
        val needsRestart: (Uuid) -> Boolean = { id -> id != Uuid.ZERO && (!onlyIfMissing || id !in signaledIds) }
        val toggles = mutableListOf<AoToggle>()
        for (id in stepCurrent[AoState.ALWAYS].orEmpty()) {
            if (needsRestart(id)) toggles += AoToggle(id, true)
        }
        for (key in trackCurrent.keys.filter { it.first == AoState.ALWAYS }) {
            val id = trackCurrent[key] ?: continue
            if (needsRestart(id)) toggles += AoToggle(id, true)
        }
        return toggles
    }

    // ------------------------------------------------------------------
    // Cycling and timers
    // ------------------------------------------------------------------

    /**
     * Cycle the active state's step (Firestorm's `cycle()`, aoengine.cpp:1268-1392).
     * Timed cycling ([CycleMode.ANY]) advances through `getAnimationsForState` and
     * is skipped when the state is not set to cycle; manual cycling
     * ([CycleMode.NEXT] / [CycleMode.PREVIOUS]) adjusts the index directly and
     * works even with cycling switched off. Skipped when sitting with sit-override
     * off, or standing in mouselook with mouselook-stand-disable; a no-op when the
     * animation did not change; shared animations are not restarted.
     */
    fun cycle(mode: CycleMode): List<AoToggle> {
        if (!enabled) return emptyList()
        val set = currentSet ?: return emptyList()
        if (lastMotion == BuiltInAnimations.SIT && !set.sitOverride) return emptyList()
        if (lastMotion == BuiltInAnimations.STAND && set.mouselookStandDisable && inMouselook) return emptyList()
        val state = stateForMotion(lastMotion) ?: return emptyList()
        val cfg = set.states[state] ?: return emptyList()
        if (cfg.steps.isEmpty()) return emptyList()
        if (!cfg.cycle && mode == CycleMode.ANY) return emptyList()
        val old = stepCurrent[state].orEmpty()
        val anims = when (mode) {
            CycleMode.ANY -> stepAnimations(state)
            CycleMode.NEXT -> {
                stepIndex[state] = ((stepIndex[state] ?: 0) + 1) % cfg.steps.size
                stepMembers(state)
            }
            CycleMode.PREVIOUS -> {
                val idx = stepIndex[state] ?: 0
                stepIndex[state] = if (idx == 0) cfg.steps.size - 1 else idx - 1
                stepMembers(state)
            }
        }
        if (anims == old) return emptyList()
        val toggles = mutableListOf<AoToggle>()
        for (a in anims) if (a !in old) toggles += startToggle(a)
        for (a in old) if (a !in anims) toggles += stopToggle(a)
        stepCurrent[state] = anims
        if (cfg.cycleTime > 0f) stateCycleDueAt = clock() + cfg.cycleTime
        return toggles
    }

    /**
     * Advance every due timer: the active state's step cycle, the track timers
     * (posture + Always), the Always step timer, the sit-cancel timer (0.1 s ×
     * 10 ticks), and the Always missing-reassert (every 2 s). The session job
     * calls this every 100 ms; the deadlines are time-based, so the behaviour
     * does not depend on the call cadence.
     */
    fun tick(now: Double = clock()): List<AoToggle> {
        if (!enabled || currentSet == null) return emptyList()
        val toggles = mutableListOf<AoToggle>()
        val dueState = stateCycleDueAt
        if (dueState != null && now >= dueState) {
            stateCycleDueAt = null
            toggles += cycle(CycleMode.ANY)
            // The set timer repeats while the state is active (LLEventTimer).
            val state = activeState
            val cfg = state?.let { currentSet?.states?.get(it) }
            if (state != null && cfg != null && cfg.cycleTime > 0f) {
                stateCycleDueAt = now + cfg.cycleTime
            }
        }
        val dueTracks = trackDueAt.filter { now >= it.value }.keys.toList()
        for ((state, i) in dueTracks) {
            trackDueAt.remove(state to i)
            toggles += trackTimeout(state, i)
        }
        val dueAlways = alwaysStepDueAt
        if (dueAlways != null && now >= dueAlways) {
            alwaysStepDueAt = null
            toggles += cycleAlwaysStep()
        }
        if (sitCancelRemaining > 0 && now >= sitCancelNextAt) {
            sitCancelRemaining--
            sitCancelNextAt = now + 0.1
            toggles += checkSitCancel()
        }
        if (activeAlwaysState && now - lastAlwaysReassertAt >= 2.0) {
            lastAlwaysReassertAt = now
            toggles += reassertAlways(lastSignaledIds(), onlyIfMissing = true)
        }
        return toggles
    }

    /**
     * Stop the sit override when seat-scripted animations are playing
     * (Firestorm's `checkSitCancel`, aoengine.cpp:1229-1252): the sit step, the
     * cycle-point cover-up, the sit-cancel timer, the state timer, and the
     * posture tracks. Only fires while the sit-cancel timer is running (the
     * ~1 s after a smart sit starts) and [foreignAnimations] is set.
     */
    fun checkSitCancel(): List<AoToggle> {
        if (!foreignAnimations) return emptyList()
        val state = AoState.SITTING
        if (stepCurrent[state].isNullOrEmpty()) return emptyList()
        val toggles = mutableListOf<AoToggle>()
        toggles += stopStep(state)
        toggles += AoToggle(BuiltInAnimations.SIT_GENERIC, false)
        sitCancelRemaining = 0
        stateCycleDueAt = null
        toggles += stopTracks()
        return toggles
    }

    // ------------------------------------------------------------------
    // State resolution and step / track selection
    // ------------------------------------------------------------------

    /**
     * The state a built-in motion maps to (Firestorm's `getStateForMotion`,
     * aoengine.cpp): the remap lookup, or — when [underWater] — the swim mapping
     * (`mapSwimming`: HOVER → FLOATING, FLY → SWIMMING_FORWARD, HOVER_UP →
     * SWIMMING_UP, HOVER_DOWN → SWIMMING_DOWN), falling back to the default
     * state when the swim state has no steps. Returns null for motions no state
     * overrides (including our own replacement animations and unknown ids).
     */
    fun stateForMotion(motion: Uuid): AoState? {
        val set = currentSet ?: return null
        val default = AoState.byRemapId(motion)
        if (!underWater) return default
        val mapped = when (motion) {
            BuiltInAnimations.HOVER -> AoState.FLOATING
            BuiltInAnimations.FLY -> AoState.SWIMMING_FORWARD
            BuiltInAnimations.HOVER_UP -> AoState.SWIMMING_UP
            BuiltInAnimations.HOVER_DOWN -> AoState.SWIMMING_DOWN
            else -> null
        } ?: return default
        val cfg = set.states[mapped]
        if (cfg == null || cfg.steps.isEmpty()) return default
        return mapped
    }

    /**
     * Firestorm's `AOSet::getAnimationsForState`: the current step's member asset
     * ids, advancing the step index first when the state cycles (random: a
     * uniform pick, repeats allowed; sequential: increment with wrap — so a
     * cycling state's first play is step 1, not step 0). Steps that shrank
     * through editing clamp the index to 0.
     */
    private fun stepAnimations(state: AoState): List<Uuid> {
        val cfg = currentSet?.states?.get(state) ?: return emptyList()
        if (cfg.steps.isEmpty()) return emptyList()
        var idx = stepIndex[state] ?: 0
        if (cfg.cycle) {
            idx = if (cfg.random) random.nextInt(cfg.steps.size)
            else (idx + 1) % cfg.steps.size
            stepIndex[state] = idx
        }
        if (idx >= cfg.steps.size) {
            idx = 0
            stepIndex[state] = 0
        }
        return cfg.steps[idx].members.map { it.assetId }.filter { it != Uuid.ZERO }
    }

    /** The current step's member asset ids without advancing the index (manual cycling). */
    private fun stepMembers(state: AoState): List<Uuid> {
        val cfg = currentSet?.states?.get(state) ?: return emptyList()
        if (cfg.steps.isEmpty()) return emptyList()
        var idx = stepIndex[state] ?: 0
        if (idx >= cfg.steps.size) {
            idx = 0
            stepIndex[state] = 0
        }
        return cfg.steps[idx].members.map { it.assetId }.filter { it != Uuid.ZERO }
    }

    /**
     * Firestorm's `AOSet::getAnimationForTrack`: the track's current animation,
     * advancing the index first when the track cycles (same off-by-one and
     * uniform-random rules as [stepAnimations]). Returns null when the track is
     * empty or the animation has no asset id yet.
     */
    private fun trackAnimation(state: AoState, trackIdx: Int): Uuid? {
        val cfg = currentSet?.states?.get(state) ?: return null
        val track = cfg.tracks.getOrNull(trackIdx) ?: return null
        if (track.animations.isEmpty()) return null
        var idx = trackIndex[state to trackIdx] ?: 0
        if (track.cycle) {
            idx = if (track.random) random.nextInt(track.animations.size)
            else (idx + 1) % track.animations.size
            trackIndex[state to trackIdx] = idx
        }
        if (idx >= track.animations.size) {
            idx = 0
            trackIndex[state to trackIdx] = 0
        }
        return track.animations[idx].assetId.takeIf { it != Uuid.ZERO }
    }

    private fun setLastMotion(motion: Uuid) {
        if (motion != BuiltInAnimations.TYPE) lastMotion = motion
    }

    private fun setLastOverriddenMotion(motion: Uuid) {
        if (motion != BuiltInAnimations.TYPE) lastOverriddenMotion = motion
    }

    /** Emit a START for a replacement, giving it a fresh synthetic sequence id when it (re)starts. */
    private fun startToggle(id: Uuid): AoToggle {
        replacementSeq.getOrPut(id) { sequenceCounter++ }
        return AoToggle(id, true)
    }

    /** Emit a STOP for a replacement, dropping its synthetic sequence id so a later restart is fresh. */
    private fun stopToggle(id: Uuid): AoToggle {
        replacementSeq.remove(id)
        return AoToggle(id, false)
    }
}
