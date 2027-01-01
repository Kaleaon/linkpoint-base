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
 * `NSURLSession` with a streaming [NSURLSessionDataDelegateProtocol].
 *
 * The seam contract (see commonMain's `Http.kt`):
 * - Only `http://`/`https://` URLs, validated by [BaseHttp] before sending;
 *   `http://` capability URLs are preserved verbatim.
 * - Shared ephemeral [NSURLSession] with cookies and disk caching disabled
 *   (`HTTPShouldSetCookies = false`, `HTTPCookieStorage = null`,
 *   `URLCache = null`, `requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData`)
 *   so requests stay stateless while reusing persistent HTTP/1.1 TCP
 *   connections internally.
 * - Automatic redirects are disabled in `willPerformHTTPRedirection`; redirects
 *   are followed manually up to [MAX_REDIRECTS] hops via
 *   [HttpValidation.resolveSafeRedirectUrl] so HTTPS→HTTP downgrades and
 *   non-HTTP schemes are rejected and returned as 3xx [HttpResponse] values.
 * - Responses with status >= 400 are returned as [HttpResponse] values with
 *   their error bodies intact.
 * - `timeoutMs` is applied per request via `NSMutableURLRequest.setTimeoutInterval`.
 * - `maxResponseBytes` is enforced both early on `Content-Length` in
 *   `didReceiveResponse` and while streaming chunks into [HttpResponseBuffer]
 *   in `didReceiveData`, cancelling the active [NSURLSessionDataTask]
 *   immediately on violation or coroutine cancellation.
 * - Transport failures throw [HttpException] with the `NSError`'s
 *   `localizedDescription`.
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
        var spec = RequestSpec(url, method, body, contentType, headers)
        for (redirects in 0..MAX_REDIRECTS) {
            val (response, location) = executeSingleRequest(spec, timeoutMs, maxResponseBytes)
            if (!HttpValidation.isRedirectStatus(response.status) || location.isNullOrBlank()) {
                return response
            }
            val nextUrl =
                HttpValidation.resolveSafeRedirectUrl(spec.url, location)
                    ?: return response
            if (redirects == MAX_REDIRECTS) {
                break
            }
            spec = spec.followRedirect(response.status, nextUrl)
        }
        throw HttpException("Too many redirects (exceeded $MAX_REDIRECTS)")
    }

    private suspend fun executeSingleRequest(
        spec: RequestSpec,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): Pair<HttpResponse, String?> {
        val request = buildUrlRequest(spec, timeoutMs)
        return suspendCancellableCoroutine { continuation ->
            val task = SharedSession.session.dataTaskWithRequest(request)
            val taskId = task.taskIdentifier
            val state =
                TaskState(
                    method = spec.method,
                    maxResponseBytes = maxResponseBytes,
                    buffer = HttpResponseBuffer(maxResponseBytes, READ_CHUNK),
                    continuation = continuation,
                )
            SharedSession.delegate.register(taskId, state)
            continuation.invokeOnCancellation {
                SharedSession.delegate.remove(taskId)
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
        val request = NSMutableURLRequest.requestWithURL(nsUrl)
        request.setHTTPMethod(spec.method)
        request.setTimeoutInterval(timeoutMs.coerceAtLeast(1) / MILLIS_PER_SECOND)
        request.setHTTPShouldHandleCookies(false)
        for ((name, value) in spec.headers) {
            request.setValue(value, forHTTPHeaderField = name)
        }
        if (spec.body != null) {
            request.setValue(
                spec.contentType ?: DEFAULT_CONTENT_TYPE,
                forHTTPHeaderField = HEADER_CONTENT_TYPE,
            )
            request.setHTTPBody(spec.body.toNSData())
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
        fun followRedirect(
            status: Int,
            nextUrl: String,
        ): RequestSpec =
            if (shouldSwitchToGetOnRedirect(status, method)) {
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

    private class TaskState(
        val method: String,
        val maxResponseBytes: Int,
        val buffer: HttpResponseBuffer,
        val continuation: CancellableContinuation<Pair<HttpResponse, String?>>,
    ) {
        var status: Int = 0
        var location: String? = null
        var failure: HttpException? = null
    }

    /**
     * Streaming delegate shared by [SharedSession.session]. Holds no reference
     * to the `NSURLSession` or [CFNetworkHttp] to avoid retain cycles, and
     * releases every [TaskState] in `didCompleteWithError` (or on coroutine
     * cancellation).
     */
    private class StreamingSessionDelegate :
        NSObject(),
        NSURLSessionDataDelegateProtocol {
        private val lock = SynchronizedObject()
        private val activeTasks = mutableMapOf<ULong, TaskState>()

        fun register(
            taskId: ULong,
            state: TaskState,
        ) {
            synchronized(lock) {
                activeTasks[taskId] = state
            }
        }

        fun remove(taskId: ULong): TaskState? =
            synchronized(lock) {
                activeTasks.remove(taskId)
            }

        private fun lookup(taskId: ULong): TaskState? =
            synchronized(lock) {
                activeTasks[taskId]
            }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            completionHandler(null)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            val state = lookup(dataTask.taskIdentifier)
            if (state == null) {
                completionHandler(NSURLSessionResponseCancel)
                return
            }
            val httpResponse = didReceiveResponse as? NSHTTPURLResponse
            state.status = httpResponse?.statusCode?.toInt() ?: 0
            state.location = httpResponse?.headerValue(HEADER_LOCATION)
            val contentLength = resolveContentLength(didReceiveResponse, httpResponse)
            val exceedsLimit =
                state.method != METHOD_HEAD &&
                    contentLength != null &&
                    !state.buffer.applyContentLength(contentLength)
            if (exceedsLimit) {
                state.failure =
                    HttpException(
                        "HTTP response exceeded limit of ${state.maxResponseBytes} bytes",
                        state.status.takeIf { it > 0 },
                    )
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
            val length = didReceiveData.length.toInt()
            if (state.failure != null || length <= 0) {
                return
            }
            val exceedsLimit =
                state.buffer.size.toLong() + length.toLong() > state.maxResponseBytes.toLong() ||
                    !appendDataChunk(state.buffer, didReceiveData, length)
            if (exceedsLimit) {
                state.failure =
                    HttpException(
                        "HTTP response exceeded limit of ${state.maxResponseBytes} bytes",
                        state.status.takeIf { it > 0 },
                    )
                dataTask.cancel()
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            didCompleteWithError: NSError?,
        ) {
            val state = remove(task.taskIdentifier) ?: return
            if (!state.continuation.isActive) {
                return
            }
            val failure = state.failure
            when {
                failure != null -> state.continuation.resumeWithException(failure)
                didCompleteWithError != null -> {
                    val message =
                        didCompleteWithError.localizedDescription
                            .takeIf { it.isNotBlank() }
                            ?: "HTTP request failed"
                    state.continuation.resumeWithException(HttpException(message))
                }
                else -> {
                    val response = HttpResponse(state.status, state.buffer.toByteArray())
                    state.continuation.resume(response to state.location)
                }
            }
        }
    }

    private object SharedSession {
        val delegate = StreamingSessionDelegate()
        val session: NSURLSession = createSession(delegate)

        private fun createSession(delegate: StreamingSessionDelegate): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.HTTPShouldSetCookies = false
            config.HTTPCookieStorage = null
            config.URLCache = null
            config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            val queue =
                NSOperationQueue().apply {
                    maxConcurrentOperationCount = 1L
                }
            return NSURLSession.sessionWithConfiguration(
                configuration = config,
                delegate = delegate,
                delegateQueue = queue,
            )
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
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val HEADER_CONTENT_LENGTH = "Content-Length"
        const val HEADER_LOCATION = "Location"
        const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

        fun shouldSwitchToGetOnRedirect(
            status: Int,
            method: String,
        ): Boolean =
            status == HTTP_SEE_OTHER ||
                (method == METHOD_POST && (status == HTTP_MOVED_PERMANENTLY || status == HTTP_FOUND))

        fun resolveContentLength(
            response: NSURLResponse,
            httpResponse: NSHTTPURLResponse?,
        ): Long? =
            HttpResponseBuffer.parseContentLength(httpResponse?.headerValue(HEADER_CONTENT_LENGTH))
                ?: response.expectedContentLength.takeIf { it >= 0L }

        fun appendDataChunk(
            buffer: HttpResponseBuffer,
            data: NSData,
            length: Int,
        ): Boolean {
            val srcBytes = data.bytes?.reinterpret<ByteVar>() ?: return true
            var copied = 0
            var ok = true
            while (ok && copied < length) {
                val writable = buffer.ensureWritableSpace()
                if (writable <= 0) {
                    ok = false
                } else {
                    val toCopy = minOf(writable, length - copied)
                    val dest = buffer.backingArray
                    val destOffset = buffer.size
                    dest.usePinned { pinned ->
                        memcpy(
                            pinned.addressOf(destOffset),
                            srcBytes + copied,
                            toCopy.convert(),
                        )
                    }
                    buffer.commitWritten(toCopy)
                    copied += toCopy
                }
            }
            return ok
        }
    }
}

private fun NSHTTPURLResponse.headerValue(name: String): String? =
    allHeaderFields.entries
        .firstOrNull { (key, _) -> (key as? String)?.equals(name, ignoreCase = true) == true }
        ?.value
        ?.toString()

private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), size.convert())
        }
    }

/** The appleMain actual: the system NSURLSession stack via [CFNetworkHttp]. */
actual fun createHttp(): Http = CFNetworkHttp()
