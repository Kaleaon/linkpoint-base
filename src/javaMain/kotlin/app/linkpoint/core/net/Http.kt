package app.linkpoint.core.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [Http] over java.net, which is available on every Android version without extra dependencies. */
class UrlConnectionHttp internal constructor(
    private val openConnection: (URL) -> HttpURLConnection,
) : BaseHttp() {
    constructor() : this({ it.openConnection() as HttpURLConnection })

    /**
     * Arbitrary verbs go through [execute], with one platform
     * limit: `HttpURLConnection` accepts only GET/POST/HEAD/
     * OPTIONS/PUT/DELETE/TRACE and throws [java.net.ProtocolException]
     * for PATCH/COPY/MOVE. That is surfaced as
     * [UnsupportedOperationException] (the [Http.request] contract's
     * "verb not supported" signal) so callers can fall back instead
     * of crashing; a shell that needs those verbs on JVM/Android
     * injects its own [Http] (e.g. an OkHttp-backed one) into the
     * session — the seam is the interface, by design.
     */
    override suspend fun execute(
        method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>,
        timeoutMs: Int, maxResponseBytes: Int,
    ): HttpResponse = try {
        withContext(Dispatchers.IO) {
            val u = try {
                URI(url).toURL()
            } catch (e: URISyntaxException) {
                throw MalformedURLException(e.message).apply { initCause(e) }
            } catch (e: IllegalArgumentException) {
                throw MalformedURLException(e.message).apply { initCause(e) }
            }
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
    } catch (e: java.net.ProtocolException) {
        throw UnsupportedOperationException("HttpURLConnection cannot send the $method verb", e)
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
