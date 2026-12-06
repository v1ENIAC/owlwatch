package tr.net.projecttienediagadv.owlwatch.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CodecSupport
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gelen H.264/AVC veya H.265/HEVC NAL birimlerini (SPS/PPS/VPS yapılandırma paketleri dahil)
 * donanım [MediaCodec] çözücüsüne besleyen ve doğrudan hedef [Surface] üzerine işleyen çözücü.
 *
 * Hata durumlarında (ör. `CodecException` veya yüzey değişimi hatası) çözücüyü sıfırlar,
 * önbelleğe alınmış yapılandırma paketini (CSD) korur ve yayıncıdan yeni bir IDR (keyframe)
 * talep edilmesi için [RecoveryCallback] tetikler.
 */
class HardwareVideoDecoder(
    private val codecSupport: CodecSupport? = null,
    private val recoveryCallback: RecoveryCallback? = null
) {

    interface RecoveryCallback {
        fun onIdrFrameRequired(reason: String)
        fun onDecoderError(error: Throwable) {}
    }

    private data class QueuedNal(
        val data: ByteArray,
        val presentationTimeUs: Long,
        val flags: Int
    )

    private val lock = Any()
    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private val pendingFrames = ConcurrentLinkedQueue<QueuedNal>()
    private val availableInputIndices = ConcurrentLinkedQueue<Int>()

    private var codec: MediaCodec? = null
    private var codecThread: HandlerThread? = null
    private var codecHandler: Handler? = null

    @Volatile
    private var currentSurface: Surface? = null

    @Volatile
    private var currentMimeType: String = DeviceCapabilities.MIME_H264

    @Volatile
    private var currentWidth: Int = StreamProfile.MAX_FHD_WIDTH

    @Volatile
    private var currentHeight: Int = StreamProfile.MAX_FHD_HEIGHT

    @Volatile
    private var cachedConfigPacket: ByteArray? = null

    @Volatile
    private var awaitingKeyFrame: Boolean = true

    val isRunning: Boolean
        get() = started.get() && !released.get()

    /**
     * Donanım çözücüyü belirtilen kodek, çözünürlük ve hedef [Surface] ile başlatır.
     */
    fun start(
        mimeType: String,
        width: Int,
        height: Int,
        outputSurface: Surface,
        initialConfigPacket: ByteArray? = null
    ) {
        synchronized(lock) {
            check(!released.get()) { "HardwareVideoDecoder zaten serbest bırakılmış." }
            require(outputSurface.isValid) { "Çözücü çıkış yüzeyi geçerli değil." }

            if (started.get()) {
                stopInternalLocked()
            }

            currentMimeType = mimeType
            currentWidth = width.coerceAtLeast(16)
            currentHeight = height.coerceAtLeast(16)
            currentSurface = outputSurface
            if (initialConfigPacket != null && initialConfigPacket.isNotEmpty()) {
                cachedConfigPacket = initialConfigPacket.copyOf()
            }
            awaitingKeyFrame = true

            startInternalLocked()
        }
    }

    /**
     * Çalışma sırasında çıkış yüzeyini (ör. SurfaceView <-> GL/TFLite SurfaceTexture) değiştirir.
     */
    fun setOutputSurface(surface: Surface): Boolean {
        synchronized(lock) {
            if (!surface.isValid || released.get()) return false
            currentSurface = surface
            val activeCodec = codec ?: return false
            if (!started.get()) return false

            return runCatching {
                activeCodec.setOutputSurface(surface)
                true
            }.getOrElse { error ->
                recoveryCallback?.onDecoderError(error)
                recoverFromErrorLocked("Çıkış yüzeyi değişimi başarısız: ${error.message}")
                false
            }
        }
    }

    /**
     * Gelen NAL birimini (SPS/PPS/VPS yapılandırması veya video karesi) çözücü kuyruğuna ekler.
     */
    fun queueNalUnit(
        payload: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean
    ): Boolean {
        if (payload.isEmpty() || released.get() || !started.get()) return false

        if (isConfig) {
            cachedConfigPacket = payload.copyOf()
        } else if (awaitingKeyFrame) {
            if (!isKeyFrame) {
                // İlk keyframe gelmeden ara kareleri (P/B) atlayarak görsel bozulmayı önle.
                return false
            }
            awaitingKeyFrame = false
        }

        // Ağ darboğazında aşırı gecikme birikmesini önlemek için eski non-config paketleri kırp.
        while (pendingFrames.size >= MAX_PENDING_FRAMES) {
            val dropped = pendingFrames.poll()
            if (dropped != null && (dropped.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                cachedConfigPacket = dropped.data
            }
        }

        var flags = 0
        if (isConfig) flags = flags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        if (isKeyFrame) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME

        pendingFrames.offer(QueuedNal(payload.copyOf(), presentationTimeUs, flags))
        codecHandler?.post { drainPendingInputs() }
        return true
    }

    /**
     * Çözücüyü sıfırlayıp yeniden yapılandırır ve yayıncıdan taze IDR karesi ister.
     */
    fun resetAndRequestIdr(reason: String = "Manuel çözücü sıfırlama") {
        synchronized(lock) {
            if (released.get()) return
            recoverFromErrorLocked(reason)
        }
    }

    /**
     * Çözücüyü ve arka plan iş parçacığını güvenli biçimde serbest bırakır.
     */
    fun release() {
        synchronized(lock) {
            if (released.getAndSet(true)) return
            stopInternalLocked()
            currentSurface = null
            cachedConfigPacket = null
        }
    }

    private fun startInternalLocked() {
        val surface = currentSurface ?: return
        val thread = HandlerThread("OwlwatchVideoDecoder").apply { start() }
        val handler = Handler(thread.looper)
        codecThread = thread
        codecHandler = handler

        val createdCodec = createHardwareDecoder(currentMimeType)
        val format = MediaFormat.createVideoFormat(currentMimeType, currentWidth, currentHeight)

        try {
            createdCodec.setCallback(createCodecCallback(), handler)
            createdCodec.configure(format, surface, null, 0)
            createdCodec.start()
            codec = createdCodec
            started.set(true)

            cachedConfigPacket?.let { csd ->
                pendingFrames.offer(QueuedNal(csd.copyOf(), 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
            }
        } catch (e: Exception) {
            runCatching { createdCodec.release() }
            stopInternalLocked()
            recoveryCallback?.onDecoderError(e)
            throw e
        }
    }

    private fun createHardwareDecoder(mimeType: String): MediaCodec {
        val candidateName = codecSupport?.hardwareDecoders?.firstOrNull { name ->
            val lower = name.lowercase()
            when (mimeType) {
                DeviceCapabilities.MIME_H265 -> lower.contains("hevc") || lower.contains("h265")
                DeviceCapabilities.MIME_H264 -> lower.contains("avc") || lower.contains("h264")
                else -> false
            }
        }
        if (candidateName != null) {
            val namedCodec = runCatching { MediaCodec.createByCodecName(candidateName) }.getOrNull()
            if (namedCodec != null) return namedCodec
        }
        return MediaCodec.createDecoderByType(mimeType)
    }

    private fun createCodecCallback(): MediaCodec.Callback {
        return object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                if (released.get() || !started.get()) return
                availableInputIndices.offer(index)
                drainPendingInputs()
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo
            ) {
                if (released.get() || !started.get()) {
                    runCatching { codec.releaseOutputBuffer(index, false) }
                    return
                }
                val render = info.size > 0 && currentSurface?.isValid == true
                runCatching {
                    codec.releaseOutputBuffer(index, render)
                }.onFailure { error ->
                    recoveryCallback?.onDecoderError(error)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                recoveryCallback?.onDecoderError(e)
                synchronized(lock) {
                    if (!released.get()) {
                        recoverFromErrorLocked("MediaCodec hatası: ${e.diagnosticInfo}")
                    }
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                // Çözücü çıkış formatı güncellendiğinde yüzey doğrudan yeni kareyi işler.
            }
        }
    }

    private fun drainPendingInputs() {
        val activeCodec = codec ?: return
        if (released.get() || !started.get()) return

        while (true) {
            val inputIndex = availableInputIndices.poll() ?: return
            val frame = pendingFrames.poll()
            if (frame == null) {
                availableInputIndices.offer(inputIndex)
                return
            }

            try {
                val inputBuffer = activeCodec.getInputBuffer(inputIndex)
                if (inputBuffer == null || inputBuffer.capacity() < frame.data.size) {
                    activeCodec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    continue
                }
                inputBuffer.clear()
                inputBuffer.put(frame.data)
                activeCodec.queueInputBuffer(
                    inputIndex,
                    0,
                    frame.data.size,
                    frame.presentationTimeUs,
                    frame.flags
                )
            } catch (e: Exception) {
                recoveryCallback?.onDecoderError(e)
                synchronized(lock) {
                    if (!released.get()) {
                        recoverFromErrorLocked("Giriş tamponu besleme hatası: ${e.message}")
                    }
                }
                return
            }
        }
    }

    private fun recoverFromErrorLocked(reason: String) {
        stopInternalLocked()
        awaitingKeyFrame = true
        if (currentSurface?.isValid == true) {
            runCatching { startInternalLocked() }
                .onFailure { recoveryCallback?.onDecoderError(it) }
        }
        recoveryCallback?.onIdrFrameRequired(reason)
    }

    private fun stopInternalLocked() {
        started.set(false)
        pendingFrames.clear()
        availableInputIndices.clear()

        val activeCodec = codec
        codec = null
        if (activeCodec != null) {
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }

        val thread = codecThread
        codecThread = null
        codecHandler = null
        if (thread != null) {
            runCatching { thread.quitSafely() }
        }
    }

    companion object {
        private const val MAX_PENDING_FRAMES = 8
    }
}
