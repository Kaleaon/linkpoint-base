package app.linkpoint.core.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Regression tests for HTTP/1.1 keep-alive connection reuse in [UrlConnectionHttp].
 *
 * Uses a local loopback keep-alive responder to prove that consecutive healthy
 * exchanges reuse a single TCP socket without calling [HttpURLConnection.disconnect],
 * while transport failures do call [HttpURLConnection.disconnect] and recover cleanly
 * on subsequent requests.
 */
class UrlConnectionHttpKeepAliveTest {

    @Test
    fun consecutiveRequestsReuseTcpConnection() = runBlocking {
        KeepAliveLoopbackServer().use { server ->
            val http = UrlConnectionHttp()
            val base = "http://127.0.0.1:${server.port}"

            for (i in 1..6) {
                val r = http.get("$base/ok/$i")
                assertEquals(200, r.status)
                assertTrue(r.ok)
                assertEquals("GET:/ok/$i:", r.text)
            }

            val post = http.post("$base/echo", "payload".encodeToByteArray(), "text/plain")
            assertEquals(200, post.status)
            assertEquals("POST:/echo:payload", post.text)

            val notFound = http.get("$base/notfound")
            assertEquals(404, notFound.status)
            assertFalse(notFound.ok)
            assertEquals("missing", notFound.text)

            val afterError = http.get("$base/ok/final")
            assertEquals(200, afterError.status)
            assertEquals("GET:/ok/final:", afterError.text)

            assertEquals(
                "Consecutive requests should reuse a single TCP connection",
                1,
                server.acceptedConnections,
            )
            assertEquals(9, server.requestsHandled)
        }
    }

    @Test
    fun healthyExchangeDoesNotCallDisconnectAndFailureCallsDisconnect() = runBlocking {
        KeepAliveLoopbackServer().use { server ->
            val disconnectCalls = AtomicInteger(0)
            val http = UrlConnectionHttp { url ->
                TrackingHttpURLConnection(
                    delegate = url.openConnection() as HttpURLConnection,
                    disconnectCalls = disconnectCalls,
                )
            }
            val base = "http://127.0.0.1:${server.port}"

            // Healthy GET, POST, and 404 error-body exchanges must drain and close
            // their streams without calling conn.disconnect().
            assertEquals(200, http.get("$base/ok/1").status)
            assertEquals(200, http.post("$base/echo", "hi".encodeToByteArray(), "text/plain").status)
            val errResp = http.get("$base/notfound")
            assertEquals(404, errResp.status)
            assertEquals("missing", errResp.text)
            assertEquals(
                "conn.disconnect() must not be called on normal completion",
                0,
                disconnectCalls.get(),
            )
            assertEquals(1, server.acceptedConnections)

            // A stalled response exceeding timeoutMs must throw IOException (SocketTimeoutException),
            // trigger conn.disconnect(), and let the next request recover on a fresh TCP connection.
            try {
                http.get("$base/stall", timeoutMs = 200)
                fail("Expected IOException on stalled response")
            } catch (_: IOException) {
                // expected
            }
            assertEquals(
                "conn.disconnect() must be called when an exception interrupts the exchange",
                1,
                disconnectCalls.get(),
            )

            val recovered = http.get("$base/ok/recovered")
            assertEquals(200, recovered.status)
            assertEquals("GET:/ok/recovered:", recovered.text)
            assertEquals(1, disconnectCalls.get())
            assertEquals(2, server.acceptedConnections)
        }
    }

    private class TrackingHttpURLConnection(
        private val delegate: HttpURLConnection,
        private val disconnectCalls: AtomicInteger,
    ) : HttpURLConnection(delegate.url) {
        override fun setRequestMethod(method: String?) { delegate.requestMethod = method }
        override fun getRequestMethod(): String = delegate.requestMethod
        override fun setConnectTimeout(timeout: Int) { delegate.connectTimeout = timeout }
        override fun getConnectTimeout(): Int = delegate.connectTimeout
        override fun setReadTimeout(timeout: Int) { delegate.readTimeout = timeout }
        override fun getReadTimeout(): Int = delegate.readTimeout
        override fun setInstanceFollowRedirects(followRedirects: Boolean) { delegate.instanceFollowRedirects = followRedirects }
        override fun getInstanceFollowRedirects(): Boolean = delegate.instanceFollowRedirects
        override fun setRequestProperty(key: String?, value: String?) { delegate.setRequestProperty(key, value) }
        override fun setDoOutput(dooutput: Boolean) { delegate.doOutput = dooutput }
        override fun getDoOutput(): Boolean = delegate.doOutput
        override fun getOutputStream(): OutputStream = delegate.outputStream
        override fun getResponseCode(): Int = delegate.responseCode
        override fun getHeaderField(name: String?): String? = delegate.getHeaderField(name)
        override fun getErrorStream(): InputStream? = delegate.errorStream
        override fun getInputStream(): InputStream = delegate.inputStream
        override fun connect() = delegate.connect()
        override fun usingProxy(): Boolean = delegate.usingProxy()
        override fun disconnect() {
            disconnectCalls.incrementAndGet()
            delegate.disconnect()
        }
    }

    private class KeepAliveLoopbackServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val workers = Executors.newCachedThreadPool { r ->
            Thread(r, "keepalive-test-worker").apply { isDaemon = true }
        }
        private val accepts = AtomicInteger(0)
        private val handled = AtomicInteger(0)

        val port: Int get() = serverSocket.localPort
        val acceptedConnections: Int get() = accepts.get()
        val requestsHandled: Int get() = handled.get()

        init {
            Thread({
                while (!serverSocket.isClosed) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    accepts.incrementAndGet()
                    workers.submit { serve(sock) }
                }
            }, "keepalive-test-accept").apply {
                isDaemon = true
                start()
            }
        }

        private fun serve(socket: Socket) {
            socket.use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                while (!serverSocket.isClosed) {
                    val requestLine = readLine(input) ?: break
                    if (requestLine.isEmpty()) continue
                    val parts = requestLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    var contentLength = 0
                    var closeRequested = false
                    while (true) {
                        val header = readLine(input) ?: return
                        if (header.isEmpty()) break
                        val lower = header.lowercase()
                        if (lower.startsWith("content-length:")) {
                            contentLength = header.substringAfter(':').trim().toInt()
                        } else if (lower.startsWith("connection:") && lower.contains("close")) {
                            closeRequested = true
                        }
                    }
                    val bodyBytes = if (contentLength > 0) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n < 0) return
                            read += n
                        }
                        buf
                    } else {
                        ByteArray(0)
                    }
                    handled.incrementAndGet()

                    if (path == "/stall") {
                        // Hold the connection open past the client's read timeout, then close.
                        try {
                            Thread.sleep(2_000)
                        } catch (_: InterruptedException) {
                            // server shutting down
                        }
                        return
                    }

                    val (statusLine, respBody) = if (path == "/notfound") {
                        "404 Not Found" to "missing".toByteArray(StandardCharsets.UTF_8)
                    } else {
                        "200 OK" to "$method:$path:${bodyBytes.decodeToString()}".toByteArray(StandardCharsets.UTF_8)
                    }
                    val connHeader = if (closeRequested) "close" else "keep-alive"
                    val headers = "HTTP/1.1 $statusLine\r\nContent-Length: ${respBody.size}\r\nConnection: $connHeader\r\n\r\n"
                    output.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    output.write(respBody)
                    output.flush()
                    if (closeRequested) break
                }
            }
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            var b = input.read()
            if (b == -1) return null
            while (b != -1 && b != '\n'.code) {
                if (b != '\r'.code) out.write(b)
                b = input.read()
            }
            return out.toString(StandardCharsets.US_ASCII.name())
        }

        override fun close() {
            runCatching { serverSocket.close() }
            workers.shutdownNow()
        }
    }
}
