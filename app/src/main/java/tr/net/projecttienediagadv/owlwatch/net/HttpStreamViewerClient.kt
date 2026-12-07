package tr.net.projecttienediagadv.owlwatch.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Kapalı Devre (LAN) ve doğrudan Uzak IP:Port HTTP/1.1 yayınlarını izlemek için
 * saf JVM `java.net.Socket` istemcisi.
 *
 * - `HttpURLConnection` yerine ham `Socket` kullanır; `AndroidManifest.xml` içindeki
 *   `android:usesCleartextTraffic="false"` politikası korunur.
 * - Özel LAN IPv4 adreslerinde Wi-Fi ağına (VPN hariç) bağlayarak mobil veri/VPN
 *   yönlendirmesinden kaynaklı bağlantı kopmalarını engeller.
 */
class HttpStreamViewerClient(
    private val host: String,
    private val port: Int,
    private val pin: String,
    private val listener: Listener,
    private val context: Context? = null
) {

    interface Listener {
        fun onConnected() {}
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
        fun onMaxViewersReached()
        fun onError(message: String)
    }

    private val running = AtomicBoolean(false)
    private val connectedNotified = AtomicBoolean(false)
    private val lastSeq = AtomicLong(0L)
    private val viewerId: String = UUID.randomUUID().toString()

    @Volatile
    private var activePollSocket: Socket? = null

    @Volatile
    private var pollThread: Thread? = null

    @Volatile
    private var commandExecutor: ExecutorService? = null

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connectedNotified.set(false)
        lastSeq.set(0L)
        commandExecutor = Executors.newSingleThreadExecutor()

        val thread = Thread({
            runPollLoop()
        }, "OwlwatchHttpViewerPoll").apply {
            isDaemon = true
            start()
        }
        pollThread = thread
    }

    fun sendCommand(jsonBody: String) {
        if (!running.get()) return
        val executor = commandExecutor ?: return
        if (executor.isShutdown) return
        executor.execute {
            sendCommandBlocking(jsonBody)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return

        val pollSock = activePollSocket
        activePollSocket = null
        if (pollSock != null) {
            runCatching { pollSock.close() }
        }

        pollThread?.interrupt()
        pollThread = null

        val exec = commandExecutor
        commandExecutor = null
        exec?.shutdownNow()

        // Yayıncı tarafındaki izleyici slotunu anında boşaltmak için en iyi çaba disconnect komutu.
        Thread({
            sendCommandBlocking("""{"type":"disconnect"}""")
        }, "OwlwatchHttpViewerBye").apply {
            isDaemon = true
            start()
        }
    }

    private fun createSocketForHost(preferWifiBinding: Boolean = true): Socket {
        val ctx = context
        if (preferWifiBinding && ctx != null && ClosedNetworkTransport.isPrivateLanIpv4(host)) {
            runCatching {
                val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val active = cm.activeNetwork
                    val activeCaps = if (active != null) cm.getNetworkCapabilities(active) else null
                    if (active != null &&
                        activeCaps != null &&
                        activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) {
                        return active.socketFactory.createSocket()
                    }
                    @Suppress("DEPRECATION")
                    for (network in cm.allNetworks.orEmpty()) {
                        val caps = cm.getNetworkCapabilities(network) ?: continue
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        ) {
                            return network.socketFactory.createSocket()
                        }
                    }
                }
            }
        }
        return Socket()
    }

    private fun formatHostHeader(): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun runPollLoop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        }
        var consecutiveErrors = 0
        val hostHeader = formatHostHeader()
        val lineBuffer = ByteArrayOutputStream(128)
        var persistentSocket: Socket? = null
        var persistentInput: BufferedInputStream? = null
        var persistentOutput: OutputStream? = null

        fun closePersistentSocket() {
            val s = persistentSocket
            persistentSocket = null
            persistentInput = null
            persistentOutput = null
            activePollSocket = null
            if (s != null) {
                runCatching { s.close() }
            }
        }

        try {
            while (running.get()) {
                try {
                    val currentSock = persistentSocket
                    if (currentSock == null || currentSock.isClosed || !currentSock.isConnected) {
                        closePersistentSocket()
                        val fresh = createSocketForHost(preferWifiBinding = (consecutiveErrors % 2 == 0))
                        activePollSocket = fresh
                        fresh.tcpNoDelay = true
                        fresh.keepAlive = true
                        fresh.soTimeout = POLL_SO_TIMEOUT_MS
                        fresh.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                        persistentSocket = fresh
                        persistentInput = BufferedInputStream(fresh.getInputStream(), SOCKET_READ_BUFFER_BYTES)
                        persistentOutput = fresh.getOutputStream()
                    }

                    val input = persistentInput ?: throw EOFException("Giriş akışı hazır değil")
                    val output = persistentOutput ?: throw EOFException("Çıkış akışı hazır değil")
                    val afterSeq = lastSeq.get()

                    val req = StringBuilder(256)
                        .append("GET /frame?afterSeq=").append(afterSeq).append("&wait=1 HTTP/1.1\r\n")
                        .append("Host: ").append(hostHeader).append("\r\n")
                        .append("X-Owl-Pin: ").append(pin).append("\r\n")
                        .append("X-Owl-Viewer-Id: ").append(viewerId).append("\r\n")
                        .append("Connection: keep-alive\r\n")
                        .append("\r\n")
                        .toString()

                    output.write(req.toByteArray(StandardCharsets.US_ASCII))
                    output.flush()

                    val statusLine = readAsciiLine(input, lineBuffer) ?: throw EOFException("Sunucu bağlantıyı kapattı")
                    val statusCode = parseStatusCode(statusLine)

                    val headers = HashMap<String, String>()
                    var headerCount = 0
                    while (headerCount < MAX_HEADERS) {
                        val line = readAsciiLine(input, lineBuffer) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val key = line.substring(0, colon).trim().lowercase(Locale.US)
                            val value = line.substring(colon + 1).trim()
                            headers[key] = value
                        }
                        headerCount++
                    }

                    val serverWantsClose = headers["connection"].equals("close", ignoreCase = true)

                    when (statusCode) {
                        200 -> {
                            val contentLength = headers["content-length"]?.toIntOrNull() ?: -1
                            if (contentLength <= 0 || contentLength > MAX_FRAME_BYTES) {
                                throw EOFException("Geçersiz kare boyutu: $contentLength")
                            }
                            val jpegBytes = ByteArray(contentLength)
                            readFully(input, jpegBytes, contentLength)

                            val seq = headers["x-owl-seq"]?.toLongOrNull() ?: (afterSeq + 1L)
                            val battery = headers["x-owl-battery"]?.toIntOrNull() ?: -1
                            val isCharging = headers["x-owl-charging"] == "1"
                            val tempC = headers["x-owl-temp"]?.takeIf { it.isNotBlank() }?.toFloatOrNull()
                            val flashOn = headers["x-owl-flash"] == "1"
                            val fps = headers["x-owl-fps"]?.toDoubleOrNull() ?: 0.0

                            lastSeq.set(seq)
                            consecutiveErrors = 0
                            if (running.get()) {
                                if (connectedNotified.compareAndSet(false, true)) {
                                    listener.onConnected()
                                }
                                listener.onFrame(jpegBytes, seq, battery, isCharging, tempC, flashOn, fps)
                            }
                            if (serverWantsClose) {
                                closePersistentSocket()
                            }
                        }

                        204 -> {
                            consecutiveErrors = 0
                            if (serverWantsClose) {
                                closePersistentSocket()
                            }
                        }

                        401 -> {
                            running.set(false)
                            listener.onUnauthorized()
                            return
                        }

                        429 -> {
                            running.set(false)
                            listener.onMaxViewersReached()
                            return
                        }

                        else -> {
                            throw EOFException("Beklenmeyen HTTP durum kodu: $statusCode")
                        }
                    }
                } catch (err: Throwable) {
                    closePersistentSocket()
                    lastSeq.set(0L)
                    if (err is Error && err !is AssertionError) throw err
                    if (!running.get()) return
                    consecutiveErrors++
                    val wasConnected = connectedNotified.get()
                    val detail = "${err.javaClass.simpleName}: ${err.message ?: "bağlantı zaman aşımı"} ($host:$port)"
                    val shouldReportError = if (wasConnected) {
                        consecutiveErrors >= 3 && (consecutiveErrors == 3 || consecutiveErrors % 3 == 0)
                    } else {
                        consecutiveErrors == 1 || consecutiveErrors % 3 == 0
                    }
                    if (shouldReportError) {
                        listener.onError(detail)
                    }
                    val backoffMs = if (wasConnected && consecutiveErrors < 3) {
                        150L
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
        } finally {
            closePersistentSocket()
        }
    }

    private fun sendCommandBlocking(jsonBody: String) {
        runCatching {
            val payload = jsonBody.toByteArray(StandardCharsets.UTF_8)
            val hostHeader = formatHostHeader()
            createSocketForHost().use { s ->
                s.tcpNoDelay = true
                s.soTimeout = COMMAND_TIMEOUT_MS
                s.connect(InetSocketAddress(host, port), COMMAND_TIMEOUT_MS)

                val req = StringBuilder(256)
                    .append("POST /command HTTP/1.1\r\n")
                    .append("Host: ").append(hostHeader).append("\r\n")
                    .append("X-Owl-Pin: ").append(pin).append("\r\n")
                    .append("X-Owl-Viewer-Id: ").append(viewerId).append("\r\n")
                    .append("Content-Type: application/json\r\n")
                    .append("Content-Length: ").append(payload.size).append("\r\n")
                    .append("Connection: close\r\n")
                    .append("\r\n")
                    .toString()

                val out = s.getOutputStream()
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()

                val input = BufferedInputStream(s.getInputStream(), 1024)
                readAsciiLine(input, ByteArrayOutputStream(128))
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) throw EOFException("Akış beklenmedik biçimde sonlandı")
            offset += read
        }
    }

    private fun readAsciiLine(input: InputStream, baos: ByteArrayOutputStream): String? {
        baos.reset()
        var prev = -1
        var count = 0
        while (count < MAX_LINE_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val raw = baos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
            prev = b
            count++
        }
        return baos.toString(StandardCharsets.US_ASCII.name())
    }

    private fun parseStatusCode(statusLine: String): Int {
        val parts = statusLine.trim().split(" ")
        return parts.getOrNull(1)?.toIntOrNull() ?: -1
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val POLL_SO_TIMEOUT_MS = 8_000
        private const val COMMAND_TIMEOUT_MS = 2_500
        private const val MAX_HEADERS = 48
        private const val MAX_LINE_BYTES = 2048
        private const val MAX_FRAME_BYTES = 4_000_000
        private const val SOCKET_READ_BUFFER_BYTES = 32 * 1024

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

            // 1. Önce [IPv6]:port
            IPV6_BRACKET_REGEX.find(cleaned)?.let { match ->
                val hostPart = match.groupValues[1]
                val portStr = match.groupValues[2]
                val portPart = if (portStr.isNotEmpty()) portStr.toIntOrNull() ?: return null else defaultPort
                return if (portPart in 1..65535) Pair(hostPart, portPart) else null
            }

            // 2. IPv4[:port] (paylaşılmış metin veya URL içinde dahi yakalar)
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

            // 3. Alan adı[:port]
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
