@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLocale
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSObject
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask

/**
 * TEMPORARY interop probe — added for the Appetize CI (2026-12-01) to
 * learn which Foundation spellings the Kotlin 2.4.21 binding against
 * the current iOS SDK actually resolves, after the property-style
 * spellings in HttpNSURLSession.kt all failed. Each function uses one
 * candidate spelling; the compiler's per-line errors say which live.
 * DELETE this file once HttpNSURLSession.kt is rewritten.
 */
public fun probeSetHTTPMethod(r: NSMutableURLRequest) {
    r.setHTTPMethod("GET")
}

public fun probeSetTimeoutInterval(r: NSMutableURLRequest) {
    r.setTimeoutInterval(5.0)
}

public fun probeSetHTTPShouldHandleCookies(r: NSMutableURLRequest) {
    r.setHTTPShouldHandleCookies(false)
}

public fun probeSetHTTPBody(r: NSMutableURLRequest) {
    r.setHTTPBody(NSData())
}

public fun probeAddValue(r: NSMutableURLRequest) {
    r.addValue("v", forHTTPHeaderField = "X-Test")
}

public fun probeDataTaskWithHandler(s: NSURLSession, r: NSURLRequest) {
    s.dataTaskWithRequest(r, completionHandler = { _: NSData?, _: NSURLResponse?, _: NSError? -> })
}

public fun probeDataWithBytes(b: ByteArray): NSData =
    b.usePinned { pinned -> NSData.dataWithBytes(pinned.addressOf(0), b.size.convert()) }

public fun probePreferredLanguages(): List<*> = NSLocale.preferredLanguages()

public fun probeSessionWithDelegate(c: NSURLSessionConfiguration): NSURLSession =
    NSURLSession.sessionWithConfiguration(c, null, null)

public class ProbeSessionDelegate : NSObject(), NSURLSessionDataDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        completionHandler(NSURLSessionResponseAllow)
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
    }
}
