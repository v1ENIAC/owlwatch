package tr.net.projecttienediagadv.owlwatch.net

import android.content.Context
import android.net.Network
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Android'in yerel [HttpURLConnection] (OkHttp bağlantı havuzu) motoruyla çalışan HTTP/1.1
 * akış izleyicisi. Windows `LanStreamClient.cs` ile birebir aynı uç noktaları ve başlıkları
 * (`GET /frame?afterSeq=X&wait=1`, `POST /command`, `X-Owl-Pin`, `X-Owl-Viewer-Id`) kullanır.
 *
 * `ConnectException` / `SocketTimeoutException` (`EHOSTUNREACH`) durumlarında yayıncının Wi-Fi
 * radyosunu uyandırmak ve yönlendirici ARP tablosunu tazelemek için tek paketlik UDP uyandırma
 * pinging (`OWLWATCH_DISCOVER_V1`) gönderir.
 */
class HttpStreamViewerClient(
    host: String,
    port: Int,
    private val pin: String,
    private val listener: Listener,
    @Suppress("UNUSED_PARAMETER") context: Context? = null,
    private val broadcastId: String? = null,
    private val lanNetwork: Network? = null
) {

    interface Listener {
        fun onConnected()
        fun onFrame(
            jpegBytes: ByteArray,
            seq: Long,
            battery: Int,
            isCharging: Boolean,
            tempC: Float?,
            flashOn: Boolean,
            fps: Double
        )
        fun onUnauthorized()
        fun onBroadcastIdChanged() {}
        fun onMaxViewersReached()
        fun onError(message: String)
    }

    private val viewerId: String = UUID.randomUUID().toString()
    private val lanPassword = broadcastId?.let { LanBroadcastIdentity.encodePassword(pin) }
    private val running = AtomicBoolean(false)
    private val connectedNotified = AtomicBoolean(false)
    private val lastSeq = AtomicLong(0L)
    private val commandExecutor = Executors.newSingleThreadExecutor()

    private val currentHost = host.trim().removePrefix("/")
    private val currentPort = port

    @Volatile
    private var pollThread: Thread? = null

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connectedNotified.set(false)
        lastSeq.set(0L)
        pollThread = Thread({ runPollLoop() }, "OwlwatchHttpViewerPoll").apply {
            isDaemon = true
            start()
        }
    }

    fun isRunning(): Boolean = running.get()

    fun stop() {
        val wasRunning = running.getAndSet(false)
        disconnectActiveConnectionAsync()
        pollThread?.interrupt()
        pollThread = null
        if (wasRunning) {
            runCatching {
                commandExecutor.execute {
                    sendCommandBlocking("""{"type":"disconnect"}""")
                }
            }
        }
        commandExecutor.shutdown()
    }

    fun sendCommand(jsonBody: String) {
        if (!running.get() || commandExecutor.isShutdown) return
        runCatching {
            commandExecutor.execute {
                sendCommandBlocking(jsonBody)
            }
        }
    }

    private fun disconnectActiveConnectionAsync() {
        val conn = activeConnection
        activeConnection = null
        if (conn == null) return
        val dispatched = if (!commandExecutor.isShutdown) {
            runCatching {
                commandExecutor.execute { runCatching { conn.disconnect() } }
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!dispatched) {
            Thread({ runCatching { conn.disconnect() } }, "OwlwatchHttpDisconnect").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun formatUrlHost(host: String): String =
        if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    private fun runPollLoop() {
        var consecutiveErrors = 0
        while (running.get()) {
            val targetHost = currentHost
            val targetPort = currentPort
            val hostPart = formatUrlHost(targetHost)
            val afterSeq = lastSeq.get()
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://$hostPart:$targetPort/frame?afterSeq=$afterSeq&wait=1")
                val opened = openConnection(url).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    doInput = true
                    setViewerHeaders()
                    setRequestProperty("Connection", "keep-alive")
                }
                conn = opened
                activeConnection = opened

                val statusCode = opened.responseCode
                when (statusCode) {
                    200 -> {
                        val jpegBytes = opened.inputStream.use { input ->
                            readBoundedBytes(input, MAX_FRAME_BYTES)
                        }
                        if (activeConnection === opened) {
                            activeConnection = null
                        }
                        val seq = opened.getHeaderField("X-Owl-Seq")?.toLongOrNull() ?: (afterSeq + 1L)
                        val battery = opened.getHeaderField("X-Owl-Battery")?.toIntOrNull() ?: -1
                        val isCharging = opened.getHeaderField("X-Owl-Charging") == "1"
                        val tempC = opened.getHeaderField("X-Owl-Temp")
                            ?.takeIf { it.isNotBlank() }
                            ?.toFloatOrNull()
                        val flashOn = opened.getHeaderField("X-Owl-Flash") == "1"
                        val fps = opened.getHeaderField("X-Owl-Fps")?.toDoubleOrNull() ?: 0.0

                        lastSeq.set(seq)
                        consecutiveErrors = 0
                        if (running.get()) {
                            if (connectedNotified.compareAndSet(false, true)) {
                                listener.onConnected()
                            }
                            listener.onFrame(jpegBytes, seq, battery, isCharging, tempC, flashOn, fps)
                        }
                    }

                    204 -> {
                        runCatching {
                            opened.inputStream.use { drainStream(it) }
                        }
                        if (activeConnection === opened) {
                            activeConnection = null
                        }
                        consecutiveErrors = 0
                    }

                    401 -> {
                        runCatching { opened.errorStream?.use { drainStream(it) } }
                        if (activeConnection === opened) {
                            activeConnection = null
                        }
                        running.set(false)
                        listener.onUnauthorized()
                        return
                    }

                    LanBroadcastIdentity.ID_MISMATCH -> {
                        if (broadcastId == null) throw EOFException("Beklenmeyen HTTP durum kodu: $statusCode")
                        runCatching { opened.errorStream?.use { drainStream(it) } }
                        if (activeConnection === opened) activeConnection = null
                        running.set(false)
                        listener.onBroadcastIdChanged()
                        return
                    }

                    429 -> {
                        runCatching { opened.errorStream?.use { drainStream(it) } }
                        if (activeConnection === opened) {
                            activeConnection = null
                        }
                        running.set(false)
                        listener.onMaxViewersReached()
                        return
                    }

                    else -> {
                        runCatching { opened.errorStream?.use { drainStream(it) } }
                        throw EOFException("Beklenmeyen HTTP durum kodu: $statusCode")
                    }
                }
            } catch (err: Throwable) {
                if (conn != null) {
                    if (activeConnection === conn) {
                        activeConnection = null
                    }
                    runCatching { conn.disconnect() }
                }
                if (err is Error && err !is AssertionError) throw err
                if (!running.get()) return
                lastSeq.set(0L)
                consecutiveErrors++

                if (err is ConnectException || err is SocketTimeoutException) {
                    sendUdpWakePing(targetHost)
                }

                val wasConnected = connectedNotified.get()
                val detail = "${err.javaClass.simpleName}: ${err.message ?: "bağlantı zaman aşımı"} ($targetHost:$targetPort)"
                val shouldReportError = if (wasConnected) {
                    consecutiveErrors >= 3 && (consecutiveErrors == 3 || consecutiveErrors % 3 == 0)
                } else {
                    consecutiveErrors == 1 || consecutiveErrors % 3 == 0
                }
                if (shouldReportError) {
                    listener.onError(detail)
                }
                val backoffMs = if (wasConnected && consecutiveErrors < 3) {
                    200L
                } else {
                    500L * consecutiveErrors.coerceAtMost(4)
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun sendUdpWakePing(targetHost: String) {
        runCatching {
            val payload = UDP_WAKE_PAYLOAD.toByteArray(StandardCharsets.UTF_8)
            val addr = InetAddress.getByName(targetHost)
            DatagramSocket().use { socket ->
                lanNetwork?.bindSocket(socket)
                socket.soTimeout = 300
                val packet = DatagramPacket(
                    payload,
                    payload.size,
                    addr,
                    ClosedNetworkTransport.DEFAULT_UDP_DISCOVERY_PORT
                )
                socket.send(packet)
            }
        }
    }

    private fun openConnection(url: URL): HttpURLConnection =
        if (broadcastId == null) {
            url.openConnection() as HttpURLConnection
        } else {
            (lanNetwork?.openConnection(url, Proxy.NO_PROXY) ?: url.openConnection(Proxy.NO_PROXY))
                .let { it as HttpURLConnection }
                .apply { instanceFollowRedirects = false }
        }

    private fun HttpURLConnection.setViewerHeaders() {
        if (broadcastId != null) {
            setRequestProperty(LanBroadcastIdentity.ID_HEADER, broadcastId)
            setRequestProperty(LanBroadcastIdentity.PASSWORD_HEADER, lanPassword)
        } else {
            setRequestProperty("X-Owl-Pin", pin)
        }
        setRequestProperty("X-Owl-Viewer-Id", viewerId)
    }

    private fun sendCommandBlocking(jsonBody: String) {
        val targetHost = currentHost
        val targetPort = currentPort
        val hostPart = formatUrlHost(targetHost)
        runCatching {
            val payload = jsonBody.toByteArray(StandardCharsets.UTF_8)
            val url = URL("http://$hostPart:$targetPort/command")
            val conn = openConnection(url).apply {
                requestMethod = "POST"
                connectTimeout = COMMAND_TIMEOUT_MS
                readTimeout = COMMAND_TIMEOUT_MS
                useCaches = false
                doOutput = true
                doInput = true
                setFixedLengthStreamingMode(payload.size)
                setViewerHeaders()
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Connection", "keep-alive")
            }
            try {
                conn.outputStream.use { out ->
                    out.write(payload)
                    out.flush()
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { drainStream(it) }
            } catch (_: Throwable) {
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream(DEFAULT_FRAME_BUFFER_BYTES)
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw EOFException("Kare boyutu sınırı aşıldı: $total")
            }
            baos.write(buffer, 0, read)
        }
        return baos.toByteArray()
    }

    private fun drainStream(input: InputStream) {
        val buffer = ByteArray(1024)
        while (input.read(buffer) != -1) {
            // Keep-alive havuzunun soketi yeniden kullanabilmesi için gövdeyi tüket.
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val COMMAND_TIMEOUT_MS = 2_500
        private const val MAX_FRAME_BYTES = 4_000_000
        private const val DEFAULT_FRAME_BUFFER_BYTES = 64 * 1024
        private const val UDP_WAKE_PAYLOAD = "OWLWATCH_DISCOVER_V1"

        private val PREFIX_OWLWATCH_REGEX = Regex("""(?i)^\s*owlwatch\s*:\s*""")
        private val PREFIX_SCHEME_REGEX = Regex("""(?i)^https?://""")
        private val IPV4_PORT_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?""")
        private val IPV6_BRACKET_REGEX = Regex("""\[([0-9a-fA-F:]+)](?::(\d{1,5}))?""")
        private val HOSTNAME_PORT_REGEX = Regex("""([a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*)(?::(\d{1,5}))?""")

        /**
         * Paylaşım metinleri, URL önekleri (`Owlwatch:`, `http://`, `https://`, `/`) ve
         * yol uzantıları (`/frame`) içinden ilk geçerli `host:port` veya `host` adresini çıkarır.
         */
        fun parseHostPort(
            raw: String,
            defaultPort: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT
        ): Pair<String, Int>? {
            var cleaned = raw.trim()
            if (cleaned.isEmpty()) return null

            cleaned = PREFIX_OWLWATCH_REGEX.replaceFirst(cleaned, "").trim()
            cleaned = PREFIX_SCHEME_REGEX.replaceFirst(cleaned, "").trim()
            cleaned = cleaned.trimStart('/')
            if (cleaned.isEmpty()) return null

            IPV6_BRACKET_REGEX.find(cleaned)?.let { match ->
                val hostPart = match.groupValues[1]
                val portStr = match.groupValues[2]
                val portPart = if (portStr.isNotEmpty()) portStr.toIntOrNull() ?: return null else defaultPort
                return if (portPart in 1..65535) Pair(hostPart, portPart) else null
            }

            IPV4_PORT_REGEX.find(cleaned)?.let { match ->
                val hostPart = match.groupValues[1]
                val octets = hostPart.split(".")
                val validIpv4 = octets.size == 4 && octets.all { o -> o.toIntOrNull() in 0..255 }
                if (validIpv4) {
                    val portStr = match.groupValues[2]
                    val portPart = if (portStr.isNotEmpty()) portStr.toIntOrNull() ?: return null else defaultPort
                    return if (portPart in 1..65535) Pair(hostPart, portPart) else null
                }
            }

            val firstToken = cleaned.substringBefore('/').substringBefore('?').substringBeforeWhitespace()
            if (firstToken.isEmpty() || firstToken.count { it == ':' } > 1) return null
            HOSTNAME_PORT_REGEX.matchEntire(firstToken)?.let { match ->
                val hostPart = match.groupValues[1]
                val portStr = match.groupValues[2]
                val portPart = if (portStr.isNotEmpty()) portStr.toIntOrNull() ?: return null else defaultPort
                return if (hostPart.isNotEmpty() && portPart in 1..65535) Pair(hostPart, portPart) else null
            }

            return null
        }

        private fun String.substringBeforeWhitespace(): String {
            val idx = indexOfFirst { it.isWhitespace() }
            return if (idx >= 0) substring(0, idx) else this
        }
    }
}
