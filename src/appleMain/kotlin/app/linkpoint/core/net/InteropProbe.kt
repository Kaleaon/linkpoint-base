@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLocale
import platform.Foundation.NSMutableData
import platform.Foundation.NSMutableDictionary
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.darwin.NSObject

/**
 * TEMPORARY interop probe, round 2 — Appetize CI (2026-12-01).
 * Round 1 results: setTimeoutInterval, sessionWithConfiguration
 * (1-arg and 3-arg delegate form) and the NSURLSessionDataDelegate
 * override signatures resolve; the NSMutableURLRequest HTTP members
 * (property and setXxx forms), NSData.dataWithBytes,
 * NSLocale.preferredLanguages and the data-task completion handler
 * do not. This round probes constructor/KVC/NSMutableData/NSLocale
 * alternatives. DELETE once HttpNSURLSession.kt is rewritten.
 */
public fun probeInitWithCachePolicy(u: NSURL): NSMutableURLRequest =
    NSMutableURLRequest(
        URL = u,
        cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
        timeoutInterval = 5.0,
    )

public fun probeFactory3Arg(u: NSURL): NSMutableURLRequest =
    NSMutableURLRequest.requestWithURL(
        u,
        cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
        timeoutInterval = 5.0,
    )

public fun probeReadMethod(r: NSURLRequest): String? = r.HTTPMethod

public fun probeSetAllHeaderFields(r: NSMutableURLRequest) {
    r.setAllHTTPHeaderFields(null)
}

public fun probeSetValueForKey(r: NSMutableURLRequest) {
    r.setValue("POST", forKey = "HTTPMethod")
}

public fun probeSetValueHeader(r: NSMutableURLRequest) {
    r.setValue("v", forHTTPHeaderField = "X-Test")
}

public fun probeMutableDictionary(d: NSMutableDictionary) {
    d.setObject("v", forKey = "k")
}

public fun probeMutableDataAppend(b: ByteArray): NSData {
    val d = NSMutableData()
    b.usePinned { pinned -> d.appendBytes(pinned.addressOf(0), b.size.convert()) }
    return d
}

public fun probeCurrentLocaleLanguage(): String? = NSLocale.currentLocale.languageCode

public fun probeCurrentLocaleIdentifier(): String = NSLocale.currentLocale.localeIdentifier

public fun probeSharedSession(): NSURLSession = NSURLSession.sharedSession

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
