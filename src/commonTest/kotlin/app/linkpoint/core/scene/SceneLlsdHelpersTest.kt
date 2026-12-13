package app.linkpoint.core.scene

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SceneLlsdHelpersTest {

    @Test
    fun llsdDoubleAcceptsNumericTypes() {
        assertEquals(42.0, llsdDouble(42))
        assertEquals(-3.5, llsdDouble(-3.5f))
        assertEquals(1.25, llsdDouble(1.25))
        assertEquals(100L.toDouble(), llsdDouble(100L))
    }

    @Test
    fun llsdDoubleRejectsNonNumericValues() {
        assertNull(llsdDouble(null))
        assertNull(llsdDouble("1.5"))
        assertNull(llsdDouble("0"))
        assertNull(llsdDouble("not-a-number"))
        assertNull(llsdDouble(true))
        assertNull(llsdDouble(emptyList<Any?>()))
    }

    @Test
    fun llsdVec3ParsesExactThreeElementNumericLists() {
        assertEquals(Vec3(1f, 2f, 3f), llsdVec3(listOf(1, 2, 3)))
        assertEquals(Vec3(1.5f, -2.5f, 3.25f), llsdVec3(listOf(1.5f, -2.5f, 3.25f)))
        assertEquals(Vec3(0.5f, -1.25f, 4.0f), llsdVec3(listOf(0.5, -1.25, 4.0)))
        assertEquals(Vec3(1f, 2.5f, 3.75f), llsdVec3(listOf(1, 2.5f, 3.75)))
    }

    @Test
    fun llsdVec3RejectsWrongLengths() {
        assertNull(llsdVec3(emptyList<Any?>()))
        assertNull(llsdVec3(listOf(1.0, 2.0)))
        assertNull(llsdVec3(listOf(1.0, 2.0, 3.0, 4.0)))
    }

    @Test
    fun llsdVec3RejectsNonNumericOrNullElements() {
        assertNull(llsdVec3(listOf("1.0", 2.0, 3.0)))
        assertNull(llsdVec3(listOf(1.0, "2.0", 3.0)))
        assertNull(llsdVec3(listOf(1.0, 2.0, true)))
        assertNull(llsdVec3(listOf(null, 2.0, 3.0)))
        assertNull(llsdVec3(listOf(1.0, null, 3.0)))
        assertNull(llsdVec3(listOf(1.0, 2.0, null)))
    }

    @Test
    fun llsdQuatParsesExactFourElementNumericListsWithoutNormalizing() {
        assertEquals(Quat(1f, 2f, 3f, 4f), llsdQuat(listOf(1, 2, 3, 4)))
        assertEquals(Quat(0.5f, -0.5f, 0.25f, 1.5f), llsdQuat(listOf(0.5f, -0.5f, 0.25f, 1.5f)))
        assertEquals(Quat(0f, 0f, 0f, 1f), llsdQuat(listOf(0.0, 0.0, 0.0, 1.0)))
        assertEquals(Quat(1f, 2.5f, 3.75f, 4f), llsdQuat(listOf(1, 2.5f, 3.75, 4L)))
        // Verify quaternions are not normalized on load.
        assertEquals(Quat(2f, 0f, 0f, 0f), llsdQuat(listOf(2.0, 0.0, 0.0, 0.0)))
    }

    @Test
    fun llsdQuatRejectsWrongLengths() {
        assertNull(llsdQuat(emptyList<Any?>()))
        assertNull(llsdQuat(listOf(0.0, 0.0, 0.0)))
        assertNull(llsdQuat(listOf(0.0, 0.0, 0.0, 1.0, 2.0)))
    }

    @Test
    fun llsdQuatRejectsNonNumericOrNullElements() {
        assertNull(llsdQuat(listOf("0.0", 0.0, 0.0, 1.0)))
        assertNull(llsdQuat(listOf(0.0, false, 0.0, 1.0)))
        assertNull(llsdQuat(listOf(0.0, 0.0, "0.0", 1.0)))
        assertNull(llsdQuat(listOf(0.0, 0.0, 0.0, "1.0")))
        assertNull(llsdQuat(listOf(null, 0.0, 0.0, 1.0)))
        assertNull(llsdQuat(listOf(0.0, null, 0.0, 1.0)))
        assertNull(llsdQuat(listOf(0.0, 0.0, null, 1.0)))
        assertNull(llsdQuat(listOf(0.0, 0.0, 0.0, null)))
    }
}
