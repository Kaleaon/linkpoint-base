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
 * - Redirects are followed (caps/asset URLs redirect to CDNs).
 * - Redirects are followed within one scheme. An HTTPS→HTTP downgrade
 *   is platform-defined: the JVM and WinHTTP actuals refuse it (the
 *   3xx is returned as a value); the NSURLSession and libcurl actuals
 *   follow it. No in-core caller issues a cross-scheme redirect.
 * - On status >= 400 the ERROR body is returned, not thrown and not
 *   emptied; the status is the signal and [HttpResponse.ok] is
 *   200..299. Callers decide what a status means — the event queue's
 *   499/502/504 "poll timed out, retry" handling is caller logic, and
 *   an actual must surface those statuses unchanged.
 * - POST sends the body with the given Content-Type, defaulting to
 *   `application/octet-stream`; GET sends no body. Headers are set
 *   verbatim; no client-added headers beyond the platform default.
 * - The client is stateless across calls: no cookies, no auth
 *   persistence, no connection-reuse contract.
 * - [HttpResponse.body] is the complete body as bytes; there is no
 *   streaming surface — per-fetcher size caps are the CALLER's job.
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
    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse
    suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse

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
}

/**
 * Shared base class for platform [Http] implementations.
 *
 * Centralizes [get]/[post] verb forwarding, uppercase verb normalization, and
 * `http://`/`https://` URL scheme validation so each platform actual only
 * implements [execute].
 */
abstract class BaseHttp : Http {
    final override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse = request("GET", url, null, null, headers, timeoutMs)

    final override suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse = request("POST", url, body, contentType, headers, timeoutMs)

    final override suspend fun request(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse {
        val normalizedMethod = method.uppercase()
        val lower = url.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Only http(s) URLs are supported"
        }
        return execute(normalizedMethod, url, body, contentType, headers, timeoutMs)
    }

    protected abstract suspend fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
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
class HttpException(message: String, val status: Int? = null) : Exception(message)
