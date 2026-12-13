@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlin.test.Test
import kotlin.test.assertEquals

class UdpSocketNativeTest {

    private fun formatGroups(vararg groups: Int): String {
        require(groups.size == 8) { "IPv6 address must have 8 groups" }
        return memScoped {
            val bytes = allocArray<UByteVar>(16)
            for (i in 0 until 8) {
                val g = groups[i]
                bytes[2 * i] = ((g ushr 8) and 0xFF).toUByte()
                bytes[2 * i + 1] = (g and 0xFF).toUByte()
            }
            formatIpv6(bytes)
        }
    }

    @Test
    fun formatsAllZeroAddress() {
        assertEquals("::", formatGroups(0, 0, 0, 0, 0, 0, 0, 0))
    }

    @Test
    fun formatsLoopback() {
        assertEquals("::1", formatGroups(0, 0, 0, 0, 0, 0, 0, 1))
    }

    @Test
    fun formatsLeadingZeroRun() {
        assertEquals("::ffff:c000:280", formatGroups(0, 0, 0, 0, 0, 0xffff, 0xc000, 0x0280))
    }

    @Test
    fun formatsTrailingZeroRun() {
        assertEquals("fe80::", formatGroups(0xfe80, 0, 0, 0, 0, 0, 0, 0))
    }

    @Test
    fun doesNotCompressSingleZeroGroup() {
        assertEquals(
            "2001:db8:0:1:1:1:1:1",
            formatGroups(0x2001, 0x0db8, 0, 1, 1, 1, 1, 1),
        )
        assertEquals(
            "0:1:2:3:4:5:6:7",
            formatGroups(0, 1, 2, 3, 4, 5, 6, 7),
        )
        assertEquals(
            "1:2:3:4:5:6:7:0",
            formatGroups(1, 2, 3, 4, 5, 6, 7, 0),
        )
    }

    @Test
    fun compressesLongestZeroRun() {
        assertEquals(
            "2001:0:0:1::1",
            formatGroups(0x2001, 0, 0, 1, 0, 0, 0, 1),
        )
        assertEquals(
            "2001::1:0:0:1",
            formatGroups(0x2001, 0, 0, 0, 1, 0, 0, 1),
        )
    }

    @Test
    fun breaksZeroRunTiesLeftmost() {
        assertEquals(
            "2001:db8::1:0:0:1",
            formatGroups(0x2001, 0x0db8, 0, 0, 1, 0, 0, 1),
        )
    }

    @Test
    fun formatsFullEightGroupAddress() {
        assertEquals(
            "2001:db8:85a3:a:b0:8a2e:370:7334",
            formatGroups(0x2001, 0x0db8, 0x85a3, 0x000a, 0x00b0, 0x8a2e, 0x0370, 0x7334),
        )
    }
}
