package app.linkpoint.core.net

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * javaMain actual for [UdpSocket] (WORK-QUEUE item 2, step 1), shared
 * by the JVM and Android targets: a thin wrapper over [DatagramSocket]
 * (java.net is present on Android unchanged), preserving Circuit's
 * audited behaviour exactly — ephemeral local port, 500 ms receive
 * timeout, connected socket, failure as a value.
 *
 * The constructor creates the unbound socket; [connect] resolves the
 * host once ([InetAddress.getByName], AF_UNSPEC first result, as
 * Circuit.to does today) and connects. [remoteHost] reads
 * `socket.inetAddress.hostAddress` after connect, so Circuit's source
 * filter compares against the *resolved* peer, not the typed host
 * string — the one subtle behaviour this seam must not get wrong.
 */
internal class JvmUdpSocket : UdpSocket {

    private val socket = DatagramSocket().apply { soTimeout = 500 }
    private val receivePacket = DatagramPacket(ByteArray(0), 0)
    @Volatile private var connectedAddress: InetAddress? = null
    @Volatile private var connectedHost: String = ""

    override val localPort: Int get() = socket.localPort

    override val remoteHost: String get() = connectedHost

    override val remotePort: Int get() = socket.port

    override fun connect(host: String, port: Int) {
        val addr = InetAddress.getByName(host)
        socket.connect(addr, port)
        connectedAddress = addr
        connectedHost = addr.hostAddress ?: ""
    }

    override fun send(bytes: ByteArray): Boolean {
        return try {
            // Connected socket: a packet with no address goes to the peer.
            socket.send(DatagramPacket(bytes, bytes.size))
            true
        } catch (_: IOException) {
            false
        }
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        receivePacket.setData(buffer, 0, buffer.size)
        return try {
            socket.receive(receivePacket)
            val addr = receivePacket.address
            val senderHost = if (addr == connectedAddress) connectedHost else (addr?.hostAddress ?: "")
            ReceivedDatagram(receivePacket.length, senderHost, receivePacket.port)
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    override fun close() {
        socket.close()
    }
}

actual fun createUdpSocket(): UdpSocket = JvmUdpSocket()
