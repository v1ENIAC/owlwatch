package tr.net.projecttienediagadv.owlwatch.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.media.FramePacer
import tr.net.projecttienediagadv.owlwatch.media.StreamProfile
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.FrameType
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.PacketFrame
import tr.net.projecttienediagadv.owlwatch.security.SessionCipher
import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bluetooth RFCOMM dar bant genişliği için 2 karelik sabit kapasiteli geri basınç (backpressure)
 * video halka tamponu.
 *
 * - Kapasite dolduğunda yeni kare gelirse öncelikle tampondaki **en eski P-frame'i** (keyframe olmayan)
 *   atar; tüm kareler keyframe ise en eski kareyi atar.
 * - Kare atıldığında `onBitrateDropRequested` callback'i tetiklenir.
 * - Soket rahatlayıp tampon tamamen boşaldığında (drain sonrası) bir kez `onSocketRecoveredRequestIdr`
 *   callback'i tetiklenerek yayıncıdan anlık IDR karesi istenir.
 */
class BluetoothVideoRingBuffer(
    private val onBitrateDropRequested: ((droppedFramesTotal: Long, recommendedBitrateScale: Float) -> Unit)? = null,
    private val onSocketRecoveredRequestIdr: (() -> Unit)? = null
) {
    private val lock = Any()
    private val slots = ArrayDeque<PacketFrame>(CAPACITY)

    private var droppedFramesTotal: Long = 0L
    private var backpressureActive: Boolean = false

    val capacity: Int = CAPACITY

    @Synchronized
    fun size(): Int = synchronized(lock) { slots.size }

    fun isEmpty(): Boolean = synchronized(lock) { slots.isEmpty() }

    fun isFull(): Boolean = synchronized(lock) { slots.size >= CAPACITY }

    fun totalDroppedFrames(): Long = synchronized(lock) { droppedFramesTotal }

    fun isBackpressureActive(): Boolean = synchronized(lock) { backpressureActive }

    /**
     * Video karesini 2 karelik halka tampona ekler.
     * @return Tampon dolu olduğu için eski bir kare düşürüldüyse `true`, aksi halde `false`.
     */
    fun enqueue(frame: PacketFrame): Boolean {
        require(frame.header.frameType == FrameType.VIDEO) {
            "BluetoothVideoRingBuffer yalnızca VIDEO çerçevelerini kabul eder."
        }

        var dropped = false
        var totalDrops = 0L
        var recommendedScale = 1.0f

        synchronized(lock) {
            if (slots.size >= CAPACITY) {
                evictOldestPFrameOrOldestLocked()
                dropped = true
                droppedFramesTotal++
                backpressureActive = true
                totalDrops = droppedFramesTotal
                recommendedScale = computeRecommendedBitrateScale(totalDrops)
            }
            slots.addLast(frame)
        }

        if (dropped) {
            onBitrateDropRequested?.invoke(totalDrops, recommendedScale)
        }
        return dropped
    }

    /**
     * Gönderim için sıradaki en eski video karesini alır.
     * Geri basınç sonrası tampon boşaldığında soket rahatladığı için anlık IDR isteği tetikler.
     */
    fun dequeue(): PacketFrame? {
        var frame: PacketFrame?
        var shouldRequestIdr = false

        synchronized(lock) {
            frame = slots.pollFirst()
            if (frame != null && slots.isEmpty() && backpressureActive) {
                backpressureActive = false
                shouldRequestIdr = true
            }
        }

        if (shouldRequestIdr) {
            onSocketRecoveredRequestIdr?.invoke()
        }
        return frame
    }

    fun clear() {
        synchronized(lock) {
            slots.clear()
            backpressureActive = false
        }
    }

    private fun evictOldestPFrameOrOldestLocked() {
        val iterator = slots.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (!candidate.header.isKeyframe && !candidate.header.isCodecConfig) {
                iterator.remove()
                return
            }
        }
        // Tamponda yalnızca keyframe/codec-config varsa en eski kareyi at
        slots.pollFirst()
    }

    private fun computeRecommendedBitrateScale(dropCount: Long): Float = when {
        dropCount >= 6L -> 0.50f
        dropCount >= 3L -> 0.65f
        else -> 0.80f
    }

    companion object {
        const val CAPACITY = 2
    }
}

/**
 * Kontrol, telemetri ve ses çerçevelerini video halka tamponunun önünde önceliklendiren
 * thread-safe Bluetooth çoklayıcı (multiplexer).
 */
class BluetoothPriorityMuxer(
    val videoRingBuffer: BluetoothVideoRingBuffer,
    private val maxPriorityQueueSize: Int = DEFAULT_MAX_PRIORITY_QUEUE
) {
    private val lock = Any()
    private val controlAndTelemetryQueue = ArrayDeque<PacketFrame>()
    private val audioQueue = ArrayDeque<PacketFrame>()

    /**
     * Çerçeveyi tipine göre ilgili öncelik kuyruğuna yerleştirir.
     * - `CONTROL` / `TELEMETRY`: En yüksek öncelik
     * - `AUDIO`: Video önü öncelik
     * - `VIDEO`: 2 karelik [BluetoothVideoRingBuffer]
     */
    fun submit(frame: PacketFrame) {
        when (frame.header.frameType) {
            FrameType.CONTROL,
            FrameType.TELEMETRY -> synchronized(lock) {
                if (controlAndTelemetryQueue.size >= maxPriorityQueueSize) {
                    controlAndTelemetryQueue.pollFirst()
                }
                controlAndTelemetryQueue.addLast(frame)
            }

            FrameType.AUDIO -> synchronized(lock) {
                if (audioQueue.size >= maxPriorityQueueSize) {
                    audioQueue.pollFirst()
                }
                audioQueue.addLast(frame)
            }

            FrameType.VIDEO -> {
                videoRingBuffer.enqueue(frame)
            }
        }
    }

    /**
     * Gönderim için sıradaki en yüksek öncelikli çerçeveyi döndürür:
     * `CONTROL/TELEMETRY` > `AUDIO` > `VIDEO`.
     */
    fun pollNextToSend(): PacketFrame? {
        synchronized(lock) {
            controlAndTelemetryQueue.pollFirst()?.let { return it }
            audioQueue.pollFirst()?.let { return it }
        }
        return videoRingBuffer.dequeue()
    }

    fun pendingPriorityCount(): Int = synchronized(lock) {
        controlAndTelemetryQueue.size + audioQueue.size
    }

    fun clear() {
        synchronized(lock) {
            controlAndTelemetryQueue.clear()
            audioQueue.clear()
        }
        videoRingBuffer.clear()
    }

    companion object {
        const val DEFAULT_MAX_PRIORITY_QUEUE = 64
    }
}

/**
 * Mod 3 — Bluetooth Classic RFCOMM (`BluetoothServerSocket` / `BluetoothSocket`) taşıma katmanı.
 *
 * - Sabit Owlwatch SPP UUID üzerinden doğrudan yakın mesafe bağlantısı
 * - SD (0–5 FPS) ve HD (FHD sıkıştırılmış, 0–3 FPS) profilleriyle uyumlu [FramePacer] desteği
 * - 2 karelik [BluetoothVideoRingBuffer] geri basınç yönetimi ve öncelikli kontrol/ses çoklaması
 */
class BluetoothClassicTransport(
    private val cipher: SessionCipher?,
    private val listener: TransportListener,
    initialQuality: BluetoothQuality = BluetoothQuality.SD_5FPS
) : Closeable {

    interface TransportListener {
        fun onConnected(remoteDeviceName: String?, remoteAddress: String)
        fun onDisconnected(reason: String?)
        fun onFrameReceived(frame: PacketFrame)
        fun onBackpressureBitrateDrop(droppedFramesTotal: Long, recommendedBitrateScale: Float)
        fun onIdrRequested()
        fun onError(error: Throwable)
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val sendSignal = Object()

    @Volatile
    private var currentQuality: BluetoothQuality = initialQuality

    private val framePacer = FramePacer(maxFpsForQuality(initialQuality))

    val videoRingBuffer = BluetoothVideoRingBuffer(
        onBitrateDropRequested = { drops, scale ->
            listener.onBackpressureBitrateDrop(drops, scale)
        },
        onSocketRecoveredRequestIdr = {
            listener.onIdrRequested()
        }
    )

    val muxer = BluetoothPriorityMuxer(videoRingBuffer)

    private var serverSocket: BluetoothServerSocket? = null
    private var clientSocket: BluetoothSocket? = null
    private var acceptThread: Thread? = null
    private var readThread: Thread? = null
    private var writeThread: Thread? = null

    fun setQualityProfile(quality: BluetoothQuality) {
        currentQuality = quality
        framePacer.updateMaxFps(maxFpsForQuality(quality))
    }

    fun getQualityProfile(): BluetoothQuality = currentQuality

    /**
     * Yayıncı (sunucu) modunda RFCOMM dinleyici başlatır ve gelen ilk izleyici bağlantısını kabul eder.
     */
    @SuppressLint("MissingPermission")
    fun startServer(adapter: BluetoothAdapter) {
        check(!closed.get()) { "BluetoothClassicTransport kapatılmış." }
        val srv = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, OWLWATCH_SPP_UUID)

        synchronized(lock) {
            stopActiveConnectionsLocked()
            serverSocket = srv
            running.set(true)
        }

        acceptThread = Thread({
            try {
                val accepted = srv.accept()
                runCatching { srv.close() }
                if (accepted != null && running.get() && !closed.get()) {
                    attachSocket(accepted)
                }
            } catch (t: Throwable) {
                if (running.get() && !closed.get()) {
                    listener.onError(t)
                    listener.onDisconnected(t.message)
                }
            }
        }, "OwlwatchBtAccept").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * İzleyici (istemci) modunda hedef Bluetooth cihazına RFCOMM bağlantısı kurar.
     */
    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        check(!closed.get()) { "BluetoothClassicTransport kapatılmış." }
        val socket = device.createRfcommSocketToServiceRecord(OWLWATCH_SPP_UUID)
        try {
            socket.connect()
            attachSocket(socket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            listener.onError(t)
            throw t
        }
    }

    /**
     * Çerçeveyi öncelikli çoklayıcıya ekler. Video çerçeveleri aktif SD (0–5 FPS) veya HD (0–3 FPS)
     * [FramePacer] tavanına göre filtrelenir (keyframe ve codec config her zaman geçirilir).
     */
    fun enqueueFrame(frame: PacketFrame, timestampNs: Long = System.nanoTime()): Boolean {
        if (closed.get() || !running.get()) return false
        if (frame.header.frameType == FrameType.VIDEO &&
            !frame.header.isKeyframe &&
            !frame.header.isCodecConfig &&
            !framePacer.shouldAcceptFrame(timestampNs)
        ) {
            return false
        }

        muxer.submit(frame)
        synchronized(sendSignal) {
            sendSignal.notifyAll()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun attachSocket(socket: BluetoothSocket) {
        synchronized(lock) {
            clientSocket = socket
            running.set(true)
            startReadLoopLocked(socket)
            startWriteLoopLocked(socket)
        }
        val remote = socket.remoteDevice
        listener.onConnected(remote?.name, remote?.address ?: "unknown")
    }

    private fun startReadLoopLocked(socket: BluetoothSocket) {
        readThread = Thread({
            try {
                val input = socket.inputStream
                while (running.get() && socket.isConnected) {
                    val incoming = PacketFrameCodec.readFrame(input)
                    val delivered = if (cipher != null) {
                        PacketFrameCodec.decryptFrame(incoming, cipher)
                    } else {
                        incoming
                    }
                    listener.onFrameReceived(delivered)
                }
            } catch (t: Throwable) {
                if (running.get() && !closed.get()) {
                    listener.onError(t)
                    listener.onDisconnected(t.message)
                }
            }
        }, "OwlwatchBtReader").apply {
            isDaemon = true
            start()
        }
    }

    private fun startWriteLoopLocked(socket: BluetoothSocket) {
        writeThread = Thread({
            try {
                val output = socket.outputStream
                while (running.get() && socket.isConnected) {
                    val next = muxer.pollNextToSend()
                    if (next == null) {
                        synchronized(sendSignal) {
                            if (running.get()) {
                                sendSignal.wait(50L)
                            }
                        }
                        continue
                    }
                    val outbound = if (cipher != null) {
                        PacketFrameCodec.encryptFrame(next, cipher)
                    } else {
                        next
                    }
                    PacketFrameCodec.writeFrame(output, outbound)
                }
            } catch (t: Throwable) {
                if (running.get() && !closed.get()) {
                    listener.onError(t)
                    listener.onDisconnected(t.message)
                }
            }
        }, "OwlwatchBtWriter").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopActiveConnectionsLocked() {
        running.set(false)
        synchronized(sendSignal) { sendSignal.notifyAll() }
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { clientSocket?.close() }
        clientSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        readThread?.interrupt()
        readThread = null
        writeThread?.interrupt()
        writeThread = null
        muxer.clear()
        framePacer.reset()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            stopActiveConnectionsLocked()
        }
        listener.onDisconnected("Bluetooth taşıma kapatıldı")
    }

    companion object {
        const val SERVICE_NAME = "OwlwatchRfcommStream"

        /**
         * Sabit Owlwatch SPP RFCOMM UUID.
         */
        val OWLWATCH_SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun maxFpsForQuality(quality: BluetoothQuality): Int = when (quality) {
            BluetoothQuality.SD_5FPS -> StreamProfile.BLUETOOTH_SD_MAX_FPS
            BluetoothQuality.HD_3FPS -> StreamProfile.BLUETOOTH_HD_MAX_FPS
        }
    }
}
