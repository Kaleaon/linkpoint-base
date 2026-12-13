package app.linkpoint.core.net

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [Http] over java.net, which is available on every Android version without extra dependencies. */
class UrlConnectionHttp : BaseHttp() {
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
        method: String, url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int,
    ): HttpResponse = try {
        withContext(Dispatchers.IO) {
            val u = URL(url)
            val conn = u.openConnection() as HttpURLConnection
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
            } finally {
                conn.disconnect()
            }
        }
    } catch (e: java.net.ProtocolException) {
        throw UnsupportedOperationException("HttpURLConnection cannot send the $method verb", e)
    }
}

/** The javaMain actual (JVM + Android): the existing [UrlConnectionHttp], unchanged. */
actual fun createHttp(): Http = UrlConnectionHttp()
