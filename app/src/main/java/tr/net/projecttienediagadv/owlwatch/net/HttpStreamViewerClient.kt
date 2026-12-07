package tr.net.projecttienediagadv.owlwatch.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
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
 * - Özel LAN IPv4 adreslerinde aynı `/24` alt ağındaki (VPN hariç) Wi-Fi ağına bağlanır.
 * - Tek kalıcı TCP soketi (`Connection: keep-alive`) kullanır; sunucu kaynaklı boşta kapanmaları
 *   Windows `SocketsHttpHandler` gibi tek seferlik şeffaf yenilemeyle (hata saymadan) atlatır.
 */
class HttpStreamViewerClient(
    host: String,
    port: Int,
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

    @Volatile
    private var currentHost: String = host

    @Volatile
    private var currentPort: Int = port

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

    /**
     * Yayıncı cihazın yerel IP/Port'u değiştiğinde (ör. Wi-Fi re-DHCP) hedefi anlık günceller,
     * sıra numarasını sıfırlar ve bekleyen soketi kapatarak yeni hedefe derhal bağlanır.
     */
    fun updateEndpoint(newHost: String, newPort: Int) {
        val cleanedHost = newHost.trim().removePrefix("/")
        if (cleanedHost.isEmpty() || newPort !in 1..65535) return
        currentHost = cleanedHost
        currentPort = newPort
        lastSeq.set(0L)
        val stalled = activePollSocket
        if (stalled != null) {
            runCatching { stalled.close() }
        }
    }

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

    private fun createSocketForHost(targetHost: String): Socket {
        val ctx = context
        if (ctx != null && ClosedNetworkTransport.isPrivateLanIpv4(targetHost)) {
            runCatching {
                val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val targetPrefix24 = extractIpv4Slash24Prefix(targetHost)
                    val wifiNetworks = mutableListOf<Network>()

                    @Suppress("DEPRECATION")
                    for (network in cm.allNetworks.orEmpty()) {
                        val caps = cm.getNetworkCapabilities(network) ?: continue
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                        ) {
                            wifiNetworks.add(network)
                        }
                    }

                    // 1. Aynı /24 alt ağındaki Wi-Fi ağı
                    if (targetPrefix24 != null) {
                        for (net in wifiNetworks) {
                            val linkProps = cm.getLinkProperties(net) ?: continue
                            val sameSubnet = linkProps.linkAddresses.any { la ->
                                val addr = la.address
                                addr is Inet4Address &&
                                    extractIpv4Slash24Prefix(addr.hostAddress.orEmpty()) == targetPrefix24
                            }
                            if (sameSubnet) {
                                return net.socketFactory.createSocket()
                            }
                        }
                    }

                    // 2. activeNetwork Wi-Fi ise onu kullan
                    val active = cm.activeNetwork
                    if (active != null && wifiNetworks.contains(active)) {
                        return active.socketFactory.createSocket()
                    }

                    // 3. Herhangi bir kısıtlamasız, VPN olmayan Wi-Fi ağı
                    wifiNetworks.firstOrNull()?.let { net ->
                        return net.socketFactory.createSocket()
                    }
                }
            }
        }
        return Socket()
    }

    private fun formatHostHeader(targetHost: String, targetPort: Int): String =
        if (targetHost.contains(':')) "[$targetHost]:$targetPort" else "$targetHost:$targetPort"

    private fun runPollLoop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        }
        var consecutiveErrors = 0
        val lineBuffer = ByteArrayOutputStream(128)
        var persistentSocket: Socket? = null
        var persistentInput: BufferedInputStream? = null
        var persistentOutput: OutputStream? = null
        var connectedHost = ""
        var connectedPort = -1
        var recycledOnce = false

        fun closePersistentSocket() {
            val s = persistentSocket
            persistentSocket = null
            persistentInput = null
            persistentOutput = null
            activePollSocket = null
            connectedHost = ""
            connectedPort = -1
            if (s != null) {
                runCatching { s.close() }
            }
        }

        try {
            while (running.get()) {
                val targetHost = currentHost
                val targetPort = currentPort
                val hostHeader = formatHostHeader(targetHost, targetPort)
                var reusedSocket = false

                try {
                    val currentSock = persistentSocket
                    val endpointChanged = connectedHost != targetHost || connectedPort != targetPort
                    if (currentSock == null || currentSock.isClosed || !currentSock.isConnected || endpointChanged) {
                        closePersistentSocket()
                        val fresh = createSocketForHost(targetHost)
                        activePollSocket = fresh
                        fresh.tcpNoDelay = true
                        fresh.keepAlive = true
                        fresh.soTimeout = POLL_SO_TIMEOUT_MS
                        fresh.connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
                        persistentSocket = fresh
                        persistentInput = BufferedInputStream(fresh.getInputStream(), SOCKET_READ_BUFFER_BYTES)
                        persistentOutput = fresh.getOutputStream()
                        connectedHost = targetHost
                        connectedPort = targetPort
                        reusedSocket = false
                    } else {
                        reusedSocket = true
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

                    val statusLine = try {
                        readAsciiLine(input, lineBuffer)
                    } catch (eof: EOFException) {
                        if (reusedSocket && !recycledOnce) {
                            recycledOnce = true
                            closePersistentSocket()
                            continue
                        }
                        throw eof
                    }
                    if (statusLine == null) {
                        if (reusedSocket && !recycledOnce) {
                            recycledOnce = true
                            closePersistentSocket()
                            continue
                        }
                        throw EOFException("Sunucu bağlantıyı kapattı")
                    }
                    recycledOnce = false

                    val statusCode = parseStatusCode(statusLine)

                    val headers = HashMap<String, String>()
                    var headerCount = 0
                    while (headerCount < MAX_HEADERS) {
                        val line = readAsciiLine(input, lineBuffer)
                            ?: throw EOFException("Başlık okunurken bağlantı kapandı")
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
                    recycledOnce = false
                    if (err is Error && err !is AssertionError) throw err
                    if (!running.get()) return
                    // Hedef anlık değiştiyse yeni hedefe hemen bağlan, hata sayma.
                    if (currentHost != targetHost || currentPort != targetPort) {
                        lastSeq.set(0L)
                        continue
                    }
                    lastSeq.set(0L)
                    consecutiveErrors++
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
        val targetHost = currentHost
        val targetPort = currentPort
        runCatching {
            val payload = jsonBody.toByteArray(StandardCharsets.UTF_8)
            val hostHeader = formatHostHeader(targetHost, targetPort)
            createSocketForHost(targetHost).use { s ->
                s.tcpNoDelay = true
                s.soTimeout = COMMAND_TIMEOUT_MS
                s.connect(InetSocketAddress(targetHost, targetPort), COMMAND_TIMEOUT_MS)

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

        private fun extractIpv4Slash24Prefix(ip: String): String? {
            val parts = ip.trim().removePrefix("/").split(".")
            if (parts.size != 4) return null
            if (parts.any { it.toIntOrNull() !in 0..255 }) return null
            return "${parts[0]}.${parts[1]}.${parts[2]}"
        }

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
