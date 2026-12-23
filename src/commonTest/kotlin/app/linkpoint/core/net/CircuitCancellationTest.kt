package app.linkpoint.core.net

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Verifies that cancelling a [Circuit]'s [CoroutineScope] terminates
 * its receive loop and closes the underlying [UdpSocket] even when
 * [Circuit.close] is not called explicitly, preventing `Dispatchers.IO`
 * worker starvation across repeated sessions.
 */
class CircuitCancellationTest {
    private class BlockingReceiveSocket : UdpSocket {
        override val localPort: Int = 54321
        override val remoteHost: String = "127.0.0.1"
        override val remotePort: Int = 9000
        private val closedFlag = atomic(false)
        val isClosed: Boolean get() = closedFlag.value

        override fun connect(
            host: String,
            port: Int,
        ) = Unit

        override fun send(bytes: ByteArray): Boolean = !closedFlag.value

        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closedFlag.value) return null
            // Simulate a short receive poll timeout without blocking forever.
            return null
        }

        override fun close() {
            closedFlag.value = true
        }
    }

    @Test
    fun cancellingScopeExitsReceiveLoopAndClosesSocket() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = BlockingReceiveSocket()
            val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
            circuit.start()
            delay(20)
            scope.cancel()

            var closed = false
            repeat(50) {
                if (socket.isClosed) {
                    closed = true
                    return@repeat
                }
                delay(20)
            }
            assertTrue(closed, "Cancelling Circuit scope should exit receiveLoop and close the socket")
        }
}
