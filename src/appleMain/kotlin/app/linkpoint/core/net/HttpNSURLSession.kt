@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Apple actual for [createHttp] (WORK-QUEUE item 3,
 * docs/HTTP-SEAM-DESIGN.md step 5): [Http] over the system
 * `NSURLSession`, bound through Kotlin/Native's bundled
 * `platform.Foundation` — no bundling, no third-party dependency,
 * per the design's no-Ktor decision.
 *
 * The seam contract (see commonMain's Http.kt) is preserved point
 * for point against the JVM reference (`UrlConnectionHttp`):
 * - Only http/https URLs, rejected before sending, same message.
 * - `timeoutMs` is the per-request timeout (the request's
 *   `timeoutInterval` and the configuration's
 *   `timeoutIntervalForRequest`, both `timeoutMs / 1000` seconds)
 *   — NSURLSession's request timeout is the per-read idle budget,
 *   the same shape as the JVM's read timeout, so the event queue's
 *   100 s poll rides its own per-request value. The resource
 *   timeout is deliberately left at the platform default: the JVM
 *   actual has no total-transfer cap, and the design requires the
 *   resource budget to stay longer than the 100 s event-queue
 *   poll — the default (7 days) satisfies both.
 * - Redirects are followed (NSURLSession's default) — caps/asset
 *   URLs redirect to CDNs.
 * - A status >= 400 is a value, never a throw: the body (the
 *   error body) is returned with the status, and callers decide
 *   what it means (the event queue's 499/502/504 handling rides
 *   through unchanged).
 * - POST sends the body with the given Content-Type (set after
 *   the caller headers, so the parameter wins over a caller
 *   header of the same name, as the JVM's setRequestProperty
 *   ordering does), defaulting to application/octet-stream.
 * - Transport failures throw [HttpException] with the NSError's
 *   localized description — the native spelling of the JVM
 *   actual's IOException throws; no message the tests assert on
 *   originates in a client.
 *
 * Statelessness: one ephemeral session per request
 * (`ephemeralSessionConfiguration` — no persistent cookie store,
 * no cache, no credential persistence), finished and invalidated
 * when the task completes; `HTTPShouldHandleCookies` is false on
 * every request, so the client never accepts or sends a cookie —
 * the JVM client has no cookie handling either. No background
 * sessions — foreground data tasks only, per the design.
 *
 * Threading (the design leaves the choice to this chunk): the
 * transfer is a semaphore-free suspend bridge —
 * `suspendCancellableCoroutine` resumed from the data task's
 * completion handler, with cancellation cancelling the task.
 * The outer `withContext(Dispatchers.IO)` keeps the shape of
 * the JVM actual (on Native, `Dispatchers.IO` is a public
 * extension property — the member is internal — hence the
 * `kotlinx.coroutines.IO` import).
 *
 * Verification: UNVERIFIED-ON-APPLE — no Apple toolchain exists
 * on this Linux VM, so this file has never been compiled; it
 * sits in appleMain, which nothing here compiles, so it cannot
 * break the verified targets. First Apple compile (the design's
 * step-5 verification, against the local OpenSim instance) is
 * owed on a real macOS machine. See the step-5 landing note in
 * docs/HTTP-SEAM-DESIGN.md.
 */
class NSURLSessionHttp : Http {
    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "GET", null, null, headers, timeoutMs)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs)

    override suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, method.uppercase(), body, contentType, headers, timeoutMs)

    private suspend fun exchange(
        url: String, method: String, body: ByteArray?, contentType: String?,
        headers: Map<String, String>, timeoutMs: Int,
    ): HttpResponse = withContext(Dispatchers.IO) {
        val lower = url.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Only http(s) URLs are supported"
        }
        val nsUrl = NSURL.URLWithString(url)
            ?: throw HttpException("Malformed URL: $url")
        val timeoutSeconds = timeoutMs / 1000.0
        suspendCancellableCoroutine { cont ->
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration()
            config.timeoutIntervalForRequest = timeoutSeconds
            val session = NSURLSession.sessionWithConfiguration(config)
            val request = NSMutableURLRequest.requestWithURL(nsUrl)
            request.HTTPMethod = method
            request.timeoutInterval = timeoutSeconds
            request.HTTPShouldHandleCookies = false
            for ((name, value) in headers) {
                request.setValue(value, forHTTPHeaderField = name)
            }
            if (body != null) {
                request.setValue(contentType ?: "application/octet-stream", forHTTPHeaderField = "Content-Type")
                request.HTTPBody = body.toNSData()
            }
            val task = session.dataTaskWithRequest(request) { data: NSData?, response: NSURLResponse?, error: NSError? ->
                session.finishTasksAndInvalidate()
                if (error != null) {
                    cont.resumeWithException(HttpException(error.localizedDescription))
                } else {
                    val status = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 0
                    cont.resume(HttpResponse(status, data?.toByteArray() ?: ByteArray(0)))
                }
            }
            cont.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }
}

/** The appleMain actual: the system NSURLSession via [NSURLSessionHttp]. */
actual fun createHttp(): Http = NSURLSessionHttp()

/** Copies an NSData's bytes out (a null or empty data is an empty array). */
private fun NSData.toByteArray(): ByteArray {
    val len = length.toInt()
    if (len == 0) return ByteArray(0)
    return ByteArray(len).also { out ->
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), bytes, length)
        }
    }
}

/** Copies a ByteArray into an NSData (empty is an empty NSData). */
private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.convert())
    }
}
