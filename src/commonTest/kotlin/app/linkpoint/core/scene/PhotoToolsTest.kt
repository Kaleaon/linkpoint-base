package app.linkpoint.core.scene

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-53 photo-tools settings tests: defaults are all-off/unset (the shell
 * keeps its own Filament defaults), and every validated field rejects
 * out-of-range values at construction.
 */
class PhotoToolsTest {

    @Test
    fun defaultsAreAllOffAndUnset() {
        val s = PhotoSettings.DEFAULT
        assertFalse(s.depthOfField.enabled)
        assertNull(s.depthOfField.focusDistance)
        assertNull(s.depthOfField.cocScale)
        assertFalse(s.lensFlare.enabled)
        assertNull(s.lensFlare.ghostCount)
        assertFalse(s.vignette.enabled)
        assertNull(s.vignette.midPoint)
        assertFalse(s.blackAndWhite.enabled)
        assertFalse(s.motionBlur.enabled)
        assertNull(s.motionBlur.strength)
        assertNull(s.shadowDistance.shadowFar)
        assertNull(s.shadowDistance.cascadeSplitPositions)
        assertEquals(PhotoSettings(), s)
    }

    @Test
    fun depthOfFieldValidation() {
        assertFailsWith<IllegalArgumentException> { DepthOfFieldSettings(focusDistance = -1f) }
        assertFailsWith<IllegalArgumentException> { DepthOfFieldSettings(cocScale = -0.5f) }
        assertFailsWith<IllegalArgumentException> { DepthOfFieldSettings(maxApertureDiameter = 0f) }
        assertFailsWith<IllegalArgumentException> { DepthOfFieldSettings(ringCount = 0) }
        assertFailsWith<IllegalArgumentException> { DepthOfFieldSettings(maxCoc = -1f) }
        // Boundary values are fine.
        DepthOfFieldSettings(enabled = true, focusDistance = 0f, cocScale = 0f, maxApertureDiameter = 0.1f, ringCount = 1, maxCoc = 0f)
    }

    @Test
    fun lensFlareValidation() {
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(ghostCount = -1) }
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(ghostSpacing = -1f) }
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(haloThickness = -1f) }
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(haloRadius = -1f) }
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(haloThreshold = 1.5f) }
        assertFailsWith<IllegalArgumentException> { LensFlareSettings(chromaticAberration = -1f) }
        LensFlareSettings(enabled = true, ghostCount = 0, haloThreshold = 1f, chromaticAberration = 0f)
    }

    @Test
    fun vignetteValidation() {
        assertFailsWith<IllegalArgumentException> { VignetteSettings(midPoint = -0.1f) }
        assertFailsWith<IllegalArgumentException> { VignetteSettings(midPoint = 1.1f) }
        assertFailsWith<IllegalArgumentException> { VignetteSettings(roundness = -1.5f) }
        assertFailsWith<IllegalArgumentException> { VignetteSettings(roundness = 1.5f) }
        assertFailsWith<IllegalArgumentException> { VignetteSettings(feather = 2f) }
        VignetteSettings(enabled = true, midPoint = 0f, roundness = -1f, feather = 1f, color = Vec3(0f, 0f, 0f))
    }

    @Test
    fun motionBlurValidation() {
        assertFailsWith<IllegalArgumentException> { MotionBlurSettings(strength = -0.1f) }
        assertFailsWith<IllegalArgumentException> { MotionBlurSettings(strength = 1.1f) }
        MotionBlurSettings(enabled = true, strength = 1f)
    }

    @Test
    fun shadowDistanceValidation() {
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(shadowFar = 0f) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(shadowFar = -5f) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0.1f, 0.2f)) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0.1f, 0.2f, 0.3f, 0.4f)) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0.3f, 0.2f, 0.1f)) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0f, 0.2f, 0.5f)) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0.1f, 0.2f, 1f)) }
        assertFailsWith<IllegalArgumentException> { ShadowDistanceSettings(cascadeSplitPositions = listOf(0.1f, 0.1f, 0.5f)) }
        // A valid decoupled shadow setup: 200 m shadow distance, splits at 5/15/40% of it.
        val ok = ShadowDistanceSettings(shadowFar = 200f, cascadeSplitPositions = listOf(0.05f, 0.15f, 0.4f))
        assertEquals(200f, ok.shadowFar)
        assertTrue(PhotoSettings(shadowDistance = ok) != PhotoSettings.DEFAULT)
    }
}
