@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setHTTPShouldHandleCookies
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Apple actual for [createHttp] (WORK-QUEUE item 3,
 * docs/HTTP-SEAM-DESIGN.md step 5): [Http] over a shared ephemeral
 * `NSURLSession` with a streaming [NSURLSessionDataDelegateProtocol],
 * bound through Kotlin/Native's bundled `platform.Foundation`.
 *
 * The Objective-C category members on `NSMutableURLRequest` and `NSData`
 * (`setHTTPMethod`, `setHTTPBody`, `setHTTPShouldHandleCookies`,
 * `setValue(..., forHTTPHeaderField = ...)`, `dataWithBytes`) are
 * explicitly imported as top-level `platform.Foundation` extension
 * functions for Kotlin 2.4.21 compatibility across all four Apple
 * targets (`iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64`).
 *
 * Contract preserved against [Http]:
 * - Only `http://` and `https://` URLs (validated by [BaseHttp]);
 *   `http://` capability URLs are passed through verbatim.
 * - Redirects are disabled on `NSURLSession` in
 *   `willPerformHTTPRedirection` and followed manually up to 20 hops
 *   via [HttpValidation.resolveSafeRedirectUrl], forbidding
 *   HTTPS->HTTP downgrades and non-HTTP schemes.
 * - Status codes >= 400 are returned as [HttpResponse] values with
 *   their error bodies intact.
 * - Stateless across calls: ephemeral configuration with
 *   `HTTPShouldSetCookies = false`, `HTTPCookieStorage = null`,
 *   `URLCache = null`, and `HTTPShouldHandleCookies = false` per
 *   request.
 * - HTTP/1.1 persistent connections are pooled by the shared
 *   `NSURLSession`.
 * - Per-request `timeoutMs` is applied as `timeoutInterval` on each
 *   `NSMutableURLRequest`, and `maxResponseBytes` is enforced both
 *   early on `Content-Length` in `didReceiveResponse` and while
 *   streaming chunks into [HttpResponseBuffer] in `didReceiveData`,
 *   cancelling the task immediately on violation or coroutine
 *   cancellation.
 */
class CFNetworkHttp : BaseHttp() {
    override suspend fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse {
        var current =
            RequestSpec(
                url = url,
                method = method,
                body = body,
                contentType = contentType,
                headers = headers,
            )
        for (redirects in 0..MAX_REDIRECTS) {
            val (response, location) = executeSingleRequest(current, timeoutMs, maxResponseBytes)
            if (!HttpValidation.isRedirectStatus(response.status) || location.isNullOrBlank()) {
                return response
            }
            val nextUrl =
                HttpValidation.resolveSafeRedirectUrl(current.url, location)
                    ?: return response
            if (redirects == MAX_REDIRECTS) {
                break
            }
            current = current.forRedirect(nextUrl, response.status)
        }
        throw HttpException("Too many redirects (exceeded $MAX_REDIRECTS)")
    }

    private suspend fun executeSingleRequest(
        spec: RequestSpec,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): Pair<HttpResponse, String?> {
        val request = buildUrlRequest(spec, timeoutMs)
        return suspendCancellableCoroutine { cont ->
            val task = SharedUrlSession.session.dataTaskWithRequest(request)
            val taskId = task.taskIdentifier
            val state =
                TaskState(
                    method = spec.method,
                    maxResponseBytes = maxResponseBytes,
                    buffer = HttpResponseBuffer(maxResponseBytes, READ_CHUNK),
                    continuation = cont,
                )
            SharedUrlSession.delegate.register(taskId, state)
            cont.invokeOnCancellation {
                task.cancel()
            }
            task.resume()
        }
    }

    private fun buildUrlRequest(
        spec: RequestSpec,
        timeoutMs: Int,
    ): NSMutableURLRequest {
        val nsUrl =
            NSURL.URLWithString(spec.url)
                ?: throw HttpException("Malformed URL: ${spec.url}")
        val timeoutSeconds = timeoutMs.coerceAtLeast(1) / MILLIS_PER_SECOND
        val request =
            NSMutableURLRequest.requestWithURL(
                nsUrl,
                cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
                timeoutInterval = timeoutSeconds,
            )
        request.setHTTPMethod(spec.method)
        request.setHTTPShouldHandleCookies(false)
        for ((name, value) in spec.headers) {
            request.setValue(value, forHTTPHeaderField = name)
        }
        val requestBody = spec.body
        if (requestBody != null) {
            request.setValue(spec.contentType ?: DEFAULT_CONTENT_TYPE, forHTTPHeaderField = HEADER_CONTENT_TYPE)
            request.setHTTPBody(requestBody.toNSData())
        }
        return request
    }

    private data class RequestSpec(
        val url: String,
        val method: String,
        val body: ByteArray?,
        val contentType: String?,
        val headers: Map<String, String>,
    ) {
        fun forRedirect(
            nextUrl: String,
            status: Int,
        ): RequestSpec {
            val shouldSwitchToGet =
                status == HTTP_SEE_OTHER ||
                    (isMovedRedirect(status) && method == METHOD_POST)
            return if (shouldSwitchToGet) {
                copy(
                    url = nextUrl,
                    method = if (method == METHOD_HEAD) METHOD_HEAD else METHOD_GET,
                    body = null,
                    contentType = null,
                    headers = headers.filterKeys { !it.equals(HEADER_CONTENT_TYPE, ignoreCase = true) },
                )
            } else {
                copy(url = nextUrl)
            }
        }
    }

    private class TaskState(
        val method: String,
        val maxResponseBytes: Int,
        val buffer: HttpResponseBuffer,
        val continuation: CancellableContinuation<Pair<HttpResponse, String?>>,
    ) {
        var httpResponse: NSHTTPURLResponse? = null
        var limitExceededError: HttpException? = null
    }

    /**
     * Streaming delegate shared by [SharedUrlSession]. Holds no reference back
     * to `NSURLSession` to avoid retain cycles, and removes every [TaskState]
     * entry in `didCompleteWithError`.
     */
    private class SessionDataDelegate :
        NSObject(),
        NSURLSessionDataDelegateProtocol {
        private val lock = SynchronizedObject()
        private val tasks = HashMap<ULong, TaskState>()

        fun register(
            taskId: ULong,
            state: TaskState,
        ) {
            synchronized(lock) {
                tasks[taskId] = state
            }
        }

        private fun lookup(taskId: ULong): TaskState? =
            synchronized(lock) {
                tasks[taskId]
            }

        private fun remove(taskId: ULong): TaskState? =
            synchronized(lock) {
                tasks.remove(taskId)
            }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            lookup(task.taskIdentifier)?.httpResponse = willPerformHTTPRedirection
            completionHandler(null)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            val state = lookup(dataTask.taskIdentifier)
            val httpResponse = didReceiveResponse as? NSHTTPURLResponse
            if (state == null) {
                completionHandler(NSURLSessionResponseCancel)
                return
            }
            state.httpResponse = httpResponse
            val contentLength = resolveContentLength(httpResponse, didReceiveResponse)
            val exceedsLimit =
                state.method != METHOD_HEAD &&
                    contentLength != null &&
                    !state.buffer.applyContentLength(contentLength)
            if (exceedsLimit) {
                val status = httpResponse?.statusCode?.toInt()?.takeIf { it > 0 }
                state.limitExceededError =
                    HttpException("HTTP response exceeded limit of ${state.maxResponseBytes} bytes", status)
                completionHandler(NSURLSessionResponseCancel)
            } else {
                completionHandler(NSURLSessionResponseAllow)
            }
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveData: NSData,
        ) {
            val state = lookup(dataTask.taskIdentifier) ?: return
            val chunkLength = didReceiveData.length
            if (state.limitExceededError == null && chunkLength > 0UL) {
                val limit = state.maxResponseBytes.toULong()
                if (chunkLength > limit || state.buffer.size.toULong() + chunkLength > limit) {
                    val status = state.httpResponse?.statusCode?.toInt()?.takeIf { it > 0 }
                    state.limitExceededError =
                        HttpException("HTTP response exceeded limit of ${state.maxResponseBytes} bytes", status)
                    dataTask.cancel()
                } else {
                    appendData(state, didReceiveData, chunkLength.toInt(), dataTask)
                }
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            didCompleteWithError: NSError?,
        ) {
            val state = remove(task.taskIdentifier) ?: return
            if (!state.continuation.isActive) return
            val limitError = state.limitExceededError
            when {
                limitError != null -> state.continuation.resumeWithException(limitError)
                didCompleteWithError != null -> {
                    val message =
                        didCompleteWithError.localizedDescription.takeIf { it.isNotBlank() }
                            ?: "HTTP request failed"
                    state.continuation.resumeWithException(HttpException(message))
                }
                else -> {
                    val httpResponse = state.httpResponse ?: (task.response as? NSHTTPURLResponse)
                    val status = httpResponse?.statusCode?.toInt() ?: 0
                    val location = httpResponse?.let { extractHeader(it, HEADER_LOCATION) }
                    state.continuation.resume(HttpResponse(status, state.buffer.toByteArray()) to location)
                }
            }
        }

        private fun appendData(
            state: TaskState,
            data: NSData,
            chunkLen: Int,
            dataTask: NSURLSessionDataTask,
        ) {
            val src = data.bytes?.reinterpret<ByteVar>() ?: return
            var copied = 0
            while (copied < chunkLen) {
                val available = state.buffer.ensureWritableSpace()
                if (available <= 0) {
                    val status = state.httpResponse?.statusCode?.toInt()?.takeIf { it > 0 }
                    state.limitExceededError =
                        HttpException("HTTP response exceeded limit of ${state.maxResponseBytes} bytes", status)
                    dataTask.cancel()
                    return
                }
                val toCopy = minOf(available, chunkLen - copied)
                val destOffset = state.buffer.size
                state.buffer.backingArray.usePinned { pinned ->
                    memcpy(pinned.addressOf(destOffset), src + copied, toCopy.convert())
                }
                state.buffer.commitWritten(toCopy)
                copied += toCopy
            }
        }
    }

    private object SharedUrlSession {
        val delegate = SessionDataDelegate()
        val session: NSURLSession = createSession(delegate)

        private fun createSession(delegate: SessionDataDelegate): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.HTTPShouldSetCookies = false
            config.HTTPCookieStorage = null
            config.URLCache = null
            config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            val delegateQueue =
                NSOperationQueue().apply {
                    maxConcurrentOperationCount = 1L
                }
            return NSURLSession.sessionWithConfiguration(config, delegate, delegateQueue)
        }
    }

    private companion object {
        const val READ_CHUNK = 16 * 1024
        const val MAX_REDIRECTS = 20
        const val MILLIS_PER_SECOND = 1000.0
        const val HTTP_MOVED_PERMANENTLY = 301
        const val HTTP_FOUND = 302
        const val HTTP_SEE_OTHER = 303
        const val METHOD_GET = "GET"
        const val METHOD_HEAD = "HEAD"
        const val METHOD_POST = "POST"
        const val HEADER_CONTENT_LENGTH = "Content-Length"
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val HEADER_LOCATION = "Location"
        const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

        fun isMovedRedirect(status: Int): Boolean =
            status == HTTP_MOVED_PERMANENTLY || status == HTTP_FOUND

        fun resolveContentLength(
            httpResponse: NSHTTPURLResponse?,
            rawResponse: NSURLResponse,
        ): Long? {
            val headerLength =
                httpResponse?.let {
                    HttpResponseBuffer.parseContentLength(extractHeader(it, HEADER_CONTENT_LENGTH))
                }
            return headerLength ?: rawResponse.expectedContentLength.takeIf { it >= 0L }
        }

        fun extractHeader(
            response: NSHTTPURLResponse,
            name: String,
        ): String? {
            for ((key, value) in response.allHeaderFields) {
                val keyName = key as? String ?: continue
                if (keyName.equals(name, ignoreCase = true)) {
                    return (value as? String) ?: value?.toString()
                }
            }
            return null
        }
    }
}

/** Copies a [ByteArray] into an [NSData] (empty array produces an empty [NSData]). */
private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.convert())
    }
}

/** The appleMain actual: the system NSURLSession stack via [CFNetworkHttp]. */
actual fun createHttp(): Http = CFNetworkHttp()
