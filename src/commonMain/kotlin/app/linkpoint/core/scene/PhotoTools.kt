package app.linkpoint.core.scene

/**
 * Photo-studio settings (Filament post-processing), §14 U-53 — the core
 * side.
 *
 * The rendering itself is the shell's (Filament post-processing); this
 * file is only the typed settings model the shell consumes, so a photo
 * setup can be saved, shared and applied identically on every platform.
 * Every field is nullable: null means "not overridden — the shell leaves
 * its own default alone". Nothing here invents a Filament default value;
 * the defaults live in the shell's Filament options.
 *
 * Field-by-field provenance (Apple session 293, verified against the
 * Filament 1.81.0 headers in `~/workspace/tools/filament/v1.81.0/`):
 *
 * - Depth of field — `DepthOfFieldOptions` (`Options.h:340`: `cocScale`,
 *   `maxApertureDiameter`, ring counts, max circle of confusion) plus
 *   `Camera::setFocusDistance` (`Camera.h:554`).
 * - Lens flare — `BloomOptions.lensFlare` (`Options.h:142-...`:
 *   `starburst`, `ghostCount`, `ghostSpacing`, `haloThickness`,
 *   `haloRadius`, `haloThreshold`, `chromaticAberration`).
 * - Vignette — `VignetteOptions` (`Options.h:404`: `midPoint`,
 *   `roundness`, `feather`, `color`).
 * - Black & white — color-grading saturation (`ColorGrading.h:429-456`,
 *   `View.h:463`): saturation 0.0 in linear space is B&W.
 * - Shadow distance — `LightManager::ShadowOptions.shadowFar` plus
 *   `cascadeSplitPositions[3]` (`LightManager.h:238-...`): fractions of
 *   `shadowFar`, independent of the camera far plane — the design doc's
 *   "shadow distance decoupled from draw distance" (survey F293.4).
 * - Motion blur — ABSENT from Filament 1.81.0 (survey F293.3): no
 *   `MotionBlur` symbol anywhere in the headers. The setting is carried
 *   here so a shell can implement it with a custom post-process material
 *   (velocity buffer); a shell with no such material ignores it. The
 *   default is off, and nothing in the core pretends the effect exists.
 *
 * Out of scope here, recorded not forgotten: the orbit camera (survey
 * O293.3 — overlaps U-61/U-66) and the snapshot/readback seam for taking
 * the photo itself (shell-side; no core contract yet).
 */

/** Depth of field: focus distance in metres + `DepthOfFieldOptions`. */
data class DepthOfFieldSettings(
    val enabled: Boolean = false,
    /** Focus distance in metres (`Camera::setFocusDistance`); null = shell default. */
    val focusDistance: Float? = null,
    /** `DepthOfFieldOptions.cocScale`; null = shell default. */
    val cocScale: Float? = null,
    /** `DepthOfFieldOptions.maxApertureDiameter`; null = shell default. */
    val maxApertureDiameter: Float? = null,
    /** `DepthOfFieldOptions` ring counts; null = shell default. */
    val ringCount: Int? = null,
    /** `DepthOfFieldOptions` maximum circle of confusion; null = shell default. */
    val maxCoc: Float? = null,
) {
    init {
        focusDistance?.let { require(it >= 0f) { "focusDistance must be >= 0" } }
        cocScale?.let { require(it >= 0f) { "cocScale must be >= 0" } }
        maxApertureDiameter?.let { require(it > 0f) { "maxApertureDiameter must be > 0" } }
        ringCount?.let { require(it > 0) { "ringCount must be > 0" } }
        maxCoc?.let { require(it >= 0f) { "maxCoc must be >= 0" } }
    }
}

/** Lens flare: `BloomOptions.lensFlare` and its ghost/halo terms. */
data class LensFlareSettings(
    val enabled: Boolean = false,
    /** `BloomOptions` starburst; null = shell default. */
    val starburst: Boolean? = null,
    /** Ghost image count; null = shell default. */
    val ghostCount: Int? = null,
    /** Ghost spacing; null = shell default. */
    val ghostSpacing: Float? = null,
    /** Halo thickness; null = shell default. */
    val haloThickness: Float? = null,
    /** Halo radius; null = shell default. */
    val haloRadius: Float? = null,
    /** Halo threshold; null = shell default. */
    val haloThreshold: Float? = null,
    /** Chromatic aberration amount; null = shell default. */
    val chromaticAberration: Float? = null,
) {
    init {
        ghostCount?.let { require(it >= 0) { "ghostCount must be >= 0" } }
        ghostSpacing?.let { require(it >= 0f) { "ghostSpacing must be >= 0" } }
        haloThickness?.let { require(it >= 0f) { "haloThickness must be >= 0" } }
        haloRadius?.let { require(it >= 0f) { "haloRadius must be >= 0" } }
        haloThreshold?.let { require(it in 0f..1f) { "haloThreshold must be in [0, 1]" } }
        chromaticAberration?.let { require(it >= 0f) { "chromaticAberration must be >= 0" } }
    }
}

/** Vignette: `VignetteOptions`. */
data class VignetteSettings(
    val enabled: Boolean = false,
    /** `VignetteOptions.midPoint`; null = shell default. */
    val midPoint: Float? = null,
    /** `VignetteOptions.roundness`; null = shell default. */
    val roundness: Float? = null,
    /** `VignetteOptions.feather`; null = shell default. */
    val feather: Float? = null,
    /** `VignetteOptions.color` as linear RGB; null = shell default. */
    val color: Vec3? = null,
) {
    init {
        midPoint?.let { require(it in 0f..1f) { "midPoint must be in [0, 1]" } }
        roundness?.let { require(it in -1f..1f) { "roundness must be in [-1, 1]" } }
        feather?.let { require(it in 0f..1f) { "feather must be in [0, 1]" } }
    }
}

/** Black & white: color-grading saturation forced to 0 (linear space). */
data class BlackAndWhiteSettings(
    val enabled: Boolean = false,
)

/**
 * Motion blur: NO Filament 1.81.0 built-in (survey F293.3). The core
 * carries the setting so a shell can implement it with a custom
 * post-process material; a shell with no such material ignores it.
 */
data class MotionBlurSettings(
    val enabled: Boolean = false,
    /** Blur strength (0 = none, 1 = full); null = shell default. */
    val strength: Float? = null,
) {
    init {
        strength?.let { require(it in 0f..1f) { "strength must be in [0, 1]" } }
    }
}

/**
 * Shadow distance, decoupled from draw distance (survey F293.4):
 * `LightManager::ShadowOptions.shadowFar` plus the three cascade split
 * positions as fractions of `shadowFar` — independent of the camera far
 * plane / draw distance.
 */
data class ShadowDistanceSettings(
    /** `shadowFar` in metres; null = shell default (the viewer default applies). */
    val shadowFar: Float? = null,
    /** The three `cascadeSplitPositions`, ascending fractions of `shadowFar` in (0, 1). */
    val cascadeSplitPositions: List<Float>? = null,
) {
    init {
        shadowFar?.let { require(it > 0f) { "shadowFar must be > 0" } }
        cascadeSplitPositions?.let {
            require(it.size == 3) { "cascadeSplitPositions must have exactly 3 entries" }
            require(it.zipWithNext().all { (a, b) -> a < b }) { "cascadeSplitPositions must ascend" }
            require(it.all { v -> v > 0f && v < 1f }) { "cascadeSplitPositions must be fractions in (0, 1)" }
        }
    }
}

/** The whole photo setup: one value per post-processing effect. */
data class PhotoSettings(
    val depthOfField: DepthOfFieldSettings = DepthOfFieldSettings(),
    val lensFlare: LensFlareSettings = LensFlareSettings(),
    val vignette: VignetteSettings = VignetteSettings(),
    val blackAndWhite: BlackAndWhiteSettings = BlackAndWhiteSettings(),
    val motionBlur: MotionBlurSettings = MotionBlurSettings(),
    val shadowDistance: ShadowDistanceSettings = ShadowDistanceSettings(),
) {
    companion object {
        /** Everything off / unset: the shell renders exactly as it would with no photo setup. */
        val DEFAULT = PhotoSettings()
    }
}
