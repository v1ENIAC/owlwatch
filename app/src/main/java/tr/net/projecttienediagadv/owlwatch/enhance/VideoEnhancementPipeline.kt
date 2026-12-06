package tr.net.projecttienediagadv.owlwatch.enhance

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import tr.net.projecttienediagadv.owlwatch.data.EnhancementMode
import tr.net.projecttienediagadv.owlwatch.media.EnhancementSurfaceProvider
import tr.net.projecttienediagadv.owlwatch.media.StreamProfile
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [EnhancementSurfaceProvider] uygulayan alıcı taraflı (sıfır yayıncı yükü) görüntü iyileştirme hattı.
 *
 * - SD, HD ve FHD tüm yayın profillerinde donanım video çözücüsü ile çıkış `SurfaceView`
 *   arasında `SurfaceTexture` tabanlı köprü kurar.
 * - [EnhancementMode.GPU_CAS]: OpenGL ES 3.0 AMD FidelityFX CAS + hafif deblocking.
 * - [EnhancementMode.AI_SUPER_RES]: [TfliteSuperResEnhancer] müsait ve bütçe/termal sınırları
 *   içindeyse TFLite SR yolunu etkinleştirir; aksi halde kesintisiz biçimde `GPU_CAS` moduna düşer.
 */
class VideoEnhancementPipeline(
    context: Context,
    private val listener: PipelineListener? = null
) : EnhancementSurfaceProvider, Closeable {

    interface PipelineListener {
        fun onEffectiveModeChanged(
            requestedMode: EnhancementMode,
            effectiveMode: EnhancementMode,
            fallbackReason: SuperResFallbackReason
        )
    }

    private val lock = Any()
    private val released = AtomicBoolean(false)

    private val gpuCasEnhancer = GpuCasEnhancer()
    private val tfliteEnhancer = TfliteSuperResEnhancer(context.applicationContext)
    private val texMatrix = FloatArray(16)

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var outputSurface: Surface? = null
    private var viewportWidth: Int = StreamProfile.MAX_FHD_WIDTH
    private var viewportHeight: Int = StreamProfile.MAX_FHD_HEIGHT
    private var sourceWidth: Int = StreamProfile.MAX_FHD_WIDTH
    private var sourceHeight: Int = StreamProfile.MAX_FHD_HEIGHT

    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    @Volatile
    private var requestedMode: EnhancementMode = EnhancementMode.GPU_CAS

    @Volatile
    private var effectiveMode: EnhancementMode = EnhancementMode.GPU_CAS

    override val isReady: Boolean
        get() = synchronized(lock) {
            !released.get() && inputSurface?.isValid == true && outputSurface?.isValid == true
        }

    fun getRequestedMode(): EnhancementMode = requestedMode

    fun getEffectiveMode(): EnhancementMode = effectiveMode

    /**
     * Çıkış `SurfaceView` yüzeyini ve ekran boyutlarını bağlar.
     */
    fun attachOutputSurface(surface: Surface?, width: Int, height: Int) {
        synchronized(lock) {
            outputSurface = surface
            if (width > 0) viewportWidth = width
            if (height > 0) viewportHeight = height
            val handler = glHandler
            if (surface != null && surface.isValid && handler != null && gpuCasEnhancer.isInitialized()) {
                handler.post {
                    gpuCasEnhancer.updateOutputSurface(surface)
                }
            }
        }
    }

    /**
     * Kullanıcı veya ayarlar tarafından seçilen iyileştirme modunu günceller.
     */
    fun setMode(mode: EnhancementMode): EnhancementMode {
        requestedMode = mode
        val (resolved, reason) = resolveEffectiveMode(mode)
        effectiveMode = resolved
        listener?.onEffectiveModeChanged(mode, resolved, reason)
        return resolved
    }

    /**
     * İzleyici cihazından gelen termal uyarıyı işler; `AI_SUPER_RES` aktifse
     * `SEVERE`/`CRITICAL` seviyelerinde otomatik `GPU_CAS` moduna geri düşer.
     */
    fun onThermalLevelChanged(level: ThermalLevel): EnhancementMode {
        val reason = tfliteEnhancer.onThermalLevelChanged(level)
        if (requestedMode == EnhancementMode.AI_SUPER_RES &&
            reason != SuperResFallbackReason.NONE &&
            effectiveMode != EnhancementMode.GPU_CAS
        ) {
            effectiveMode = EnhancementMode.GPU_CAS
            listener?.onEffectiveModeChanged(requestedMode, EnhancementMode.GPU_CAS, reason)
        } else if (requestedMode == EnhancementMode.AI_SUPER_RES &&
            reason == SuperResFallbackReason.NONE &&
            tfliteEnhancer.isAvailable() &&
            effectiveMode != EnhancementMode.AI_SUPER_RES
        ) {
            effectiveMode = EnhancementMode.AI_SUPER_RES
            listener?.onEffectiveModeChanged(
                requestedMode,
                EnhancementMode.AI_SUPER_RES,
                SuperResFallbackReason.NONE
            )
        }
        return effectiveMode
    }

    fun setCasSharpness(sharpness: Float) {
        gpuCasEnhancer.setSharpness(sharpness)
    }

    override fun acquireInputSurface(width: Int, height: Int): Surface? {
        synchronized(lock) {
            if (released.get()) return null
            sourceWidth = width.coerceAtLeast(16)
            sourceHeight = height.coerceAtLeast(16)

            val existing = inputSurface
            if (existing != null && existing.isValid) {
                inputSurfaceTexture?.setDefaultBufferSize(sourceWidth, sourceHeight)
                return existing
            }

            val outSurf = outputSurface?.takeIf { it.isValid } ?: return null
            ensureGlThreadLocked()
            val handler = glHandler ?: return null

            val latch = CountDownLatch(1)
            var createdSurface: Surface? = null

            handler.post {
                val oesTexId = gpuCasEnhancer.initialize(outSurf)
                if (oesTexId != 0) {
                    val st = SurfaceTexture(oesTexId).apply {
                        setDefaultBufferSize(sourceWidth, sourceHeight)
                        setOnFrameAvailableListener({ surfaceTexture ->
                            onDecoderFrameAvailable(surfaceTexture)
                        }, handler)
                    }
                    inputSurfaceTexture = st
                    createdSurface = Surface(st)
                    inputSurface = createdSurface
                }
                latch.countDown()
            }

            latch.await(GL_INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (createdSurface != null) {
                setMode(requestedMode)
            }
            return createdSurface
        }
    }

    override fun releaseInputSurface() {
        val handler: Handler?
        synchronized(lock) {
            handler = glHandler
            runCatching { inputSurface?.release() }
            inputSurface = null
            runCatching { inputSurfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { inputSurfaceTexture?.release() }
            inputSurfaceTexture = null
        }

        if (handler != null) {
            val latch = CountDownLatch(1)
            handler.post {
                gpuCasEnhancer.release()
                latch.countDown()
            }
            latch.await(GL_RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        releaseInputSurface()
        tfliteEnhancer.close()
        synchronized(lock) {
            outputSurface = null
            val thread = glThread
            glThread = null
            glHandler = null
            if (thread != null) {
                runCatching { thread.quitSafely() }
            }
        }
    }

    private fun onDecoderFrameAvailable(surfaceTexture: SurfaceTexture) {
        if (released.get()) return
        runCatching {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)

            // AI_SUPER_RES aktifse sağlık/termal kontrolü sonrası gerekirse GPU_CAS'a düşer;
            // tüm modlarda (SD/HD/FHD) nihai sunum GPU CAS + deblocking üzerinden ekrana çizilir.
            if (effectiveMode == EnhancementMode.AI_SUPER_RES && !tfliteEnhancer.isAvailable()) {
                val reason = tfliteEnhancer.lastFallbackReason()
                effectiveMode = EnhancementMode.GPU_CAS
                listener?.onEffectiveModeChanged(requestedMode, EnhancementMode.GPU_CAS, reason)
            }

            gpuCasEnhancer.renderFrame(
                texMatrix = texMatrix,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight
            )
        }
    }

    private fun resolveEffectiveMode(mode: EnhancementMode): Pair<EnhancementMode, SuperResFallbackReason> {
        return when (mode) {
            EnhancementMode.OFF -> EnhancementMode.OFF to SuperResFallbackReason.NONE
            EnhancementMode.GPU_CAS -> EnhancementMode.GPU_CAS to SuperResFallbackReason.NONE
            EnhancementMode.AI_SUPER_RES -> {
                if (tfliteEnhancer.ensureLoaded() && tfliteEnhancer.isAvailable()) {
                    EnhancementMode.AI_SUPER_RES to SuperResFallbackReason.NONE
                } else {
                    EnhancementMode.GPU_CAS to tfliteEnhancer.lastFallbackReason()
                }
            }
        }
    }

    private fun ensureGlThreadLocked() {
        if (glThread == null) {
            val thread = HandlerThread("OwlwatchEnhancementGL").apply { start() }
            glThread = thread
            glHandler = Handler(thread.looper)
        }
    }

    companion object {
        private const val GL_INIT_TIMEOUT_MS = 2_000L
        private const val GL_RELEASE_TIMEOUT_MS = 1_000L
    }
}
