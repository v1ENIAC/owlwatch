package tr.net.projecttienediagadv.owlwatch.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Eşleşmiş Bluetooth Classic (SPP RFCOMM) yayıncı cihazına bağlanıp
 * `"OWBT"` ikili çerçeve protokolüyle canlı JPEG kareleri ve telemetri alan izleyici istemcisi.
 */
class BluetoothStreamViewerClient(
    private val context: Context,
    private val targetDeviceNameOrAddress: String,
    private val listener: Listener
) {

    interface Listener {
        fun onFrame(jpegBytes: ByteArray)
        fun onTelemetry(battery: Int, isCharging: Boolean, tempC: Float?, flashOn: Boolean)
        fun onError(message: String)
    }

    private val running = AtomicBoolean(false)
    private val writeLock = Any()

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var commandExecutor: ExecutorService? = null

    fun isRunning(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        commandExecutor = Executors.newSingleThreadExecutor()

        val thread = Thread({
            runReadLoop()
        }, "OwlwatchBtViewerRead").apply {
            isDaemon = true
            start()
        }
        readerThread = thread
    }

    fun sendCommand(json: String) {
        if (!running.get()) return
        val exec = commandExecutor ?: return
        if (exec.isShutdown) return
        exec.execute {
            val socket = activeSocket ?: return@execute
            val payload = json.toByteArray(StandardCharsets.UTF_8)
            val packet = BluetoothRfcommServer.buildPacket(
                BluetoothRfcommServer.TYPE_COMMAND_JSON,
                payload
            )
            runCatching {
                synchronized(writeLock) {
                    val out = socket.outputStream
                    out.write(packet)
                    out.flush()
                }
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return

        val sock = activeSocket
        activeSocket = null
        if (sock != null) {
            runCatching { sock.close() }
        }

        readerThread?.interrupt()
        readerThread = null

        val exec = commandExecutor
        commandExecutor = null
        exec?.shutdownNow()
    }

    @SuppressLint("MissingPermission")
    private fun runReadLoop() {
        try {
            val btManager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter
            if (adapter == null || !adapter.isEnabled) {
                listener.onError("Bluetooth kapalı veya kullanılamıyor.")
                running.set(false)
                return
            }

            val target = targetDeviceNameOrAddress.trim()
            val bonded = try {
                adapter.bondedDevices.orEmpty()
            } catch (sec: SecurityException) {
                listener.onError("Bluetooth bağlantı izni eksik.")
                running.set(false)
                return
            }

            val device = bonded.firstOrNull { d ->
                d.address.equals(target, ignoreCase = true) ||
                    runCatching { d.name }.getOrNull()?.equals(target, ignoreCase = true) == true
            }
            if (device == null) {
                listener.onError("Eşleşmiş Bluetooth cihazı bulunamadı: $target")
                running.set(false)
                return
            }

            runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }

            val socket = device.createRfcommSocketToServiceRecord(BluetoothRfcommServer.SPP_UUID)
            activeSocket = socket
            socket.connect()

            val input = BufferedInputStream(socket.inputStream)
            val header = ByteArray(HEADER_SIZE)

            while (running.get()) {
                readFully(input, header, HEADER_SIZE)
                if (header[0] != MAGIC_0 || header[1] != MAGIC_1 ||
                    header[2] != MAGIC_2 || header[3] != MAGIC_3
                ) {
                    throw EOFException("Geçersiz OWBT çerçeve başlığı")
                }

                val type = header[4].toInt() and 0xFF
                val payloadLen = ((header[5].toInt() and 0xFF) shl 16) or
                    ((header[6].toInt() and 0xFF) shl 8) or
                    (header[7].toInt() and 0xFF)
                if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_BYTES) {
                    throw EOFException("Geçersiz OWBT yük boyutu: $payloadLen")
                }

                val payload = ByteArray(payloadLen)
                if (payloadLen > 0) {
                    readFully(input, payload, payloadLen)
                }

                when (type) {
                    BluetoothRfcommServer.TYPE_JPEG -> {
                        if (running.get() && payload.isNotEmpty()) {
                            listener.onFrame(payload)
                        }
                    }

                    BluetoothRfcommServer.TYPE_TELEMETRY_JSON -> {
                        if (running.get() && payload.isNotEmpty()) {
                            val json = String(payload, StandardCharsets.UTF_8)
                            parseAndEmitTelemetry(json)
                        }
                    }
                }
            }
        } catch (sec: SecurityException) {
            if (running.get()) {
                listener.onError("Bluetooth erişim izni reddedildi.")
            }
        } catch (err: Exception) {
            if (running.get()) {
                listener.onError(err.message ?: "Bluetooth akışı kesildi.")
            }
        } finally {
            running.set(false)
            val sock = activeSocket
            activeSocket = null
            if (sock != null) {
                runCatching { sock.close() }
            }
        }
    }

    private fun parseAndEmitTelemetry(json: String) {
        val battery = BATTERY_REGEX.find(json)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        val isCharging = CHARGING_REGEX.find(json)?.groupValues?.getOrNull(1)
            ?.equals("true", ignoreCase = true) ?: false
        val tempRaw = TEMP_REGEX.find(json)?.groupValues?.getOrNull(1)
        val tempC = if (tempRaw != null && !tempRaw.equals("null", ignoreCase = true)) {
            tempRaw.toFloatOrNull()
        } else {
            null
        }
        val flashOn = FLASH_REGEX.find(json)?.groupValues?.getOrNull(1)
            ?.equals("true", ignoreCase = true) ?: false
        listener.onTelemetry(battery, isCharging, tempC, flashOn)
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) throw EOFException("Bluetooth akışı sonlandı")
            offset += read
        }
    }

    companion object {
        private const val HEADER_SIZE = 8
        private const val MAX_PAYLOAD_BYTES = 1_500_000
        private const val MAGIC_0: Byte = 'O'.code.toByte()
        private const val MAGIC_1: Byte = 'W'.code.toByte()
        private const val MAGIC_2: Byte = 'B'.code.toByte()
        private const val MAGIC_3: Byte = 'T'.code.toByte()

        private val BATTERY_REGEX = Regex(""""battery"\s*:\s*(-?\d+)""")
        private val CHARGING_REGEX = Regex(""""charging"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        private val TEMP_REGEX = Regex(""""tempC"\s*:\s*(null|-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val FLASH_REGEX = Regex(""""flash"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
    }
}
