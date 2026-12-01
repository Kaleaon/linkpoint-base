@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CFNetwork.CFHTTPMessageCreateRequest
import platform.CFNetwork.CFHTTPMessageSetBody
import platform.CFNetwork.CFHTTPMessageSetHeaderFieldValue
import platform.CFNetwork.CFReadStreamCreateForHTTPRequest
import platform.CoreFoundation.CFLocaleCopyCurrent
import platform.CoreFoundation.CFLocaleGetIdentifier
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFURLCreateWithString
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFStringEncodingUTF8

/**
 * TEMPORARY interop probe, round 3 (CF side) — Appetize CI
 * (2026-12-01). If the CFNetwork/CoreFoundation C bindings generate
 * completely (C interop, unlike the reduced ObjC Foundation binding
 * seen in rounds 1–2), the Apple HTTP actual can be built on
 * CFHTTPMessage + CFReadStream, and the locale actual on CFLocale.
 * DELETE once the Apple actuals are rewritten.
 */
public fun probeCfLocale(): Any? {
    val locale = CFLocaleCopyCurrent()
    return CFLocaleGetIdentifier(locale)
}

public fun probeCfHttp(url: String, method: String): Any? {
    val cfUrl = CFURLCreateWithString(kCFAllocatorDefault, url, null) ?: return null
    val cfMethod = CFStringCreateWithCString(kCFAllocatorDefault, method, kCFStringEncodingUTF8)
    val request = CFHTTPMessageCreateRequest(kCFAllocatorDefault, cfMethod, cfUrl, null) ?: return null
    val cfName = CFStringCreateWithCString(kCFAllocatorDefault, "X-Test", kCFStringEncodingUTF8)
    val cfValue = CFStringCreateWithCString(kCFAllocatorDefault, "v", kCFStringEncodingUTF8)
    CFHTTPMessageSetHeaderFieldValue(request, cfName, cfValue)
    CFHTTPMessageSetBody(request, null)
    val stream = CFReadStreamCreateForHTTPRequest(kCFAllocatorDefault, request)
    CFRelease(cfUrl)
    CFRelease(request)
    return stream
}
