package app.linkpoint.core.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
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
        exchange(url, "GET", null, null, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int) =
        exchange(url, "GET", null, null, headers, timeoutMs, maxResponseBytes)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int) =
        exchange(url, "POST", body, contentType, headers, timeoutMs, maxResponseBytes)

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
        request(method, url, body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

    override suspend fun request(method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int): HttpResponse =
        try {
            exchange(url, method, body, contentType, headers, timeoutMs, maxResponseBytes)
        } catch (e: java.net.ProtocolException) {
            throw UnsupportedOperationException("HttpURLConnection cannot send the $method verb", e)
        }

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
            if (!method.equals("HEAD", ignoreCase = true)) {
                val contentLength = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
                if (contentLength != null && contentLength > maxResponseBytes.toLong()) {
                    throw HttpException(
                        "HTTP response Content-Length ($contentLength bytes) exceeds limit of $maxResponseBytes bytes",
                        status,
                    )
                }
            }
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val responseBody = if (stream == null) {
                ByteArray(0)
            } else {
                stream.use { readBounded(it, maxResponseBytes, status) }
            }
            HttpResponse(status, responseBody)
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    private fun readBounded(input: InputStream, maxResponseBytes: Int, status: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxResponseBytes.toLong()) {
                throw HttpException(
                    "HTTP response exceeded limit of $maxResponseBytes bytes",
                    status,
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private companion object {
        const val READ_CHUNK = 16 * 1024
    }
}

/** The javaMain actual (JVM + Android): the existing [UrlConnectionHttp], unchanged. */
actual fun createHttp(): Http = UrlConnectionHttp()
