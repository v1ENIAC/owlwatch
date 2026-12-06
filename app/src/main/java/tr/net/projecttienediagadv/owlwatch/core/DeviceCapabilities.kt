package tr.net.projecttienediagadv.owlwatch.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * Tek bir cihaza sabitlenmeyen çalışma zamanı donanım algılama sınıfı.
 * Kamera video profilleri, donanım kodek desteği (H.265/H.264), üretici ailesi,
 * ekran ve pil yardımcı verilerini dinamik olarak okur.
 */
class DeviceCapabilities(private val context: Context) {

    enum class OemFamily {
        XIAOMI,
        SAMSUNG,
        INFINIX,
        OTHER
    }

    data class VideoSize(
        val width: Int,
        val height: Int
    ) {
        val pixelCount: Long
            get() = width.toLong() * height.toLong()
    }

    data class CameraVideoProfile(
        val cameraId: String,
        val maxSize: VideoSize,
        val maxFps: Int,
        val isBackFacing: Boolean
    )

    data class CodecDescriptor(
        val name: String,
        val isEncoder: Boolean,
        val isHardwareAccelerated: Boolean,
        val supportedTypes: List<String>
    )

    data class CodecSupport(
        val hasHardwareH265Encoder: Boolean,
        val hasHardwareH265Decoder: Boolean,
        val hasHardwareH264Encoder: Boolean,
        val hasHardwareH264Decoder: Boolean,
        val preferredVideoMime: String,
        val hardwareEncoders: List<String>,
        val hardwareDecoders: List<String>
    )

    data class DisplaySummary(
        val widthPx: Int,
        val heightPx: Int,
        val densityDpi: Int,
        val refreshRateHz: Float
    )

    data class BatterySummary(
        val levelPercent: Int,
        val isCharging: Boolean,
        val temperatureCelsius: Float?
    )

    data class HardwareSnapshot(
        val oemFamily: OemFamily,
        val bestCameraProfile: CameraVideoProfile?,
        val codecSupport: CodecSupport,
        val displaySummary: DisplaySummary,
        val batterySummary: BatterySummary
    )

    fun captureSnapshot(): HardwareSnapshot = HardwareSnapshot(
        oemFamily = detectOemFamily(),
        bestCameraProfile = detectBestCameraVideoProfile(),
        codecSupport = detectCodecSupport(),
        displaySummary = readDisplaySummary(),
        batterySummary = readBatterySummary()
    )

    fun detectOemFamily(): OemFamily = resolveOemFamily(Build.MANUFACTURER, Build.BRAND)

    fun detectBestCameraVideoProfile(preferBackCamera: Boolean = true): CameraVideoProfile? {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return null

        val profiles = mutableListOf<CameraVideoProfile>()
        val cameraIds = try {
            cameraManager.cameraIdList
        } catch (_: CameraAccessException) {
            return null
        } catch (_: SecurityException) {
            return null
        }

        for (cameraId in cameraIds) {
            val characteristics = try {
                cameraManager.getCameraCharacteristics(cameraId)
            } catch (_: CameraAccessException) {
                continue
            } catch (_: SecurityException) {
                continue
            }

            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            val isBack = facing == CameraCharacteristics.LENS_FACING_BACK
            val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: continue

            val sizes = configMap.getOutputSizes(MediaRecorder::class.java)
                ?.map { VideoSize(it.width, it.height) }
                .orEmpty()

            val fpsRanges = characteristics
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.map { it.lower to it.upper }
                .orEmpty()

            val best = selectBestVideoProfile(sizes, fpsRanges) ?: continue
            profiles += CameraVideoProfile(
                cameraId = cameraId,
                maxSize = best.first,
                maxFps = best.second,
                isBackFacing = isBack
            )
        }

        if (profiles.isEmpty()) return null
        val filtered = if (preferBackCamera) {
            profiles.filter { it.isBackFacing }.ifEmpty { profiles }
        } else {
            profiles
        }
        return filtered.maxWithOrNull(
            compareBy<CameraVideoProfile> { it.maxSize.pixelCount }
                .thenBy { it.maxFps }
        )
    }

    fun detectCodecSupport(): CodecSupport {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val descriptors = codecList.codecInfos.map { info ->
            CodecDescriptor(
                name = info.name,
                isEncoder = info.isEncoder,
                isHardwareAccelerated = isHardwareCodec(info),
                supportedTypes = info.supportedTypes.toList()
            )
        }
        return evaluateCodecSupport(descriptors)
    }

    @Suppress("DEPRECATION")
    fun readDisplaySummary(): DisplaySummary {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val resourcesMetrics: DisplayMetrics = context.resources.displayMetrics
        val refreshRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display?.refreshRate }.getOrNull() ?: 60f
        } else {
            windowManager?.defaultDisplay?.refreshRate ?: 60f
        }

        val (widthPx, heightPx) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            resourcesMetrics.widthPixels to resourcesMetrics.heightPixels
        }

        return DisplaySummary(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = resourcesMetrics.densityDpi,
            refreshRateHz = refreshRate
        )
    }

    fun readBatterySummary(): BatterySummary {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?: Int.MIN_VALUE
        val tempCelsius = if (rawTemp != Int.MIN_VALUE) rawTemp / 10f else null

        return BatterySummary(
            levelPercent = percent,
            isCharging = isCharging,
            temperatureCelsius = tempCelsius
        )
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            isLikelyHardwareCodecName(info.name)
        }
    }

    companion object {
        const val MIME_H265: String = "video/hevc"
        const val MIME_H264: String = "video/avc"

        private val SOFTWARE_CODEC_PREFIXES = listOf(
            "omx.google.",
            "c2.android.",
            "omx.sec.avc.sw",
            "omx.sec.hevc.sw",
            "avcdecoder",
            "hevcdecoder"
        )

        fun resolveOemFamily(manufacturer: String?, brand: String?): OemFamily {
            val combined = listOfNotNull(manufacturer, brand)
                .joinToString(" ")
                .trim()
                .lowercase()

            return when {
                combined.contains("xiaomi") ||
                    combined.contains("redmi") ||
                    combined.contains("poco") -> OemFamily.XIAOMI

                combined.contains("samsung") -> OemFamily.SAMSUNG

                combined.contains("infinix") ||
                    combined.contains("transsion") -> OemFamily.INFINIX

                else -> OemFamily.OTHER
            }
        }

        fun isLikelyHardwareCodecName(codecName: String): Boolean {
            val normalized = codecName.trim().lowercase()
            if (normalized.isEmpty()) return false
            return SOFTWARE_CODEC_PREFIXES.none { normalized.startsWith(it) }
        }

        fun selectBestVideoProfile(
            sizes: List<VideoSize>,
            fpsRanges: List<Pair<Int, Int>>,
            maxAllowedPixels: Long = Long.MAX_VALUE
        ): Pair<VideoSize, Int>? {
            val validSizes = sizes.filter {
                it.width > 0 && it.height > 0 && it.pixelCount <= maxAllowedPixels
            }
            val bestSize = validSizes.maxWithOrNull(
                compareBy<VideoSize> { it.pixelCount }.thenBy { it.width }
            ) ?: return null

            val maxFps = fpsRanges
                .map { it.second }
                .filter { it > 0 }
                .maxOrNull()
                ?: 30

            return bestSize to maxFps
        }

        fun evaluateCodecSupport(codecs: List<CodecDescriptor>): CodecSupport {
            val hwEncoders = mutableListOf<String>()
            val hwDecoders = mutableListOf<String>()

            var hwH265Enc = false
            var hwH265Dec = false
            var hwH264Enc = false
            var hwH264Dec = false

            for (codec in codecs) {
                if (!codec.isHardwareAccelerated || !isLikelyHardwareCodecName(codec.name)) {
                    continue
                }
                val normalizedTypes = codec.supportedTypes.map { it.lowercase() }
                val supportsH265 = normalizedTypes.contains(MIME_H265)
                val supportsH264 = normalizedTypes.contains(MIME_H264)

                if (!supportsH265 && !supportsH264) continue

                if (codec.isEncoder) {
                    hwEncoders += codec.name
                    if (supportsH265) hwH265Enc = true
                    if (supportsH264) hwH264Enc = true
                } else {
                    hwDecoders += codec.name
                    if (supportsH265) hwH265Dec = true
                    if (supportsH264) hwH264Dec = true
                }
            }

            val preferredMime = when {
                hwH265Enc && hwH265Dec -> MIME_H265
                hwH264Enc -> MIME_H264
                hwH265Enc -> MIME_H265
                else -> MIME_H264
            }

            return CodecSupport(
                hasHardwareH265Encoder = hwH265Enc,
                hasHardwareH265Decoder = hwH265Dec,
                hasHardwareH264Encoder = hwH264Enc,
                hasHardwareH264Decoder = hwH264Dec,
                preferredVideoMime = preferredMime,
                hardwareEncoders = hwEncoders.distinct(),
                hardwareDecoders = hwDecoders.distinct()
            )
        }
    }
}
