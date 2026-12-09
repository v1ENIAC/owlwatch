package tr.net.projecttienediagadv.owlwatch.net

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Owns the UDP socket across Wi-Fi discovery refreshes. */
internal class UdpDiscoveryResponder(private val executor: Executor, private val port: Int) {
    private var activeSocket: DatagramSocket? = null

    fun start(probe: String, reply: ByteArray) {
        val socket = synchronized(this) {
            if (activeSocket != null) return
            val listener = DatagramSocket(null)
            try {
                listener.reuseAddress = true
                listener.broadcast = true
                listener.bind(InetSocketAddress(port))
            } catch (_: IOException) {
                listener.close()
                return
            }
            listener.also { activeSocket = it }
        }
        try {
            executor.execute {
                try {
                    val buffer = ByteArray(256)
                    val packet = DatagramPacket(buffer, buffer.size)
                    while (!socket.isClosed) {
                        packet.length = buffer.size
                        socket.receive(packet)
                        if (String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim() == probe) {
                            runCatching { socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) }
                        }
                    }
                } catch (_: IOException) {
                    // Closing the socket also wakes the worker blocked in receive().
                } finally {
                    close(socket)
                }
            }
        } catch (_: RejectedExecutionException) {
            close(socket)
        }
    }

    @Synchronized
    fun stop() {
        activeSocket?.close()
        activeSocket = null
    }

    @Synchronized
    private fun close(socket: DatagramSocket) {
        socket.close()
        if (activeSocket === socket) activeSocket = null
    }
}
