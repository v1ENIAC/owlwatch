package tr.net.projecttienediagadv.owlwatch.media

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient.RemoteCommand
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Ekran kapalı `ForegroundService` uyumlu, yüksek FPS / düşük gecikmeli `Camera2` +
 * `ImageReader(YUV_420_888)` tabanlı CGNAT uyumlu canlı bulut yayıncısı.
 *
 * - Tüm Android 9–15 Camera2 HAL'lerinde desteklenen `ImageFormat.YUV_420_888` yüzeyini kullanır.
 * - NV21 dönüşümünde hızlı yığın kopyalama (interleaved VU fast-path) + stride-güvenli fallback uygular.
 * - 2 paralel (pipelined) `Dispatchers.IO` yükleme işçisi + `X-Owl-Client-Seq` monotonik sıra numarası
 *   + yapay gecikmesiz sürekli akış + RTT'ye göre adaptif JPEG kalitesi ile akıcı uzaktan yayın sağlar.
 */
class CloudFrameBroadcaster(
    private val context: Context,
    private val client: CloudPairAndStreamClient,
    private val batteryMonitor: BatteryTelemetryMonitor,
    private val listener: Listener
) {

    interface Listener {
        fun onFramePushed(seq: Long, rttMs: Long, flashOn: Boolean, preset: String)
        fun onRemoteDisconnect()
        fun onError(message: String, fatal: Boolean)
    }

    private data class QualitySpec(val preset: String, val width: Int, val height: Int, val jpegQuality: Int)
    private data class RawYuvFrame(val nv21: ByteArray, val width: Int, val height: Int)

    private val running = AtomicBoolean(false)
    private val latestYuvFrame = AtomicReference<RawYuvFrame?>(null)
    private val lastCapturedAtMs = AtomicLong(0L)
    private val clientSeqCounter = AtomicLong(0L)
    private val lastRttMs = AtomicLong(0L)
    private val lock = Any()
    private val preferences = OwlwatchPreferences(context.applicationContext)

    @Volatile
    private var flashEnabled: Boolean = false

    @Volatile
    private var hasFlashUnit: Boolean = false

    @Volatile
    private var activeUseFrontCamera: Boolean = false

    @Volatile
    private var activeSpec: QualitySpec = SPEC_HD

    @Volatile
    private var activeToken: String = ""

    @Volatile
    private var activeLocalFrameSink: ((ByteArray, Int, Boolean, Float?, Boolean, String) -> Unit)? = null

    @Volatile
    private var activeHasConsumers: (() -> Boolean)? = null

    private val nv21Pool = arrayOfNulls<ByteArray>(2)
    private var nv21PoolIdx: Int = 0

    @Volatile
    private var cachedBattery: Int = -1

    @Volatile
    private var cachedCharging: Boolean = false

    @Volatile
    private var cachedTempC: Float? = null

    @Volatile
    private var lastTelemetryReadMs: Long = 0L

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var uploadScope: CoroutineScope? = null
    private val uploadJobs = mutableListOf<Job>()

    @SuppressLint("MissingPermission")
    fun start(
        deviceBearerToken: String? = null,
        initialPreset: String = "hd",
        useFrontCamera: Boolean = false,
        localFrameSink: ((jpegBytes: ByteArray, battery: Int, isCharging: Boolean, tempC: Float?, flashOn: Boolean, mode: String) -> Unit)? = null,
        hasActiveConsumers: (() -> Boolean)? = null
    ) {
        val normalizedToken = deviceBearerToken?.trim().orEmpty()
        require(normalizedToken.isNotEmpty() || localFrameSink != null) {
            "Cihaz Bearer jetonu veya yerel akış hedefi gerekli."
        }
        if (!running.compareAndSet(false, true)) return

        activeToken = normalizedToken
        activeLocalFrameSink = localFrameSink
        activeHasConsumers = hasActiveConsumers
        activeSpec = resolveQualitySpec(initialPreset)
        activeUseFrontCamera = useFrontCamera
        flashEnabled = false
        hasFlashUnit = false
        latestYuvFrame.set(null)
        lastCapturedAtMs.set(0L)
        clientSeqCounter.set(0L)
        lastRttMs.set(0L)
        lastTelemetryReadMs = 0L

        val thread = HandlerThread("OwlwatchCloudCamera").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        openCameraOnHandler(handler)
        startUploadWorkers()
    }

    /**
     * Uzak veya yerel (LAN) kalite komutunu (`sd`, `hd`, `fhd`) anlık uygular.
     */
    fun applyRemoteQuality(preset: String) {
        switchQualityPreset(preset)
    }

    /**
     * Flaş kontrolü. Flaş donanımı olmayan ön kamerada güvenli no-op olarak `false` döner.
     */
    fun setTorchEnabled(enabled: Boolean): Boolean {
        if (!hasFlashUnit) {
            flashEnabled = false
            return false
        }
        if (flashEnabled == enabled) return true
        flashEnabled = enabled
        updateFlashOnCamera()
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        latestYuvFrame.set(null)
        activeLocalFrameSink = null
        activeHasConsumers = null
        nv21Pool[0] = null
        nv21Pool[1] = null
        nv21PoolIdx = 0
        flashEnabled = false
        hasFlashUnit = false

        synchronized(lock) {
            for (job in uploadJobs) {
                job.cancel()
            }
            uploadJobs.clear()
        }
        uploadScope?.cancel()
        uploadScope = null

        synchronized(lock) {
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { imageReader?.close() }
            imageReader = null
        }

        val thread = cameraThread
        cameraThread = null
        cameraHandler = null
        if (thread != null) {
            runCatching { thread.quitSafely() }
        }
    }

    fun isRunning(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    private fun openCameraOnHandler(handler: Handler) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            listener.onError("CameraManager erişilemiyor.", fatal = true)
            stop()
            return
        }
        val cameraId = selectCameraId(manager, activeUseFrontCamera)
        if (cameraId == null) {
            listener.onError("Kullanılabilir kamera bulunamadı.", fatal = true)
            stop()
            return
        }

        hasFlashUnit = runCatching {
            manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }.getOrDefault(false)

        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (!running.get()) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                        }
                        configureSessionLocked(camera, manager, cameraId, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        synchronized(lock) {
                            if (cameraDevice == camera) cameraDevice = null
                        }
                        if (running.get()) {
                            listener.onError("Kamera bağlantısı kesildi.", fatal = true)
                            stop()
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        synchronized(lock) {
                            if (cameraDevice == camera) cameraDevice = null
                        }
                        if (running.get()) {
                            listener.onError("Kamera hatası (kod=$error).", fatal = true)
                            stop()
                        }
                    }
                },
                handler
            )
        }.onFailure { err ->
            listener.onError("Kamera açılamadı: ${err.message}", fatal = true)
            stop()
        }
    }

    @Suppress("DEPRECATION")
    private fun configureSessionLocked(
        camera: CameraDevice,
        manager: CameraManager,
        cameraId: String,
        handler: Handler
    ) {
        val spec = activeSpec
        val chosenSize = chooseBestYuvSize(manager, cameraId, spec.width, spec.height)

        synchronized(lock) {
            if (!running.get() || cameraDevice !== camera) return
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { imageReader?.close() }

            val reader = ImageReader.newInstance(
                chosenSize.width,
                chosenSize.height,
                ImageFormat.YUV_420_888,
                2
            )
            reader.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val nowMs = SystemClock.elapsedRealtime()
                    val prevMs = lastCapturedAtMs.get()
                    val effectiveCaptureIntervalMs = computeEffectiveCaptureIntervalMs()
                    if (latestYuvFrame.get() == null && (nowMs - prevMs) >= effectiveCaptureIntervalMs) {
                        val slot = nv21PoolIdx
                        val nv21 = yuv420888ToNv21(image, nv21Pool[slot])
                        if (nv21 != null) {
                            nv21Pool[slot] = nv21
                            nv21PoolIdx = (slot + 1) and 1
                            lastCapturedAtMs.set(nowMs)
                            latestYuvFrame.set(RawYuvFrame(nv21, image.width, image.height))
                        }
                    }
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            runCatching {
                camera.createCaptureSession(
                    listOf(reader.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            synchronized(lock) {
                                if (!running.get() || imageReader !== reader) {
                                    runCatching { session.close() }
                                    return
                                }
                                captureSession = session
                                applyRepeatingRequest(camera, session, reader, handler)
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            session.close()
                            synchronized(lock) {
                                if (running.get() && imageReader === reader) {
                                    listener.onError("Kamera yakalama oturumu yapılandırılamadı.", fatal = true)
                                    stop()
                                }
                            }
                        }
                    },
                    handler
                )
            }.onFailure { err ->
                listener.onError("Kamera oturumu başlatılamadı: ${err.message}", fatal = true)
                stop()
            }
        }
    }

    private fun applyRepeatingRequest(
        camera: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        handler: Handler
    ) {
        runCatching {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (hasFlashUnit) {
                    set(
                        CaptureRequest.FLASH_MODE,
                        if (flashEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                    )
                }
            }
            session.setRepeatingRequest(builder.build(), null, handler)
        }.onFailure { error ->
            if (running.get()) {
                listener.onError("Kamera kare üretmeye başlayamadı: ${error.message}", fatal = true)
                stop()
            }
        }
    }

    private fun updateFlashOnCamera() {
        if (!hasFlashUnit) return
        val handler = cameraHandler ?: return
        handler.post {
            synchronized(lock) {
                val camera = cameraDevice ?: return@post
                val session = captureSession ?: return@post
                val reader = imageReader ?: return@post
                applyRepeatingRequest(camera, session, reader, handler)
            }
        }
    }

    private fun switchQualityPreset(preset: String) {
        val next = resolveQualitySpec(preset)
        if (next.preset == activeSpec.preset) return
        activeSpec = next
        val handler = cameraHandler ?: return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = selectCameraId(manager, activeUseFrontCamera) ?: return
        handler.post {
            val camera = synchronized(lock) { cameraDevice } ?: return@post
            configureSessionLocked(camera, manager, cameraId, handler)
        }
    }

    private fun refreshCachedTelemetryIfNeeded() {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastTelemetryReadMs >= TELEMETRY_CACHE_INTERVAL_MS || lastTelemetryReadMs == 0L) {
            lastTelemetryReadMs = nowMs
            val telemetry = runCatching { batteryMonitor.readCurrentTelemetry() }.getOrNull()
            if (telemetry != null) {
                cachedBattery = telemetry.levelPercent
                cachedCharging = telemetry.isCharging
                cachedTempC = telemetry.temperatureCelsius
            }
        }
    }

    private fun startUploadWorkers() {
        synchronized(lock) {
            if (!running.get()) return
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            uploadScope = scope
            uploadJobs.clear()
            if (activeToken.isNotBlank()) {
                repeat(UPLOAD_WORKER_COUNT) {
                    val job = scope.launch {
                        runUploadWorkerLoop()
                    }
                    uploadJobs.add(job)
                }
            } else {
                val job = scope.launch {
                    runLocalOnlyWorkerLoop()
                }
                uploadJobs.add(job)
            }
        }
    }

    private fun computeEffectiveCaptureIntervalMs(): Long {
        if (activeToken.isEmpty() && activeHasConsumers?.invoke() == false) return 250L
        if (preferences.fpsLimitUnlocked) {
            return UNLIMITED_CAPTURE_INTERVAL_MS
        }
        val targetFps = when (activeSpec.preset) {
            "sd" -> preferences.sdMaxFps
            "fhd" -> preferences.fhdMaxFps
            else -> preferences.hdMaxFps
        }.coerceIn(1, 30)
        val userIntervalMs = 1000L / targetFps
        val tempC = cachedTempC
        return when {
            tempC != null && tempC >= 46f -> {
                if (flashEnabled) setTorchEnabled(false)
                maxOf(userIntervalMs, 160L)
            }

            tempC != null && tempC >= 43f -> {
                if (flashEnabled) setTorchEnabled(false)
                maxOf(userIntervalMs, 70L)
            }

            else -> userIntervalMs
        }
    }

    private suspend fun runLocalOnlyWorkerLoop() {
        val jpegBuffer = ByteArrayOutputStream(64 * 1024)
        while (running.get()) {
            val rawFrame = latestYuvFrame.getAndSet(null)
            if (rawFrame == null) {
                delay(IDLE_POLL_MS)
                continue
            }

            val spec = activeSpec
            val jpegBytes = compressNv21ToJpeg(rawFrame, spec.jpegQuality, jpegBuffer)
            if (jpegBytes == null) {
                delay(IDLE_POLL_MS)
                continue
            }

            refreshCachedTelemetryIfNeeded()
            val seq = clientSeqCounter.incrementAndGet()
            val torchState = hasFlashUnit && flashEnabled
            activeLocalFrameSink?.invoke(
                jpegBytes,
                cachedBattery,
                cachedCharging,
                cachedTempC,
                torchState,
                spec.preset
            )
            listener.onFramePushed(seq, 0L, torchState, spec.preset)
        }
    }

    private suspend fun runUploadWorkerLoop() {
        var consecutiveErrors = 0
        val jpegBuffer = ByteArrayOutputStream(64 * 1024)

        while (running.get()) {
            val rawFrame = latestYuvFrame.getAndSet(null)
            if (rawFrame == null) {
                delay(IDLE_POLL_MS)
                continue
            }

            val spec = activeSpec
            val adaptiveQuality = if (lastRttMs.get() > HIGH_RTT_THRESHOLD_MS) {
                (spec.jpegQuality - 10).coerceAtLeast(MIN_ADAPTIVE_JPEG_QUALITY)
            } else {
                spec.jpegQuality
            }
            val jpegBytes = compressNv21ToJpeg(rawFrame, adaptiveQuality, jpegBuffer)
            if (jpegBytes == null) {
                delay(IDLE_POLL_MS)
                continue
            }

            refreshCachedTelemetryIfNeeded()
            val clientSeq = clientSeqCounter.incrementAndGet()
            val torchState = hasFlashUnit && flashEnabled

            // Yerel HTTP akış sunucusu da açıksa ağ gecikmesi beklemeden anında besle.
            activeLocalFrameSink?.invoke(
                jpegBytes,
                cachedBattery,
                cachedCharging,
                cachedTempC,
                torchState,
                spec.preset
            )

            try {
                val result = client.pushFrame(
                    token = activeToken,
                    jpegBytes = jpegBytes,
                    battery = cachedBattery,
                    isCharging = cachedCharging,
                    tempC = cachedTempC,
                    flashOn = torchState,
                    mode = spec.preset,
                    clientSeq = clientSeq
                )
                consecutiveErrors = 0
                lastRttMs.set(result.rttMs)
                listener.onFramePushed(result.seq, result.rttMs, hasFlashUnit && flashEnabled, spec.preset)

                for (cmd in result.commands) {
                    when (cmd) {
                        is RemoteCommand.FlashCommand -> setTorchEnabled(cmd.enabled)
                        is RemoteCommand.QualityCommand -> switchQualityPreset(cmd.preset)
                        is RemoteCommand.DisconnectCommand -> {
                            if (running.get()) {
                                listener.onRemoteDisconnect()
                                stop()
                            }
                            return
                        }
                    }
                }
            } catch (sec: SecurityException) {
                if (running.get()) {
                    listener.onError(sec.message ?: "Cihaz yetkilendirmesi iptal edildi.", fatal = true)
                    stop()
                }
                return
            } catch (err: Exception) {
                consecutiveErrors++
                if (consecutiveErrors == 1 || consecutiveErrors % 5 == 0) {
                    listener.onError("Ağ yükleme gecikmesi: ${err.message ?: "yeniden deneniyor"}", fatal = false)
                }
                delay((350L * consecutiveErrors.coerceAtMost(6)))
            }
        }
    }

    private fun compressNv21ToJpeg(
        frame: RawYuvFrame,
        initialQuality: Int,
        baos: ByteArrayOutputStream
    ): ByteArray? {
        return runCatching {
            val yuvImage = YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
            val rect = Rect(0, 0, frame.width, frame.height)
            var quality = initialQuality.coerceIn(36, 90)

            while (quality >= 36) {
                baos.reset()
                yuvImage.compressToJpeg(rect, quality, baos)
                val bytes = baos.toByteArray()
                if (bytes.size <= CloudPairAndStreamClient.MAX_FRAME_BYTES) {
                    return@runCatching bytes
                }
                quality -= 14
            }
            null
        }.getOrNull()
    }

    private fun selectCameraId(manager: CameraManager, useFrontCamera: Boolean): String? {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        val desiredFacing = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            if (chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing) {
                return id
            }
        }
        return ids.firstOrNull()
    }

    private fun chooseBestYuvSize(
        manager: CameraManager,
        cameraId: String,
        targetW: Int,
        targetH: Int
    ): Size {
        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(targetW, targetH)
        return sizes.minByOrNull { s ->
            abs(s.width - targetW) + abs(s.height - targetH)
        } ?: Size(targetW, targetH)
    }

    companion object {
        private const val UNLIMITED_CAPTURE_INTERVAL_MS = 0L
        private const val IDLE_POLL_MS = 12L
        private const val UPLOAD_WORKER_COUNT = 2
        private const val HIGH_RTT_THRESHOLD_MS = 180L
        private const val MIN_ADAPTIVE_JPEG_QUALITY = 42
        private const val TELEMETRY_CACHE_INTERVAL_MS = 4_000L

        private val SPEC_SD = QualitySpec("sd", 854, 480, 48)
        private val SPEC_HD = QualitySpec("hd", 960, 540, 60)
        private val SPEC_FHD = QualitySpec("fhd", 1280, 720, 68)

        private fun resolveQualitySpec(preset: String): QualitySpec = when (preset.lowercase().trim()) {
            "sd" -> SPEC_SD
            "fhd" -> SPEC_FHD
            else -> SPEC_HD
        }

        /**
         * `ImageFormat.YUV_420_888` karesini NV21 (`YYYY...VUVU...`) dizisine dönüştürür.
         * Standart interleaved VU (`pixelStride == 2`, `rowStride == width`) düzlemlerinde
         * ~1 ms yığın kopyalama (bulk fast-path) kullanır; diğer tüm HAL düzenlerinde
         * sınır kontrollü satır/piksel döngüsüne güvenli geri dönüş yapar.
         */
        internal fun yuv420888ToNv21(image: Image, reuseBuffer: ByteArray? = null): ByteArray? {
            if (image.format != ImageFormat.YUV_420_888) return null
            val planes = image.planes
            if (planes.size < 3) return null

            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return null

            val ySize = width * height
            val uvSize = (width / 2) * (height / 2) * 2
            val expectedSize = ySize + uvSize
            val nv21 = if (reuseBuffer != null && reuseBuffer.size == expectedSize) {
                reuseBuffer
            } else {
                ByteArray(expectedSize)
            }

            // 1. Y düzlemi
            val yPlane = planes[0]
            val yBuf = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            val yLimit = yBuf.limit()

            var outPos = 0
            if (yPixelStride == 1 && yRowStride == width && yLimit >= ySize) {
                yBuf.position(0)
                yBuf.get(nv21, 0, ySize)
                outPos = ySize
            } else {
                for (row in 0 until height) {
                    val rowStart = row * yRowStride
                    if (yPixelStride == 1 && rowStart + width <= yLimit) {
                        yBuf.position(rowStart)
                        yBuf.get(nv21, outPos, width)
                        outPos += width
                    } else {
                        for (col in 0 until width) {
                            val idx = rowStart + col * yPixelStride
                            nv21[outPos++] = if (idx in 0 until yLimit) yBuf.get(idx) else 0
                        }
                    }
                }
            }

            // 2. V ve U düzlemleri (NV21 sırası: V sonra U)
            val uPlane = planes[1]
            val vPlane = planes[2]
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val uRowStride = uPlane.rowStride
            val vRowStride = vPlane.rowStride
            val uPixelStride = uPlane.pixelStride
            val vPixelStride = vPlane.pixelStride
            val uLimit = uBuf.limit()
            val vLimit = vBuf.limit()

            // Fast-path: interleaved VU (NV21) yığın kopyalama
            if (vPixelStride == 2 && uPixelStride == 2 &&
                vRowStride == width && uRowStride == width &&
                uvSize >= 2 &&
                vLimit >= uvSize - 1 && uLimit >= uvSize - 1 &&
                vBuf.get(1) == uBuf.get(0)
            ) {
                vBuf.position(0)
                vBuf.get(nv21, ySize, uvSize - 1)
                nv21[ySize + uvSize - 1] = uBuf.get(uvSize - 2)
                return nv21
            }

            // Stride-güvenli fallback döngüsü (NV12 / planar / padded HAL)
            val chromaHeight = height / 2
            val chromaWidth = width / 2
            for (row in 0 until chromaHeight) {
                val uRowStart = row * uRowStride
                val vRowStart = row * vRowStride
                for (col in 0 until chromaWidth) {
                    val vIdx = vRowStart + col * vPixelStride
                    val uIdx = uRowStart + col * uPixelStride
                    nv21[outPos++] = if (vIdx in 0 until vLimit) vBuf.get(vIdx) else 128.toByte()
                    nv21[outPos++] = if (uIdx in 0 until uLimit) uBuf.get(uIdx) else 128.toByte()
                }
            }
            return nv21
        }
    }
}
