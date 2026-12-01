package app.linkpoint.core.render

import app.linkpoint.base.Uuid

/**
 * The render-mode model (design §14 U-57) — the official viewer's
 * decision machinery plus Catznip's Render-Others-As switch over it,
 * as pure functions the shell drives and the core tests without a
 * renderer.
 *
 * Official sources, `secondlife/viewer` @
 * `cf5868712b8a6cad93f7bdca550206a318f6c7fa` (release 26.5.1):
 * `llvoavatar.cpp` (`isVisuallyMuted`, `isTooComplex`, `isTooSlow`,
 * `updateTooSlow`, `computeUpdatePeriod`, `shouldImpostor`,
 * `isImpostor`, `getOverallAppearance`, `calcMutedAVColor`),
 * `llvoavatar.h` (`RenderAvatarComplexityMode`, `VisualMuteSettings`),
 * `official-settings-26.5.xml` (defaults). Catznip R12.1 release
 * notes (wiki.catznip.com, get.catznip.com) for the five-mode switch
 * and its exceptions (survey session 298, F298.5); the Catznip source
 * is not public (O298.1), so where the release notes do not pin the
 * interaction, the core's choice is recorded as a D57 decision below
 * rather than presented as Catznip behaviour.
 *
 * The core decides; the shell draws. [RenderDecision.FULL] means draw
 * the avatar normally; [RenderDecision.IMPOSTER] means the textured
 * billboard (`LLPipeline::generateImpostor`); [RenderDecision.SILHOUETTE]
 * means the solid-colour jelly (billboard tinted by [jellyColor]);
 * [RenderDecision.HIDDEN] means do not draw the avatar at all.
 * The shell owns the billboard draw, the jelly tint, the
 * texture-download suppression for silhouetted avatars (Catznip
 * silhouettes prevent avatar texture downloads), and the
 * "Not Everyone Is Rendered Fully" warning bar.
 */

/** `RenderAvatarComplexityMode` (llvoavatar.h:509). */
enum class RenderComplexityMode(val value: Int) {
    /** 0 — mute over the complexity limit. */
    LIMIT_BY_COMPLEXITY(0),

    /** 1 — friends are always shown fully. */
    ALWAYS_SHOW_FRIENDS(1),

    /** 2 — only friends are shown; every non-friend is muted. */
    ONLY_SHOW_FRIENDS(2);

    companion object {
        fun fromValue(value: Int): RenderComplexityMode? = entries.firstOrNull { it.value == value }
    }
}

/** Per-avatar `VisualMuteSettings` (llvoavatar.h:521). */
enum class VisualMuteSettings(val value: Int) {
    /** 0 — decide normally. */
    NORMALLY(0),

    /** 1 — never render (jellydoll). */
    DO_NOT_RENDER(1),

    /** 2 — always render fully. */
    ALWAYS_RENDER(2);

    companion object {
        fun fromValue(value: Int): VisualMuteSettings? = entries.firstOrNull { it.value == value }
    }
}

/** Catznip R12.1's Render-Others-As modes (Quick Preferences "Render" dropdown). */
enum class RenderOthersMode {
    /** Everyone normally (default; subject to the two sliders). */
    EVERYONE,

    /** Everyone as imposters — overrides # Non-impostors; all non-exceptions become textured imposters. */
    IMPOSTERS,

    /** Everyone as silhouettes — forces the muted path for all non-exceptions. */
    SILHOUETTES,

    /** Only self + exceptions render; everyone else is de-rendered. */
    SELF_AND_EXCEPTIONS,

    /** Only myself renders. */
    ONLY_SELF,
}

/** The four outcomes the shell draws. */
enum class RenderDecision {
    FULL,
    IMPOSTER,
    SILHOUETTE,
    HIDDEN,
}

/** The reason a jellydoll is tinted [jellyColor]'s colour. */
enum class JellyReason {
    DO_NOT_RENDER,
    MUTE_LIST,
    TOO_COMPLEX,
    TOO_SLOW,
    SIMPLE_IMPOSTER,
}

/**
 * The render settings bundle. Every official setting carries its
 * verified default from `official-settings-26.5.xml` @ cf586871; the
 * Catznip additions carry the core's choice, documented on each field.
 * There is no settings store in the base yet (same gap class as
 * F297.5) — the session holds the bundle in a flow and the shell
 * persists it; the core owns the shape and the defaults.
 */
data class RenderSettings(
    val complexityMode: RenderComplexityMode = RenderComplexityMode.LIMIT_BY_COMPLEXITY,
    /** 0 = disabled (unlimited). Over the limit → solid-colour jelly. */
    val maxComplexity: Int = 0,
    /** Nearest N avatars render full; the rest become textured imposters. */
    val maxNonImpostors: Int = 12,
    /** GPU render-time limit in ms; over it → the too-slow path. */
    val maxArtMs: Float = 4.699f,
    /** Hide all non-friends (does not affect animesh or self). */
    val friendsOnly: Boolean = false,
    /** Avatar LOD multiplier on screen area (shell LOD; carried as data). */
    val lodFactor: Float = 0.5f,
    /** Avatar-physics LOD (shell LOD; carried as data). */
    val physicsLodFactor: Float = 1.0f,
    /** Distance-based impostors (opt-in in the viewer). */
    val autoTuneImpostorByDist: Boolean = false,
    /** Beyond this distance an avatar is optimised (distance variant only). */
    val autoTuneImpostorFarAwayDistance: Float = 64.0f,
    /** The own avatar may be impostored. */
    val allowSelfImpostor: Boolean = false,
    /** Per-attachment clamp ceiling. */
    val maxAttachmentComplexity: Float = DEFAULT_MAX_ATTACHMENT_COMPLEXITY,
    /** Attachment-surface-area mute gate; 0 disables the gate. */
    val autoMuteSurfaceAreaLimit: Float = 1000.0f,
    /** Seconds to show own-complexity notices (0 = off; the viewer code default is 20). */
    val showMyComplexityChanges: Int = 0,
    /** Seconds between over-limit pop-ups. */
    val complexityChangesPopUpDelay: Int = 300,
    /**
     * Colourise jellydolls by UUID spectrum (`COLORIZE_JELLYDOLLS`).
     * The official build does NOT define it (no `#define` in
     * llvoavatar.cpp, no match in newview/CMakeLists.txt), so the
     * official build's jelly colour is grey4 and this defaults to
     * false — the official-build behaviour.
     */
    val colorizeJellydolls: Boolean = false,
    /**
     * Catznip: friends always render fully (the exceptions checkbox).
     * Catznip's checkbox default is unpinned (O298.1); the core
     * defaults it on, matching the feature's name and the official
     * mode-1 rule it mirrors.
     */
    val friendsAlwaysFull: Boolean = true,
    /**
     * Catznip: nearby avatars (within [nearbyRangeMeters]) are
     * exceptions. Opt-in in Catznip's UI; the core defaults it off.
     */
    val nearbyExceptions: Boolean = false,
    /** Chat range, the Catznip "nearby" distance. */
    val nearbyRangeMeters: Float = 20.0f,
    /** The Catznip mode switch. */
    val othersMode: RenderOthersMode = RenderOthersMode.EVERYONE,
) {
    companion object {
        val DEFAULT = RenderSettings()

        /**
         * The # Non-impostors slider's maximum: setting the slider to
         * max means unlimited (`sMaxNonImpostors = 0`,
         * `sLimitNonImpostors = false`).
         */
        const val NON_IMPOSTORS_MAX_SLIDER: Int = 66
    }
}

/** Everything [decideRender] needs about one avatar. */
data class RenderDecisionInputs(
    val isSelf: Boolean,
    val setting: VisualMuteSettings = VisualMuteSettings.NORMALLY,
    /** The avatar is on the mute list (blocked). */
    val isMuted: Boolean = false,
    val isFriend: Boolean = false,
    /**
     * A Catznip exception: a friend (when [RenderSettings.friendsAlwaysFull]),
     * a nearby avatar (when [RenderSettings.nearbyExceptions]), or an
     * individual exception. The session computes it; the decision
     * function only consumes it.
     */
    val isException: Boolean = false,
    /** An animesh control avatar (U-58); only the too-slow rule applies to it, and the hiding modes exempt it. */
    val isControlAvatar: Boolean = false,
    /** The avatar's ARC total ([avatarComplexity]). */
    val complexity: Long = 0,
    /**
     * The avatar's attachment surface area. The core does not compute
     * it yet (it needs prim surface areas — a volume-geometry chunk),
     * so the gatherer passes 0 and the surface-area gate never fires;
     * a shell that computes it can feed it here.
     */
    val attachmentSurfaceArea: Float = 0f,
    /** The mTooSlow flag from the ART feed ([computeTooSlow]). */
    val tooSlow: Boolean = false,
)

/**
 * `LLVOAvatar::isTooComplex`, verbatim: self, friends when the mode
 * is > 0, and always-render avatars are never too complex; mode 2
 * mutes every non-friend outright (control avatars excepted); otherwise
 * the limit is the complexity cap or the attachment-area gate — and
 * when the complexity cap is unlimited (0) the area gate is disregarded
 * too ("unlimited will completely disable the overly complex impostor
 * rendering").
 */
fun isTooComplex(inputs: RenderDecisionInputs, settings: RenderSettings): Boolean {
    val renderFriend = inputs.isFriend && settings.complexityMode != RenderComplexityMode.LIMIT_BY_COMPLEXITY
    if (inputs.isSelf || renderFriend || inputs.setting == VisualMuteSettings.ALWAYS_RENDER) return false
    if (settings.complexityMode == RenderComplexityMode.ONLY_SHOW_FRIENDS && !inputs.isControlAvatar) return true
    return settings.maxComplexity > 0 &&
        (inputs.complexity > settings.maxComplexity ||
            (settings.autoMuteSurfaceAreaLimit > 0f && inputs.attachmentSurfaceArea > settings.autoMuteSurfaceAreaLimit))
}

/**
 * `LLVOAvatar::isTooSlow`, verbatim, over the mTooSlow flag: control
 * avatars read the flag directly; friends when the mode is > 0 and
 * always-render avatars are never too slow; mode 2 and
 * `RenderAvatarFriendsOnly` make every non-friend too slow.
 */
fun isTooSlow(inputs: RenderDecisionInputs, settings: RenderSettings): Boolean {
    if (inputs.isControlAvatar) return inputs.tooSlow
    val renderFriend = inputs.isFriend && settings.complexityMode != RenderComplexityMode.LIMIT_BY_COMPLEXITY
    if (renderFriend || inputs.setting == VisualMuteSettings.ALWAYS_RENDER) return false
    if (settings.complexityMode == RenderComplexityMode.ONLY_SHOW_FRIENDS) return true
    if (!inputs.isFriend && settings.friendsOnly) return true
    return inputs.tooSlow
}

/** `LLVOAvatar::isVisuallyMuted`, verbatim, over the two predicates above. */
fun isVisuallyMuted(inputs: RenderDecisionInputs, settings: RenderSettings): Boolean {
    if (inputs.isSelf && !settings.allowSelfImpostor) return false
    if (inputs.setting == VisualMuteSettings.ALWAYS_RENDER) return false
    if (inputs.setting == VisualMuteSettings.DO_NOT_RENDER) return true
    if (inputs.isMuted) return true
    return if (inputs.isControlAvatar) isTooSlow(inputs, settings)
    else isTooComplex(inputs, settings) || isTooSlow(inputs, settings)
}

/**
 * The `mTooSlow` / `mTooSlowWithoutShadows` flags (`updateTooSlow`),
 * verbatim, from the shell's per-avatar GPU render-time feed
 * (O298.4 — only the shell's renderer can supply it; the core cannot
 * compute it). [ignoreTune] is the autotune bookkeeping (the shell's
 * perf tuner may ignore the ART limit for a few avatars); the core
 * defaults it to false.
 *
 * Divergence, recorded: the viewer's shadow flag is sticky within a
 * slow episode (it is only set when newly slow); the core recomputes
 * it from the current render time. The two agree whenever the avatar
 * is slow — a slow avatar's render time is at least the limit, so its
 * doubled time is always over it — and both clear together when the
 * avatar recovers.
 */
fun computeTooSlow(
    gpuRenderTimeMs: Float,
    settings: RenderSettings,
    inputs: RenderDecisionInputs,
    ignoreTune: Boolean = false,
): Pair<Boolean, Boolean> {
    val exceeds = settings.maxArtMs > 0f && gpuRenderTimeMs >= settings.maxArtMs
    if (!exceeds || ignoreTune) return false to false
    val tooSlow = true
    val renderFriendOrException = (settings.complexityMode != RenderComplexityMode.LIMIT_BY_COMPLEXITY && inputs.isFriend) ||
        inputs.setting == VisualMuteSettings.ALWAYS_RENDER
    val tooSlowWithoutShadows = if ((!inputs.isSelf || settings.allowSelfImpostor) && !renderFriendOrException) {
        // NOTE: assumes shadow rendering doubles render time.
        gpuRenderTimeMs * 2f >= settings.maxArtMs ||
            (settings.complexityMode == RenderComplexityMode.ONLY_SHOW_FRIENDS && !inputs.isControlAvatar)
    } else {
        false
    }
    return tooSlow to tooSlowWithoutShadows
}

/**
 * `LLVOAvatar::shouldImpostor(rank_factor)`, verbatim: self never;
 * visually muted always; otherwise the visibility rank against the
 * non-impostor budget scaled by [rankFactor].
 */
fun shouldImpostor(
    inputs: RenderDecisionInputs,
    settings: RenderSettings,
    visibilityRank: Int,
    rankFactor: Float = 1.0f,
): Boolean {
    if (inputs.isSelf && !settings.allowSelfImpostor) return false
    if (isVisuallyMuted(inputs, settings)) return true
    val limit = updateImpostorRendering(settings.maxNonImpostors)
    return limit.second && visibilityRank > limit.first * rankFactor
}

/**
 * `LLVOAvatar::updateImpostorRendering`: the slider value becomes the
 * non-impostor budget; the slider at max ([RenderSettings.NON_IMPOSTORS_MAX_SLIDER])
 * means unlimited — returns (budget, limited?).
 */
fun updateImpostorRendering(maxNonImpostorsSetting: Int): Pair<Int, Boolean> {
    return if (maxNonImpostorsSetting >= RenderSettings.NON_IMPOSTORS_MAX_SLIDER) 0 to false
    else maxNonImpostorsSetting to true
}

/**
 * The render decision for one avatar: `getOverallAppearance`'s
 * priority (self → normal; mute-list → invisible; always-render →
 * normal; do-not-render → jellydoll; too-complex/too-slow →
 * jellydoll) layered with the Catznip mode switch (F298.5) and the
 * imposter-count rule (`isImpostor`: visually muted, or the update
 * period is over 1 — i.e. the rank rule demoted a full render to a
 * textured imposter).
 *
 * D57.1 (core choice, Catznip's source-level hook unpinned — O298.1):
 * a per-avatar setting beats the mode switch — DO_NOT_RENDER still
 * yields a silhouette in IMPOSTERS mode, ALWAYS_RENDER still yields
 * full in SILHOUETTES mode — because the per-avatar setting is the
 * more specific user intent. The mute list beats everything (a blocked
 * avatar is never resurrected as an imposter by a mode switch).
 * D57.2: ONLY_SELF is absolute for non-self avatars (exceptions do
 * not render in it — that is the mode's point), but control avatars
 * are exempt from both hiding modes (SELF_AND_EXCEPTIONS, ONLY_SELF),
 * per the U-58 interaction note: `RenderAvatarFriendsOnly` does not
 * affect animeshes, so the only-myself filter must not either.
 * [visibilityRank] is the shell-supplied visibility rank (self = 1;
 * visible avatars 2, 3, 4… in instance order; invisible avatars
 * `maxNonImpostors × 5`) — the core's camera model (U-61) does not
 * carry a visibility rank, so the shell owns the rank.
 */
fun decideRender(
    inputs: RenderDecisionInputs,
    settings: RenderSettings,
    visibilityRank: Int,
): RenderDecision {
    if (inputs.isSelf && !settings.allowSelfImpostor) return RenderDecision.FULL
    // The mute list beats everything: a blocked avatar is invisible,
    // never a jelly or an imposter.
    if (inputs.isMuted) return RenderDecision.HIDDEN
    if (inputs.setting == VisualMuteSettings.ALWAYS_RENDER) return RenderDecision.FULL
    if (inputs.setting == VisualMuteSettings.DO_NOT_RENDER) return RenderDecision.SILHOUETTE

    val mode = settings.othersMode
    if (mode == RenderOthersMode.ONLY_SELF && !inputs.isControlAvatar) return RenderDecision.HIDDEN
    if (mode == RenderOthersMode.SELF_AND_EXCEPTIONS && !inputs.isException && !inputs.isControlAvatar) {
        return RenderDecision.HIDDEN
    }
    if (mode == RenderOthersMode.IMPOSTERS && !inputs.isException) return RenderDecision.IMPOSTER
    if (mode == RenderOthersMode.SILHOUETTES && !inputs.isException) return RenderDecision.SILHOUETTE

    // The official predicates (F298.2): control avatars only the
    // too-slow rule; everyone else too-complex or too-slow.
    val muted = if (inputs.isControlAvatar) isTooSlow(inputs, settings)
    else isTooComplex(inputs, settings) || isTooSlow(inputs, settings)
    if (muted) return RenderDecision.SILHOUETTE

    // The imposter-count rule: a full render demoted by rank.
    if (shouldImpostor(inputs, settings, visibilityRank)) return RenderDecision.IMPOSTER
    return RenderDecision.FULL
}

/**
 * `LLVOAvatar::calcMutedAVColor`, verbatim. [reason] selects the
 * branch; [colorize] gates the spectrum path (`COLORIZE_JELLYDOLLS`,
 * off in the official build — see [RenderSettings.colorizeJellydolls]).
 * Returns RGB floats 0..1 (the viewer's alpha is 1 except the
 * colourised path, which scales all four components by 0.28; the
 * shell's jelly material owns its alpha).
 */
fun jellyColor(avatarId: Uuid, reason: JellyReason, colorize: Boolean = false): FloatArray {
    return when (reason) {
        JellyReason.DO_NOT_RENDER, JellyReason.MUTE_LIST -> floatArrayOf(0.3f, 0.3f, 0.3f)
        JellyReason.SIMPLE_IMPOSTER -> floatArrayOf(1f, 1f, 1f)
        JellyReason.TOO_COMPLEX, JellyReason.TOO_SLOW -> {
            if (!colorize) {
                floatArrayOf(0.3f, 0.3f, 0.3f)
            } else {
                // Select a colour based on the first byte of the agent's
                // uuid so any muted agent is always the same colour.
                val spectrum = (avatarId.mostSignificantBits ushr 56).toFloat() / 256f * 6f
                val index1 = spectrum.toInt()
                val index2 = index1 + 1
                val fract = spectrum - index1
                // Arranged so only one RGB colour changes between each
                // step, looping back to red for an even distribution.
                val colors = arrayOf(
                    floatArrayOf(1f, 0f, 0f),
                    floatArrayOf(1f, 0f, 1f),
                    floatArrayOf(0f, 0f, 1f),
                    floatArrayOf(0f, 1f, 1f),
                    floatArrayOf(0f, 1f, 0f),
                    floatArrayOf(1f, 1f, 0f),
                    floatArrayOf(1f, 0f, 0f),
                )
                val c1 = colors[index1]
                val c2 = colors[index2]
                val lerped = FloatArray(3) { i -> c1[i] + (c2[i] - c1[i]) * fract }
                val len = kotlin.math.sqrt(lerped[0] * lerped[0] + lerped[1] * lerped[1] + lerped[2] * lerped[2])
                FloatArray(3) { i -> (lerped[i] / len) * 0.28f }
            }
        }
    }
}

/**
 * `LLVOAvatar::computeUpdatePeriod`, verbatim, as a pure function.
 * [halfExtentsDiagonal] is half the diagonal length of the avatar's
 * spatial extents (the session computes it from
 * `avatarSpatialExtents`); [distanceToCamera] is the drawable's
 * distance to the camera; [rezzedStatus] is the avatar's rezzed
 * status (≤ 0 is a cloud avatar). The viewer notes (Oct 2020) that
 * these rates may never have had effect, because
 * `mNeedsImpostorUpdate` was not being set in `updateCharacter` —
 * the core implements the function as written and leaves the
 * scheduling to the shell.
 */
fun computeUpdatePeriod(
    inputs: RenderDecisionInputs,
    settings: RenderSettings,
    visibilityRank: Int,
    distanceToCamera: Float,
    halfExtentsDiagonal: Float,
    rezzedStatus: Int,
    isVisible: Boolean = true,
    isUiAvatar: Boolean = false,
    needsAnimUpdate: Boolean = false,
): Int {
    val visuallyMuted = isVisuallyMuted(inputs, settings)
    val limit = updateImpostorRendering(settings.maxNonImpostors)
    if (isVisible && (!inputs.isSelf || visuallyMuted) && !isUiAvatar &&
        (limit.second || visuallyMuted) && !needsAnimUpdate
    ) {
        if (visuallyMuted) return 64
        if (!shouldImpostor(inputs, settings, visibilityRank) || distanceToCamera < 1f + halfExtentsDiagonal) return 1
        if (shouldImpostor(inputs, settings, visibilityRank, 4.0f)) return 64
        if (rezzedStatus <= 0) return 64
        if (shouldImpostor(inputs, settings, visibilityRank, 3.0f)) return 48
        return 32
    }
    return 1
}

/**
 * The per-avatar render-setting exceptions (`LLRenderMuteList` in the
 * viewer; its persistence filename/format is unpinned — O298.2 — so
 * the core owns the format and the shell owns the file, the same split
 * as U-51/U-53/U-54). The session holds the in-memory map; the shell
 * persists it per account.
 */
data class RenderExceptions(val settings: Map<Uuid, VisualMuteSettings> = emptyMap()) {
    fun settingFor(id: Uuid): VisualMuteSettings = settings[id] ?: VisualMuteSettings.NORMALLY
    fun with(id: Uuid, setting: VisualMuteSettings): RenderExceptions =
        if (setting == VisualMuteSettings.NORMALLY) RenderExceptions(settings - id)
        else RenderExceptions(settings + (id to setting))

    fun without(id: Uuid): RenderExceptions = RenderExceptions(settings - id)

    /** The `linkpoint-render-exceptions v1` text form. */
    fun serialize(): String {
        val out = StringBuilder("# linkpoint-render-exceptions v1\n")
        for ((id, setting) in settings.entries.sortedBy { it.key.toString() }) {
            out.append(id.toString()).append(' ').append(setting.value).append('\n')
        }
        return out.toString()
    }

    companion object {
        val EMPTY = RenderExceptions()

        /** Fail-open parse: unknown lines, bad UUIDs and bad setting values are dropped, never fatal. */
        fun parse(text: String?): RenderExceptions {
            if (text.isNullOrBlank()) return EMPTY
            val map = LinkedHashMap<Uuid, VisualMuteSettings>()
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
                if (parts.size != 2) continue
                val id = runCatching { Uuid.fromString(parts[0]) }.getOrNull() ?: continue
                val setting = parts[1].toIntOrNull()?.let { VisualMuteSettings.fromValue(it) } ?: continue
                if (setting == VisualMuteSettings.NORMALLY) map.remove(id) else map[id] = setting
            }
            return RenderExceptions(map)
        }
    }
}

/**
 * The region-notification change rule (`LLAvatarRenderNotifier::
 * updateNotificationRegion`): the "N% of avatars can't see you fully"
 * notice shows on a significant change (`RENDER_ALLOWED_CHANGE_PCT`
 * = 0.1) or a drop to/from zero, with a 300 s pop-up delay
 * ([RenderSettings.complexityChangesPopUpDelay]) — the delay itself is
 * shell-side timing; this is the pure "did it change enough" half.
 */
fun shouldNotifyRegion(
    reporting: Int,
    overlimit: Int,
    previousReporting: Int,
    previousOverlimit: Int,
): Boolean {
    if (reporting == 0 && previousReporting != 0) return true
    if (reporting != 0 && previousReporting == 0) return true
    if (overlimit == 0 && previousOverlimit != 0) return true
    if (overlimit != 0 && previousOverlimit == 0) return true
    if (previousReporting > 0) {
        val change = kotlin.math.abs(reporting - previousReporting).toFloat() / previousReporting
        if (change > 0.1f) return true
    }
    if (previousOverlimit > 0) {
        val change = kotlin.math.abs(overlimit - previousOverlimit).toFloat() / previousOverlimit
        if (change > 0.1f) return true
    }
    return false
}
