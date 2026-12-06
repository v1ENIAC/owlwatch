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
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Ekran kapalı `ForegroundService` uyumlu, önizlemesiz `Camera2` + `ImageReader(YUV_420_888)` tabanlı
 * CGNAT uyumlu canlı bulut yayıncısı.
 *
 * - Tüm Android 9–15 Camera2 HAL'lerinde (Samsung/Xiaomi/MediaTek) %100 desteklenen
 *   `ImageFormat.YUV_420_888` yüzeyini tekrarlayan önizleme hedefi olarak kullanır.
 * - Stride-uyumlu NV21 dönüşümü + `YuvImage.compressToJpeg` ile arka planda (`Dispatchers.IO`)
 *   512 KB tavanını aşmayacak şekilde JPEG sıkıştırır.
 * - `useFrontCamera` ile ön (`LENS_FACING_FRONT`) veya arka (`LENS_FACING_BACK`) kamera desteği;
 *   flaş donanımı olmayan ön kamerada `setTorchEnabled` güvenli no-op kalır.
 * - Kuyruk birikmesini önlemek için yalnızca en son yakalanan kareyi tutar (`AtomicReference`).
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
    private val lock = Any()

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

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var uploadScope: CoroutineScope? = null
    private var uploadJob: Job? = null

    @SuppressLint("MissingPermission")
    fun start(
        deviceBearerToken: String,
        initialPreset: String = "hd",
        useFrontCamera: Boolean = false
    ) {
        require(deviceBearerToken.isNotBlank()) { "Cihaz Bearer jetonu gerekli." }
        if (!running.compareAndSet(false, true)) return

        activeToken = deviceBearerToken.trim()
        activeSpec = resolveQualitySpec(initialPreset)
        activeUseFrontCamera = useFrontCamera
        flashEnabled = false
        hasFlashUnit = false
        latestYuvFrame.set(null)
        lastCapturedAtMs.set(0L)

        val thread = HandlerThread("OwlwatchCloudCamera").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        openCameraOnHandler(handler)
        startUploadLoop()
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
        flashEnabled = false
        hasFlashUnit = false

        uploadJob?.cancel()
        uploadJob = null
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
                        if (!running.get()) {
                            runCatching { camera.close() }
                            return
                        }
                        synchronized(lock) { cameraDevice = camera }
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
                    // Önceki kare tüketildiyse ve asgari yakalama aralığı geçtiyse NV21 kopyala.
                    if (latestYuvFrame.get() == null && (nowMs - prevMs) >= MIN_CAPTURE_INTERVAL_MS) {
                        val nv21 = yuv420888ToNv21(image)
                        if (nv21 != null) {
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
                            if (!running.get()) {
                                runCatching { session.close() }
                                return
                            }
                            synchronized(lock) { captureSession = session }
                            applyRepeatingRequest(camera, session, reader, handler)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            listener.onError("Kamera yakalama oturumu yapılandırılamadı.", fatal = true)
                            stop()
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

    private fun startUploadLoop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        uploadScope = scope
        uploadJob = scope.launch {
            var targetIntervalMs = 250L // ~4 FPS başlangıç
            var consecutiveErrors = 0

            while (isActive && running.get()) {
                val rawFrame = latestYuvFrame.getAndSet(null)
                if (rawFrame == null) {
                    delay(40L)
                    continue
                }

                val jpegBytes = compressNv21ToJpeg(rawFrame, activeSpec.jpegQuality)
                if (jpegBytes == null) {
                    delay(40L)
                    continue
                }

                val telemetry = runCatching { batteryMonitor.readCurrentTelemetry() }.getOrNull()
                try {
                    val result = client.pushFrame(
                        token = activeToken,
                        jpegBytes = jpegBytes,
                        battery = telemetry?.levelPercent ?: -1,
                        isCharging = telemetry?.isCharging ?: false,
                        tempC = telemetry?.temperatureCelsius,
                        flashOn = hasFlashUnit && flashEnabled,
                        mode = activeSpec.preset
                    )
                    consecutiveErrors = 0
                    listener.onFramePushed(result.seq, result.rttMs, hasFlashUnit && flashEnabled, activeSpec.preset)

                    // Piggyback komutları işle
                    for (cmd in result.commands) {
                        when (cmd) {
                            is RemoteCommand.FlashCommand -> {
                                setTorchEnabled(cmd.enabled)
                            }
                            is RemoteCommand.QualityCommand -> {
                                switchQualityPreset(cmd.preset)
                            }
                            is RemoteCommand.DisconnectCommand -> {
                                listener.onRemoteDisconnect()
                                stop()
                                return@launch
                            }
                        }
                    }

                    // Ağ RTT'sine göre adaptif 2–6 FPS pacing (170 ms .. 500 ms)
                    targetIntervalMs = when {
                        result.rttMs < 120L -> 170L // ~6 FPS
                        result.rttMs < 250L -> 250L // ~4 FPS
                        result.rttMs < 450L -> 360L // ~2.8 FPS
                        else -> 500L // ~2 FPS
                    }
                    delay(targetIntervalMs)
                } catch (sec: SecurityException) {
                    listener.onError(sec.message ?: "Cihaz yetkilendirmesi iptal edildi.", fatal = true)
                    stop()
                    return@launch
                } catch (err: Exception) {
                    consecutiveErrors++
                    if (consecutiveErrors == 1 || consecutiveErrors % 5 == 0) {
                        listener.onError("Ağ yükleme gecikmesi: ${err.message ?: "yeniden deneniyor"}", fatal = false)
                    }
                    delay((500L * consecutiveErrors.coerceAtMost(6)))
                }
            }
        }
    }

    private fun compressNv21ToJpeg(frame: RawYuvFrame, initialQuality: Int): ByteArray? {
        return runCatching {
            val yuvImage = YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
            val rect = Rect(0, 0, frame.width, frame.height)
            var quality = initialQuality.coerceIn(40, 90)
            val baos = ByteArrayOutputStream(64 * 1024)

            while (quality >= 36) {
                baos.reset()
                yuvImage.compressToJpeg(rect, quality, baos)
                val bytes = baos.toByteArray()
                if (bytes.size <= CloudPairAndStreamClient.MAX_FRAME_BYTES) {
                    return@runCatching bytes
                }
                quality -= 16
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
        private const val MIN_CAPTURE_INTERVAL_MS = 140L
        private val SPEC_SD = QualitySpec("sd", 640, 480, 72)
        private val SPEC_HD = QualitySpec("hd", 1280, 720, 76)
        private val SPEC_FHD = QualitySpec("fhd", 1920, 1080, 78)

        private fun resolveQualitySpec(preset: String): QualitySpec = when (preset.lowercase().trim()) {
            "sd" -> SPEC_SD
            "fhd" -> SPEC_FHD
            else -> SPEC_HD
        }

        /**
         * `ImageFormat.YUV_420_888` karesini tüm Android HAL rowStride/pixelStride düzenleriyle
         * uyumlu biçimde sıkı sınır kontrollü NV21 (`YYYY...VUVU...`) dizisine dönüştürür.
         */
        internal fun yuv420888ToNv21(image: Image): ByteArray? {
            if (image.format != ImageFormat.YUV_420_888) return null
            val planes = image.planes
            if (planes.size < 3) return null

            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return null

            val ySize = width * height
            val uvSize = (width / 2) * (height / 2) * 2
            val nv21 = ByteArray(ySize + uvSize)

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
