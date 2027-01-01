@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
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
 * Apple actual for [createHttp] (docs/HTTP-SEAM-DESIGN.md step 5): [Http]
 * backed by a shared ephemeral `NSURLSession` and a streaming
 * [NSURLSessionDataDelegateProtocol].
 *
 * Contract guarantees preserved against `UrlConnectionHttp`:
 * - Only `http://` and `https://` URLs (validated by [BaseHttp] via
 *   [HttpValidation.validateRequest]); `http://` capability and loopback URLs
 *   are sent verbatim.
 * - Stateless across calls: uses `ephemeralSessionConfiguration` with
 *   `HTTPShouldSetCookies = false`, `HTTPCookieStorage = null`,
 *   `URLCache = null`, and `HTTPShouldHandleCookies = false` on every request,
 *   while reusing HTTP/1.1 keep-alive connections through the shared session.
 * - Per-request `timeoutMs` is applied as `NSMutableURLRequest.timeoutInterval`.
 * - Automatic redirects are disabled in `willPerformHTTPRedirection` and
 *   resolved manually up to 20 hops via [HttpValidation.resolveSafeRedirectUrl]
 *   so HTTPS->HTTP downgrades and non-HTTP schemes are never followed.
 * - Status codes >= 400 are returned as [HttpResponse] values with their error
 *   bodies intact.
 * - `maxResponseBytes` is enforced both early (against `Content-Length` in
 *   `didReceiveResponse`) and while streaming chunks directly into a single
 *   growable [HttpResponseBuffer] in `didReceiveData`, cancelling the active
 *   `NSURLSessionDataTask` immediately on overflow or coroutine cancellation.
 * - Transport failures throw [HttpException] with the `NSError` description.
 *
 * Note on Kotlin/Native `platform.Foundation` bindings: Objective-C category
 * members (`NSMutableURLRequest.setHTTPMethod`, `setHTTPBody`,
 * `setHTTPShouldHandleCookies`, `setValue:forHTTPHeaderField:`, and
 * `NSData.dataWithBytes:length:`) are generated as top-level extension
 * functions in `platform.Foundation` and therefore require explicit imports.
 */
class NSURLSessionHttp : BaseHttp() {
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
                limits = RequestLimits(timeoutMs = timeoutMs, maxResponseBytes = maxResponseBytes),
            )
        for (redirects in 0..MAX_REDIRECTS) {
            val (response, location) = executeSingleRequest(current)
            val nextUrl =
                if (HttpValidation.isRedirectStatus(response.status) && !location.isNullOrBlank()) {
                    HttpValidation.resolveSafeRedirectUrl(current.url, location)
                } else {
                    null
                }
            if (nextUrl == null) {
                return response
            }
            if (redirects == MAX_REDIRECTS) {
                break
            }
            current = advanceRedirect(current, response.status, nextUrl)
        }
        throw HttpException("Too many redirects (exceeded $MAX_REDIRECTS)")
    }

    private suspend fun executeSingleRequest(spec: RequestSpec): SingleResponse {
        val request = buildRequest(spec)
        return suspendCancellableCoroutine { cont ->
            val task = SharedUrlSession.session.dataTaskWithRequest(request)
            val taskId = task.taskIdentifier.toLong()
            val state =
                TaskState(
                    method = spec.method,
                    maxResponseBytes = spec.limits.maxResponseBytes,
                    buffer = HttpResponseBuffer(spec.limits.maxResponseBytes, READ_CHUNK),
                    continuation = cont,
                )
            SharedUrlSession.delegate.register(taskId, state)
            cont.invokeOnCancellation {
                SharedUrlSession.delegate.cancelAndRemove(taskId)
                task.cancel()
            }
            task.resume()
        }
    }

    private fun buildRequest(spec: RequestSpec): NSMutableURLRequest {
        val nsUrl =
            NSURL.URLWithString(spec.url)
                ?: throw HttpException("Malformed URL: ${spec.url}")
        val request = NSMutableURLRequest.requestWithURL(nsUrl)
        val timeoutSeconds = spec.limits.timeoutMs.coerceAtLeast(1) / MILLIS_PER_SECOND
        request.setTimeoutInterval(timeoutSeconds)
        request.setHTTPMethod(spec.method)
        request.setHTTPShouldHandleCookies(false)
        for ((name, value) in spec.headers) {
            request.setValue(value, forHTTPHeaderField = name)
        }
        val requestBody = spec.body
        if (requestBody != null) {
            request.setValue(
                spec.contentType ?: DEFAULT_CONTENT_TYPE,
                forHTTPHeaderField = HEADER_CONTENT_TYPE,
            )
            request.setHTTPBody(requestBody.toNSData())
        }
        return request
    }

    private fun advanceRedirect(
        current: RequestSpec,
        status: Int,
        nextUrl: String,
    ): RequestSpec =
        if (shouldSwitchRedirectToGet(status, current.method)) {
            current.copy(
                url = nextUrl,
                method = if (current.method == METHOD_HEAD) METHOD_HEAD else METHOD_GET,
                body = null,
                contentType = null,
                headers = current.headers.filterKeys { !it.equals(HEADER_CONTENT_TYPE, ignoreCase = true) },
            )
        } else {
            current.copy(url = nextUrl)
        }

    private fun shouldSwitchRedirectToGet(
        status: Int,
        method: String,
    ): Boolean {
        val isPostDowngrade = (status == HTTP_MOVED_PERMANENTLY || status == HTTP_FOUND) && method == METHOD_POST
        return status == HTTP_SEE_OTHER || isPostDowngrade
    }

    private data class RequestLimits(
        val timeoutMs: Int,
        val maxResponseBytes: Int,
    )

    private data class RequestSpec(
        val url: String,
        val method: String,
        val body: ByteArray?,
        val contentType: String?,
        val headers: Map<String, String>,
        val limits: RequestLimits,
    )

    private data class SingleResponse(
        val response: HttpResponse,
        val location: String?,
    )

    private class TaskState(
        val method: String,
        val maxResponseBytes: Int,
        val buffer: HttpResponseBuffer,
        val continuation: CancellableContinuation<SingleResponse>,
    ) {
        var status: Int = 0
        var location: String? = null
        var failure: HttpException? = null
    }

    /**
     * Process-wide shared ephemeral `NSURLSession`.
     *
     * [delegate] holds no reference back to [session] or any [NSURLSessionHttp]
     * instance, avoiding retain cycles; per-task [TaskState] entries are
     * removed in `didCompleteWithError` or on coroutine cancellation.
     */
    private object SharedUrlSession {
        val delegate: StreamingSessionDelegate = StreamingSessionDelegate()
        val session: NSURLSession =
            NSURLSession.sessionWithConfiguration(
                configuration = createConfiguration(),
                delegate = delegate,
                delegateQueue = null,
            )

        private fun createConfiguration(): NSURLSessionConfiguration =
            NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
                HTTPShouldSetCookies = false
                HTTPCookieStorage = null
                URLCache = null
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            }
    }

    private class StreamingSessionDelegate :
        NSObject(),
        NSURLSessionDataDelegateProtocol {
        private val lock = SynchronizedObject()
        private val tasks = HashMap<Long, TaskState>()

        fun register(
            taskId: Long,
            state: TaskState,
        ) {
            synchronized(lock) {
                tasks[taskId] = state
            }
        }

        fun cancelAndRemove(taskId: Long) {
            synchronized(lock) {
                tasks.remove(taskId)
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            val taskId = task.taskIdentifier.toLong()
            synchronized(lock) {
                val state = tasks[taskId]
                if (state != null) {
                    recordResponseHeaders(state, willPerformHTTPRedirection)
                }
            }
            completionHandler(null)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            val taskId = dataTask.taskIdentifier.toLong()
            val disposition =
                synchronized(lock) {
                    val state = tasks[taskId]
                    if (state == null || state.failure != null) {
                        NSURLSessionResponseCancel
                    } else {
                        evaluateResponseHeaders(state, didReceiveResponse)
                    }
                }
            completionHandler(disposition)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveData: NSData,
        ) {
            val taskId = dataTask.taskIdentifier.toLong()
            val shouldCancel =
                synchronized(lock) {
                    val state = tasks[taskId]
                    if (state == null || state.failure != null) {
                        false
                    } else {
                        val overflow = appendNSData(state, didReceiveData)
                        if (overflow != null) {
                            state.failure = overflow
                            true
                        } else {
                            false
                        }
                    }
                }
            if (shouldCancel) {
                dataTask.cancel()
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            didCompleteWithError: NSError?,
        ) {
            val taskId = task.taskIdentifier.toLong()
            val state = synchronized(lock) { tasks.remove(taskId) } ?: return
            if (!state.continuation.isActive) return
            val failure = resolveFailure(state, didCompleteWithError)
            if (failure != null) {
                state.continuation.resumeWithException(failure)
            } else {
                if (state.status == 0) {
                    (task.response as? NSHTTPURLResponse)?.let { recordResponseHeaders(state, it) }
                }
                val result = SingleResponse(HttpResponse(state.status, state.buffer.toByteArray()), state.location)
                state.continuation.resume(result)
            }
        }

        private fun evaluateResponseHeaders(
            state: TaskState,
            response: NSURLResponse,
        ): NSURLSessionResponseDisposition {
            val httpResponse = response as? NSHTTPURLResponse
            if (httpResponse != null) {
                recordResponseHeaders(state, httpResponse)
            }
            val contentLength = resolveContentLength(response, httpResponse)
            val rejected =
                state.method != METHOD_HEAD &&
                    contentLength != null &&
                    !state.buffer.applyContentLength(contentLength)
            return if (rejected) {
                state.failure =
                    HttpException(
                        "HTTP response exceeded limit of ${state.maxResponseBytes} bytes",
                        state.status.takeIf { it > 0 },
                    )
                NSURLSessionResponseCancel
            } else {
                NSURLSessionResponseAllow
            }
        }

        private fun recordResponseHeaders(
            state: TaskState,
            httpResponse: NSHTTPURLResponse,
        ) {
            state.status = httpResponse.statusCode.toInt()
            state.location = headerValue(httpResponse, HEADER_LOCATION)
        }

        private fun appendNSData(
            state: TaskState,
            data: NSData,
        ): HttpException? {
            val chunkLength = data.length.toLong()
            val rawBytes = data.bytes
            return when {
                chunkLength <= 0L || rawBytes == null -> null
                state.buffer.size.toLong() + chunkLength > state.maxResponseBytes.toLong() ->
                    HttpException(
                        "HTTP response exceeded limit of ${state.maxResponseBytes} bytes",
                        state.status.takeIf { it > 0 },
                    )
                else -> {
                    copyBytesIntoBuffer(state.buffer, rawBytes.reinterpret(), chunkLength.toInt())
                    null
                }
            }
        }

        private fun resolveFailure(
            state: TaskState,
            error: NSError?,
        ): HttpException? =
            state.failure ?: error?.let {
                HttpException(it.localizedDescription.takeIf { msg -> msg.isNotBlank() } ?: DEFAULT_ERROR_MESSAGE)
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
        const val DEFAULT_ERROR_MESSAGE = "HTTP transport error"

        fun resolveContentLength(
            response: NSURLResponse,
            httpResponse: NSHTTPURLResponse?,
        ): Long? {
            val headerLength =
                httpResponse?.let { HttpResponseBuffer.parseContentLength(headerValue(it, HEADER_CONTENT_LENGTH)) }
            return headerLength ?: response.expectedContentLength.takeIf { it >= 0L }
        }

        fun headerValue(
            httpResponse: NSHTTPURLResponse,
            name: String,
        ): String? =
            httpResponse.allHeaderFields.entries
                .firstOrNull { (it.key as? String)?.equals(name, ignoreCase = true) == true }
                ?.value as? String

        fun copyBytesIntoBuffer(
            buffer: HttpResponseBuffer,
            srcBase: CPointer<ByteVar>,
            totalToCopy: Int,
        ) {
            var srcOffset = 0
            while (srcOffset < totalToCopy) {
                val writable = buffer.ensureWritableSpace()
                val toCopy = minOf(writable, totalToCopy - srcOffset)
                val destOffset = buffer.size
                buffer.backingArray.usePinned { pinned ->
                    memcpy(pinned.addressOf(destOffset), srcBase + srcOffset, toCopy.convert())
                }
                buffer.commitWritten(toCopy)
                srcOffset += toCopy
            }
        }
    }
}

/** Copies a [ByteArray] into an `NSData` (empty array produces an empty `NSData`). */
private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), size.convert())
        }
    }

/** Compatibility alias preserving the historical Apple client type name for tests and callers. */
typealias CFNetworkHttp = NSURLSessionHttp

/** The appleMain actual: the system `NSURLSession` stack via [NSURLSessionHttp]. */
actual fun createHttp(): Http = NSURLSessionHttp()
