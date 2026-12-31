@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.AF_INET
import platform.posix.IPPROTO_TCP
import platform.posix.POLLIN
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loopback regression tests for HTTP/1.1 keep-alive connection reuse and
 * single-buffer reads in [CFNetworkHttp] on macOS.
 *
 * Modeled after `UrlConnectionHttpKeepAliveTest` on JVM: proves consecutive
 * GET, POST, and 404 requests reuse a single TCP connection, and verifies
 * `maxResponseBytes` violations and abrupt transport drops recover cleanly on
 * a fresh connection.
 */
class CFNetworkHttpKeepAliveTest {
    @Test
    fun consecutiveRequestsReuseTcpConnection() =
        runBlocking {
            val server = KeepAlivePosixLoopbackServer()
            try {
                val http = CFNetworkHttp()
                val base = "http://127.0.0.1:${server.port}"

                for (i in 1..GET_BURST_COUNT) {
                    val response = http.get("$base/ok/$i")
                    assertEquals(HTTP_OK, response.status)
                    assertTrue(response.ok)
                    assertEquals("GET:/ok/$i:", response.text)
                }

                val post = http.post("$base/echo", "payload".encodeToByteArray(), "text/plain")
                assertEquals(HTTP_OK, post.status)
                assertEquals("POST:/echo:payload", post.text)

                val notFound = http.get("$base/notfound")
                assertEquals(HTTP_NOT_FOUND, notFound.status)
                assertFalse(notFound.ok)
                assertEquals("missing", notFound.text)

                val afterError = http.get("$base/ok/final")
                assertEquals(HTTP_OK, afterError.status)
                assertEquals("GET:/ok/final:", afterError.text)

                assertEquals(1, server.acceptedConnections, "Consecutive requests should reuse one TCP connection")
                assertEquals(EXPECTED_TOTAL_REQUESTS, server.requestsHandled)
                assertTrue(server.sawHttp11, "CFNetworkHttp must send HTTP/1.1 requests")
            } finally {
                server.close()
            }
        }

    @Test
    fun maxResponseBytesAndTransportErrorRecoverOnFreshConnection() =
        runBlocking {
            val server = KeepAlivePosixLoopbackServer()
            try {
                val http = CFNetworkHttp()
                val base = "http://127.0.0.1:${server.port}"

                val initial = http.get("$base/ok/1")
                assertEquals(HTTP_OK, initial.status)
                assertEquals(1, server.acceptedConnections)

                // Early Content-Length rejection must abort cleanly without breaking future calls.
                assertFailsWith<HttpException> {
                    http.get("$base/large", maxResponseBytes = SMALL_RESPONSE_LIMIT)
                }
                val afterLarge = http.get("$base/ok/after-large")
                assertEquals(HTTP_OK, afterLarge.status)
                assertEquals("GET:/ok/after-large:", afterLarge.text)

                // Streaming chunked maxResponseBytes violation must also recover cleanly.
                assertFailsWith<HttpException> {
                    http.get("$base/chunked-large", maxResponseBytes = SMALL_RESPONSE_LIMIT)
                }
                val afterChunked = http.get("$base/ok/after-chunked")
                assertEquals(HTTP_OK, afterChunked.status)
                assertEquals("GET:/ok/after-chunked:", afterChunked.text)

                // Abrupt socket drop by server must fail with HttpException and recover on a new socket.
                assertFailsWith<HttpException> {
                    http.get("$base/drop")
                }
                val recovered = http.get("$base/ok/recovered")
                assertEquals(HTTP_OK, recovered.status)
                assertEquals("GET:/ok/recovered:", recovered.text)
                assertTrue(server.acceptedConnections >= 2, "Recovery after failure should open a fresh connection")
            } finally {
                server.close()
            }
        }

    @Test
    fun largeContentLengthAndChunkedResponsesReadCleanly() =
        runBlocking {
            val server = KeepAlivePosixLoopbackServer()
            try {
                val http = CFNetworkHttp()
                val base = "http://127.0.0.1:${server.port}"

                val large = http.get("$base/large")
                assertEquals(HTTP_OK, large.status)
                assertContentEquals(LARGE_BODY, large.body)

                val chunked = http.get("$base/chunked-large")
                assertEquals(HTTP_OK, chunked.status)
                assertContentEquals(LARGE_BODY, chunked.body)

                assertEquals(1, server.acceptedConnections, "Large responses should reuse the persistent connection")
            } finally {
                server.close()
            }
        }

    private class KeepAlivePosixLoopbackServer {
        private val closed = atomic(false)
        private val accepts = atomic(0)
        private val handled = atomic(0)
        private val http11Seen = atomic(false)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val listenFd: Int

        val port: Int
        val acceptedConnections: Int get() = accepts.value
        val requestsHandled: Int get() = handled.value
        val sawHttp11: Boolean get() = http11Seen.value

        init {
            val fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
            check(fd >= 0) { "socket() failed" }
            listenFd = fd
            port = bindAndListen(fd)
            scope.launch { acceptLoop() }
        }

        private fun bindAndListen(fd: Int): Int =
            memScoped {
                val reuse = alloc<IntVar> { value = 1 }
                setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, reuse.ptr, sizeOf<IntVar>().convert())
                val addr =
                    alloc<sockaddr_in> {
                        sin_family = AF_INET.convert()
                        sin_port = 0u
                    }
                val ip = addr.sin_addr.ptr.reinterpret<UByteVar>()
                ip[0] = LOOPBACK_OCTET_0
                ip[1] = 0u
                ip[2] = 0u
                ip[LOOPBACK_OCTET_3_INDEX] = 1u
                check(bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind() failed" }
                check(listen(fd, LISTEN_BACKLOG) == 0) { "listen() failed" }
                val bound = alloc<sockaddr_in>()
                val len = alloc<socklen_tVar> { value = sizeOf<sockaddr_in>().convert() }
                check(getsockname(fd, bound.ptr.reinterpret(), len.ptr) == 0) { "getsockname() failed" }
                swapShort(bound.sin_port).toInt()
            }

        private fun acceptLoop() {
            while (!closed.value) {
                val ready =
                    memScoped {
                        val pfd =
                            alloc<pollfd> {
                                fd = listenFd
                                events = POLLIN.convert()
                                revents = 0
                            }
                        poll(pfd.ptr, 1.convert(), POLL_TIMEOUT_MS)
                    }
                if (ready > 0) {
                    val clientFd = accept(listenFd, null, null)
                    if (clientFd >= 0) {
                        accepts.incrementAndGet()
                        scope.launch { serveClient(clientFd) }
                    }
                }
            }
        }

        private fun serveClient(clientFd: Int) {
            try {
                configureClientSocket(clientFd)
                val reader = SocketLineReader(clientFd)
                var keepOpen = true
                while (keepOpen && !closed.value) {
                    keepOpen = handleSingleRequest(clientFd, reader)
                }
            } finally {
                close(clientFd)
            }
        }

        private fun handleSingleRequest(
            clientFd: Int,
            reader: SocketLineReader,
        ): Boolean {
            val requestLine = reader.readLine()
            return when {
                requestLine == null -> false
                requestLine.isEmpty() -> true
                else -> {
                    val parts = requestLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    if (parts.getOrNull(2) == "HTTP/1.1") {
                        http11Seen.value = true
                    }
                    val headerState = readHeaders(reader)
                    val requestBody = headerState?.let { reader.readExact(it.first) }
                    if (headerState != null && requestBody != null) {
                        handled.incrementAndGet()
                        val closeRequested = headerState.second
                        writeResponse(clientFd, method, path, requestBody, closeRequested) && !closeRequested
                    } else {
                        false
                    }
                }
            }
        }

        private fun configureClientSocket(clientFd: Int) {
            memScoped {
                val one = alloc<IntVar> { value = 1 }
                setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
                val timeout =
                    alloc<timeval> {
                        tv_sec = CLIENT_READ_TIMEOUT_SEC
                        tv_usec = 0
                    }
                setsockopt(clientFd, SOL_SOCKET, SO_RCVTIMEO, timeout.ptr, sizeOf<timeval>().convert())
            }
        }

        private fun readHeaders(reader: SocketLineReader): Pair<Int, Boolean>? {
            var contentLength = 0
            var closeRequested = false
            while (true) {
                val header = reader.readLine() ?: return null
                if (header.isEmpty()) break
                val lower = header.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                } else if (lower.startsWith("connection:") && lower.contains("close")) {
                    closeRequested = true
                }
            }
            return contentLength to closeRequested
        }

        private fun writeResponse(
            clientFd: Int,
            method: String,
            path: String,
            requestBody: ByteArray,
            closeRequested: Boolean,
        ): Boolean {
            val connHeader = if (closeRequested) "close" else "keep-alive"
            return when (path) {
                "/drop" -> false
                "/chunked-large" -> writeChunkedLarge(clientFd, connHeader)
                else -> {
                    val (statusLine, body) =
                        when (path) {
                            "/notfound" -> "404 Not Found" to "missing".encodeToByteArray()
                            "/large" -> "200 OK" to LARGE_BODY
                            else -> "200 OK" to "$method:$path:${requestBody.decodeToString()}".encodeToByteArray()
                        }
                    val header =
                        "HTTP/1.1 $statusLine\r\nContent-Length: ${body.size}\r\nConnection: $connHeader\r\n\r\n"
                            .encodeToByteArray()
                    sendAll(clientFd, header) && sendAll(clientFd, body)
                }
            }
        }

        private fun writeChunkedLarge(
            clientFd: Int,
            connHeader: String,
        ): Boolean {
            val header =
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: $connHeader\r\n\r\n"
                    .encodeToByteArray()
            var ok = sendAll(clientFd, header)
            var offset = 0
            while (ok && offset < LARGE_BODY.size) {
                val end = minOf(offset + CHUNK_SIZE, LARGE_BODY.size)
                val lenLine = "${(end - offset).toString(HEX_RADIX)}\r\n".encodeToByteArray()
                ok =
                    sendAll(clientFd, lenLine) &&
                    sendAll(clientFd, LARGE_BODY.copyOfRange(offset, end)) &&
                    sendAll(clientFd, CRLF)
                offset = end
            }
            return ok && sendAll(clientFd, FINAL_CHUNK)
        }

        private fun sendAll(
            fd: Int,
            bytes: ByteArray,
        ): Boolean {
            var offset = 0
            while (offset < bytes.size) {
                val sent = send(fd, bytes.refTo(offset), (bytes.size - offset).convert(), 0)
                if (sent <= 0) return false
                offset += sent.toInt()
            }
            return true
        }

        fun close() {
            if (closed.compareAndSet(expect = false, update = true)) {
                shutdown(listenFd, SHUT_RDWR)
                close(listenFd)
                scope.cancel()
            }
        }
    }

    private class SocketLineReader(
        private val fd: Int,
    ) {
        private val buf = ByteArray(READ_BUFFER_SIZE)
        private var pos = 0
        private var limit = 0

        private fun readByte(): Int {
            if (pos >= limit) {
                val n = recv(fd, buf.refTo(0), buf.size.convert(), 0)
                if (n <= 0) return -1
                pos = 0
                limit = n.toInt()
            }
            return buf[pos++].toInt() and BYTE_MASK
        }

        fun readLine(): String? {
            val first = readByte()
            if (first < 0) return null
            val out = StringBuilder()
            var current = first
            while (current >= 0 && current != '\n'.code) {
                if (current != '\r'.code) out.append(current.toChar())
                current = readByte()
            }
            return out.toString()
        }

        fun readExact(length: Int): ByteArray? {
            var result: ByteArray? = ByteArray(length.coerceAtLeast(0))
            var offset = 0
            while (result != null && offset < length) {
                val b = readByte()
                if (b < 0) {
                    result = null
                } else {
                    result[offset++] = b.toByte()
                }
            }
            return result
        }
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_NOT_FOUND = 404
        const val GET_BURST_COUNT = 6
        const val EXPECTED_TOTAL_REQUESTS = 9
        const val SMALL_RESPONSE_LIMIT = 1024
        const val LISTEN_BACKLOG = 16
        const val POLL_TIMEOUT_MS = 50
        const val CLIENT_READ_TIMEOUT_SEC = 5L
        const val CHUNK_SIZE = 8 * 1024
        const val READ_BUFFER_SIZE = 4096
        const val HEX_RADIX = 16
        const val BYTE_MASK = 0xFF
        const val SHIFT_BYTE = 8
        const val LOOPBACK_OCTET_0: UByte = 127u
        const val LOOPBACK_OCTET_3_INDEX = 3
        const val LARGE_BODY_SIZE = 96 * 1024
        const val BODY_PATTERN_MUL = 13
        const val BODY_PATTERN_ADD = 7
        val CRLF = "\r\n".encodeToByteArray()
        val FINAL_CHUNK = "0\r\n\r\n".encodeToByteArray()
        val LARGE_BODY =
            ByteArray(LARGE_BODY_SIZE) { ((it * BODY_PATTERN_MUL + BODY_PATTERN_ADD) and BYTE_MASK).toByte() }

        fun swapShort(v: UShort): UShort =
            (((v.toInt() and BYTE_MASK) shl SHIFT_BYTE) or (v.toInt() ushr SHIFT_BYTE)).toUShort()
    }
}
