@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get

/** Format 16 address bytes as compressed IPv6 (longest zero run → "::"). */
internal fun formatIpv6(b: CPointer<UByteVar>): String {
    val groups = IntArray(8) { i -> (b[2 * i].toInt() shl 8) or b[2 * i + 1].toInt() }
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLen) {
                bestStart = i
                bestLen = j - i
            }
            i = j
        } else {
            i++
        }
    }
    if (bestLen < 2) bestStart = -1
    val sb = StringBuilder()
    var k = 0
    while (k < 8) {
        if (k == bestStart) {
            sb.append("::")
            k += bestLen
            if (k >= 8) break
            continue
        }
        if (sb.isNotEmpty() && !sb.endsWith(":")) sb.append(":")
        sb.append(groups[k].toString(16))
        k++
    }
    return sb.toString()
}
