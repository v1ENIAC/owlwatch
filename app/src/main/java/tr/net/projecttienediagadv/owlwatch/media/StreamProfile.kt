package tr.net.projecttienediagadv.owlwatch.media

import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CameraVideoProfile
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CodecSupport
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.VideoSize
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bağlantı kanalına ve cihazın çalışma zamanı donanım yeteneklerine göre
 * belirlenen video yayın kalite ön ayarları.
 */
enum class QualityPreset {
    /** Yerel Wi-Fi / LAN kapalı ağ üzerinden yüksek kaliteli FHD yayın. */
    CLOSED_NET_FHD,

    /** İnternet (WAN) üzerinden adaptif bit hızlı FHD yayın. */
    REMOTE_WAN_FHD,

    /** Bluetooth yakın mesafe düşük bant genişliği: maks 5 FPS, 640x360/640x480. */
    BLUETOOTH_SD,

    /** Bluetooth yüksek detay: maks 3 FPS, cihazın donanım FHD çözünürlüğü (sıkıştırılmış). */
    BLUETOOTH_HD
}

/**
 * Tek bir cihaza sabitlenmeyen, çalışma zamanında [DeviceCapabilities] verileriyle
 * çözümlenen somut video kodlama profili.
 */
data class StreamProfile(
    val preset: QualityPreset,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val minFps: Int,
    val maxFps: Int,
    val minBitrateBps: Int,
    val targetBitrateBps: Int,
    val maxBitrateBps: Int,
    val keyFrameIntervalSec: Int,
    val mimeType: String,
    val allowHevc: Boolean,
    val useFramePacer: Boolean
) {
    val pixelCount: Long
        get() = width.toLong() * height.toLong()

    /**
     * Bit hızını profilin izin verdiği alt ve üst sınırlar içine hapseder.
     */
    fun clampBitrate(bitrateBps: Int): Int =
        bitrateBps.coerceIn(minBitrateBps, maxBitrateBps)

    companion object {
        const val MAX_FHD_WIDTH = 1920
        const val MAX_FHD_HEIGHT = 1080
        const val MAX_FHD_PIXELS = MAX_FHD_WIDTH.toLong() * MAX_FHD_HEIGHT.toLong()

        const val BLUETOOTH_SD_MAX_FPS = 5
        const val BLUETOOTH_HD_MAX_FPS = 3
        const val FHD_MIN_FPS = 24
        const val FHD_MAX_FPS = 30

        const val BT_SD_MIN_BITRATE_BPS = 200_000
        const val BT_SD_TARGET_BITRATE_BPS = 350_000
        const val BT_SD_MAX_BITRATE_BPS = 550_000

        const val BT_HD_MIN_BITRATE_BPS = 350_000
        const val BT_HD_TARGET_BITRATE_BPS = 550_000
        const val BT_HD_MAX_BITRATE_BPS = 750_000

        const val LAN_FHD_MIN_BITRATE_BPS = 6_000_000
        const val LAN_FHD_TARGET_BITRATE_BPS = 8_000_000
        const val LAN_FHD_MAX_BITRATE_BPS = 12_000_000

        const val WAN_FHD_MIN_BITRATE_BPS = 1_500_000
        const val WAN_FHD_TARGET_BITRATE_BPS = 3_500_000
        const val WAN_FHD_MAX_BITRATE_BPS = 6_000_000

        // 8 piksel hizalaması 1920x1080, 1280x720, 640x360 ve 640x480 standart boyutlarını tam korur.
        private const val DIMENSION_ALIGNMENT = 8

        /**
         * Çalışma zamanında [DeviceCapabilities] üzerinden donanım verilerini okuyarak
         * uygun [StreamProfile] örneğini oluşturur.
         */
        fun fromDeviceCapabilities(
            preset: QualityPreset,
            capabilities: DeviceCapabilities,
            preferBackCamera: Boolean = true,
            requestedMaxFps: Int? = null,
            preferFourByThreeForBluetoothSd: Boolean = false
        ): StreamProfile {
            return resolve(
                preset = preset,
                cameraProfile = capabilities.detectBestCameraVideoProfile(preferBackCamera),
                codecSupport = capabilities.detectCodecSupport(),
                requestedMaxFps = requestedMaxFps,
                preferFourByThreeForBluetoothSd = preferFourByThreeForBluetoothSd
            )
        }

        /**
         * Saf JVM ortamında da doğrudan test edilebilen deterministik profil çözümleyici.
         */
        fun resolve(
            preset: QualityPreset,
            cameraProfile: CameraVideoProfile?,
            codecSupport: CodecSupport?,
            requestedMaxFps: Int? = null,
            preferFourByThreeForBluetoothSd: Boolean = false
        ): StreamProfile {
            val mimeType = selectVideoMime(codecSupport, allowHevc = true)
            val deviceMaxFps = (cameraProfile?.maxFps ?: FHD_MAX_FPS).coerceAtLeast(1)

            return when (preset) {
                QualityPreset.BLUETOOTH_SD -> {
                    val size = resolveBluetoothSdSize(
                        cameraSize = cameraProfile?.maxSize,
                        preferFourByThree = preferFourByThreeForBluetoothSd
                    )
                    val cappedFps = (requestedMaxFps ?: BLUETOOTH_SD_MAX_FPS)
                        .coerceIn(0, minOf(BLUETOOTH_SD_MAX_FPS, deviceMaxFps))
                    StreamProfile(
                        preset = preset,
                        width = size.width,
                        height = size.height,
                        targetFps = cappedFps,
                        minFps = 0,
                        maxFps = BLUETOOTH_SD_MAX_FPS,
                        minBitrateBps = BT_SD_MIN_BITRATE_BPS,
                        targetBitrateBps = BT_SD_TARGET_BITRATE_BPS,
                        maxBitrateBps = BT_SD_MAX_BITRATE_BPS,
                        keyFrameIntervalSec = 2,
                        mimeType = mimeType,
                        allowHevc = true,
                        useFramePacer = true
                    )
                }

                QualityPreset.BLUETOOTH_HD -> {
                    val size = resolveHardwareFhdSize(cameraProfile?.maxSize)
                    val cappedFps = (requestedMaxFps ?: BLUETOOTH_HD_MAX_FPS)
                        .coerceIn(0, minOf(BLUETOOTH_HD_MAX_FPS, deviceMaxFps))
                    StreamProfile(
                        preset = preset,
                        width = size.width,
                        height = size.height,
                        targetFps = cappedFps,
                        minFps = 0,
                        maxFps = BLUETOOTH_HD_MAX_FPS,
                        minBitrateBps = BT_HD_MIN_BITRATE_BPS,
                        targetBitrateBps = BT_HD_TARGET_BITRATE_BPS,
                        maxBitrateBps = BT_HD_MAX_BITRATE_BPS,
                        keyFrameIntervalSec = 2,
                        mimeType = mimeType,
                        allowHevc = true,
                        useFramePacer = true
                    )
                }

                QualityPreset.CLOSED_NET_FHD -> {
                    val size = resolveHardwareFhdSize(cameraProfile?.maxSize)
                    val upperFps = minOf(FHD_MAX_FPS, deviceMaxFps)
                    val lowerFps = minOf(FHD_MIN_FPS, upperFps)
                    val target = (requestedMaxFps ?: upperFps).coerceIn(lowerFps, upperFps)
                    StreamProfile(
                        preset = preset,
                        width = size.width,
                        height = size.height,
                        targetFps = target,
                        minFps = lowerFps,
                        maxFps = upperFps,
                        minBitrateBps = LAN_FHD_MIN_BITRATE_BPS,
                        targetBitrateBps = LAN_FHD_TARGET_BITRATE_BPS,
                        maxBitrateBps = LAN_FHD_MAX_BITRATE_BPS,
                        keyFrameIntervalSec = 2,
                        mimeType = mimeType,
                        allowHevc = true,
                        useFramePacer = false
                    )
                }

                QualityPreset.REMOTE_WAN_FHD -> {
                    val size = resolveHardwareFhdSize(cameraProfile?.maxSize)
                    val upperFps = minOf(FHD_MAX_FPS, deviceMaxFps)
                    val lowerFps = minOf(FHD_MIN_FPS, upperFps)
                    val target = (requestedMaxFps ?: upperFps).coerceIn(lowerFps, upperFps)
                    StreamProfile(
                        preset = preset,
                        width = size.width,
                        height = size.height,
                        targetFps = target,
                        minFps = lowerFps,
                        maxFps = upperFps,
                        minBitrateBps = WAN_FHD_MIN_BITRATE_BPS,
                        targetBitrateBps = WAN_FHD_TARGET_BITRATE_BPS,
                        maxBitrateBps = WAN_FHD_MAX_BITRATE_BPS,
                        keyFrameIntervalSec = 2,
                        mimeType = mimeType,
                        allowHevc = true,
                        useFramePacer = false
                    )
                }
            }
        }

        internal fun selectVideoMime(codecSupport: CodecSupport?, allowHevc: Boolean): String {
            if (codecSupport == null) return DeviceCapabilities.MIME_H264
            if (allowHevc && codecSupport.hasHardwareH265Encoder) {
                return DeviceCapabilities.MIME_H265
            }
            return DeviceCapabilities.MIME_H264
        }

        internal fun resolveHardwareFhdSize(cameraSize: VideoSize?): VideoSize {
            if (cameraSize == null || cameraSize.width <= 0 || cameraSize.height <= 0) {
                return VideoSize(MAX_FHD_WIDTH, MAX_FHD_HEIGHT)
            }
            if (cameraSize.width <= MAX_FHD_WIDTH &&
                cameraSize.height <= MAX_FHD_HEIGHT &&
                cameraSize.pixelCount <= MAX_FHD_PIXELS
            ) {
                return alignDimensions(cameraSize.width, cameraSize.height)
            }

            val scaleW = MAX_FHD_WIDTH.toDouble() / cameraSize.width.toDouble()
            val scaleH = MAX_FHD_HEIGHT.toDouble() / cameraSize.height.toDouble()
            val scale = minOf(scaleW, scaleH)
            val scaledW = (cameraSize.width * scale).roundToInt()
            val scaledH = (cameraSize.height * scale).roundToInt()
            return alignDimensions(scaledW, scaledH)
        }

        internal fun resolveBluetoothSdSize(
            cameraSize: VideoSize?,
            preferFourByThree: Boolean
        ): VideoSize {
            val useFourByThree = if (preferFourByThree) {
                true
            } else if (cameraSize != null && cameraSize.width > 0 && cameraSize.height > 0) {
                val aspect = cameraSize.width.toDouble() / cameraSize.height.toDouble()
                abs(aspect - (4.0 / 3.0)) < abs(aspect - (16.0 / 9.0))
            } else {
                false
            }

            val targetW = 640
            val targetH = if (useFourByThree) 480 else 360

            if (cameraSize != null && cameraSize.width > 0 && cameraSize.height > 0 &&
                (cameraSize.width < targetW || cameraSize.height < targetH)
            ) {
                return alignDimensions(
                    minOf(cameraSize.width, targetW),
                    minOf(cameraSize.height, targetH)
                )
            }
            return alignDimensions(targetW, targetH)
        }

        internal fun alignDimensions(width: Int, height: Int): VideoSize {
            val alignedW = (width / DIMENSION_ALIGNMENT) * DIMENSION_ALIGNMENT
            val alignedH = (height / DIMENSION_ALIGNMENT) * DIMENSION_ALIGNMENT
            return VideoSize(
                width = alignedW.coerceAtLeast(DIMENSION_ALIGNMENT),
                height = alignedH.coerceAtLeast(DIMENSION_ALIGNMENT)
            )
        }
    }
}

/**
 * Zaman damgası (nanosaniye) tabanlı saf Kotlin düşük FPS kilidi.
 * MediaTek Helio G90T gibi donanım AE FPS tabanı yüksek cihazlarda dahi
 * 0–3 FPS (Bluetooth HD) veya 0–5 FPS (Bluetooth SD) tavanını kararlı biçimde korur.
 */
class FramePacer(initialMaxFps: Int) {

    @Volatile
    private var maxFps: Int = initialMaxFps.coerceAtLeast(0)

    private var lastAcceptedTimestampNs: Long = Long.MIN_VALUE

    @Synchronized
    fun currentMaxFps(): Int = maxFps

    @Synchronized
    fun minFrameIntervalNs(): Long {
        val fps = maxFps
        return if (fps <= 0) Long.MAX_VALUE else NANOS_PER_SECOND / fps.toLong()
    }

    @Synchronized
    fun updateMaxFps(newMaxFps: Int) {
        maxFps = newMaxFps.coerceAtLeast(0)
    }

    @Synchronized
    fun reset() {
        lastAcceptedTimestampNs = Long.MIN_VALUE
    }

    /**
     * Verilen nanosaniye zaman damgasına sahip karenin işlenip işlenmeyeceğini belirler.
     * - `maxFps == 0` ise tüm kareleri reddeder (duraklatılmış / 0 FPS).
     * - Geriye giden (monotonik olmayan) zaman damgalarını reddeder.
     */
    @Synchronized
    fun shouldAcceptFrame(timestampNs: Long): Boolean {
        val fps = maxFps
        if (fps <= 0) return false

        if (lastAcceptedTimestampNs == Long.MIN_VALUE) {
            lastAcceptedTimestampNs = timestampNs
            return true
        }

        if (timestampNs < lastAcceptedTimestampNs) {
            return false
        }

        val intervalNs = NANOS_PER_SECOND / fps.toLong()
        return if (timestampNs - lastAcceptedTimestampNs >= intervalNs) {
            lastAcceptedTimestampNs = timestampNs
            true
        } else {
            false
        }
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
