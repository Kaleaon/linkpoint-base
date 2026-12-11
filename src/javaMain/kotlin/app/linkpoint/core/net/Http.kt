package app.linkpoint.core.net

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [Http] over java.net, which is available on every Android version without extra dependencies. */
class UrlConnectionHttp internal constructor(
    private val openConnection: (URL) -> HttpURLConnection,
) : Http {
    constructor() : this({ it.openConnection() as HttpURLConnection })

    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "GET", null, null, headers, timeoutMs)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs)

    /**
     * Arbitrary verbs go through [exchange], with one platform
     * limit: `HttpURLConnection` accepts only GET/POST/HEAD/
     * OPTIONS/PUT/DELETE/TRACE and throws [java.net.ProtocolException]
     * for PATCH/COPY/MOVE. That is surfaced as
     * [UnsupportedOperationException] (the [Http.request] contract's
     * "verb not supported" signal) so callers can fall back instead
     * of crashing; a shell that needs those verbs on JVM/Android
     * injects its own [Http] (e.g. an OkHttp-backed one) into the
     * session — the seam is the interface, by design.
     */
    override suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int): HttpResponse =
        try {
            exchange(url, method, body, contentType, headers, timeoutMs)
        } catch (e: java.net.ProtocolException) {
            throw UnsupportedOperationException("HttpURLConnection cannot send the $method verb", e)
        }

    private suspend fun exchange(
        url: String, method: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int,
    ): HttpResponse = withContext(Dispatchers.IO) {
        val lower = url.lowercase()
        require(lower.startsWith("http://") || lower.startsWith("https://")) {
            "Only http(s) URLs are supported"
        }
        val u = URL(url)
        val conn = openConnection(u)
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", contentType ?: "application/octet-stream")
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val out = ByteArrayOutputStream()
            stream?.use { it.copyTo(out) }
            HttpResponse(status, out.toByteArray())
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }
}

/** The javaMain actual (JVM + Android): the existing [UrlConnectionHttp], unchanged. */
actual fun createHttp(): Http = UrlConnectionHttp()
