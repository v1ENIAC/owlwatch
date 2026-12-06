package tr.net.projecttienediagadv.owlwatch.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CodecSupport
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kodlayıcıdan çıkan tek bir NAL birimini (SPS/PPS/VPS yapılandırması veya video karesi) temsil eder.
 */
data class EncodedVideoFrame(
    val payload: ByteArray,
    val presentationTimeUs: Long,
    val isKeyFrame: Boolean,
    val isConfig: Boolean,
    val mimeType: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedVideoFrame) return false
        return presentationTimeUs == other.presentationTimeUs &&
            isKeyFrame == other.isKeyFrame &&
            isConfig == other.isConfig &&
            mimeType == other.mimeType &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = payload.contentHashCode()
        result = 31 * result + presentationTimeUs.hashCode()
        result = 31 * result + isKeyFrame.hashCode()
        result = 31 * result + isConfig.hashCode()
        result = 31 * result + mimeType.hashCode()
        return result
    }
}

/**
 * Sıfır kopyalı (`COLOR_FormatSurface`) donanım H.265/HEVC ve H.264/AVC video kodlayıcı.
 *
 * [DeviceCapabilities] çıktısına göre cihazdaki donanım kodlayıcıyı seçer; H.265 yapılandırması
 * herhangi bir cihazda başarısız olursa otomatik olarak donanım H.264 kodlayıcıya düşer.
 */
class HardwareVideoEncoder(
    private val profile: StreamProfile,
    private val codecSupport: CodecSupport? = null,
    private val frameCallback: FrameCallback,
    private val errorCallback: ErrorCallback? = null
) {

    fun interface FrameCallback {
        fun onEncodedFrame(frame: EncodedVideoFrame)
    }

    fun interface ErrorCallback {
        fun onEncoderError(error: Throwable)
    }

    private val lock = Any()
    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private var codec: MediaCodec? = null
    private var codecThread: HandlerThread? = null
    private var codecHandler: Handler? = null

    @Volatile
    private var _inputSurface: Surface? = null

    @Volatile
    private var _activeMimeType: String = profile.mimeType

    @Volatile
    private var currentBitrateBps: Int = profile.targetBitrateBps

    val inputSurface: Surface?
        get() = _inputSurface

    val activeMimeType: String
        get() = _activeMimeType

    val isRunning: Boolean
        get() = started.get() && !released.get()

    /**
     * Donanım kodlayıcıyı yapılandırır, sıfır kopyalı giriş yüzeyini (`createInputSurface()`)
     * oluşturur ve asenkron kodlama döngüsünü başlatır.
     */
    fun start(): Surface {
        synchronized(lock) {
            check(!released.get()) { "HardwareVideoEncoder zaten serbest bırakılmış." }
            if (started.get()) {
                return checkNotNull(_inputSurface) { "Giriş yüzeyi bulunamadı." }
            }

            val thread = HandlerThread("OwlwatchVideoEncoder").apply { start() }
            val handler = Handler(thread.looper)
            codecThread = thread
            codecHandler = handler

            val preferredMime = if (profile.allowHevc &&
                profile.mimeType == DeviceCapabilities.MIME_H265 &&
                (codecSupport == null || codecSupport.hasHardwareH265Encoder)
            ) {
                DeviceCapabilities.MIME_H265
            } else {
                DeviceCapabilities.MIME_H264
            }

            val configuredCodec = try {
                configureCodec(preferredMime, handler)
            } catch (primaryError: Exception) {
                if (preferredMime == DeviceCapabilities.MIME_H265) {
                    configureCodec(DeviceCapabilities.MIME_H264, handler)
                } else {
                    cleanupLocked()
                    throw primaryError
                }
            }

            val surface = try {
                configuredCodec.createInputSurface()
            } catch (e: Exception) {
                runCatching { configuredCodec.release() }
                cleanupLocked()
                throw e
            }

            codec = configuredCodec
            _inputSurface = surface
            currentBitrateBps = profile.targetBitrateBps

            try {
                configuredCodec.start()
            } catch (e: Exception) {
                cleanupLocked()
                throw e
            }

            started.set(true)
            return surface
        }
    }

    /**
     * Çalışan kodlayıcının hedef bit hızını anlık olarak günceller.
     */
    fun updateBitrate(newBitrateBps: Int): Boolean {
        val clamped = profile.clampBitrate(newBitrateBps)
        synchronized(lock) {
            val activeCodec = codec ?: return false
            if (!started.get() || released.get()) return false
            return runCatching {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
                }
                activeCodec.setParameters(params)
                currentBitrateBps = clamped
                true
            }.getOrElse { error ->
                errorCallback?.onEncoderError(error)
                false
            }
        }
    }

    /**
     * Yeni izleyici bağlandığında veya paket kaybı sonrası anlık IDR (keyframe) talep eder.
     */
    fun requestKeyFrame(): Boolean {
        synchronized(lock) {
            val activeCodec = codec ?: return false
            if (!started.get() || released.get()) return false
            return runCatching {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                activeCodec.setParameters(params)
                true
            }.getOrElse { error ->
                errorCallback?.onEncoderError(error)
                false
            }
        }
    }

    /**
     * Aktif bit hızını döndürür.
     */
    fun getCurrentBitrateBps(): Int = currentBitrateBps

    /**
     * Kodlayıcıyı, giriş yüzeyini ve arka plan iş parçacığını güvenli biçimde serbest bırakır.
     */
    fun release() {
        synchronized(lock) {
            if (released.getAndSet(true)) return
            started.set(false)
            cleanupLocked()
        }
    }

    private fun configureCodec(mimeType: String, handler: Handler): MediaCodec {
        val created = createHardwareEncoder(mimeType)
        val format = buildMediaFormat(mimeType)
        try {
            created.setCallback(createCodecCallback(mimeType), handler)
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            _activeMimeType = mimeType
            return created
        } catch (e: Exception) {
            runCatching { created.release() }
            throw e
        }
    }

    private fun createHardwareEncoder(mimeType: String): MediaCodec {
        val candidateName = codecSupport?.hardwareEncoders?.firstOrNull { name ->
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
        return MediaCodec.createEncoderByType(mimeType)
    }

    private fun buildMediaFormat(mimeType: String): MediaFormat {
        val safeFps = profile.targetFps.coerceAtLeast(1)
        return MediaFormat.createVideoFormat(mimeType, profile.width, profile.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, profile.targetBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, profile.keyFrameIntervalSec)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }
    }

    private fun createCodecCallback(mimeType: String): MediaCodec.Callback {
        return object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // COLOR_FormatSurface modunda giriş tamponları kullanılmaz.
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
                try {
                    val outputBuffer = codec.getOutputBuffer(index)
                    if (outputBuffer != null && info.size > 0) {
                        outputBuffer.position(info.offset)
                        outputBuffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outputBuffer.get(bytes)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        frameCallback.onEncodedFrame(
                            EncodedVideoFrame(
                                payload = bytes,
                                presentationTimeUs = info.presentationTimeUs,
                                isKeyFrame = isKeyFrame,
                                isConfig = isConfig,
                                mimeType = mimeType
                            )
                        )
                    }
                } catch (e: Exception) {
                    errorCallback?.onEncoderError(e)
                } finally {
                    runCatching { codec.releaseOutputBuffer(index, false) }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                errorCallback?.onEncoderError(e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                // SPS/PPS/VPS verileri BUFFER_FLAG_CODEC_CONFIG ile callback'e iletilir.
            }
        }
    }

    private fun cleanupLocked() {
        val activeCodec = codec
        codec = null
        if (activeCodec != null) {
            runCatching { activeCodec.signalEndOfInputStream() }
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }

        val surface = _inputSurface
        _inputSurface = null
        if (surface != null) {
            runCatching { surface.release() }
        }

        val thread = codecThread
        codecThread = null
        codecHandler = null
        if (thread != null) {
            runCatching { thread.quitSafely() }
        }
    }
}
