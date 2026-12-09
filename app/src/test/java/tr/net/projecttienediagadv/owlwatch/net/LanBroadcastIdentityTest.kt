package tr.net.projecttienediagadv.owlwatch.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LanBroadcastIdentityTest {
    @Test
    fun generatedIdIsFiveDigitsAndRenewalProducesAnotherId() {
        val id = LanBroadcastIdentity.newId()
        val renewed = LanBroadcastIdentity.newId(id)

        assertTrue(LanBroadcastIdentity.isValidId(id))
        assertTrue(LanBroadcastIdentity.isValidId(renewed))
        assertNotEquals(id, renewed)
        assertFalse(LanBroadcastIdentity.isValidId("1234"))
        assertFalse(LanBroadcastIdentity.isValidId("12A45"))
        assertNull(LanBroadcastIdentity.idFromServiceName("Owlwatch-12345"))
        assertEquals("12345", LanBroadcastIdentity.idFromServiceName("Owlwatch-ID-12345 (2)"))
    }

    @Test
    fun udpDiscoveryCarriesIdAndServerPortWithoutPassword() {
        val executor = Executors.newSingleThreadExecutor()
        val discoveryPort = DatagramSocket(0).use { it.localPort }
        val responder = UdpDiscoveryResponder(executor, discoveryPort)
        try {
            val announce = ClosedNetworkTransport.formatUdpAnnounce(
                LanBroadcastIdentity.serviceName("12345"), 41890, "Kapalı Devre"
            )
            responder.start("OWLWATCH_DISCOVER_V1", announce.toByteArray(Charsets.UTF_8))

            DatagramSocket().use { socket ->
                socket.soTimeout = 2_000
                val probe = "OWLWATCH_DISCOVER_V1".toByteArray()
                socket.send(DatagramPacket(probe, probe.size, InetAddress.getLoopbackAddress(), discoveryPort))
                val reply = DatagramPacket(ByteArray(512), 512)
                socket.receive(reply)
                val payload = String(reply.data, 0, reply.length, Charsets.UTF_8)
                val result = requireNotNull(ClosedNetworkTransport.parseUdpAnnounce(payload, "127.0.0.1"))
                assertEquals("OWLWATCH_HERE_V1|Owlwatch-ID-12345|41890|Kapalı Devre", payload)
                assertEquals("12345", result.broadcastId)
                assertEquals(41890, result.port)
            }
        } finally {
            responder.stop()
            executor.shutdownNow()
        }
    }

    @Test
    fun androidViewerReceivesFrameWithIdAndUnicodePassword() {
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalHttpStreamServer()
        val firstFrame = AtomicReference<ByteArray>()
        val error = AtomicReference<String>()
        val finished = CountDownLatch(1)
        val viewer = HttpStreamViewerClient(
            host = "127.0.0.1",
            port = port,
            pin = "örnek şifre",
            broadcastId = "12345",
            listener = object : HttpStreamViewerClient.Listener {
                override fun onConnected() = Unit

                override fun onFrame(
                    jpegBytes: ByteArray, seq: Long, battery: Int, isCharging: Boolean,
                    tempC: Float?, flashOn: Boolean, fps: Double
                ) {
                    firstFrame.compareAndSet(null, jpegBytes)
                    finished.countDown()
                }

                override fun onUnauthorized() = onError("Password rejected")
                override fun onMaxViewersReached() = onError("Viewer capacity exceeded")
                override fun onBroadcastIdChanged() = onError("Broadcast ID rejected")
                override fun onError(message: String) {
                    error.set(message)
                    finished.countDown()
                }
            }
        )
        try {
            server.start(port, "örnek şifre", broadcastId = "12345")
            server.publishFrame(JPEG, 80, false, null, false, "sd")
            viewer.start()

            assertTrue("Viewer timed out", finished.await(5, TimeUnit.SECONDS))
            assertNull(error.get())
            assertArrayEquals(JPEG, firstFrame.get())
        } finally {
            viewer.stop()
            server.stop()
        }
    }

    @Test
    fun rotationInvalidatesOldIdAndPreservesExistingPinClients() {
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalHttpStreamServer()
        try {
            server.start(port, "4816", broadcastId = "12345")
            server.publishFrame(JPEG, 80, false, null, false, "sd")
            assertEquals(200, frameStatus(port, id = "12345"))
            assertEquals(401, frameStatus(port, id = "12345", password = "bad password"))

            server.setLocalBroadcastId("54321")

            assertEquals(LanBroadcastIdentity.ID_MISMATCH, frameStatus(port, id = "12345"))
            assertEquals(200, frameStatus(port, id = "54321"))
            assertEquals(200, frameStatus(port, id = null))
        } finally {
            server.stop()
        }
    }

    @Test
    fun authorizedLongPollRequestsCaptureBeforeTheFirstFrameExists() {
        val port = ServerSocket(0).use { it.localPort }
        val demand = CountDownLatch(1)
        val server = LocalHttpStreamServer(object : LocalHttpStreamServer.Listener {
            override fun onViewersChanged(viewerIps: List<String>) {
                if (viewerIps.isNotEmpty()) demand.countDown()
            }
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            server.start(port, "4816", broadcastId = "12345")
            assertEquals(401, frameStatus(port, id = "12345", password = "wrong"))
            assertEquals(1L, demand.count)

            val response = executor.submit<Int> { frameStatus(port, id = "12345", waitForFrame = true) }
            assertTrue(demand.await(2, TimeUnit.SECONDS))
            assertEquals(1, server.getActiveViewerCount())
            server.publishFrame(JPEG, 80, false, null, false, "sd")
            assertEquals(200, response.get(3, TimeUnit.SECONDS))
        } finally {
            server.stop()
            executor.shutdownNow()
        }
    }

    @Test
    fun listenerReopensOnTheSamePortWithTheSameIdAfterWifiRecovery() {
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalHttpStreamServer()
        try {
            server.start(port, "4816", broadcastId = "12345")
            server.publishFrame(JPEG, 80, false, null, false, "sd")
            assertEquals(200, frameStatus(port, id = "12345"))
            server.clearFrame()

            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                socket.getOutputStream().write("GET /frame HTTP/1.1\r\nX-Owl-Pin: 4816\r\n\r\n".toByteArray())
                val reader = socket.getInputStream().bufferedReader()
                assertEquals("HTTP/1.1 204 No Content", reader.readLine())
                while (!reader.readLine().isNullOrEmpty()) Unit

                server.reopenListener()
                assertEquals(-1, reader.read())
            }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            var status: Int? = null
            while (status == null && System.nanoTime() < deadline) {
                status = try {
                    frameStatus(port, id = "12345")
                } catch (_: java.net.ConnectException) {
                    Thread.sleep(20)
                    null
                }
            }
            assertEquals(204, status)
            server.publishFrame(JPEG, 80, false, null, false, "sd")
            assertEquals(200, frameStatus(port, id = "12345"))
        } finally {
            server.stop()
        }
    }

    private fun frameStatus(
        port: Int,
        id: String?,
        password: String = "4816",
        waitForFrame: Boolean = false
    ): Int {
        val query = if (waitForFrame) "?wait=1" else ""
        val connection = URL("http://127.0.0.1:$port/frame$query").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 2_000
            connection.readTimeout = 3_000
            connection.setRequestProperty("Connection", "close")
            if (id != null) {
                connection.setRequestProperty(LanBroadcastIdentity.ID_HEADER, id)
                connection.setRequestProperty(LanBroadcastIdentity.PASSWORD_HEADER, LanBroadcastIdentity.encodePassword(password))
            } else {
                connection.setRequestProperty("X-Owl-Pin", password)
            }
            return connection.responseCode.also { code ->
                (if (code == 200) connection.inputStream else connection.errorStream)?.use { it.readBytes() }
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        val JPEG = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
    }
}
