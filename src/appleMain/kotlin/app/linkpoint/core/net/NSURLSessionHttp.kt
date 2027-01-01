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
import platform.darwin.NSUInteger
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Apple actual for [createHttp] (docs/HTTP-SEAM-DESIGN.md): [Http] backed by a
 * shared stateless `NSURLSession` (`ephemeralSessionConfiguration`, cookies and
 * disk cache disabled) with a streaming [NSURLSessionDataDelegateProtocol].
 *
 * Objective-C category members on `NSMutableURLRequest` (`NSMutableHTTPURLRequest`)
 * and `NSData` (`NSDataCreation`) are generated as top-level Kotlin/Native extension
 * functions in `platform.Foundation` and are imported explicitly above.
 *
 * Contract highlights (see commonMain's `Http.kt`):
 * - Shared `NSURLSession` reuses persistent HTTP/1.1 keep-alive connections across
 *   consecutive requests to the same host without leaking un-invalidated sessions.
 * - Automatic redirects are disabled in `willPerformHTTPRedirection`; redirects are
 *   followed manually up to [MAX_REDIRECTS] hops via [HttpValidation.resolveSafeRedirectUrl]
 *   so HTTPS->HTTP downgrades and non-HTTP schemes are rejected.
 * - Status codes >= 400 are returned as [HttpResponse] values with their error bodies.
 * - `maxResponseBytes` is enforced both early on `Content-Length` in `didReceiveResponse`
 *   and incrementally per chunk in `didReceiveData` into a single [HttpResponseBuffer],
 *   cancelling the active `NSURLSessionDataTask` immediately on overflow or coroutine
 *   cancellation.
 * - Per-request `timeoutMs` is applied via `NSMutableURLRequest.setTimeoutInterval`.
 * - `http://` URLs are passed verbatim for `ViewerAsset`, OpenSim capabilities, and
 *   loopback tests.
 */
open class NSURLSessionHttp : BaseHttp() {
    override suspend fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse {
        var currentUrl = url
        var currentMethod = method
        var currentBody = body
        var currentContentType = contentType
        var currentHeaders = headers
        for (redirects in 0..MAX_REDIRECTS) {
            val spec =
                RequestSpec(
                    url = currentUrl,
                    method = currentMethod,
                    body = currentBody,
                    contentType = currentContentType,
                    headers = currentHeaders,
                    timeoutMs = timeoutMs,
                )
            val (response, location) = executeSingleRequest(spec, maxResponseBytes)
            if (!HttpValidation.isRedirectStatus(response.status) || location.isNullOrBlank()) {
                return response
            }
            val nextUrl =
                HttpValidation.resolveSafeRedirectUrl(currentUrl, location)
                    ?: return response
            if (redirects == MAX_REDIRECTS) {
                break
            }
            if (shouldRewriteRedirectToGet(response.status, currentMethod)) {
                if (currentMethod != "HEAD") currentMethod = "GET"
                currentBody = null
                currentContentType = null
                currentHeaders = currentHeaders.filterKeys { !it.equals("Content-Type", ignoreCase = true) }
            }
            currentUrl = nextUrl
        }
        throw HttpException("Too many redirects (exceeded $MAX_REDIRECTS)")
    }

    private suspend fun executeSingleRequest(
        spec: RequestSpec,
        maxResponseBytes: Int,
    ): Pair<HttpResponse, String?> {
        val request = buildRequest(spec)
        return suspendCancellableCoroutine { cont ->
            val task = SharedSession.session.dataTaskWithRequest(request)
            val state =
                TaskState(
                    method = spec.method,
                    maxResponseBytes = maxResponseBytes,
                    buffer = HttpResponseBuffer(maxResponseBytes, READ_CHUNK),
                    continuation = cont,
                )
            SharedSession.delegate.register(task.taskIdentifier, state)
            cont.invokeOnCancellation {
                SharedSession.delegate.markCancelled(task.taskIdentifier)
                task.cancel()
            }
            task.resume()
        }
    }

    private fun buildRequest(spec: RequestSpec): NSMutableURLRequest {
        val nsUrl = NSURL.URLWithString(spec.url) ?: throw HttpException("Malformed URL: ${spec.url}")
        val request = NSMutableURLRequest.requestWithURL(nsUrl)
        request.setCachePolicy(NSURLRequestReloadIgnoringLocalCacheData)
        request.setTimeoutInterval(spec.timeoutMs.coerceAtLeast(1) / MILLIS_PER_SECOND)
        request.setHTTPMethod(spec.method)
        request.setHTTPShouldHandleCookies(false)
        for ((name, value) in spec.headers) {
            request.setValue(value, forHTTPHeaderField = name)
        }
        if (spec.body != null) {
            request.setValue(spec.contentType ?: "application/octet-stream", forHTTPHeaderField = "Content-Type")
            request.setHTTPBody(spec.body.toNSData())
        }
        return request
    }

    private class RequestSpec(
        val url: String,
        val method: String,
        val body: ByteArray?,
        val contentType: String?,
        val headers: Map<String, String>,
        val timeoutMs: Int,
    )

    private class TaskState(
        val method: String,
        val maxResponseBytes: Int,
        val buffer: HttpResponseBuffer,
        var continuation: CancellableContinuation<Pair<HttpResponse, String?>>?,
    ) {
        var status: Int = 0
        var location: String? = null
        var failure: HttpException? = null
        var cancelled: Boolean = false
    }

    /**
     * Streaming delegate owned by [SharedSession]. Holds no reference back to
     * `NSURLSession` or [NSURLSessionHttp] to avoid retain cycles, and removes
     * every task's [TaskState] in `didCompleteWithError`.
     */
    private class StreamingSessionDelegate :
        NSObject(),
        NSURLSessionDataDelegateProtocol {
        private val lock = SynchronizedObject()
        private val tasks = mutableMapOf<NSUInteger, TaskState>()

        fun register(
            taskId: NSUInteger,
            state: TaskState,
        ) {
            synchronized(lock) {
                tasks[taskId] = state
            }
        }

        fun markCancelled(taskId: NSUInteger) {
            synchronized(lock) {
                val state = tasks[taskId] ?: return
                state.cancelled = true
                state.continuation = null
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            synchronized(lock) {
                tasks[task.taskIdentifier]?.let { state ->
                    captureResponseHeaders(state, willPerformHTTPRedirection)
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
            val disposition =
                synchronized(lock) {
                    val state = tasks[dataTask.taskIdentifier]
                    if (state == null || state.cancelled) {
                        NSURLSessionResponseCancel
                    } else {
                        val httpResponse = didReceiveResponse as? NSHTTPURLResponse
                        captureResponseHeaders(state, httpResponse)
                        val contentLength =
                            HttpResponseBuffer.parseContentLength(headerValue(httpResponse, "Content-Length"))
                                ?: didReceiveResponse.expectedContentLength.takeIf { it >= 0L }
                        if (state.method != "HEAD" &&
                            contentLength != null &&
                            !state.buffer.applyContentLength(contentLength)
                        ) {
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
                }
            completionHandler(disposition)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveData: NSData,
        ) {
            val chunkLen = didReceiveData.length.toLong()
            if (chunkLen <= 0L) return
            val shouldCancel =
                synchronized(lock) {
                    val state = tasks[dataTask.taskIdentifier]
                    when {
                        state == null || state.cancelled || state.failure != null -> false
                        !appendChunk(state, didReceiveData, chunkLen) -> {
                            state.failure =
                                HttpException(
                                    "HTTP response exceeded limit of ${state.maxResponseBytes} bytes",
                                    state.status.takeIf { it > 0 },
                                )
                            true
                        }
                        else -> false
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
            var continuation: CancellableContinuation<Pair<HttpResponse, String?>>? = null
            var failure: HttpException? = null
            var result: Pair<HttpResponse, String?>? = null
            synchronized(lock) {
                val state = tasks.remove(task.taskIdentifier) ?: return
                continuation = state.continuation
                state.continuation = null
                if (continuation != null && !state.cancelled) {
                    if (state.status == 0) {
                        captureResponseHeaders(state, task.response as? NSHTTPURLResponse)
                    }
                    failure =
                        state.failure
                            ?: didCompleteWithError?.let { error ->
                                HttpException(error.localizedDescription.ifBlank { "HTTP request failed" })
                            }
                    if (failure == null) {
                        result = HttpResponse(state.status, state.buffer.toByteArray()) to state.location
                    }
                }
            }
            val cont = continuation ?: return
            val err = failure
            if (err != null) {
                cont.resumeWithException(err)
            } else {
                val completed = result
                if (completed != null) {
                    cont.resume(completed)
                }
            }
        }

        private fun captureResponseHeaders(
            state: TaskState,
            httpResponse: NSHTTPURLResponse?,
        ) {
            if (httpResponse == null) return
            state.status = httpResponse.statusCode.toInt()
            state.location = headerValue(httpResponse, "Location")
        }

        private fun appendChunk(
            state: TaskState,
            data: NSData,
            chunkLen: Long,
        ): Boolean =
            if (state.buffer.size.toLong() + chunkLen > state.maxResponseBytes.toLong()) {
                false
            } else {
                val srcPtr = data.bytes?.reinterpret<ByteVar>()
                srcPtr == null || copyBytesIntoBuffer(state.buffer, srcPtr, chunkLen.toInt())
            }

        private fun copyBytesIntoBuffer(
            buffer: HttpResponseBuffer,
            srcPtr: CPointer<ByteVar>,
            totalBytes: Int,
        ): Boolean {
            var srcOffset = 0L
            var remaining = totalBytes
            while (remaining > 0) {
                val writable = buffer.ensureWritableSpace()
                if (writable <= 0) return false
                val toCopy = minOf(remaining, writable)
                val destOffset = buffer.size
                buffer.backingArray.usePinned { pinned ->
                    memcpy(pinned.addressOf(destOffset), srcPtr + srcOffset, toCopy.convert())
                }
                buffer.commitWritten(toCopy)
                srcOffset += toCopy
                remaining -= toCopy
            }
            return true
        }
    }

    private object SharedSession {
        val delegate: StreamingSessionDelegate = StreamingSessionDelegate()
        val session: NSURLSession =
            NSURLSession.sessionWithConfiguration(
                NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
                    HTTPShouldSetCookies = false
                    HTTPCookieStorage = null
                    URLCache = null
                    requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
                },
                delegate = delegate,
                delegateQueue = null,
            )
    }

    private companion object {
        const val READ_CHUNK = 16 * 1024
        const val MAX_REDIRECTS = 20
        const val MILLIS_PER_SECOND = 1000.0
        const val HTTP_MOVED_PERMANENTLY = 301
        const val HTTP_FOUND = 302
        const val HTTP_SEE_OTHER = 303

        fun shouldRewriteRedirectToGet(
            status: Int,
            method: String,
        ): Boolean =
            status == HTTP_SEE_OTHER ||
                ((status == HTTP_MOVED_PERMANENTLY || status == HTTP_FOUND) && method == "POST")

        fun headerValue(
            response: NSHTTPURLResponse?,
            name: String,
        ): String? =
            response
                ?.allHeaderFields
                ?.entries
                ?.firstOrNull { (key, _) -> key is String && key.equals(name, ignoreCase = true) }
                ?.value
                ?.toString()

        fun ByteArray.toNSData(): NSData =
            if (isEmpty()) {
                NSData()
            } else {
                usePinned { pinned ->
                    NSData.dataWithBytes(pinned.addressOf(0), size.convert())
                }
            }
    }
}

/** The appleMain actual: the system `NSURLSession` stack via [NSURLSessionHttp]. */
actual fun createHttp(): Http = NSURLSessionHttp()
