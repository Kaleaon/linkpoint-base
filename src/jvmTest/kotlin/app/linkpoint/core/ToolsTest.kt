package app.linkpoint.core

import app.linkpoint.core.tools.*
import org.junit.Assert.*
import org.junit.Test

/**
 * What is left of ToolsTest on the JVM: the MapTiles test, whose file
 * is still jvmMain. The Ics + Contacts tests moved to commonTest
 * (ToolsCommonTest) with their files in seam #7
 * (docs/DATETIME-SEAM-DESIGN.md §5 step 1).
 */
class ToolsTest {
    @Test fun mapTilesAreCentredAndClipped() {
        val t = MapTiles.around(1, 1, 1)
        assertEquals(9, t.size); assertTrue(t.single { it.center }.let { it.x == 1 && it.y == 1 })
        assertEquals(4, MapTiles.around(0, 0, 1).size)
        assertEquals("Moderate", MapTiles.ratingName(21)); assertEquals("Unknown", MapTiles.ratingName(null))
    }
}
