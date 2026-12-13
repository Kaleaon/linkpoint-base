@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import libcurl.CURLE_OK
import libcurl.CURLINFO_RESPONSE_CODE
import libcurl.CURLOPT_CONNECTTIMEOUT_MS
import libcurl.CURLOPT_CUSTOMREQUEST
import libcurl.CURLOPT_FOLLOWLOCATION
import libcurl.CURLOPT_HEADERDATA
import libcurl.CURLOPT_HEADERFUNCTION
import libcurl.CURLOPT_HTTPHEADER
import libcurl.CURLOPT_MAXREDIRS
import libcurl.CURLOPT_NOSIGNAL
import libcurl.CURLOPT_POST
import libcurl.CURLOPT_POSTFIELDS
import libcurl.CURLOPT_POSTFIELDSIZE
import libcurl.CURLOPT_REDIR_PROTOCOLS_STR
import libcurl.CURLOPT_TIMEOUT_MS
import libcurl.CURLOPT_URL
import libcurl.CURLOPT_WRITEDATA
import libcurl.CURLOPT_WRITEFUNCTION
import libcurl.CURL_GLOBAL_DEFAULT
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_getinfo
import libcurl.curl_easy_init
import libcurl.curl_easy_perform
import libcurl.curl_easy_reset
import libcurl.curl_easy_setopt
import libcurl.curl_easy_strerror
import libcurl.curl_global_init
import libcurl.curl_slist
import libcurl.curl_slist_append
import libcurl.curl_slist_free_all

/**
 * Linux actual for [createHttp] (WORK-QUEUE item 3,
 * docs/HTTP-SEAM-DESIGN.md step 6): [Http] over the system libcurl,
 * bound via the cinterop in `src/linuxMain/nativeInterop/cinterop/
 * libcurl.def`. libcurl is the system library on the distros that
 * run the Linux shell — no bundling, no third-party Kotlin
 * dependency, per the design's no-Ktor decision.
 *
 * The seam contract (see commonMain's Http.kt) is preserved point
 * for point against the JVM reference (`UrlConnectionHttp`):
 * - Only http/https URLs, rejected before sending, same message.
 * - `timeoutMs` is both the connect timeout
 *   (CURLOPT_CONNECTTIMEOUT_MS) and the transfer timeout
 *   (CURLOPT_TIMEOUT_MS), honoured per request. Idle easy handles
 *   are pooled up to [MAX_POOL_SIZE] and reset via
 *   `curl_easy_reset` on checkout so per-request options (URL,
 *   headers, verb, body, timeouts) never leak across calls while
 *   libcurl's internal connection, DNS, and TLS caches are reused
 *   (the client remains observably stateless: no cookies are
 *   enabled, no auth persistence).
 * - Redirects are followed (CURLOPT_FOLLOWLOCATION), capped at
 *   20 like HttpURLConnection's default http.maxRedirects, and
 *   restricted via CURLOPT_REDIR_PROTOCOLS_STR to `"https"` for
 *   HTTPS requests and `"http,https"` for HTTP requests so
 *   HTTPS→HTTP downgrades and non-HTTP schemes are refused. The
 *   header callback resets the body buffer at each new response's
 *   status line, so the returned body is the FINAL response's
 *   body, as on the JVM — redirect responses' bodies never leak
 *   into it.
 * - A status >= 400 is a value, never a throw: the body (the
 *   error body) is returned with the status, and callers decide
 *   what it means (the event queue's 499/502/504 handling rides
 *   through unchanged).
 * - POST sends the body with the given Content-Type (the
 *   parameter wins over a caller header of the same name, as the
 *   JVM's setRequestProperty ordering does), defaulting to
 *   application/octet-stream; an explicit empty `Expect:` header
 *   suppresses libcurl's own `Expect: 100-continue`, which the
 *   JVM client never sends.
 * - Transport failures (DNS, connect, TLS, timeouts, write
 *   aborts) throw [HttpException] with libcurl's error string —
 *   the native spelling of the JVM actual's IOException throws;
 *   no message the tests assert on originates in a client.
 *
 * Threading (the design leaves the choice to this chunk): the
 * blocking transfer runs in `withContext(Dispatchers.IO)`, the
 * same shape as the JVM actual — on Native, `Dispatchers.IO` is
 * a public extension property (the member is internal), hence
 * the `kotlinx.coroutines.IO` import. `curl_global_init` runs exactly
 * once via [CurlRuntime]'s object initialiser (object init is
 * thread-safe under the Kotlin/Native memory model), and
 * CURLOPT_NOSIGNAL is set because timeouts are used from multiple
 * threads.
 *
 * Verification: compile-checked with the standalone cinterop +
 * kotlinc-native for linux_x64 and linux_arm64, and EXECUTED on
 * linux_x64 by a native probe against a local HTTP responder,
 * differentially against the JVM actual on identical requests
 * (GET, redirect, 404 error body, POST echo, header pass-through,
 * multi-chunk body, scheme rejection) — see the step-6 landing
 * note in docs/HTTP-SEAM-DESIGN.md.
 */
class CurlHttp : Http {
    private val poolLock = SynchronizedObject()
    private val idleHandles = ArrayDeque<COpaquePointer>()

    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "GET", null, null, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int) =
        exchange(url, "GET", null, null, headers, timeoutMs, maxResponseBytes)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs, maxResponseBytes)

    override suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, method.uppercase(), body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int) =
        exchange(url, method.uppercase(), body, contentType, headers, timeoutMs, maxResponseBytes)

    /**
     * Checks out a pooled easy handle (resetting all per-request
     * options via `curl_easy_reset` while preserving libcurl's live
     * connection, DNS, and TLS caches) or creates a new one if the
     * pool is empty. Never holds [poolLock] across libcurl calls.
     */
    private fun acquireHandle(): COpaquePointer {
        val pooled = synchronized(poolLock) {
            if (idleHandles.isNotEmpty()) idleHandles.removeLast() else null
        }
        if (pooled != null) {
            curl_easy_reset(pooled)
            return pooled
        }
        return curl_easy_init()
            ?: throw HttpException("libcurl could not create a request handle")
    }

    /**
     * Returns a healthy handle to the pool up to [MAX_POOL_SIZE], or
     * destroys errored/excess handles with `curl_easy_cleanup`
     * outside [poolLock].
     */
    private fun releaseHandle(handle: COpaquePointer, healthy: Boolean) {
        val discard = if (healthy) {
            synchronized(poolLock) {
                if (idleHandles.size < MAX_POOL_SIZE) {
                    idleHandles.addLast(handle)
                    false
                } else {
                    true
                }
            }
        } else {
            true
        }
        if (discard) {
            curl_easy_cleanup(handle)
        }
    }

    /**
     * [body] == null sends no body. The verb is [method]: POST uses
     * CURLOPT_POST as before; any other non-GET verb rides
     * CURLOPT_CUSTOMREQUEST, with the body (when present) still
     * delivered through POSTFIELDS — the standard libcurl shape
     * for PATCH/PUT-with-body and bodyless DELETE/COPY (U-22).
     */
    private suspend fun exchange(
        url: String, method: String, body: ByteArray?, contentType: String?, headers: Map<String, String>,
        timeoutMs: Int, maxResponseBytes: Int,
    ): HttpResponse = withContext(Dispatchers.IO) {
        HttpValidation.validateRequest(url, method, headers, contentType)
        require(maxResponseBytes > 0) {
            "maxResponseBytes must be positive, was $maxResponseBytes"
        }
        CurlRuntime.ensureStarted()
        val handle = acquireHandle()
        var headerList: CPointer<curl_slist>? = null
        val collector = ResponseCollector(maxResponseBytes)
        val collectorRef = StableRef.create(collector)
        var healthy = false
        try {
            curl_easy_setopt(handle, CURLOPT_URL, url)
            curl_easy_setopt(handle, CURLOPT_WRITEFUNCTION, writeCallback)
            curl_easy_setopt(handle, CURLOPT_WRITEDATA, collectorRef.asCPointer())
            curl_easy_setopt(handle, CURLOPT_HEADERFUNCTION, headerCallback)
            curl_easy_setopt(handle, CURLOPT_HEADERDATA, collectorRef.asCPointer())
            curl_easy_setopt(handle, CURLOPT_FOLLOWLOCATION, 1L)
            curl_easy_setopt(handle, CURLOPT_MAXREDIRS, 20L)
            val redirProtocols = if (url.startsWith("https://", ignoreCase = true)) "https" else "http,https"
            curl_easy_setopt(handle, CURLOPT_REDIR_PROTOCOLS_STR, redirProtocols)
            curl_easy_setopt(handle, CURLOPT_NOSIGNAL, 1L)
            curl_easy_setopt(handle, CURLOPT_TIMEOUT_MS, timeoutMs.toLong())
            curl_easy_setopt(handle, CURLOPT_CONNECTTIMEOUT_MS, timeoutMs.toLong())
            for ((name, value) in headers) {
                // The POST Content-Type parameter replaces a caller
                // header of the same name (JVM setRequestProperty
                // order); every other header goes verbatim.
                if (body != null && name.equals("Content-Type", ignoreCase = true)) continue
                headerList = curl_slist_append(headerList, "$name: $value")
            }
            if (method == "POST") {
                curl_easy_setopt(handle, CURLOPT_POST, 1L)
            } else if (method != "GET") {
                curl_easy_setopt(handle, CURLOPT_CUSTOMREQUEST, method)
            }
            if (body != null) {
                headerList = curl_slist_append(
                    headerList,
                    "Content-Type: ${contentType ?: "application/octet-stream"}",
                )
                headerList = curl_slist_append(headerList, "Expect:")
                curl_easy_setopt(handle, CURLOPT_POSTFIELDSIZE, body.size.toLong())
            }
            if (headerList != null) {
                curl_easy_setopt(handle, CURLOPT_HTTPHEADER, headerList)
            }
            // CURLOPT_POSTFIELDS stores the pointer — the transfer
            // must run while the body is pinned.
            val code = if (body != null && body.isNotEmpty()) {
                body.usePinned { pinned ->
                    curl_easy_setopt(handle, CURLOPT_POSTFIELDS, pinned.addressOf(0))
                    curl_easy_perform(handle)
                }
            } else {
                curl_easy_perform(handle)
            }
            val status = memScoped {
                val responseCode = alloc<LongVar>()
                curl_easy_getinfo(handle, CURLINFO_RESPONSE_CODE, responseCode.ptr)
                responseCode.value.toInt()
            }
            if (collector.exceededLimit) {
                throw HttpException(
                    "HTTP response exceeded limit of $maxResponseBytes bytes",
                    status.takeIf { it > 0 },
                )
            }
            if (code != CURLE_OK) {
                val reason = curl_easy_strerror(code)?.toKString() ?: "unknown error"
                throw HttpException("libcurl request failed: $reason (code $code)")
            }
            val response = HttpResponse(status, collector.toByteArray())
            healthy = true
            response
        } finally {
            releaseHandle(handle, healthy)
            headerList?.let { curl_slist_free_all(it) }
            collectorRef.dispose()
        }
    }

    private companion object {
        const val MAX_POOL_SIZE = 16
    }
}

/** The linuxMain actual: the system libcurl via [CurlHttp]. */
actual fun createHttp(): Http = CurlHttp()

/** One-time libcurl global initialisation (see [CurlHttp]). */
private object CurlRuntime {
    init {
        curl_global_init(CURL_GLOBAL_DEFAULT.toLong())
    }

    /** Referencing the object runs its initialiser exactly once. */
    fun ensureStarted() = Unit
}

/** Growable byte sink for the transfer callbacks, bounded to [maxResponseBytes]. */
private class ResponseCollector(private val maxResponseBytes: Int) {
    private var buffer = ByteArray(minOf(16 * 1024, maxResponseBytes))

    var size: Int = 0
        private set

    var exceededLimit: Boolean = false
        private set

    fun canAccept(length: ULong): Boolean {
        val remaining = (maxResponseBytes - size).toULong()
        if (length > remaining) {
            exceededLimit = true
            return false
        }
        return true
    }

    fun append(bytes: ByteArray): Boolean {
        val needed = size.toLong() + bytes.size.toLong()
        if (needed > maxResponseBytes.toLong()) {
            exceededLimit = true
            return false
        }
        val neededInt = needed.toInt()
        if (neededInt > buffer.size) {
            var capacity = buffer.size.toLong().coerceAtLeast(1L)
            while (capacity < needed) {
                capacity = minOf(capacity * 2L, maxResponseBytes.toLong())
            }
            buffer = buffer.copyOf(capacity.toInt())
        }
        bytes.copyInto(buffer, size)
        size = neededInt
        return true
    }

    /** A new response in a redirect chain starts a fresh body. */
    fun reset() {
        size = 0
        exceededLimit = false
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

/**
 * libcurl write callback: appends the chunk to the collector in
 * [userdata]. Must not throw across the C boundary — a failure
 * returns 0, which aborts the transfer as CURLE_WRITE_ERROR.
 */
private val writeCallback = staticCFunction<CPointer<ByteVar>?, ULong, ULong, COpaquePointer?, ULong> {
        buffer, size, nmemb, userdata ->
    try {
        val total = size * nmemb
        if (buffer != null && total > 0uL) {
            val collector = userdata!!.asStableRef<ResponseCollector>().get()
            if (!collector.canAccept(total)) {
                return@staticCFunction 0uL
            }
            if (!collector.append(buffer.readBytes(total.toInt()))) {
                return@staticCFunction 0uL
            }
        }
        total
    } catch (t: Throwable) {
        0uL
    }
}

/**
 * libcurl header callback: watches for a new response's status
 * line ("HTTP/…") and resets the collector, so a redirect chain
 * yields only the final response's body.
 */
private val headerCallback = staticCFunction<CPointer<ByteVar>?, ULong, ULong, COpaquePointer?, ULong> {
        buffer, size, nmemb, userdata ->
    try {
        val total = (size * nmemb).toInt()
        if (buffer != null && total >= 5) {
            val head = buffer.readBytes(5).decodeToString()
            if (head == "HTTP/") {
                userdata!!.asStableRef<ResponseCollector>().get().reset()
            }
        }
        total.toULong()
    } catch (t: Throwable) {
        0uL
    }
}
