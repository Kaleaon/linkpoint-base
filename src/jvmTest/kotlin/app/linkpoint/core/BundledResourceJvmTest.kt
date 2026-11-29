package app.linkpoint.core

import app.linkpoint.core.env.Windlight
import app.linkpoint.core.io.readBundledResource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM parity for the bundled-resource seam (docs/RESOURCE-LOADER-DESIGN.md
 * §6 V1 + V7): the common loader must return exactly what the classpath
 * read `Windlight` used to make returns, byte for byte, and the two
 * decode spellings must agree (the presets are pure ASCII, so V7 is a
 * guard against a future non-ASCII preset silently changing the decode).
 */
class BundledResourceJvmTest {
    private val names = listOf("A-12AM", "A-3AM", "A-6AM", "A-9AM", "A-12PM", "A-3PM", "A-6PM", "A-9PM")

    @Test fun loaderMatchesTheClasspathReadByteForByte() {
        for (name in names) {
            val viaLoader = readBundledResource("windlight/$name.xml")
            val viaClasspath = Windlight::class.java.getResourceAsStream("/windlight/$name.xml")!!.readBytes()
            assertNotNull("loader returned null for $name", viaLoader)
            assertArrayEquals("preset $name bytes differ", viaClasspath, viaLoader)
        }
    }

    @Test fun decodeSpellingsAgree() {
        val bytes = readBundledResource("windlight/A-12AM.xml")!!
        assertEquals(String(bytes, Charsets.UTF_8), bytes.decodeToString())
    }

    @Test fun missingPathIsNull() {
        assertNull(readBundledResource("windlight/NOPE.xml"))
    }
}
