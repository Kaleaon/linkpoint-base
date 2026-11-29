package app.linkpoint.core.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Loader-level vectors for the bundled-resource seam
 * (docs/RESOURCE-LOADER-DESIGN.md §6): V1's portable half — the
 * bundled bytes themselves, pinned by length and head — and V2
 * (a missing path is null, never an exception). The strict JVM
 * byte-parity half of V1 lives in jvmTest (`BundledResourceJvmTest`),
 * where the classpath read it replaces is available. On native
 * targets these same tests prove the platform actual resolves; on
 * JVM they pin the bundled content itself.
 */
class BundledResourceTest {

    @Test fun bundledPresetBytesArePinned() {
        val bytes = readBundledResource("windlight/A-12AM.xml")
        assertNotNull(bytes)
        assertEquals(3983, bytes.size)
        assertEquals("<llsd>", bytes.decodeToString().substring(0, 6))
    }

    @Test fun everyBundledPresetResolves() {
        val lengths = mapOf(
            "A-12AM" to 3983, "A-3AM" to 4091, "A-6AM" to 4104, "A-9AM" to 4105,
            "A-12PM" to 4057, "A-3PM" to 4088, "A-6PM" to 3984, "A-9PM" to 4090,
        )
        for ((name, length) in lengths) {
            val bytes = readBundledResource("windlight/$name.xml")
            assertNotNull(bytes, "missing bundled preset $name")
            assertEquals(length, bytes.size, "preset $name length")
        }
    }

    @Test fun missingPathIsNullNotAnException() {
        assertNull(readBundledResource("windlight/NOPE.xml"))
        assertNull(readBundledResource("nope/nothing.bin"))
    }
}
