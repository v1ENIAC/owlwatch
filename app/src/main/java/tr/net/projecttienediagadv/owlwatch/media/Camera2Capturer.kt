package tr.net.projecttienediagadv.owlwatch.media

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Sıfır kopyalı Camera2 yakalayıcı.
 *
 * Yerel önizleme yüzeyi oluşturmadan doğrudan [HardwareVideoEncoder.inputSurface]
 * hedefine bağlanır; ISP güç tasarrufu bayraklarını uygular ve flaş desteği olan
 * cihazlarda uzaktan flaş (`FLASH_MODE_TORCH`) kontrolü sunar.
 */
class Camera2Capturer(
    private val context: Context,
    private val deviceCapabilities: DeviceCapabilities,
    private val listener: Listener? = null
) {

    interface Listener {
        fun onCaptureStarted(cameraId: String, selectedFpsRange: Range<Int>?) {}
        fun onCaptureStopped() {}
        fun onCaptureError(error: Throwable) {}
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewlessBuilder: CaptureRequest.Builder? = null

    @Volatile
    private var activeCameraId: String? = null

    @Volatile
    private var hasFlashUnit: Boolean = false

    @Volatile
    private var torchEnabled: Boolean = false

    val isCapturing: Boolean
        get() = running.get()

    val isTorchSupported: Boolean
        get() = hasFlashUnit

    val isTorchEnabled: Boolean
        get() = torchEnabled

    /**
     * Kamerayı açar ve doğrudan [encoderInputSurface] hedefine bağlı sıfır kopyalı
     * [CameraCaptureSession] başlatır.
     *
     * @param useFrontCamera `true` ise ön kamera (`LENS_FACING_FRONT`), `false` ise arka kamera (`LENS_FACING_BACK`).
     */
    @SuppressLint("MissingPermission")
    fun start(
        encoderInputSurface: Surface,
        profile: StreamProfile,
        useFrontCamera: Boolean = false
    ) {
        synchronized(lock) {
            if (running.get()) return
            require(encoderInputSurface.isValid) { "Kodlayıcı giriş yüzeyi geçerli değil." }

            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: throw IllegalStateException("CameraManager servisine erişilemedi.")

            val cameraId = selectCameraId(cameraManager, useFrontCamera)
                ?: throw IllegalStateException("Uygun kamera sensörü bulunamadı.")

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            hasFlashUnit = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            activeCameraId = cameraId

            val selectedFpsRange = selectBestFpsRange(
                availableRanges = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                )?.toList().orEmpty(),
                profile = profile
            )

            val thread = HandlerThread("OwlwatchCamera2").apply { start() }
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler
            running.set(true)

            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            synchronized(lock) {
                                if (!running.get()) {
                                    runCatching { camera.close() }
                                    return
                                }
                                cameraDevice = camera
                                createZeroCopySessionLocked(
                                    camera = camera,
                                    characteristics = characteristics,
                                    targetSurface = encoderInputSurface,
                                    fpsRange = selectedFpsRange,
                                    handler = handler
                                )
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            stop()
                            listener?.onCaptureError(
                                IllegalStateException("Kamera bağlantısı sistem tarafından kesildi.")
                            )
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            stop()
                            listener?.onCaptureError(
                                IllegalStateException("Camera2 açılış hatası (kod=$error).")
                            )
                        }
                    },
                    handler
                )
            } catch (e: CameraAccessException) {
                stop()
                listener?.onCaptureError(e)
            } catch (e: SecurityException) {
                stop()
                listener?.onCaptureError(e)
            }
        }
    }

    /**
     * Uzaktan flaş kontrolü. Flaş donanımı olmayan cihazlarda güvenli no-op olarak `false` döner.
     */
    fun setTorchEnabled(enabled: Boolean): Boolean {
        synchronized(lock) {
            if (!hasFlashUnit) {
                torchEnabled = false
                return false
            }
            val session = captureSession ?: return false
            val builder = previewlessBuilder ?: return false
            if (!running.get()) return false

            return try {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
                torchEnabled = enabled
                true
            } catch (e: CameraAccessException) {
                listener?.onCaptureError(e)
                false
            } catch (e: IllegalStateException) {
                listener?.onCaptureError(e)
                false
            }
        }
    }

    /**
     * Kamera oturumunu, cihazı ve arka plan iş parçacığını güvenli biçimde kapatır.
     */
    fun stop() {
        val wasRunning = running.getAndSet(false)
        synchronized(lock) {
            torchEnabled = false
            previewlessBuilder = null

            val session = captureSession
            captureSession = null
            if (session != null) {
                runCatching { session.stopRepeating() }
                runCatching { session.close() }
            }

            val device = cameraDevice
            cameraDevice = null
            if (device != null) {
                runCatching { device.close() }
            }

            val thread = cameraThread
            cameraThread = null
            cameraHandler = null
            if (thread != null) {
                runCatching { thread.quitSafely() }
            }
        }
        if (wasRunning) {
            listener?.onCaptureStopped()
        }
    }

    private fun createZeroCopySessionLocked(
        camera: CameraDevice,
        characteristics: CameraCharacteristics,
        targetSurface: Surface,
        fpsRange: Range<Int>?,
        handler: Handler
    ) {
        val executor = Executor { command -> handler.post(command) }
        val outputConfig = OutputConfiguration(targetSurface)
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                synchronized(lock) {
                    if (!running.get()) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    try {
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(targetSurface)
                            applyIspPowerSaving(this, characteristics, fpsRange)
                            if (hasFlashUnit) {
                                set(
                                    CaptureRequest.FLASH_MODE,
                                    if (torchEnabled) {
                                        CaptureRequest.FLASH_MODE_TORCH
                                    } else {
                                        CaptureRequest.FLASH_MODE_OFF
                                    }
                                )
                            }
                        }
                        previewlessBuilder = builder
                        session.setRepeatingRequest(builder.build(), null, handler)
                        listener?.onCaptureStarted(activeCameraId.orEmpty(), fpsRange)
                    } catch (e: Exception) {
                        stop()
                        listener?.onCaptureError(e)
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                stop()
                listener?.onCaptureError(
                    IllegalStateException("Camera2 sıfır kopyalı oturum yapılandırılamadı.")
                )
            }
        }

        try {
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                executor,
                stateCallback
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            stop()
            listener?.onCaptureError(e)
        }
    }

    private fun applyIspPowerSaving(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        fpsRange: Range<Int>?
    ) {
        // ISP güç tasarrufu: dijital sabitleme ve kenar keskinleştirme kapalı, hızlı gürültü azaltma.
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST
        )

        val oisModes = characteristics.get(
            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
        )
        if (oisModes != null && oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }

        if (fpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }
    }

    /**
     * `useFrontCamera` seçimine göre ön (`LENS_FACING_FRONT`) veya arka (`LENS_FACING_BACK`)
     * kamera kimliğini seçer; bulunamazsa ilk uygun kameraya güvenli fallback yapar.
     */
    fun selectCameraId(
        cameraManager: CameraManager,
        useFrontCamera: Boolean = false
    ): String? {
        val preferBackCamera = !useFrontCamera
        val detected = deviceCapabilities.detectBestCameraVideoProfile(preferBackCamera)
        if (detected != null) return detected.cameraId

        val ids = runCatching { cameraManager.cameraIdList }.getOrNull().orEmpty()
        if (ids.isEmpty()) return null
        val desiredFacing = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return ids.firstOrNull { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == desiredFacing
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    }

    companion object {
        /**
         * Cihazın desteklediği AE FPS aralıkları içinden [StreamProfile] hedefine en uygun
         * (düşük FPS Bluetooth modlarında en düşük güç tüketen) aralığı seçer.
         */
        fun selectBestFpsRange(
            availableRanges: List<Range<Int>>,
            profile: StreamProfile
        ): Range<Int>? {
            if (availableRanges.isEmpty()) return null

            if (profile.useFramePacer) {
                // Düşük FPS modlarında ISP gücünü azaltmak için en düşük üst sınır + en geniş alt esneklik.
                return availableRanges.minWithOrNull(
                    compareBy<Range<Int>> { it.upper }.thenBy { it.lower }
                )
            }

            val desired = profile.targetFps.coerceIn(1, profile.maxFps.coerceAtLeast(1))
            return availableRanges.minWithOrNull(
                compareBy<Range<Int>> { abs(it.upper - desired) }
                    .thenBy { abs(it.lower - desired) }
            )
        }
    }
}
