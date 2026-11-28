@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.*

import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.INADDR_ANY
import platform.posix.INVALID_SOCKET
import platform.posix.SOCKET
import platform.posix.SOCKET_ERROR
import platform.posix.bind
import platform.posix.closesocket
import platform.posix.connect
import platform.posix.getsockname
import platform.posix.init_sockets
import platform.posix.recvfrom
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.sockaddr_storage
import platform.posix.socket
import platform.windows.AF_UNSPEC
import platform.windows.IPPROTO_UDP
import platform.windows.SOCK_DGRAM
import platform.windows.SOL_SOCKET
import platform.windows.SO_RCVTIMEO
import platform.windows.addrinfo
import platform.windows.freeaddrinfo
import platform.windows.getaddrinfo
import platform.windows.ntohs
import platform.windows.sockaddr_in6

/**
 * WinSock actual for [UdpSocket] (WORK-QUEUE item 2, step 3): the
 * same shape as the POSIX actual (UdpSocketPosix.kt), via the WinSock2
 * API, for the mingwX64 target consumed by linkpoint-pc. The two
 * actuals duplicate the resolve → socket → timeout → bind → connect
 * flow because the cinterop types differ (SOCKET is ULong, socklen
 * is Int, SO_RCVTIMEO is a DWORD of milliseconds); no shared
 * implementation is possible across them.
 *
 * Mingw binding split (verified against Kotlin/Native 2.4.21):
 * the core socket API — SOCKET, sockaddr_in, sockaddr_storage,
 * socket/connect/bind/send/recvfrom, INVALID_SOCKET — lives in
 * `platform.posix`, because the mingw posix.def includes winsock2.h
 * directly; only the ws2tcpip.h items (getaddrinfo, addrinfo,
 * sockaddr_in6) live in `platform.windows`. Importing the core types
 * from `platform.windows` fails (unresolved reference) — that is the
 * split, not a missing API.
 *
 * Behaviour mirrors the JVM actual exactly: ephemeral local port
 * (explicit bind to port 0), 500 ms receive timeout, connected
 * socket, failure as a value. [connect] resolves once via
 * getaddrinfo (AF_UNSPEC, first result) and caches the *resolved*
 * peer literal, so Circuit's source filter compares against the
 * resolved peer, never the typed host string (design point 1;
 * R204.3).
 *
 * WSAStartup: called once per process before the first socket via
 * the posix.def's [init_sockets] wrapper (WSAStartup 2.2), behind
 * the [wsaStartupDone] guard below. A racing second call is benign
 * (WSAStartup is reference-counted), and WSACleanup is deliberately
 * never called — the process owns the WinSock session for its
 * lifetime. Ownership of the startup call (base init vs shell) is
 * still open point 4 in docs/UDP-SEAM-DESIGN.md; this guard is the
 * interim, not the decision.
 */
private var wsaStartupDone = false

internal class WinSockUdpSocket : UdpSocket {

    /** INVALID_SOCKET until [connect] creates the socket. */
    private var fd: SOCKET = INVALID_SOCKET

    private var boundPort: Int = -1
    private var peerHost: String = ""
    private var peerPort: Int = -1

    override val localPort: Int get() = boundPort

    override val remoteHost: String get() = peerHost

    override val remotePort: Int get() = peerPort

    override fun connect(host: String, port: Int) {
        require(fd == INVALID_SOCKET) { "WinSockUdpSocket.connect() called twice" }
        ensureWsaStartup()
        memScoped {
            val hints = alloc<addrinfo> {
                ai_family = AF_UNSPEC
                ai_socktype = SOCK_DGRAM
                ai_protocol = IPPROTO_UDP
            }
            val result = alloc<CPointerVar<addrinfo>>()
            val rc = getaddrinfo(host, port.toString(), hints.ptr, result.ptr)
            if (rc != 0 || result.value == null) {
                throw IllegalStateException("getaddrinfo($host) failed: $rc")
            }
            val ai = result.value!!.pointed
            try {
                val newFd = socket(ai.ai_family, ai.ai_socktype, ai.ai_protocol)
                if (newFd == INVALID_SOCKET) throw IllegalStateException("socket() failed")
                // 500 ms receive timeout, as Circuit had on DatagramSocket.
                // Unlike POSIX timeval, WinSock SO_RCVTIMEO is a DWORD
                // of milliseconds.
                val timeoutMs = alloc<IntVar> { value = 500 }
                setsockopt(
                    newFd,
                    SOL_SOCKET,
                    SO_RCVTIMEO,
                    timeoutMs.ptr.reinterpret<ByteVar>(),
                    sizeOf<IntVar>().toInt(),
                )
                // Bind an ephemeral local port (design: bind port 0).
                // The peer address from getaddrinfo must NOT be reused
                // here — bind takes a wildcard address, port 0.
                val bindRc = when (ai.ai_family) {
                    AF_INET -> {
                        val addr = alloc<sockaddr_in> {
                            // Mingw's binding types sin_family as Short
                            // (Linux POSIX: UShort) — same value, signed.
                            sin_family = AF_INET.toShort()
                            sin_port = 0u
                            sin_addr.S_un.S_addr = INADDR_ANY
                        }
                        bind(newFd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().toInt())
                    }
                    AF_INET6 -> {
                        val addr = alloc<sockaddr_in6> {
                            sin6_family = AF_INET6.toShort()
                            sin6_port = 0u
                            // sin6_addr stays all-zero (alloc zero-inits)
                            // — that is in6addr_any.
                        }
                        bind(newFd, addr.ptr.reinterpret(), sizeOf<sockaddr_in6>().toInt())
                    }
                    else -> SOCKET_ERROR
                }
                if (bindRc == SOCKET_ERROR) {
                    closesocket(newFd)
                    throw IllegalStateException("bind() failed for $host")
                }
                if (connect(newFd, ai.ai_addr, ai.ai_addrlen.toInt()) == SOCKET_ERROR) {
                    closesocket(newFd)
                    throw IllegalStateException("connect($host:$port) failed")
                }
                // Resolve the peer literal once, for the source filter.
                val peer = ai.ai_addr!!.reinterpret<sockaddr_storage>()
                val (resolvedHost, resolvedPort) = sockaddrToHost(peer)
                fd = newFd
                peerHost = resolvedHost
                peerPort = resolvedPort
                boundPort = localPortFromFd(newFd)
            } finally {
                freeaddrinfo(result.value)
            }
        }
    }

    override fun send(bytes: ByteArray): Boolean {
        val currentFd = fd
        if (currentFd == INVALID_SOCKET) return false
        // refTo pins the array for the call; no usePinned needed.
        val sent = send(currentFd, bytes.refTo(0), bytes.size, 0)
        // UDP either delivers the whole datagram or fails.
        return sent != SOCKET_ERROR && sent == bytes.size
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        val currentFd = fd
        if (currentFd == INVALID_SOCKET) return null
        return memScoped {
            val from = alloc<sockaddr_storage>()
            val fromLen = alloc<IntVar> {
                value = sizeOf<sockaddr_storage>().toInt()
            }
            val n = recvfrom(
                currentFd,
                buffer.refTo(0),
                buffer.size,
                0,
                from.ptr.reinterpret(),
                fromLen.ptr,
            )
            if (n == SOCKET_ERROR) {
                // Timeout (SO_RCVTIMEO) or error — the loop continues
                // unless closed, exactly as on the JVM actual.
                null
            } else {
                val (senderHost, senderPort) = sockaddrToHost(from.ptr)
                ReceivedDatagram(n, senderHost, senderPort)
            }
        }
    }

    override fun close() {
        val currentFd = fd
        if (currentFd != INVALID_SOCKET) {
            fd = INVALID_SOCKET
            closesocket(currentFd)
        }
    }

    /** Local port of a connected socket, via getsockname; -1 on failure. */
    private fun localPortFromFd(fd: SOCKET): Int = memScoped {
        val addr = alloc<sockaddr_storage>()
        val len = alloc<IntVar> {
            value = sizeOf<sockaddr_storage>().toInt()
        }
        if (getsockname(fd, addr.ptr.reinterpret(), len.ptr) == SOCKET_ERROR) return@memScoped -1
        when (addr.ss_family.toInt()) {
            AF_INET -> ntohs(addr.ptr.reinterpret<sockaddr_in>().pointed.sin_port).toInt()
            AF_INET6 -> ntohs(addr.ptr.reinterpret<sockaddr_in6>().pointed.sin6_port).toInt()
            else -> -1
        }
    }
}

/**
 * Render a sockaddr as (IP literal, port). The host is always the
 * resolved literal, never a typed hostname — this is what Circuit's
 * source filter compares against.
 *
 * Addresses are formatted by hand from the sockaddr bytes instead of
 * inet_ntop: inet_ntop lives in `platform.posix` on Apple but in
 * `platform.linux` on Linux, so no single import compiles on all
 * POSIX families, and the WinSock spelling is a third question. The
 * filter only needs the two sides to agree — both the peer literal
 * (from connect) and the sender (from receive) pass through this one
 * function — and dotted-decimal / RFC 5952-style compressed IPv6 is
 * unambiguous for display too. Bytes are read from the sockaddr
 * memory directly, so the formatting is endian-safe.
 */
private fun MemScope.sockaddrToHost(addr: CPointer<sockaddr_storage>): Pair<String, Int> {
    return when (addr.pointed.ss_family.toInt()) {
        AF_INET -> {
            val sin = addr.reinterpret<sockaddr_in>().pointed
            val b = sin.sin_addr.ptr.reinterpret<UByteVar>()
            "${b[0]}.${b[1]}.${b[2]}.${b[3]}" to ntohs(sin.sin_port).toInt()
        }
        AF_INET6 -> {
            val sin6 = addr.reinterpret<sockaddr_in6>().pointed
            val b = sin6.sin6_addr.ptr.reinterpret<UByteVar>()
            formatIpv6(b) to ntohs(sin6.sin6_port).toInt()
        }
        else -> "" to -1
    }
}

/** Format 16 address bytes as compressed IPv6 (longest zero run → "::"). */
private fun formatIpv6(b: CPointer<UByteVar>): String {
    val groups = IntArray(8) { i -> (b[2 * i].toInt() shl 8) or b[2 * i + 1].toInt() }
    var bestStart = -1
    var bestLen = 0
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLen) {
                bestStart = i
                bestLen = j - i
            }
            i = j
        } else {
            i++
        }
    }
    if (bestLen < 2) bestStart = -1
    val sb = StringBuilder()
    var k = 0
    while (k < 8) {
        if (k == bestStart) {
            sb.append("::")
            k += bestLen
            if (k >= 8) break
            continue
        }
        if (sb.isNotEmpty() && !sb.endsWith(":")) sb.append(":")
        sb.append(groups[k].toString(16))
        k++
    }
    return sb.toString()
}

/** WSAStartup 2.2 once per process, via the posix.def wrapper. */
private fun ensureWsaStartup() {
    if (wsaStartupDone) return
    val rc = init_sockets()
    if (rc != 0) throw IllegalStateException("WSAStartup failed: $rc")
    wsaStartupDone = true
}

actual fun createUdpSocket(): UdpSocket = WinSockUdpSocket()
