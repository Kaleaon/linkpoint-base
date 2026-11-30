package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * U-57: the render decision (F298.2/F298.3/F298.5) as a table over the
 * official viewer's predicates, plus the jelly colour, the update
 * period, the exceptions file, and the region-notification rule.
 */
class RenderModeTest {

    private fun inputs(
        isSelf: Boolean = false,
        setting: VisualMuteSettings = VisualMuteSettings.NORMALLY,
        isMuted: Boolean = false,
        isFriend: Boolean = false,
        isException: Boolean = false,
        isControlAvatar: Boolean = false,
        complexity: Long = 0,
        attachmentSurfaceArea: Float = 0f,
        tooSlow: Boolean = false,
    ) = RenderDecisionInputs(
        isSelf = isSelf, setting = setting, isMuted = isMuted, isFriend = isFriend,
        isException = isException, isControlAvatar = isControlAvatar, complexity = complexity,
        attachmentSurfaceArea = attachmentSurfaceArea, tooSlow = tooSlow,
    )

    private val settings = RenderSettings.DEFAULT

    // ---- getOverallAppearance priority ----

    @Test
    fun selfAlwaysRendersFully() {
        assertEquals(RenderDecision.FULL, decideRender(inputs(isSelf = true, isMuted = true), settings, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isSelf = true, complexity = 999999), settings, 1))
    }

    @Test
    fun muteListIsInvisible() {
        assertEquals(RenderDecision.HIDDEN, decideRender(inputs(isMuted = true), settings, 1))
        // The mute list beats the mode switch: a blocked avatar is never
        // resurrected as an imposter.
        assertEquals(
            RenderDecision.HIDDEN,
            decideRender(inputs(isMuted = true), settings.copy(othersMode = RenderOthersMode.IMPOSTERS), 1),
        )
    }

    @Test
    fun alwaysRenderBeatsComplexity() {
        val over = inputs(setting = VisualMuteSettings.ALWAYS_RENDER, complexity = 999999)
        assertEquals(RenderDecision.FULL, decideRender(over, settings, 1))
    }

    @Test
    fun doNotRenderIsSilhouette() {
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(setting = VisualMuteSettings.DO_NOT_RENDER), settings, 1))
    }

    @Test
    fun tooComplexIsSilhouette() {
        val over = inputs(complexity = 1000)
        assertEquals(RenderDecision.SILHOUETTE, decideRender(over, settings.copy(maxComplexity = 500), 1))
        assertEquals(RenderDecision.FULL, decideRender(over, settings.copy(maxComplexity = 0), 1))
        assertEquals(RenderDecision.FULL, decideRender(over, settings.copy(maxComplexity = 1000), 1))
    }

    @Test
    fun tooSlowIsSilhouette() {
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(tooSlow = true), settings, 1))
    }

    // ---- isTooComplex / isTooSlow (official mode rules) ----

    @Test
    fun mode1ExemptsFriendsFromComplexity() {
        val friendOver = inputs(isFriend = true, complexity = 1000)
        val mode1 = settings.copy(complexityMode = RenderComplexityMode.ALWAYS_SHOW_FRIENDS, maxComplexity = 500)
        assertFalse(isTooComplex(friendOver, mode1))
        assertEquals(RenderDecision.FULL, decideRender(friendOver, mode1, 1))
        val strangerOver = inputs(complexity = 1000)
        assertTrue(isTooComplex(strangerOver, mode1))
    }

    @Test
    fun mode2MutesEveryNonFriend() {
        val mode2 = settings.copy(complexityMode = RenderComplexityMode.ONLY_SHOW_FRIENDS, maxComplexity = 0)
        assertTrue(isTooComplex(inputs(), mode2))
        assertTrue(isTooSlow(inputs(), mode2))
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(), mode2, 1))
        // Friends still render.
        assertFalse(isTooComplex(inputs(isFriend = true), mode2))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isFriend = true), mode2, 1))
        // Control avatars are exempt from the mode-2 mute.
        assertFalse(isTooComplex(inputs(isControlAvatar = true), mode2))
    }

    @Test
    fun friendsOnlyHidesNonFriendsAsSilhouette() {
        val mode = settings.copy(friendsOnly = true)
        assertTrue(isTooSlow(inputs(), mode))
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(), mode, 1))
        assertFalse(isTooSlow(inputs(isFriend = true), mode))
    }

    @Test
    fun controlAvatarOnlyTooSlowApplies() {
        val control = inputs(isControlAvatar = true, complexity = 999999)
        // isTooComplex itself has NO control exemption in its final
        // branch (llvoavatar.cpp:8817: the mode-2 branch exempts
        // control avatars, the limit comparison does not) — a control
        // avatar over the limit IS too complex. The control-only-
        // tooSlow rule lives in isVisuallyMuted, which is what the
        // two decideRender lines below pin: over-limit but not slow
        // still renders FULL, slow renders SILHOUETTE.
        assertTrue(isTooComplex(control, settings.copy(maxComplexity = 1)))
        assertEquals(RenderDecision.FULL, decideRender(control, settings.copy(maxComplexity = 1), 1))
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(isControlAvatar = true, tooSlow = true), settings, 1))
    }

    @Test
    fun surfaceAreaGateNeedsALimit() {
        val big = inputs(attachmentSurfaceArea = 2000f)
        assertTrue(isTooComplex(big, settings.copy(maxComplexity = 100000, autoMuteSurfaceAreaLimit = 1000f)))
        // Unlimited complexity disables the area gate too.
        assertFalse(isTooComplex(big, settings.copy(maxComplexity = 0, autoMuteSurfaceAreaLimit = 1000f)))
        // A zero area limit disables the gate.
        assertFalse(isTooComplex(big, settings.copy(maxComplexity = 100000, autoMuteSurfaceAreaLimit = 0f)))
    }

    // ---- imposter count (F298.3) ----

    @Test
    fun rankDemotesFullToImposter() {
        assertEquals(RenderDecision.FULL, decideRender(inputs(), settings, 12))
        assertEquals(RenderDecision.IMPOSTER, decideRender(inputs(), settings, 13))
        assertEquals(RenderDecision.IMPOSTER, decideRender(inputs(), settings, 60))
    }

    @Test
    fun unlimitedNonImpostorsNeverDemotes() {
        val unlimited = settings.copy(maxNonImpostors = RenderSettings.NON_IMPOSTORS_MAX_SLIDER)
        assertEquals(RenderDecision.FULL, decideRender(inputs(), unlimited, 999))
        assertEquals(0 to false, updateImpostorRendering(66))
        assertEquals(12 to true, updateImpostorRendering(12))
    }

    @Test
    fun shouldImpostorRespectsRankFactor() {
        assertTrue(shouldImpostor(inputs(), settings, 13, 1.0f))
        assertFalse(shouldImpostor(inputs(), settings, 13, 4.0f))
        assertTrue(shouldImpostor(inputs(), settings, 49, 4.0f))
        assertFalse(shouldImpostor(inputs(isSelf = true), settings, 999, 1.0f))
    }

    // ---- Catznip mode switch (F298.5) ----

    @Test
    fun catznipImpostersMode() {
        val mode = settings.copy(othersMode = RenderOthersMode.IMPOSTERS)
        assertEquals(RenderDecision.IMPOSTER, decideRender(inputs(), mode, 1))
        // Exceptions render full.
        assertEquals(RenderDecision.FULL, decideRender(inputs(isException = true), mode, 1))
        // A per-avatar setting beats the mode (D57.1).
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(setting = VisualMuteSettings.DO_NOT_RENDER), mode, 1))
    }

    @Test
    fun catznipSilhouettesMode() {
        val mode = settings.copy(othersMode = RenderOthersMode.SILHOUETTES)
        assertEquals(RenderDecision.SILHOUETTE, decideRender(inputs(), mode, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isException = true), mode, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(setting = VisualMuteSettings.ALWAYS_RENDER), mode, 1))
    }

    @Test
    fun catznipSelfAndExceptionsMode() {
        val mode = settings.copy(othersMode = RenderOthersMode.SELF_AND_EXCEPTIONS)
        assertEquals(RenderDecision.HIDDEN, decideRender(inputs(), mode, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isException = true), mode, 1))
        // Control avatars are exempt from the hiding modes (D57.2).
        assertEquals(RenderDecision.FULL, decideRender(inputs(isControlAvatar = true), mode, 1))
    }

    @Test
    fun catznipOnlySelfMode() {
        val mode = settings.copy(othersMode = RenderOthersMode.ONLY_SELF)
        assertEquals(RenderDecision.HIDDEN, decideRender(inputs(), mode, 1))
        assertEquals(RenderDecision.HIDDEN, decideRender(inputs(isException = true), mode, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isSelf = true), mode, 1))
        assertEquals(RenderDecision.FULL, decideRender(inputs(isControlAvatar = true), mode, 1))
    }

    // ---- computeTooSlow (ART feed) ----

    @Test
    fun computeTooSlowGolden() {
        val (slow, withoutShadows) = computeTooSlow(5.0f, settings, inputs())
        assertTrue(slow)
        assertTrue(withoutShadows)
        val (fast, fastShadows) = computeTooSlow(4.0f, settings, inputs())
        assertFalse(fast)
        assertFalse(fastShadows)
        // A friend in mode 1 is slow-flagged but never shadow-stripped.
        val mode1 = settings.copy(complexityMode = RenderComplexityMode.ALWAYS_SHOW_FRIENDS)
        val (friendSlow, friendShadows) = computeTooSlow(5.0f, mode1, inputs(isFriend = true))
        assertTrue(friendSlow)
        assertFalse(friendShadows)
    }

    // ---- jellyColor ----

    @Test
    fun jellyColorGolden() {
        assertEquals(listOf(0.3f, 0.3f, 0.3f), jellyColor(Uuid(1L, 1L), JellyReason.DO_NOT_RENDER).toList())
        assertEquals(listOf(0.3f, 0.3f, 0.3f), jellyColor(Uuid(1L, 1L), JellyReason.MUTE_LIST).toList())
        assertEquals(listOf(1f, 1f, 1f), jellyColor(Uuid(1L, 1L), JellyReason.SIMPLE_IMPOSTER).toList())
        assertEquals(listOf(0.3f, 0.3f, 0.3f), jellyColor(Uuid(1L, 1L), JellyReason.TOO_COMPLEX, colorize = false).toList())
        // First UUID byte 0x00 -> spectrum 0 -> red, normalised, x0.28.
        val red = jellyColor(Uuid(0L, 0L), JellyReason.TOO_COMPLEX, colorize = true)
        assertEquals(0.28f, red[0], 0.001f)
        assertEquals(0f, red[1], 0.001f)
        assertEquals(0f, red[2], 0.001f)
        // First UUID byte 0x80 -> spectrum 3.0 -> cyan, normalised, x0.28.
        val cyan = jellyColor(Uuid(0x80L shl 56, 0L), JellyReason.TOO_SLOW, colorize = true)
        assertEquals(0f, cyan[0], 0.001f)
        assertEquals(0.198f, cyan[1], 0.002f)
        assertEquals(0.198f, cyan[2], 0.002f)
    }

    // ---- computeUpdatePeriod ----

    @Test
    fun updatePeriodGolden() {
        // Visually muted -> 64.
        assertEquals(64, computeUpdatePeriod(inputs(complexity = 1000), settings.copy(maxComplexity = 1), 1, 10f, 1f, 2))
        // Not an impostor (rank 1) -> 1.
        assertEquals(1, computeUpdatePeriod(inputs(), settings, 1, 10f, 1f, 2))
        // Very close -> 1.
        assertEquals(1, computeUpdatePeriod(inputs(), settings, 20, 1.5f, 1f, 2))
        // Far background rank -> 64 (shouldImpostor(4.0): rank > 48).
        assertEquals(64, computeUpdatePeriod(inputs(), settings, 49, 10f, 1f, 2))
        // Cloud avatar (rezzed <= 0) -> 64.
        assertEquals(64, computeUpdatePeriod(inputs(), settings, 20, 10f, 1f, 0))
        // Back rank -> 48 (shouldImpostor(3.0): rank > 36).
        assertEquals(48, computeUpdatePeriod(inputs(), settings, 40, 10f, 1f, 2))
        // Nearby impostor -> 32.
        assertEquals(32, computeUpdatePeriod(inputs(), settings, 20, 10f, 1f, 2))
    }

    // ---- RenderExceptions ----

    @Test
    fun exceptionsRoundTrip() {
        val id = Uuid(11L, 22L)
        val parsed = RenderExceptions.parse(
            RenderExceptions.EMPTY.with(id, VisualMuteSettings.ALWAYS_RENDER).serialize(),
        )
        assertEquals(VisualMuteSettings.ALWAYS_RENDER, parsed.settingFor(id))
        assertEquals(VisualMuteSettings.NORMALLY, parsed.settingFor(Uuid(99L, 99L)))
    }

    @Test
    fun exceptionsParseIsFailOpen() {
        val id = Uuid(11L, 22L)
        val parsed = RenderExceptions.parse(
            "# linkpoint-render-exceptions v1\nbad-uuid 2\n${id} 9\n${id} 1\ngarbage\n",
        )
        assertEquals(VisualMuteSettings.DO_NOT_RENDER, parsed.settingFor(id))
        assertEquals(VisualMuteSettings.NORMALLY, parsed.settingFor(Uuid(99L, 99L)))
        assertEquals(RenderExceptions.EMPTY, RenderExceptions.parse(null))
        assertEquals(RenderExceptions.EMPTY, RenderExceptions.parse(""))
    }

    @Test
    fun exceptionsNormallyClears() {
        val id = Uuid(11L, 22L)
        val with = RenderExceptions.EMPTY.with(id, VisualMuteSettings.ALWAYS_RENDER)
        assertEquals(RenderExceptions.EMPTY, with.with(id, VisualMuteSettings.NORMALLY))
        assertEquals(RenderExceptions.EMPTY, with.without(id))
    }

    // ---- shouldNotifyRegion ----

    @Test
    fun notifyRegionGolden() {
        // Drop to/from zero notifies.
        assertTrue(shouldNotifyRegion(0, 0, 5, 2))
        assertTrue(shouldNotifyRegion(5, 2, 0, 0))
        // A >10% change notifies; a small one does not.
        assertTrue(shouldNotifyRegion(12, 2, 10, 2))
        assertFalse(shouldNotifyRegion(11, 2, 10, 2))
        assertFalse(shouldNotifyRegion(10, 2, 10, 2))
    }
}
