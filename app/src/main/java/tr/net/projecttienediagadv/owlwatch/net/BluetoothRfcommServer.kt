package tr.net.projecttienediagadv.owlwatch.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Windows Owlwatch ile birebir uyumlu `"OWBT"` ikili çerçeve protokolünü kullanan
 * Bluetooth Classic RFCOMM (SPP) yayın sunucusu.
 *
 * Çerçeve biçimi:
 * `[4 bayt ASCII "OWBT"] [1 bayt tür: 0x01=JPEG, 0x02=TelemetryJSON, 0x03=CommandJSON] [3 bayt BE uint24 uzunluk] [yük]`
 */
class BluetoothRfcommServer(
    private val context: Context,
    private val listener: Listener? = null
) {

    sealed class Command {
        data class Flash(val enabled: Boolean) : Command()
        data class Quality(val preset: String) : Command()
        data object Disconnect : Command()
    }

    interface Listener {
        fun onViewersChanged(names: List<String>) {}
        fun onCommand(command: Command) {}
        fun onError(message: String) {}
    }

    private class ClientSession(
        val socket: BluetoothSocket,
        val displayName: String
    ) {
        val writeLock = Any()
        val closed = AtomicBoolean(false)

        fun closeSafely() {
            if (closed.compareAndSet(false, true)) {
                runCatching { socket.close() }
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val frameWriteInFlight = AtomicBoolean(false)
    private val sessions = CopyOnWriteArrayList<ClientSession>()

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var writerExecutor: ExecutorService? = null

    @Volatile
    private var readerExecutor: ExecutorService? = null

    @Volatile
    private var lastFrameSentMs: Long = 0L

    @Volatile
    private var lastTelemetrySentMs: Long = 0L

    @Volatile
    private var currentFps: Double = 0.0

    private var fpsWindowStartMs: Long = 0L
    private var fpsWindowFrames: Int = 0

    fun isRunning(): Boolean = running.get()

    fun getActiveViewerCount(): Int = if (running.get()) sessions.size else 0

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        stop()

        val btManager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            listener?.onError("Bluetooth kapalı veya bu cihazda kullanılamıyor.")
            return false
        }

        val srvSocket = try {
            adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
        } catch (sec: SecurityException) {
            listener?.onError("Bluetooth bağlantı izni eksik: ${sec.message ?: "BLUETOOTH_CONNECT gerekli"}")
            return false
        } catch (err: Exception) {
            listener?.onError("Bluetooth RFCOMM sunucusu başlatılamadı: ${err.message}")
            return false
        }

        serverSocket = srvSocket
        writerExecutor = Executors.newSingleThreadExecutor()
        readerExecutor = Executors.newCachedThreadPool()
        lastFrameSentMs = 0L
        lastTelemetrySentMs = 0L
        currentFps = 0.0
        fpsWindowStartMs = SystemClock.elapsedRealtime()
        fpsWindowFrames = 0
        running.set(true)

        val thread = Thread({
            while (running.get()) {
                try {
                    val clientSocket = srvSocket.accept() ?: continue
                    onClientConnected(clientSocket)
                } catch (sec: SecurityException) {
                    if (running.get()) {
                        listener?.onError("Bluetooth erişim izni kesildi: ${sec.message}")
                    }
                    break
                } catch (err: Exception) {
                    if (running.get()) {
                        listener?.onError("Bluetooth kabul hatası: ${err.message}")
                    }
                    break
                }
            }
        }, "OwlwatchBtRfcommAccept").apply {
            isDaemon = true
            start()
        }
        acceptThread = thread
        return true
    }

    /**
     * SD için 5 FPS (200 ms), HD için 3 FPS (333 ms) hız sınırlamasıyla JPEG karesi ve
     * periyodik pil telemetrisi JSON paketini bağlı Bluetooth izleyicilere gönderir.
     */
    fun publishFrame(
        jpegBytes: ByteArray,
        battery: Int,
        isCharging: Boolean,
        tempC: Float?,
        flashOn: Boolean,
        mode: String
    ) {
        if (!running.get() || sessions.isEmpty()) return
        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_PAYLOAD_BYTES) return

        val nowMs = SystemClock.elapsedRealtime()
        val isHd = mode.equals("hd", ignoreCase = true) || mode.equals("fhd", ignoreCase = true)
        val minIntervalMs = if (isHd) HD_MIN_INTERVAL_MS else SD_MIN_INTERVAL_MS
        if (nowMs - lastFrameSentMs < minIntervalMs) return
        if (!frameWriteInFlight.compareAndSet(false, true)) return

        lastFrameSentMs = nowMs
        val sendTelemetryNow = (nowMs - lastTelemetrySentMs) >= TELEMETRY_INTERVAL_MS
        if (sendTelemetryNow) {
            lastTelemetrySentMs = nowMs
        }

        val executor = writerExecutor
        if (executor == null || executor.isShutdown) {
            frameWriteInFlight.set(false)
            return
        }

        executor.execute {
            try {
                fpsWindowFrames++
                val elapsed = SystemClock.elapsedRealtime() - fpsWindowStartMs
                if (elapsed >= 1_000L) {
                    currentFps = (fpsWindowFrames * 1000.0) / elapsed.toDouble()
                    fpsWindowStartMs = SystemClock.elapsedRealtime()
                    fpsWindowFrames = 0
                }

                val jpegPacket = buildPacket(TYPE_JPEG, jpegBytes)
                val telemetryPacket = if (sendTelemetryNow) {
                    val tempPart = tempC?.let { String.format(Locale.US, "%.1f", it) } ?: "null"
                    val fpsPart = String.format(Locale.US, "%.1f", currentFps)
                    val safeMode = mode.replace("\"", "")
                    val json = """{"battery":$battery,"charging":$isCharging,"tempC":$tempPart,"flash":$flashOn,"mode":"$safeMode","fps":$fpsPart}"""
                    buildPacket(TYPE_TELEMETRY_JSON, json.toByteArray(StandardCharsets.UTF_8))
                } else {
                    null
                }

                var removedAny = false
                for (session in sessions) {
                    if (session.closed.get()) continue
                    val ok = writePacketToSession(session, jpegPacket) &&
                        (telemetryPacket == null || writePacketToSession(session, telemetryPacket))
                    if (!ok) {
                        session.closeSafely()
                        sessions.remove(session)
                        removedAny = true
                    }
                }
                if (removedAny) {
                    notifyViewersChanged()
                }
            } finally {
                frameWriteInFlight.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)

        val srv = serverSocket
        serverSocket = null
        if (srv != null) {
            runCatching { srv.close() }
        }

        acceptThread?.interrupt()
        acceptThread = null

        for (session in sessions) {
            session.closeSafely()
        }
        val hadViewers = sessions.isNotEmpty()
        sessions.clear()
        if (hadViewers) {
            notifyViewersChanged()
        }

        writerExecutor?.shutdownNow()
        writerExecutor = null
        readerExecutor?.shutdownNow()
        readerExecutor = null
        frameWriteInFlight.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun onClientConnected(socket: BluetoothSocket) {
        val remoteName = runCatching { socket.remoteDevice?.name }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: runCatching { socket.remoteDevice?.address }.getOrNull()
            ?: "Bluetooth İzleyici"

        val session = ClientSession(socket, remoteName)
        sessions.add(session)
        notifyViewersChanged()

        readerExecutor?.execute {
            runClientReadLoop(session)
        }
    }

    private fun runClientReadLoop(session: ClientSession) {
        try {
            val input = BufferedInputStream(session.socket.inputStream)
            val header = ByteArray(HEADER_SIZE)
            while (running.get() && !session.closed.get()) {
                readFully(input, header, HEADER_SIZE)
                if (header[0] != MAGIC_0 || header[1] != MAGIC_1 ||
                    header[2] != MAGIC_2 || header[3] != MAGIC_3
                ) {
                    break
                }
                val type = header[4].toInt() and 0xFF
                val payloadLen = ((header[5].toInt() and 0xFF) shl 16) or
                    ((header[6].toInt() and 0xFF) shl 8) or
                    (header[7].toInt() and 0xFF)
                if (payloadLen < 0 || payloadLen > MAX_COMMAND_BYTES) {
                    break
                }
                val payload = ByteArray(payloadLen)
                if (payloadLen > 0) {
                    readFully(input, payload, payloadLen)
                }
                if (type == TYPE_COMMAND_JSON) {
                    val json = String(payload, StandardCharsets.UTF_8)
                    val cmd = parseCommandJson(json)
                    if (cmd != null) {
                        listener?.onCommand(cmd)
                    }
                }
            }
        } catch (_: Exception) {
            // İstemci bağlantısı kapandı.
        } finally {
            session.closeSafely()
            if (sessions.remove(session)) {
                notifyViewersChanged()
            }
        }
    }

    private fun writePacketToSession(session: ClientSession, packet: ByteArray): Boolean {
        return try {
            synchronized(session.writeLock) {
                val out = session.socket.outputStream
                out.write(packet)
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun notifyViewersChanged() {
        val names = sessions.map { it.displayName }
        listener?.onViewersChanged(names)
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) throw EOFException("Bluetooth akışı kapandı")
            offset += read
        }
    }

    companion object {
        const val SERVICE_NAME = "OwlwatchBT"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        const val TYPE_JPEG = 0x01
        const val TYPE_TELEMETRY_JSON = 0x02
        const val TYPE_COMMAND_JSON = 0x03

        private const val MAGIC_0: Byte = 'O'.code.toByte()
        private const val MAGIC_1: Byte = 'W'.code.toByte()
        private const val MAGIC_2: Byte = 'B'.code.toByte()
        private const val MAGIC_3: Byte = 'T'.code.toByte()

        private const val HEADER_SIZE = 8
        private const val MAX_PAYLOAD_BYTES = 1_500_000
        private const val MAX_COMMAND_BYTES = 4_096
        private const val SD_MIN_INTERVAL_MS = 200L
        private const val HD_MIN_INTERVAL_MS = 333L
        private const val TELEMETRY_INTERVAL_MS = 2_000L

        private val TYPE_REGEX = Regex(""""type"\s*:\s*"([^"]+)"""")
        private val ENABLED_REGEX = Regex(""""enabled"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        private val PRESET_REGEX = Regex(""""preset"\s*:\s*"([^"]+)"""")

        internal fun buildPacket(type: Int, payload: ByteArray): ByteArray {
            val len = payload.size
            val packet = ByteArray(HEADER_SIZE + len)
            packet[0] = MAGIC_0
            packet[1] = MAGIC_1
            packet[2] = MAGIC_2
            packet[3] = MAGIC_3
            packet[4] = (type and 0xFF).toByte()
            packet[5] = ((len ushr 16) and 0xFF).toByte()
            packet[6] = ((len ushr 8) and 0xFF).toByte()
            packet[7] = (len and 0xFF).toByte()
            System.arraycopy(payload, 0, packet, HEADER_SIZE, len)
            return packet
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
                        ?.takeIf { it.isNotEmpty() } ?: "sd"
                    Command.Quality(preset)
                }

                "disconnect" -> Command.Disconnect
                else -> null
            }
        }
    }
}
