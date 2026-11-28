package app.linkpoint.core.net

/**
 * One received datagram: the number of bytes read into the caller's
 * buffer, plus the sender's resolved address.
 *
 * The sender is part of the result because Circuit's source filter
 * compares it against the resolved peer — a datagram whose sender is
 * not the connected sim is dropped. The filter compares against the
 * *resolved* peer (see [UdpSocket.remoteHost]), never the typed host
 * string: a hostname typed as "sim.example.com" resolves to 1.2.3.4,
 * and the datagram's sender arrives as 1.2.3.4.
 */
class ReceivedDatagram(
    val length: Int,
    val senderHost: String,
    val senderPort: Int,
)

/**
 * The platform-neutral UDP socket surface (WORK-QUEUE item 2).
 *
 * One interface + one factory, not an expect/actual class: construction
 * differs per family in ways a shared constructor cannot express (JVM
 * creates an unbound DatagramSocket then connects; POSIX needs
 * socket() + getaddrinfo() + bind() + connect(); WinSock needs
 * WSAStartup once per process before any socket call). A factory
 * function hides all of it; the interface is the contract, and it is
 * mockable — commonTest drives Circuit's logic with a fake socket.
 *
 * Behaviour preserved from Circuit's DatagramSocket use (audit in
 * docs/UDP-SEAM-DESIGN.md):
 * - 500 ms receive timeout; the 2048-byte buffer stays a Circuit
 *   constant, not part of this surface.
 * - [send] returns false on failure (the caller ignores it, as today —
 *   resend logic covers reliable messages). Common code has no
 *   java.io.IOException, so failure is a value, not an exception.
 * - [receive] returns null on timeout or error; the receive loop
 *   continues unless closed.
 * - [connect] resolves once; [send] never resolves. Per-packet
 *   resolution would be a performance and behaviour regression.
 * - IPv4/IPv6: resolve AF_UNSPEC, first result (JVM getByName does the
 *   same). Never hard-code AF_INET — SL sims are IPv4 today; the seam
 *   must not bake that in.
 *
 * Threading: [receive] blocks; it runs on the scope Circuit is given
 * (Dispatchers.IO on JVM today). The iOS/macOS shell must hand Circuit
 * a background dispatcher and never run start() on the main thread;
 * the native actual must not assume a particular thread.
 */
interface UdpSocket {

    /** Ephemeral local port assigned by the OS; -1 before [connect]. */
    val localPort: Int

    /** Resolved peer, as an IP literal, after [connect]; "" before. */
    val remoteHost: String

    /** Connected peer port; -1 before [connect]. */
    val remotePort: Int

    /**
     * Resolve [host], bind an ephemeral local port, connect to the peer.
     * Call once. Implementations may throw on DNS failure (the JVM
     * actual propagates UnknownHostException, as Circuit.to does today).
     */
    fun connect(host: String, port: Int)

    /** Send to the connected peer. Returns false on failure. */
    fun send(bytes: ByteArray): Boolean

    /**
     * Blocking receive into [buffer]; returns the datagram read, or
     * null on timeout or error (the loop continues unless closed).
     */
    fun receive(buffer: ByteArray): ReceivedDatagram?

    fun close()
}

/**
 * Platform factory: JVM -> DatagramSocket wrapper; native -> POSIX /
 * WinSock. One actual per platform family (see docs/UDP-SEAM-DESIGN.md
 * for the POSIX and WinSock actuals, which land in a later chunk).
 */
expect fun createUdpSocket(): UdpSocket
