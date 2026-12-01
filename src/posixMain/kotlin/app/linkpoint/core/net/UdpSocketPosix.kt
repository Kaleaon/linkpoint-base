@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.net

import kotlinx.cinterop.*

import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.INADDR_ANY
import platform.posix.INET6_ADDRSTRLEN
import platform.posix.INET_ADDRSTRLEN
import platform.posix.IPPROTO_UDP
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_RCVTIMEO
import platform.posix.addrinfo
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockname
import platform.posix.recvfrom
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6
import platform.posix.sockaddr_storage
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval

/**
 * POSIX actual for [UdpSocket] (WORK-QUEUE item 2, step 3): a thin
 * wrapper over BSD sockets, for the Apple + Linux native targets.
 * Lives in posixMain, not nativeMain — mingwX64's `platform.posix`
 * has no socket API, so the shared native set cannot hold this file;
 * the WinSock actual lives in mingwMain instead.
 *
 * Behaviour mirrors the JVM actual (UdpSocketJvm.kt) exactly:
 * ephemeral local port (explicit bind to port 0), 500 ms receive
 * timeout, connected socket, failure as a value. [connect] resolves
 * once via getaddrinfo (AF_UNSPEC, first result) and caches the
 * *resolved* peer literal, so Circuit's source filter compares
 * against the resolved peer, never the typed host string (design
 * point 1; R204.3 — [Circuit.to] passes an already-resolved literal,
 * getaddrinfo accepts literals as-is, so the invariant holds on
 * both paths).
 *
 * No errno use: like the JVM actual, [receive] returns null on
 * timeout *or* error and [send] returns false on any failure, so
 * the errno value is never needed.
 *
 * Apple targets (iosArm64 / iosSimulatorArm64 / macosArm64 /
 * macosX64) share this file via the posixMain set declared in
 * build.gradle.kts, but they are UNVERIFIED-ON-APPLE: no Apple
 * toolchain exists on this Linux VM, so this actual is proven here
 * only for linuxX64 — full-target compile plus an executed
 * loopback echo probe (connect / send / receive-with-data /
 * 500 ms timeout-to-null, 2026-11-29) — the Apple compile is
 * step 5 of the migration plan, on a real macOS machine.
 */
internal class PosixUdpSocket : UdpSocket {

    /** -1 until [connect] creates the socket. */
    private var fd: Int = -1

    private var boundPort: Int = -1
    private var peerHost: String = ""
    private var peerPort: Int = -1

    override val localPort: Int get() = boundPort

    override val remoteHost: String get() = peerHost

    override val remotePort: Int get() = peerPort

    override fun connect(host: String, port: Int) {
        require(fd < 0) { "PosixUdpSocket.connect() called twice" }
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
                if (newFd < 0) throw IllegalStateException("socket() failed")
                // 500 ms receive timeout, as Circuit had on DatagramSocket.
                val timeout = alloc<timeval> {
                    tv_sec = 0
                    tv_usec = 500_000
                }
                setsockopt(newFd, SOL_SOCKET, SO_RCVTIMEO, timeout.ptr, sizeOf<timeval>().convert())
                // Bind an ephemeral local port (design: bind port 0).
                // The peer address from getaddrinfo must NOT be reused
                // here — bind takes a wildcard address, port 0.
                val bindRc = when (ai.ai_family) {
                    AF_INET -> {
                        val addr = alloc<sockaddr_in> {
                            sin_family = AF_INET.convert()
                            sin_port = 0u
                            sin_addr.s_addr = INADDR_ANY
                        }
                        bind(newFd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
                    }
                    AF_INET6 -> {
                        val addr = alloc<sockaddr_in6> {
                            sin6_family = AF_INET6.convert()
                            sin6_port = 0u
                            // sin6_addr stays all-zero (alloc zero-inits)
                            // — that is in6addr_any.
                        }
                        bind(newFd, addr.ptr.reinterpret(), sizeOf<sockaddr_in6>().convert())
                    }
                    else -> -1
                }
                if (bindRc != 0) {
                    close(newFd)
                    throw IllegalStateException("bind() failed for $host")
                }
                if (connect(newFd, ai.ai_addr, ai.ai_addrlen) != 0) {
                    close(newFd)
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
        if (currentFd < 0) return false
        // refTo pins the array for the call; no usePinned needed.
        val sent = send(currentFd, bytes.refTo(0), bytes.size.convert(), 0)
        // UDP either delivers the whole datagram or fails.
        return sent >= 0 && sent == bytes.size.toLong()
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        val currentFd = fd
        if (currentFd < 0) return null
        return memScoped {
            val from = alloc<sockaddr_storage>()
            val fromLen = alloc<socklen_tVar> {
                value = sizeOf<sockaddr_storage>().convert()
            }
            val n = recvfrom(
                currentFd,
                buffer.refTo(0),
                buffer.size.convert(),
                0,
                from.ptr.reinterpret(),
                fromLen.ptr,
            )
            if (n < 0) {
                // Timeout (SO_RCVTIMEO) or error — the loop continues
                // unless closed, exactly as on the JVM actual.
                null
            } else {
                val (senderHost, senderPort) = sockaddrToHost(from.ptr)
                ReceivedDatagram(n.toInt(), senderHost, senderPort)
            }
        }
    }

    override fun close() {
        val currentFd = fd
        if (currentFd >= 0) {
            fd = -1
            close(currentFd)
        }
    }

    /** Local port of a connected socket, via getsockname; -1 on failure. */
    private fun localPortFromFd(fd: Int): Int = memScoped {
        val addr = alloc<sockaddr_storage>()
        val len = alloc<socklen_tVar> {
            value = sizeOf<sockaddr_storage>().convert()
        }
        if (getsockname(fd, addr.ptr.reinterpret(), len.ptr) != 0) return@memScoped -1
        when (addr.ss_family.toInt()) {
            AF_INET -> networkToHostShort(addr.ptr.reinterpret<sockaddr_in>().pointed.sin_port).toInt()
            AF_INET6 -> networkToHostShort(addr.ptr.reinterpret<sockaddr_in6>().pointed.sin6_port).toInt()
            else -> -1
        }
    }
}

/**
 * `ntohs` for a port read out of a sockaddr. `platform.posix.ntohs`
 * does not resolve on the Darwin targets (it is a macro there, not an
 * importable function — the first real Kotlin/Native compile,
 * Linkpoint-Apple Appetize CI, 2026-12-01, reported it unresolved),
 * so swap by hand: every target this file serves (Apple + Linux,
 * arm64/x86_64) is little-endian, and on a little-endian host ntohs is
 * exactly a byte swap.
 */
private fun networkToHostShort(v: UShort): UShort =
    (((v.toInt() and 0xFF) shl 8) or (v.toInt() ushr 8)).toUShort()

/**
 * Render a sockaddr as (IP literal, port). The host is always the
 * resolved literal, never a typed hostname — this is what Circuit's
 * source filter compares against.
 *
 * Addresses are formatted by hand from the sockaddr bytes instead of
 * inet_ntop: inet_ntop lives in `platform.posix` on Apple but in
 * `platform.linux` on Linux (and its WinSock spelling is a third
 * question), so no single import compiles on all three families.
 * The filter only needs the two sides to agree — both the peer
 * literal (from connect) and the sender (from receive) pass through
 * this one function — and dotted-decimal / RFC 5952-style compressed
 * IPv6 is unambiguous for display too. Bytes are read from the
 * sockaddr memory directly, so the formatting is endian-safe.
 */
private fun MemScope.sockaddrToHost(addr: CPointer<sockaddr_storage>): Pair<String, Int> {
    return when (addr.pointed.ss_family.toInt()) {
        AF_INET -> {
            val sin = addr.reinterpret<sockaddr_in>().pointed
            val b = sin.sin_addr.ptr.reinterpret<UByteVar>()
            "${b[0]}.${b[1]}.${b[2]}.${b[3]}" to networkToHostShort(sin.sin_port).toInt()
        }
        AF_INET6 -> {
            val sin6 = addr.reinterpret<sockaddr_in6>().pointed
            val b = sin6.sin6_addr.ptr.reinterpret<UByteVar>()
            formatIpv6(b) to networkToHostShort(sin6.sin6_port).toInt()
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

actual fun createUdpSocket(): UdpSocket = PosixUdpSocket()
