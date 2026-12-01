@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSLocale
import platform.Foundation.NSMutableData
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession

/**
 * TEMPORARY interop probe, round 3 — Appetize CI (2026-12-01).
 * Established so far: the binding exposes only a reduced
 * NSMutableURLRequest (requestWithURL factories and setTimeoutInterval
 * work; no HTTP method/body/header members in any spelling), no
 * NSData.dataWithBytes, no NSLocale class properties, but the
 * NSURLSession delegate form compiles. This round checks NSData
 * constructor forms, NSLocale factories, and basic NSURLRequest reads.
 * DELETE once the Apple HTTP/Locale actuals are rewritten.
 */
public fun probeRequestURL(r: NSURLRequest): NSURL? = r.URL

public fun probeRequestTimeout(r: NSURLRequest): Double = r.timeoutInterval

public fun probeDataTaskWithURL(s: NSURLSession, u: NSURL) {
    s.dataTaskWithURL(u)
}

public fun probeNSDataConstructor(b: ByteArray): NSData =
    b.usePinned { pinned -> NSData(bytes = pinned.addressOf(0), length = b.size.convert()) }

public fun probeNSDataDataWithData(d: NSData): NSData = NSData.dataWithData(d)

public fun probeNSMutableAppendData(d: NSMutableData, chunk: NSData) {
    d.appendData(chunk)
}

public fun probeLocaleFactory(): NSLocale = NSLocale.localeWithLocaleIdentifier("en_US")

public fun probeLocaleIdentifier(l: NSLocale): String = l.localeIdentifier

public fun probeAvailableLocales(): List<*> = NSLocale.availableLocaleIdentifiers()
