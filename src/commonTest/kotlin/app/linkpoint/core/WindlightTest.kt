package app.linkpoint.core

import app.linkpoint.core.env.Env
import app.linkpoint.core.env.RegionEnvironment
import app.linkpoint.core.env.Windlight
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `windlightFallbackFollowsLumiyaRules` half of the old jvmTest
 * EnvTest, moved to commonTest by the bundled-resource seam
 * (docs/RESOURCE-LOADER-DESIGN.md D8) when Windlight moved to
 * commonMain: the assertions are the JVM originals verbatim (JUnit →
 * kotlin.test forms) and they exercise the real loader on every
 * target — on JVM they prove classpath parity, on native they prove
 * the platform actual resolves. These are the design's §6 vectors
 * V3–V6; V8 (lazy, once) is the repeat-call check at the end.
 * The env_ref.json-driven tests stay in jvmTest EnvTest.
 */
class WindlightTest {

    @Test fun windlightFallbackFollowsLumiyaRules() {
        val noon = Windlight.at(0.5)
        // Ambient: the 12PM preset's 1.05 / 3, gamma 1/2.2, x1.25.
        assertEquals((1.05 / 3).pow(1 / 2.2) * 1.25, noon.ambient[0], 1e-4)
        // Between presets the values interpolate; at midnight and 3 AM the sun is below the horizon.
        val (_, midnightSun) = Windlight.sky(0.0)
        assertTrue(midnightSun[2] < 0, "midnight sun should be down")
        val (daySky, noonSun) = Windlight.sky(0.5)
        assertTrue(noonSun[2] > 0.5, "noon sun should be up")
        val st = Env.skyState(daySky, noonSun, doubleArrayOf(-noonSun[0], -noonSun[1], -noonSun[2]))
        assertTrue(st.sunUp && !st.moonUp)
        // Periodic: the hour wraps.
        assertEquals(Windlight.at(0.25).ambient[1], Windlight.at(1.25).ambient[1], 1e-9)
        assertEquals(0.25, Windlight.estimatedSunHour(3600_000L), 1e-9)
        // The sky is blue overhead by day and darker at night.
        val dayBlue = Env.atmosphereColor(daySky, st, doubleArrayOf(0.0, 0.0, 1.0))
        assertTrue(dayBlue[2] > dayBlue[0])
        val (nightSky, nightSun) = Windlight.sky(0.0)
        val ns = Env.skyState(nightSky, nightSun, doubleArrayOf(-nightSun[0], -nightSun[1], -nightSun[2]))
        val night = Env.atmosphereColor(nightSky, ns, doubleArrayOf(0.0, 0.0, 1.0))
        assertTrue(night.sum() < dayBlue.sum(), "night sky ${night.toList()} should be darker than day ${dayBlue.toList()}")
        // V8: repeated calls return equal values (the presets parse once, behind the lazy).
        assertTrue(Windlight.at(0.5).ambient.contentEquals(Windlight.at(0.5).ambient))
    }

    @Test fun regionEnvironmentFallbackSamplesTheBundledPresets() {
        // 7,200 s into the 14,400 s estimated day is noon (hour 0.5).
        val sample = RegionEnvironment.FALLBACK.sample(7200.0)
        assertTrue(sample.estimated)
        assertTrue(sample.state.sunUp)
    }
}
