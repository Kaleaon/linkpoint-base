@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.winhttp.HINTERNET
import platform.winhttp.INTERNET_SCHEME_HTTPS
import platform.winhttp.WINHTTP_ACCESS_TYPE_DEFAULT_PROXY
import platform.winhttp.URL_COMPONENTS
import platform.winhttp.WINHTTP_ADDREQ_FLAG_ADD
import platform.winhttp.WINHTTP_ADDREQ_FLAG_REPLACE
import platform.winhttp.WINHTTP_DISABLE_COOKIES
import platform.winhttp.WINHTTP_FLAG_SECURE
import platform.winhttp.WINHTTP_OPTION_DISABLE_FEATURE
import platform.winhttp.WINHTTP_QUERY_FLAG_NUMBER
import platform.winhttp.WINHTTP_QUERY_STATUS_CODE
import platform.winhttp.WinHttpAddRequestHeaders
import platform.winhttp.WinHttpCloseHandle
import platform.winhttp.WinHttpConnect
import platform.winhttp.WinHttpCrackUrl
import platform.winhttp.WinHttpOpen
import platform.winhttp.WinHttpOpenRequest
import platform.winhttp.WinHttpQueryDataAvailable
import platform.winhttp.WinHttpQueryHeaders
import platform.winhttp.WinHttpReadData
import platform.winhttp.WinHttpReceiveResponse
import platform.winhttp.WinHttpSendRequest
import platform.winhttp.WinHttpSetOption
import platform.winhttp.WinHttpSetTimeouts
import platform.posix.memcpy
import platform.windows.GetLastError

/**
 * Windows actual for [createHttp] (WORK-QUEUE item 3,
 * docs/HTTP-SEAM-DESIGN.md step 7): [Http] over the system WinHTTP
 * API, bound through Kotlin/Native's bundled `platform.winhttp`
 * library — no bundling, no third-party dependency, per the
 * design's no-Ktor decision (WinHTTP was the design's preference;
 * the libcurl fallback was not needed).
 *
 * The seam contract (see commonMain's Http.kt) is preserved point
 * for point against the JVM reference (`UrlConnectionHttp`):
 * - Only http/https URLs, rejected before sending, same message.
 * - `timeoutMs` is both the connect and the read timeout, honoured
 *   per request: `WinHttpSetTimeouts` is called on every request
 *   handle with all four timeouts = `timeoutMs` (the event queue's
 *   100 s poll rides its own per-request value).
 * - Redirects are followed under WinHTTP's default policy — it
 *   follows same-scheme redirects and refuses an HTTPS→HTTP
 *   downgrade (WINHTTP_REDIRECT_POLICY_ALWAYS is not in this
 *   SDK generation's bindings, so the policy is not overridden;
 *   caps/asset URLs redirect within one scheme in practice).
 * - A status >= 400 is a value, never a throw: the body (the
 *   error body) is returned with the status, and callers decide
 *   what it means (the event queue's 499/502/504 handling rides
 *   through unchanged).
 * - POST sends the body with the given Content-Type (the
 *   parameter wins over a caller header of the same name, as the
 *   JVM's setRequestProperty ordering does — sent with ADD |
 *   REPLACE), defaulting to application/octet-stream.
 * - Transport failures throw [HttpException] with the WinHTTP
 *   error code — the native spelling of the JVM actual's
 *   IOException throws; no message the tests assert on originates
 *   in a client.
 *
 * Statelessness and keep-alive reuse: the client holds one
 * `WinHttpOpen` session handle (created once, never closed — a
 * session is the WinHTTP unit that carries proxy configuration) and
 * caches `WinHttpConnect` handles per `(host, port)` in a bounded
 * LRU map ([MAX_CONNECT_CACHE_SIZE] entries) so WinHTTP reuses
 * persistent HTTP/1.1 keep-alive connections across calls. Only the
 * per-call `WinHttpOpenRequest` handle is closed in `finally` after
 * draining the response body; evicted or failed connect handles are
 * closed safely once no in-flight request references them. Cookies
 * are disabled on the session (WINHTTP_DISABLE_COOKIES), so the
 * client remains observably stateless — no cookies, no auth
 * persistence.
 *
 * Threading (the design leaves the choice to this chunk): the
 * blocking transfer runs in `withContext(Dispatchers.IO)`, the
 * same shape as the JVM actual — on Native, `Dispatchers.IO` is
 * a public extension property (the member is internal), hence
 * the `kotlinx.coroutines.IO` import.
 *
 * Verification: compile-checked with the standalone kotlinc-native
 * for mingw_x64 (a probe binary is produced); EXECUTION stays
 * Joe-verified/pending — there is no Windows runtime in this
 * sandbox, and WinHTTP has no loopback behaviour to emulate on
 * Linux. See the step-7 landing note in docs/HTTP-SEAM-DESIGN.md.
 */
class WinHttpClient : Http {
    private data class HostPort(val host: String, val port: Int)

    private class ConnectEntry(
        val handle: HINTERNET,
        var inFlight: Int = 0,
        var retired: Boolean = false,
    )

    private val connectLock = SynchronizedObject()
    private val connectCache = LinkedHashMap<HostPort, ConnectEntry>()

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
     * Checks out a cached `WinHttpConnect` handle for `(host, port)`
     * (promoting it to MRU and incrementing `inFlight`), or opens a
     * new one outside [connectLock] and inserts it with bounded LRU
     * eviction. Evicted handles with `inFlight == 0` are closed
     * outside [connectLock]; active evicted handles are closed by
     * [releaseConnect] when their last in-flight request finishes.
     */
    private fun acquireConnect(session: HINTERNET, key: HostPort, host: String): ConnectEntry {
        val cached = synchronized(connectLock) {
            val existing = connectCache.remove(key)
            if (existing != null) {
                connectCache[key] = existing
                existing.inFlight++
            }
            existing
        }
        if (cached != null) return cached

        val opened = WinHttpConnect(session, host, key.port.toUShort(), 0u)
            ?: fail("WinHttpConnect")
        val handlesToClose = ArrayList<HINTERNET>(1)
        val entry = synchronized(connectLock) {
            val raced = connectCache.remove(key)
            if (raced != null) {
                connectCache[key] = raced
                raced.inFlight++
                handlesToClose += opened
                raced
            } else {
                val created = ConnectEntry(opened, inFlight = 1, retired = false)
                connectCache[key] = created
                while (connectCache.size > MAX_CONNECT_CACHE_SIZE) {
                    val iter = connectCache.entries.iterator()
                    val evicted = iter.next().value
                    iter.remove()
                    evicted.retired = true
                    if (evicted.inFlight == 0) {
                        handlesToClose += evicted.handle
                    }
                }
                created
            }
        }
        for (handle in handlesToClose) {
            WinHttpCloseHandle(handle)
        }
        return entry
    }

    /**
     * Releases one in-flight reference on [entry]. On failure,
     * retires [entry] from [connectCache] so subsequent requests
     * open a fresh connect handle. Closes [entry.handle] outside
     * [connectLock] only once `retired && inFlight == 0`.
     */
    private fun releaseConnect(key: HostPort, entry: ConnectEntry, failed: Boolean) {
        val handleToClose = synchronized(connectLock) {
            if (failed && connectCache[key] === entry) {
                connectCache.remove(key)
                entry.retired = true
            }
            entry.inFlight--
            if (entry.retired && entry.inFlight == 0) entry.handle else null
        }
        if (handleToClose != null) {
            WinHttpCloseHandle(handleToClose)
        }
    }

    /** [body] == null sends no body; the verb is [method], passed verbatim to WinHttpOpenRequest (U-22). */
    private suspend fun exchange(
        url: String, method: String, body: ByteArray?, contentType: String?, headers: Map<String, String>,
        timeoutMs: Int, maxResponseBytes: Int,
    ): HttpResponse = withContext(Dispatchers.IO) {
        val lower = url.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Only http(s) URLs are supported"
        }
        require(maxResponseBytes > 0) {
            "maxResponseBytes must be positive, was $maxResponseBytes"
        }
        val session = WinHttpSession.handle
            ?: throw HttpException("WinHTTP session could not be opened")
        val cracked = crackUrl(url)
        val key = HostPort(cracked.host.lowercase(), cracked.port)
        var connectEntry: ConnectEntry? = null
        var request: HINTERNET? = null
        var healthy = false
        try {
            connectEntry = acquireConnect(session, key, cracked.host)
            request = WinHttpOpenRequest(
                connectEntry.handle,
                method,
                cracked.path,
                null,
                null,
                null,
                if (cracked.secure) WINHTTP_FLAG_SECURE.convert() else 0u,
            ) ?: fail("WinHttpOpenRequest")
            if (WinHttpSetTimeouts(request, timeoutMs, timeoutMs, timeoutMs, timeoutMs) == 0) {
                fail("WinHttpSetTimeouts")
            }
            for ((name, value) in headers) {
                // The POST Content-Type parameter replaces a caller
                // header of the same name (JVM setRequestProperty
                // order); every other header goes verbatim.
                if (body != null && name.equals("Content-Type", ignoreCase = true)) continue
                if (WinHttpAddRequestHeaders(request, "$name: $value", UInt.MAX_VALUE, WINHTTP_ADDREQ_FLAG_ADD.convert()) == 0) {
                    fail("WinHttpAddRequestHeaders")
                }
            }
            if (body != null) {
                if (WinHttpAddRequestHeaders(
                        request,
                        "Content-Type: ${contentType ?: "application/octet-stream"}",
                        UInt.MAX_VALUE,
                        WINHTTP_ADDREQ_FLAG_ADD.toUInt() or WINHTTP_ADDREQ_FLAG_REPLACE,
                    ) == 0
                ) {
                    fail("WinHttpAddRequestHeaders")
                }
            }
            // WinHttpSendRequest stores the body pointer — the call
            // must run while the body is pinned.
            val sent = if (body != null && body.isNotEmpty()) {
                body.usePinned { pinned ->
                    WinHttpSendRequest(
                        request, null, 0u,
                        pinned.addressOf(0).reinterpret(),
                        body.size.convert(), body.size.convert(), 0uL,
                    )
                }
            } else {
                WinHttpSendRequest(request, null, 0u, null, 0u, 0u, 0uL)
            }
            if (sent == 0) fail("WinHttpSendRequest")
            if (WinHttpReceiveResponse(request, null) == 0) fail("WinHttpReceiveResponse")
            val status = memScoped {
                val value = alloc<UIntVar>()
                val length = alloc<UIntVar> { this.value = sizeOf<UIntVar>().convert() }
                if (WinHttpQueryHeaders(
                        request,
                        (WINHTTP_QUERY_STATUS_CODE or WINHTTP_QUERY_FLAG_NUMBER).convert(),
                        null, value.ptr.reinterpret(), length.ptr, null,
                    ) == 0
                ) {
                    fail("WinHttpQueryHeaders")
                }
                value.value.toInt()
            }
            val response = HttpResponse(status, readBody(request, maxResponseBytes, status))
            healthy = true
            response
        } finally {
            request?.let { WinHttpCloseHandle(it) }
            connectEntry?.let { releaseConnect(key, it, failed = !healthy) }
        }
    }

    private companion object {
        const val MAX_CONNECT_CACHE_SIZE = 16
    }

    /** Reads the response body to completion (WinHTTP chunked loop), bounded to [maxResponseBytes]. */
    private fun readBody(request: HINTERNET, maxResponseBytes: Int, status: Int): ByteArray = memScoped {
        val chunks = ArrayList<ByteArray>()
        var total = 0L
        val scratch = allocArray<ByteVar>(16 * 1024)
        val available = alloc<UIntVar>()
        val read = alloc<UIntVar>()
        while (true) {
            if (WinHttpQueryDataAvailable(request, available.ptr) == 0) {
                fail("WinHttpQueryDataAvailable")
            }
            var remaining = available.value.toLong()
            if (remaining == 0L) break
            while (remaining > 0L) {
                val toRead = minOf(remaining, 16L * 1024L).toInt()
                if (WinHttpReadData(request, scratch.reinterpret(), toRead.convert(), read.ptr) == 0) {
                    fail("WinHttpReadData")
                }
                val got = read.value.toInt()
                if (got == 0) break
                total += got.toLong()
                if (total > maxResponseBytes.toLong()) {
                    throw HttpException(
                        "HTTP response exceeded limit of $maxResponseBytes bytes",
                        status,
                    )
                }
                chunks += scratch.readBytes(got)
                remaining -= got.toLong()
            }
        }
        val out = ByteArray(total.toInt())
        var at = 0
        for (chunk in chunks) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        out
    }
}

/** The mingwMain actual: the system WinHTTP API via [WinHttpClient]. */
actual fun createHttp(): Http = WinHttpClient()

/** One WinHTTP session per client instance (see [WinHttpClient]). */
private object WinHttpSession {
    val handle: HINTERNET? = run {
        // Default-proxy access: the system proxy configuration, as
        // HttpURLConnection uses the JVM's proxy settings by default.
        val session = WinHttpOpen("Linkpoint", WINHTTP_ACCESS_TYPE_DEFAULT_PROXY.toUInt(), null, null, 0u)
        if (session != null) {
            // No cookie jar: the JVM client has no cookie handling,
            // and the seam contract forbids auth persistence.
            memScoped {
                val flag = alloc<UIntVar> { value = WINHTTP_DISABLE_COOKIES.toUInt() }
                WinHttpSetOption(session, WINHTTP_OPTION_DISABLE_FEATURE.toUInt(), flag.ptr, sizeOf<UIntVar>().convert())
            }
        }
        session
    }
}

/** The components of a cracked URL, for one WinHTTP request. */
private data class CrackedUrl(val host: String, val port: Int, val path: String, val secure: Boolean)

/**
 * Splits [url] into host/port/path(+query)/secure via WinHttpCrackUrl.
 * The component pointers point into the wide string built for this
 * call, so the Kotlin strings are materialised inside the same
 * memScoped block — they never outlive the buffer.
 */
private fun crackUrl(url: String): CrackedUrl = memScoped {
    val comps = alloc<URL_COMPONENTS> {
        dwStructSize = sizeOf<URL_COMPONENTS>().convert()
        dwSchemeLength = UInt.MAX_VALUE
        dwHostNameLength = UInt.MAX_VALUE
        dwUserNameLength = UInt.MAX_VALUE
        dwPasswordLength = UInt.MAX_VALUE
        dwUrlPathLength = UInt.MAX_VALUE
        dwExtraInfoLength = UInt.MAX_VALUE
    }
    val wide = url.wcstr.getPointer(this)
    if (WinHttpCrackUrl(wide, url.length.convert(), 0u, comps.ptr) == 0) {
        fail("WinHttpCrackUrl")
    }
    val host = comps.lpszHostName.readWide(comps.dwHostNameLength.toInt())
    val path = (comps.lpszUrlPath.readWide(comps.dwUrlPathLength.toInt()) +
        comps.lpszExtraInfo.readWide(comps.dwExtraInfoLength.toInt()))
        .ifEmpty { "/" }
    CrackedUrl(host, comps.nPort.toInt(), path, comps.nScheme == INTERNET_SCHEME_HTTPS)
}

/**
 * Reads a length-delimited wide string out of a URL_COMPONENTS field.
 * Plain `CPointer<UShortVar>` has no index operator in this Kotlin
 * version, so the UTF-16LE units are copied out with memcpy and
 * assembled by hand — surrogate pairs survive verbatim as Kotlin
 * Chars, exactly as a UShort-by-UShort read would give.
 */
private fun CPointer<UShortVar>?.readWide(length: Int): String {
    val src = this ?: return ""
    if (length <= 0) return ""
    val bytes = ByteArray(length * 2)
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), src, (length * 2).convert())
    }
    val chars = CharArray(length)
    for (i in 0 until length) {
        val lo = bytes[2 * i].toInt() and 0xFF
        val hi = bytes[2 * i + 1].toInt() and 0xFF
        chars[i] = ((hi shl 8) or lo).toChar()
    }
    return chars.concatToString()
}

/** Throws the [HttpException] for a failed WinHTTP call, naming the step and the error code. */
private fun fail(step: String): Nothing {
    throw HttpException("WinHTTP $step failed (error ${GetLastError()})")
}
