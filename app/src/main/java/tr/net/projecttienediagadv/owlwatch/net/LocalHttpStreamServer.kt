package tr.net.projecttienediagadv.owlwatch.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Kapalı Devre (LAN) ve doğrudan Uzak IP:Port bağlantıları için saf JVM HTTP/1.1 kamera akış sunucusu.
 *
 * - `GET /frame?afterSeq=<n>&wait=1`: Long-poll destekli canlı JPEG kare dağıtımı (20+ FPS).
 * - `POST /command`: İzleyiciden gelen `flash`, `quality`, `disconnect` JSON komutlarını işler.
 * - Tüm istekler `X-Owl-Pin` başlığı veya `?pin=` sorgu parametresi ile sabit zamanlı doğrulanır.
 */
class LocalHttpStreamServer(
    private val listener: Listener? = null
) {

    sealed class Command {
        data class Flash(val enabled: Boolean) : Command()
        data class Quality(val preset: String) : Command()
        data object Disconnect : Command()
    }

    interface Listener {
        fun onViewersChanged(viewerIps: List<String>) {}
        fun onCommand(command: Command) {}
        fun onError(message: String) {}
    }

    private data class FrameSnapshot(
        val seq: Long,
        val jpegBytes: ByteArray,
        val battery: Int,
        val isCharging: Boolean,
        val tempC: Float?,
        val flashOn: Boolean,
        val mode: String
    )

    private val running = AtomicBoolean(false)
    private val seqCounter = AtomicLong(0L)
    private val listenerLock = Any()
    private val clientSockets = mutableSetOf<Socket>()
    private val frameLock = Object()
    private data class ViewerSlot(val ip: String, val lastSeenMs: Long)

    private val activeViewers = mutableMapOf<String, ViewerSlot>()

    @Volatile
    private var activeViewerCountCache: Int = 0

    @Volatile
    private var activePort: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT

    private var lastReportedViewers: List<String> = emptyList()

    @Volatile
    private var lastViewerPruneMs: Long = viewerTimeMs()

    @Volatile
    private var activePin: String = ""

    @Volatile
    private var localBroadcastId: String? = null

    @Volatile
    private var latestFrame: FrameSnapshot? = null

    @Volatile
    private var currentFps: Double = 0.0

    private var fpsWindowStartMs: Long = 0L
    private var fpsWindowFrames: Int = 0

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerExecutor: ExecutorService? = null

    fun isRunning(): Boolean = running.get()

    fun setLocalBroadcastId(id: String?) {
        require(id == null || LanBroadcastIdentity.isValidId(id))
        localBroadcastId = id
    }

    fun getActiveViewerCount(): Int = if (running.get()) activeViewerCountCache else 0

    /**
     * Belirtilen TCP portunda PIN korumalı HTTP/1.1 akış sunucusunu başlatır.
     */
    fun start(port: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT, pin: String, broadcastId: String? = null) {
        require(port in ClosedNetworkTransport.MIN_PORT..ClosedNetworkTransport.MAX_PORT) {
            "Geçersiz port: $port"
        }
        require(pin.isNotBlank()) { "PIN boş olamaz." }

        stop()

        activePin = pin.trim()
        setLocalBroadcastId(broadcastId)
        activePort = port
        seqCounter.set(0L)
        latestFrame = null
        currentFps = 0.0
        fpsWindowStartMs = System.currentTimeMillis()
        fpsWindowFrames = 0
        lastViewerPruneMs = viewerTimeMs()

        val initialSocket = try {
            openListener()
        } catch (err: Exception) {
            listener?.onError("Yerel akış sunucusu port $port üzerinde açılamadı: ${err.message}")
            return
        }

        val executor = Executors.newCachedThreadPool()
        synchronized(listenerLock) {
            serverSocket = initialSocket
            workerExecutor = executor
            running.set(true)
        }

        val thread = Thread({
            while (workerExecutor === executor) {
                val currentServer = try {
                    synchronized(listenerLock) {
                        if (workerExecutor !== executor) return@Thread
                        serverSocket ?: openListener().also { serverSocket = it }
                    }
                } catch (err: Exception) {
                    listener?.onError("Sunucu yeniden bağlama hatası: ${err.message}")
                    try {
                        Thread.sleep(LISTENER_RETRY_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                try {
                    handleAcceptedClient(currentServer, currentServer.accept(), executor)
                } catch (err: Exception) {
                    val failed = synchronized(listenerLock) {
                        if (serverSocket !== currentServer) false
                        else {
                            closeListenerLocked()
                            true
                        }
                    }
                    if (failed && workerExecutor === executor) {
                        listener?.onError("Bağlantı kabul hatası: ${err.message}")
                        try {
                            Thread.sleep(LISTENER_RETRY_MS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
        }, "OwlwatchLocalHttpAccept").apply {
            isDaemon = true
            start()
        }
        acceptThread = thread
    }

    /** Interrupt accept so the server binds a fresh socket after Wi-Fi recovers. */
    internal fun reopenListener() = synchronized(listenerLock) {
        if (running.get()) {
            closeListenerLocked()
            closeClientsLocked()
        }
    }

    private fun handleAcceptedClient(server: ServerSocket, client: Socket, executor: ExecutorService) {
        synchronized(listenerLock) {
            if (serverSocket !== server) {
                client.close()
                return
            }
            clientSockets.add(client)
            executor.execute {
                try {
                    handleClient(client)
                } finally {
                    synchronized(listenerLock) { clientSockets.remove(client) }
                }
            }
        }
    }

    private fun openListener(): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.receiveBufferSize = 65_536
            socket.bind(InetSocketAddress(activePort))
            return socket
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }

    private fun closeListenerLocked() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun closeClientsLocked() {
        clientSockets.forEach { client -> runCatching { client.close() } }
        clientSockets.clear()
    }

    internal fun clearFrame() = synchronized(frameLock) {
        latestFrame = null
        currentFps = 0.0
        fpsWindowFrames = 0
        fpsWindowStartMs = System.currentTimeMillis()
    }

    internal fun expireViewers() = pruneAndNotifyViewers()

    /**
     * Yeni yakalanan JPEG karesini yayınlar ve long-poll bekleyen tüm izleyicileri anında uyandırır.
     */
    fun publishFrame(
        jpegBytes: ByteArray,
        battery: Int,
        isCharging: Boolean,
        tempC: Float?,
        flashOn: Boolean,
        mode: String
    ) {
        if (!running.get()) return
        val nextSeq = seqCounter.incrementAndGet()
        val nowMs = System.currentTimeMillis()

        val snapshot = FrameSnapshot(
            seq = nextSeq,
            jpegBytes = jpegBytes,
            battery = battery,
            isCharging = isCharging,
            tempC = tempC,
            flashOn = flashOn,
            mode = mode
        )

        synchronized(frameLock) {
            fpsWindowFrames++
            val elapsedMs = nowMs - fpsWindowStartMs
            if (elapsedMs >= 1_000L) {
                currentFps = (fpsWindowFrames * 1000.0) / elapsedMs.toDouble()
                fpsWindowStartMs = nowMs
                fpsWindowFrames = 0
            }
            latestFrame = snapshot
            frameLock.notifyAll()
        }

        val viewerTimeMs = viewerTimeMs()
        if (viewerTimeMs - lastViewerPruneMs >= VIEWER_PRUNE_INTERVAL_MS) {
            lastViewerPruneMs = viewerTimeMs
            pruneAndNotifyViewers()
        }
    }

    /**
     * Sunucuyu, aktif soketleri ve bekleyen izleyicileri temiz biçimde durdurur.
     */
    fun stop() {
        val exec = synchronized(listenerLock) {
            running.set(false)
            closeListenerLocked()
            closeClientsLocked()
            workerExecutor.also { workerExecutor = null }
        }

        synchronized(frameLock) {
            frameLock.notifyAll()
        }

        acceptThread?.interrupt()
        acceptThread = null
        exec?.shutdownNow()

        synchronized(activeViewers) {
            activeViewers.clear()
            notifyViewersLocked()
        }
        clearFrame()
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = CLIENT_SO_TIMEOUT_MS
                socket.tcpNoDelay = true
                socket.keepAlive = true
                runCatching { socket.trafficClass = 0x10 }

                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                val viewerIp = socket.inetAddress?.hostAddress ?: "unknown"

                while (running.get() && !socket.isClosed) {
                    val requestLine = readAsciiLine(input) ?: break
                    if (requestLine.isBlank()) continue

                    val parts = requestLine.split(" ")
                    if (parts.size < 2) {
                        writeJsonResponse(output, 400, "Bad Request", """{"error":"bad_request"}""", keepAlive = false)
                        break
                    }
                    val method = parts[0].uppercase(Locale.US)
                    val rawTarget = parts[1]

                    val headers = HashMap<String, String>()
                    var headerCount = 0
                    while (headerCount < MAX_HEADERS) {
                        val line = readAsciiLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val key = line.substring(0, colon).trim().lowercase(Locale.US)
                            val value = line.substring(colon + 1).trim()
                            headers[key] = value
                        }
                        headerCount++
                    }

                    val wantsClose = headers["connection"].equals("close", ignoreCase = true)
                    val qIndex = rawTarget.indexOf('?')
                    val path = if (qIndex >= 0) rawTarget.substring(0, qIndex) else rawTarget
                    val queryParams = if (qIndex >= 0) parseQueryParams(rawTarget.substring(qIndex + 1)) else emptyMap()

                    val requestedId = headers[LanBroadcastIdentity.ID_HEADER.lowercase(Locale.ROOT)]
                    if (requestedId != null && requestedId != localBroadcastId) {
                        writeJsonResponse(
                            output, LanBroadcastIdentity.ID_MISMATCH, "Conflict",
                            """{"error":"broadcast_id_changed"}""", keepAlive = false
                        )
                        break
                    }
                    val suppliedPin = if (requestedId != null) {
                        headers[LanBroadcastIdentity.PASSWORD_HEADER.lowercase(Locale.ROOT)]
                            ?.let(LanBroadcastIdentity::decodePassword).orEmpty()
                    } else {
                        headers["x-owl-pin"] ?: queryParams["pin"] ?: ""
                    }
                    if (!constantTimeEquals(activePin, suppliedPin)) {
                        writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""", keepAlive = false)
                        break
                    }

                    val viewerId = headers["x-owl-viewer-id"]?.takeIf { it.isNotBlank() } ?: viewerIp
                    if (!tryAcquireOrRefreshViewer(viewerId, viewerIp)) {
                        writeJsonResponse(
                            output,
                            429,
                            "Too Many Requests",
                            """{"error":"max_viewers_reached","maxViewers":$MAX_CONCURRENT_VIEWERS}""",
                            keepAlive = false
                        )
                        break
                    }

                    val shouldClose = when {
                        method == "GET" && path == "/frame" -> {
                            handleGetFrame(queryParams, output, keepAlive = !wantsClose)
                            wantsClose
                        }

                        method == "POST" && path == "/command" -> {
                            handlePostCommand(viewerId, headers, input, output, keepAlive = !wantsClose)
                        }

                        else -> {
                            writeJsonResponse(output, 404, "Not Found", """{"error":"not_found"}""", keepAlive = false)
                            true
                        }
                    }

                    if (shouldClose) break
                }
            }
        } catch (_: Exception) {
            // İstemci bağlantıyı erken kapattı veya zaman aşımı oluştu.
        }
    }

    private fun handleGetFrame(
        queryParams: Map<String, String>,
        output: OutputStream,
        keepAlive: Boolean
    ) {
        val afterSeq = queryParams["afterSeq"]?.toLongOrNull() ?: 0L
        val waitParam = queryParams["wait"]
        val shouldWait = waitParam == "1" || waitParam.equals("true", ignoreCase = true)

        var frame: FrameSnapshot?
        synchronized(frameLock) {
            frame = latestFrame
            if (shouldWait && (frame == null || (afterSeq > 0L && (frame?.seq ?: 0L) == afterSeq))) {
                val deadline = System.currentTimeMillis() + LONG_POLL_TIMEOUT_MS
                while (running.get() && (latestFrame == null || (afterSeq > 0L && (latestFrame?.seq ?: 0L) == afterSeq))) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    try {
                        frameLock.wait(remaining)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                frame = latestFrame
            }
        }

        val connHeader = if (keepAlive) {
            "Connection: keep-alive\r\nKeep-Alive: timeout=10\r\n"
        } else {
            "Connection: close\r\n"
        }

        val ready = frame
        if (ready == null || (afterSeq > 0L && ready.seq == afterSeq)) {
            val noContent = "HTTP/1.1 204 No Content\r\n" +
                connHeader +
                "Cache-Control: no-store\r\n" +
                "\r\n"
            output.write(noContent.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            return
        }

        val tempHeader = ready.tempC?.let { String.format(Locale.US, "%.1f", it) } ?: ""
        val fpsHeader = String.format(Locale.US, "%.1f", currentFps)
        val headerText = StringBuilder(288)
            .append("HTTP/1.1 200 OK\r\n")
            .append("Content-Type: image/jpeg\r\n")
            .append("Content-Length: ").append(ready.jpegBytes.size).append("\r\n")
            .append(connHeader)
            .append("Cache-Control: no-store\r\n")
            .append("X-Owl-Seq: ").append(ready.seq).append("\r\n")
            .append("X-Owl-Battery: ").append(ready.battery).append("\r\n")
            .append("X-Owl-Charging: ").append(if (ready.isCharging) "1" else "0").append("\r\n")
            .append("X-Owl-Temp: ").append(tempHeader).append("\r\n")
            .append("X-Owl-Flash: ").append(if (ready.flashOn) "1" else "0").append("\r\n")
            .append("X-Owl-Mode: ").append(ready.mode).append("\r\n")
            .append("X-Owl-Fps: ").append(fpsHeader).append("\r\n")
            .append("\r\n")
            .toString()

        output.write(headerText.toByteArray(StandardCharsets.US_ASCII))
        output.write(ready.jpegBytes)
        output.flush()
    }

    private fun handlePostCommand(
        viewerId: String,
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        keepAlive: Boolean
    ): Boolean {
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_COMMAND_BODY_BYTES) ?: 0
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        val body = String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8)
        val command = parseCommandJson(body)
        return when (command) {
            is Command.Disconnect -> {
                synchronized(activeViewers) {
                    activeViewers.remove(viewerId)
                    notifyViewersLocked()
                }
                writeJsonResponse(output, 200, "OK", """{"ok":true}""", keepAlive = false)
                true
            }

            null -> {
                writeJsonResponse(output, 200, "OK", """{"ok":true}""", keepAlive = keepAlive)
                !keepAlive
            }

            else -> {
                listener?.onCommand(command)
                writeJsonResponse(output, 200, "OK", """{"ok":true}""", keepAlive = keepAlive)
                !keepAlive
            }
        }
    }

    private fun tryAcquireOrRefreshViewer(viewerId: String, ip: String): Boolean {
        synchronized(activeViewers) {
            if (!running.get()) return false
            val nowMs = viewerTimeMs()
            removeExpiredViewersLocked(nowMs)
            if (!activeViewers.containsKey(viewerId) && activeViewers.size >= MAX_CONCURRENT_VIEWERS) {
                return false
            }
            activeViewers[viewerId] = ViewerSlot(ip = ip, lastSeenMs = nowMs)
            notifyViewersLocked()
        }
        return true
    }

    private fun pruneAndNotifyViewers() = synchronized(activeViewers) {
        removeExpiredViewersLocked(viewerTimeMs())
        notifyViewersLocked()
    }

    private fun removeExpiredViewersLocked(nowMs: Long) {
        val cutoff = nowMs - VIEWER_EXPIRY_MS
        activeViewers.entries.removeIf { it.value.lastSeenMs < cutoff }
    }

    private fun notifyViewersLocked() {
        activeViewerCountCache = activeViewers.size
        val currentList = activeViewers.values.map { it.ip }.sorted()
        if (currentList != lastReportedViewers) {
            lastReportedViewers = currentList
            listener?.onViewersChanged(currentList)
        }
    }

    private fun viewerTimeMs(): Long = System.nanoTime() / 1_000_000L

    private fun writeJsonResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        json: String,
        keepAlive: Boolean = false
    ) {
        val body = json.toByteArray(StandardCharsets.UTF_8)
        val connHeader = if (keepAlive) {
            "Connection: keep-alive\r\nKeep-Alive: timeout=10\r\n"
        } else {
            "Connection: close\r\n"
        }
        val header = "HTTP/1.1 $statusCode $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\n" +
            connHeader +
            "Cache-Control: no-store\r\n" +
            "\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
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

    companion object {
        private const val LONG_POLL_TIMEOUT_MS = 2_500L
        private const val CLIENT_SO_TIMEOUT_MS = 15_000
        const val MAX_CONCURRENT_VIEWERS = 5
        private const val VIEWER_EXPIRY_MS = 15_000L
        private const val VIEWER_PRUNE_INTERVAL_MS = 2_000L
        private const val LISTENER_RETRY_MS = 500L
        private const val MAX_HEADERS = 48
        private const val MAX_LINE_BYTES = 2048
        private const val MAX_COMMAND_BODY_BYTES = 512

        private val TYPE_REGEX = Regex(""""type"\s*:\s*"([^"]+)"""")
        private val ENABLED_REGEX = Regex(""""enabled"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        private val PRESET_REGEX = Regex(""""preset"\s*:\s*"([^"]+)"""")

        internal fun constantTimeEquals(expected: String, actual: String): Boolean {
            if (expected.isEmpty() || actual.isEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(StandardCharsets.UTF_8),
                actual.toByteArray(StandardCharsets.UTF_8)
            )
        }

        internal fun parseQueryParams(query: String): Map<String, String> {
            if (query.isBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (pair in query.split("&")) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val key = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }
                        .getOrDefault(pair.substring(0, eq))
                    val value = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }
                        .getOrDefault(pair.substring(eq + 1))
                    map[key] = value
                }
            }
            return map
        }

        internal fun parseCommandJson(body: String): Command? {
            val type = TYPE_REGEX.find(body)?.groupValues?.getOrNull(1)?.lowercase(Locale.US) ?: return null
            return when (type) {
                "flash" -> {
                    val enabled = ENABLED_REGEX.find(body)?.groupValues?.getOrNull(1)
                        ?.equals("true", ignoreCase = true) ?: false
                    Command.Flash(enabled)
                }

                "quality" -> {
                    val preset = PRESET_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: "hd"
                    Command.Quality(preset)
                }

                "disconnect" -> Command.Disconnect
                else -> null
            }
        }
    }
}
