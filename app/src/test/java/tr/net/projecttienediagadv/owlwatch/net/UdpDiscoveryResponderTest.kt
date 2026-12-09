package tr.net.projecttienediagadv.owlwatch.net

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UdpDiscoveryResponderTest {
    @Test
    fun delayedOldWorkerCannotStealSocketFromReplacement() {
        val port = DatagramSocket(0).use { it.localPort }
        val queued = ArrayDeque<Runnable>()
        val worker = Executors.newSingleThreadExecutor()
        val responder = UdpDiscoveryResponder(Executor { queued.addLast(it) }, port)
        try {
            responder.start("discover", "old".toByteArray())
            responder.stop()
            responder.start("discover", "new".toByteArray())

            // The Wi-Fi link changed before the executor started the old responder.
            worker.submit(queued.removeFirst()).get(2, TimeUnit.SECONDS)
            worker.submit(queued.removeFirst())

            DatagramSocket().use { client ->
                client.soTimeout = 2_000
                val probe = "discover".toByteArray()
                client.send(DatagramPacket(probe, probe.size, InetAddress.getLoopbackAddress(), port))
                val reply = DatagramPacket(ByteArray(32), 32)
                client.receive(reply)
                assertEquals("new", String(reply.data, reply.offset, reply.length, Charsets.UTF_8))
            }
        } finally {
            responder.stop()
            worker.shutdownNow()
        }
    }
}
