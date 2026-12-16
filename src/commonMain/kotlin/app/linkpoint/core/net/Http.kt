package app.linkpoint.core.net

/**
 * The HTTP seam (WORK-QUEUE item 3, design docs/HTTP-SEAM-DESIGN.md).
 *
 * [Http] + [HttpResponse] lived in jvmMain until this landing; the
 * interface uses only common types, so it moves here verbatim and the
 * platform clients sit behind [createHttp]. All in-core consumers
 * already take [Http] by constructor injection — the seam is the
 * interface, and no consumer rewiring was needed.
 *
 * The contract every actual must preserve (audited from the JVM
 * `UrlConnectionHttp` and its callers):
 * - Only `http`/`https` URLs; anything else is rejected before sending.
 * - `timeoutMs` is BOTH the connect and the read timeout (default
 *   30 s); it is honoured per request, not per client — the event
 *   queue long-polls with 100 s.
 * - Redirects are followed within the same scheme (and HTTP→HTTPS
 *   upgrades where supported), capped at 20 hops (caps/asset URLs
 *   redirect to CDNs). All platform actuals forbid HTTPS→HTTP
 *   downgrades and non-HTTP redirect schemes, refusing to follow
 *   them (returning the 3xx response as a value or failing safely
 *   with [HttpException]).
 * - All platform actuals validate inputs via [HttpValidation.validateRequest]
 *   before sending any bytes: only `http://`/`https://` URLs with no
 *   CR/LF/NUL, RFC 7230 token HTTP methods and header names, and
 *   header values / `Content-Type` without CR, LF, or NUL.
 * - On status >= 400 the ERROR body is returned, not thrown and not
 *   emptied; the status is the signal and [HttpResponse.ok] is
 *   200..299. Callers decide what a status means — the event queue's
 *   499/502/504 "poll timed out, retry" handling is caller logic, and
 *   an actual must surface those statuses unchanged.
 * - POST sends the body with the given Content-Type, defaulting to
 *   `application/octet-stream`; GET sends no body. Headers are set
 *   verbatim; no client-added headers beyond the platform default.
 * - The client is observably stateless across calls (no cookies, no
 *   auth persistence); platform implementations reuse HTTP keep-alive
 *   connections internally.
 * - [HttpResponse.body] is the complete body as bytes; there is no
 *   streaming surface. Every platform actual enforces a per-request
 *   `maxResponseBytes` cap (defaulting to [Http.DEFAULT_MAX_RESPONSE_BYTES])
 *   during chunked reads for both success and error bodies, aborting with
 *   [HttpException] before buffering past the limit and rejecting non-positive
 *   limits with [IllegalArgumentException].
 */

class HttpResponse(val status: Int, val body: ByteArray) {
    // decodeToString() is the UTF-8 decode that exists on every
    // target: the Kotlin/Native stdlib has no kotlin.text.Charsets
    // (nor String(bytes, charset)), so the JVM spelling
    // `body.toString(Charsets.UTF_8)` never compiled natively —
    // found by the step 5–7 native actuals chunk (2026-11-28).
    // Behaviour is identical: malformed sequences are replaced,
    // never thrown on, exactly as the JVM decode did; the contract
    // tests pin the UTF-8 behaviour.
    val text: String get() = body.decodeToString()
    val ok: Boolean get() = status in 200..299
}

/** Minimal HTTP surface the viewer needs; a fake is used in tests. */
interface Http {
    companion object {
        /** Safe default response body size limit (16 MiB) enforced by all platform actuals. */
        const val DEFAULT_MAX_RESPONSE_BYTES: Int = 16 * 1024 * 1024
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse

    /**
     * Same as [get], with an explicit response body cap of [maxResponseBytes] bytes.
     *
     * The default implementation delegates to [get] so pre-existing test fakes and
     * custom [Http] implementations remain source-compatible; every platform actual
     * overrides this to enforce [maxResponseBytes] during chunked reads.
     */
    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 30_000,
        maxResponseBytes: Int,
    ): HttpResponse = get(url, headers, timeoutMs)

    suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse

    /**
     * Same as [post], with an explicit response body cap of [maxResponseBytes] bytes.
     *
     * The default implementation delegates to [post] for source compatibility with
     * pre-existing fakes and custom implementations.
     */
    suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 30_000,
        maxResponseBytes: Int,
    ): HttpResponse = post(url, body, contentType, headers, timeoutMs)

    /**
     * One request with an explicit HTTP verb (U-22: the AIS3
     * inventory service speaks PATCH / DELETE / COPY / PUT, which
     * [get]/[post] cannot express). Same contract as [get]/[post]:
     * statuses are values, error bodies are returned, [timeoutMs]
     * is both timeouts. [body] is null for a bodyless request;
     * [contentType] is sent only when a body is present.
     *
     * The default implementation routes GET/POST through
     * [get]/[post] and throws [UnsupportedOperationException] for
     * any other verb, so an actual (or a test fake) that predates
     * this member keeps compiling and fails loudly — never
     * silently — if a caller asks for a verb it cannot send. Every
     * platform actual in this repo overrides it with full verb
     * support.
     */
    suspend fun request(
        method: String, url: String, body: ByteArray? = null, contentType: String? = null,
        headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000,
    ): HttpResponse = when (method.uppercase()) {
        "GET" -> get(url, headers, timeoutMs)
        "POST" -> post(url, body ?: ByteArray(0), contentType ?: "application/octet-stream", headers, timeoutMs)
        else -> throw UnsupportedOperationException("HTTP verb $method is not supported by this Http implementation")
    }

    /**
     * Same as [request], with an explicit response body cap of [maxResponseBytes] bytes.
     */
    suspend fun request(
        method: String, url: String, body: ByteArray? = null, contentType: String? = null,
        headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000,
        maxResponseBytes: Int,
    ): HttpResponse = when (method.uppercase()) {
        "GET" -> get(url, headers, timeoutMs, maxResponseBytes)
        "POST" -> post(url, body ?: ByteArray(0), contentType ?: "application/octet-stream", headers, timeoutMs, maxResponseBytes)
        else -> request(method, url, body, contentType, headers, timeoutMs)
    }
}

/**
 * Shared base class for platform [Http] implementations.
 *
 * Centralizes [get]/[post] verb forwarding, default [Http.DEFAULT_MAX_RESPONSE_BYTES]
 * forwarding, uppercase verb normalization, request input validation via
 * [HttpValidation.validateRequest], and positive `maxResponseBytes` validation so
 * each platform actual only implements [execute].
 */
abstract class BaseHttp : Http {
    final override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse = request("GET", url, null, null, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    final override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse = request("GET", url, null, null, headers, timeoutMs, maxResponseBytes)

    final override suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse = request("POST", url, body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    final override suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse = request("POST", url, body, contentType, headers, timeoutMs, maxResponseBytes)

    final override suspend fun request(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse = request(method, url, body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    final override suspend fun request(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse {
        val normalizedMethod = method.uppercase()
        HttpValidation.validateRequest(url, normalizedMethod, headers, contentType)
        require(maxResponseBytes > 0) {
            "maxResponseBytes must be positive, was $maxResponseBytes"
        }
        return execute(normalizedMethod, url, body, contentType, headers, timeoutMs, maxResponseBytes)
    }

    protected abstract suspend fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        maxResponseBytes: Int,
    ): HttpResponse
}

/**
 * Creates this platform's [Http] implementation. One actual per
 * platform family, never a platform import in shared code. The JVM
 * actual is the existing `UrlConnectionHttp`; the Apple (NSURLSession),
 * Linux (libcurl) and Windows (WinHTTP) actuals are the design's
 * steps 5–7.
 *
 * This is the multiplatform spelling of the one construction site the
 * shells already have: Linkpoint-Android builds `UrlConnectionHttp()`
 * in app code (ViewerHost) and passes it into the session.
 */
expect fun createHttp(): Http

/**
 * A failed HTTP exchange, carrying the status where one was received
 * (design open point 2, decided with this landing: a plain common
 * exception, not an expect/actual type).
 *
 * The seam's client never throws this for a status — statuses are
 * [HttpResponse] values. Consumers that treat a non-OK status as a
 * failure throw it (the asset fetchers as their files move; `Caps`
 * since this landing), so common code can catch one type instead of
 * `java.io.IOException`. Message strings are unchanged from the
 * `IOException` throws they replace — tests assert on them.
 */
class HttpException(
    message: String,
    val status: Int? = null,
    val localized: app.linkpoint.core.i18n.LocalizedMessage? = null,
) : Exception(message)

/**
 * Shared input validation and safe redirect resolution used by every
 * platform [Http] actual.
 *
 * Lives in an `internal object` (rather than top-level functions) so
 * `commonMain/.../Http.kt` does not emit an `HttpKt` JVM facade that
 * collides with `javaMain/.../Http.kt`'s `actual fun createHttp()`.
 */
internal object HttpValidation {
    /**
     * Validates an outgoing HTTP request before any native handle is
     * created or any bytes are sent. Rejects:
     * - non-`http://`/`https://` URLs or URLs containing CR/LF/NUL,
     * - invalid HTTP method tokens (must be non-empty RFC 7230 `tchar+`),
     * - invalid header names (must be non-empty RFC 7230 `tchar+`),
     * - header values or `contentType` containing CR (`\r`), LF (`\n`),
     *   or NUL (`\u0000`).
     */
    fun validateRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
        contentType: String?,
    ) {
        val lower = url.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Only http(s) URLs are supported"
        }
        require(!hasForbiddenHeaderChars(url)) {
            "HTTP URL must not contain CR, LF, or NUL characters"
        }
        require(isHttpToken(method)) {
            "Invalid HTTP method token: $method"
        }
        for ((name, value) in headers) {
            require(isHttpToken(name)) {
                "Invalid HTTP header name: $name"
            }
            require(!hasForbiddenHeaderChars(value)) {
                "HTTP header value for '$name' must not contain CR, LF, or NUL characters"
            }
        }
        if (contentType != null) {
            require(!hasForbiddenHeaderChars(contentType)) {
                "HTTP Content-Type must not contain CR, LF, or NUL characters"
            }
        }
    }

    fun isRedirectStatus(status: Int): Boolean =
        status == 301 || status == 302 || status == 303 || status == 307 || status == 308

    /**
     * Resolves a redirect `Location` header against [currentUrl] and enforces
     * the seam's redirect policy: only `http://` and `https://` targets are
     * permitted, and HTTPS→HTTP downgrades are rejected (returning `null`).
     */
    fun resolveSafeRedirectUrl(currentUrl: String, location: String): String? {
        val target = location.trim()
        if (target.isEmpty() || hasForbiddenHeaderChars(target)) return null

        val currentLower = currentUrl.lowercase()
        val currentScheme = when {
            currentLower.startsWith("https://") -> "https"
            currentLower.startsWith("http://") -> "http"
            else -> return null
        }

        val explicitScheme = extractUrlScheme(target)
        val resolved = if (explicitScheme != null) {
            val targetScheme = explicitScheme.lowercase()
            if (targetScheme != "http" && targetScheme != "https") return null
            if (currentScheme == "https" && targetScheme == "http") return null
            val afterScheme = target.substring(explicitScheme.length)
            if (!afterScheme.startsWith("://") || afterScheme.length <= 3) return null
            target
        } else if (target.startsWith("//")) {
            if (target.length <= 2) return null
            "$currentScheme:$target"
        } else {
            val schemeEnd = currentUrl.indexOf("://") + 3
            val authorityEnd = currentUrl.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemeEnd)
                .let { if (it < 0) currentUrl.length else it }
            val origin = currentUrl.substring(0, authorityEnd)
            when {
                target.startsWith("/") -> "$origin$target"
                target.startsWith("?") -> {
                    val baseNoQueryOrFrag = currentUrl.substringBefore('#').substringBefore('?')
                    "$baseNoQueryOrFrag$target"
                }
                target.startsWith("#") -> {
                    val baseNoFrag = currentUrl.substringBefore('#')
                    "$baseNoFrag$target"
                }
                else -> {
                    val baseNoQueryOrFrag = currentUrl.substringBefore('#').substringBefore('?')
                    val lastSlash = baseNoQueryOrFrag.lastIndexOf('/')
                    val baseDir = if (lastSlash >= schemeEnd) {
                        baseNoQueryOrFrag.substring(0, lastSlash + 1)
                    } else {
                        "$origin/"
                    }
                    "$baseDir$target"
                }
            }
        }

        val resolvedLower = resolved.lowercase()
        if (!resolvedLower.startsWith("http://") && !resolvedLower.startsWith("https://")) return null
        if (hasForbiddenHeaderChars(resolved)) return null
        return resolved
    }

    private fun hasForbiddenHeaderChars(value: String): Boolean =
        value.any { it == '\r' || it == '\n' || it == '\u0000' }

    private fun isHttpTokenChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
            c == '!' || c == '#' || c == '$' || c == '%' || c == '&' ||
            c == '\'' || c == '*' || c == '+' || c == '-' || c == '.' ||
            c == '^' || c == '_' || c == '`' || c == '|' || c == '~'

    private fun isHttpToken(value: String): Boolean =
        value.isNotEmpty() && value.all(::isHttpTokenChar)

    private fun extractUrlScheme(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        val first = url[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return null
        for (i in 1 until colon) {
            val c = url[i]
            val valid = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '-' || c == '.'
            if (!valid) return null
        }
        return url.substring(0, colon)
    }
}
