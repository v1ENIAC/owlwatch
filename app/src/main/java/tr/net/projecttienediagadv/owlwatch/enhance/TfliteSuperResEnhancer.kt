package tr.net.projecttienediagadv.owlwatch.enhance

import android.content.Context
import android.os.Build
import tr.net.projecttienediagadv.owlwatch.data.EnhancementMode
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TFLite Super-Resolution çalıştırıcısının `GPU_CAS` moduna geri düşme nedenleri.
 */
enum class SuperResFallbackReason {
    NONE,
    MODEL_MISSING,
    RUNTIME_UNAVAILABLE,
    DELEGATE_UNAVAILABLE,
    FRAME_BUDGET_EXCEEDED,
    THERMAL_THROTTLE,
    INFERENCE_ERROR
}

/**
 * Saf Kotlin kare süresi bütçesi ve termal sağlık denetleyicisi.
 * Kare işleme süresi bütçeyi ardışık aşarsa veya termal uyarı gelirse
 * otomatik [EnhancementMode.GPU_CAS] geri dönüşü önerir.
 */
class SuperResHealthMonitor(
    private val frameBudgetMs: Long = DEFAULT_FRAME_BUDGET_MS,
    private val maxConsecutiveBreaches: Int = DEFAULT_MAX_CONSECUTIVE_BREACHES
) {
    private var consecutiveBreaches: Int = 0
    private var thermalBlocked: Boolean = false
    private var fallbackReason: SuperResFallbackReason = SuperResFallbackReason.NONE

    @Synchronized
    fun onThermalLevelChanged(level: ThermalLevel): SuperResFallbackReason {
        thermalBlocked = level == ThermalLevel.SEVERE || level == ThermalLevel.CRITICAL
        if (thermalBlocked) {
            fallbackReason = SuperResFallbackReason.THERMAL_THROTTLE
        } else if (fallbackReason == SuperResFallbackReason.THERMAL_THROTTLE) {
            fallbackReason = SuperResFallbackReason.NONE
        }
        return fallbackReason
    }

    @Synchronized
    fun recordInferenceDuration(durationMs: Long): SuperResFallbackReason {
        if (thermalBlocked) {
            fallbackReason = SuperResFallbackReason.THERMAL_THROTTLE
            return fallbackReason
        }
        if (durationMs > frameBudgetMs) {
            consecutiveBreaches++
            if (consecutiveBreaches >= maxConsecutiveBreaches) {
                fallbackReason = SuperResFallbackReason.FRAME_BUDGET_EXCEEDED
            }
        } else {
            consecutiveBreaches = 0
        }
        return fallbackReason
    }

    @Synchronized
    fun shouldFallbackToGpuCas(): Boolean = fallbackReason != SuperResFallbackReason.NONE

    @Synchronized
    fun currentFallbackReason(): SuperResFallbackReason = fallbackReason

    @Synchronized
    fun reset() {
        consecutiveBreaches = 0
        thermalBlocked = false
        fallbackReason = SuperResFallbackReason.NONE
    }

    companion object {
        const val DEFAULT_FRAME_BUDGET_MS = 28L // ~30 FPS akışı bozmamak için kare üst bütçesi
        const val DEFAULT_MAX_CONSECUTIVE_BREACHES = 3
    }
}

/**
 * Ücretsiz açık kaynaklı yerel TFLite Super-Resolution (QuickSRNet-Small / Real-ESRGAN-tiny)
 * için reflection/lazy yükleyici arayüzü.
 *
 * - Derleme zamanında ağır TFLite bağımlılığı zorunlu kılmaz; çalışma zamanında
 *   `assets/models/owlwatch_sr.tflite` dosyasını ve TFLite GPU/NNAPI sınıflarını arar.
 * - Model dosyası yoksa, donanım delegesi uygun değilse, kare süresi bütçeyi aşarsa veya
 *   termal uyarı (`SEVERE`/`CRITICAL`) gelirse otomatik [EnhancementMode.GPU_CAS] moduna
 *   zarifçe geri düşer.
 */
class TfliteSuperResEnhancer(
    private val context: Context,
    private val modelAssetPath: String = DEFAULT_MODEL_ASSET_PATH,
    frameBudgetMs: Long = SuperResHealthMonitor.DEFAULT_FRAME_BUDGET_MS
) : Closeable {

    enum class DelegateType {
        NONE,
        GPU,
        NNAPI
    }

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val healthMonitor = SuperResHealthMonitor(frameBudgetMs = frameBudgetMs)

    private var interpreterInstance: Any? = null
    private var delegateInstance: Any? = null
    private var activeDelegate: DelegateType = DelegateType.NONE
    private var lastFallbackReason: SuperResFallbackReason = SuperResFallbackReason.NONE
    private var loadAttempted: Boolean = false

    fun activeDelegateType(): DelegateType = synchronized(lock) { activeDelegate }

    fun lastFallbackReason(): SuperResFallbackReason = synchronized(lock) { lastFallbackReason }

    fun isAvailable(): Boolean = synchronized(lock) {
        !closed.get() &&
            interpreterInstance != null &&
            activeDelegate != DelegateType.NONE &&
            !healthMonitor.shouldFallbackToGpuCas()
    }

    /**
     * Termal seviye değiştiğinde [SuperResHealthMonitor] üzerinden `GPU_CAS` geri dönüşünü değerlendirir.
     */
    fun onThermalLevelChanged(level: ThermalLevel): SuperResFallbackReason {
        val reason = healthMonitor.onThermalLevelChanged(level)
        synchronized(lock) {
            if (reason != SuperResFallbackReason.NONE) {
                lastFallbackReason = reason
            } else if (lastFallbackReason == SuperResFallbackReason.THERMAL_THROTTLE) {
                lastFallbackReason = SuperResFallbackReason.NONE
            }
        }
        return reason
    }

    /**
     * Model ve GPU/NNAPI delegesini tembel (lazy) biçimde reflection ile yüklemeyi dener.
     * @return Hazırsa `true`, aksi halde `false` (bu durumda çağıran `GPU_CAS` moduna düşmelidir).
     */
    fun ensureLoaded(): Boolean {
        synchronized(lock) {
            if (closed.get()) return false
            if (healthMonitor.shouldFallbackToGpuCas()) {
                lastFallbackReason = healthMonitor.currentFallbackReason()
                return false
            }
            if (interpreterInstance != null) return true
            if (loadAttempted) return false
            loadAttempted = true

            val modelBuffer = loadModelFromAssets()
            if (modelBuffer == null) {
                lastFallbackReason = SuperResFallbackReason.MODEL_MISSING
                return false
            }

            return loadInterpreterViaReflection(modelBuffer)
        }
    }

    /**
     * Verilen giriş tensör tamponu üzerinde süper çözünürlük çıkarımı çalıştırır.
     * Bütçe aşımı, termal uyarı veya hata durumunda `false` dönerek çağıranı `GPU_CAS` moduna yönlendirir.
     */
    fun runSuperRes(inputBuffer: ByteBuffer, outputBuffer: ByteBuffer): Boolean {
        if (!ensureLoaded()) return false

        val interpreter = synchronized(lock) { interpreterInstance } ?: return false
        val startNs = System.nanoTime()

        return try {
            val runMethod = interpreter.javaClass.getMethod("run", Any::class.java, Any::class.java)
            runMethod.invoke(interpreter, inputBuffer, outputBuffer)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val reason = healthMonitor.recordInferenceDuration(elapsedMs)
            if (reason != SuperResFallbackReason.NONE) {
                synchronized(lock) { lastFallbackReason = reason }
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            synchronized(lock) {
                lastFallbackReason = SuperResFallbackReason.INFERENCE_ERROR
            }
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            runCatching {
                interpreterInstance?.javaClass?.getMethod("close")?.invoke(interpreterInstance)
            }
            interpreterInstance = null
            runCatching {
                delegateInstance?.javaClass?.getMethod("close")?.invoke(delegateInstance)
            }
            delegateInstance = null
            activeDelegate = DelegateType.NONE
        }
    }

    private fun loadModelFromAssets(): ByteBuffer? {
        return runCatching {
            context.assets.open(modelAssetPath).use { stream ->
                val bytes = stream.readBytes()
                if (bytes.isEmpty()) return null
                ByteBuffer.allocateDirect(bytes.size)
                    .order(ByteOrder.nativeOrder())
                    .apply {
                        put(bytes)
                        rewind()
                    }
            }
        }.getOrNull()
    }

    private fun loadInterpreterViaReflection(modelBuffer: ByteBuffer): Boolean {
        val interpreterClass = runCatching {
            Class.forName(TFLITE_INTERPRETER_CLASS)
        }.getOrNull()
        val optionsClass = runCatching {
            Class.forName(TFLITE_OPTIONS_CLASS)
        }.getOrNull()

        if (interpreterClass == null || optionsClass == null) {
            lastFallbackReason = SuperResFallbackReason.RUNTIME_UNAVAILABLE
            return false
        }

        val options = runCatching { optionsClass.getDeclaredConstructor().newInstance() }.getOrNull()
            ?: run {
                lastFallbackReason = SuperResFallbackReason.RUNTIME_UNAVAILABLE
                return false
            }

        // Önce GPU delegesi, yoksa API 28+ NNAPI delegesi dene; saf CPU ağır olacağından GPU_CAS tercih edilir.
        val (delegate, type) = tryCreateHardwareDelegate()
        if (delegate == null || type == DelegateType.NONE) {
            lastFallbackReason = SuperResFallbackReason.DELEGATE_UNAVAILABLE
            return false
        }

        return runCatching {
            val delegateInterface = Class.forName(TFLITE_DELEGATE_INTERFACE)
            optionsClass.getMethod("addDelegate", delegateInterface).invoke(options, delegate)
            val ctor = interpreterClass.getConstructor(ByteBuffer::class.java, optionsClass)
            interpreterInstance = ctor.newInstance(modelBuffer, options)
            delegateInstance = delegate
            activeDelegate = type
            lastFallbackReason = SuperResFallbackReason.NONE
            true
        }.getOrElse {
            runCatching { delegate.javaClass.getMethod("close").invoke(delegate) }
            lastFallbackReason = SuperResFallbackReason.DELEGATE_UNAVAILABLE
            false
        }
    }

    private fun tryCreateHardwareDelegate(): Pair<Any?, DelegateType> {
        val gpuDelegate = runCatching {
            Class.forName(TFLITE_GPU_DELEGATE_CLASS).getDeclaredConstructor().newInstance()
        }.getOrNull()
        if (gpuDelegate != null) {
            return gpuDelegate to DelegateType.GPU
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val nnapiDelegate = runCatching {
                Class.forName(TFLITE_NNAPI_DELEGATE_CLASS).getDeclaredConstructor().newInstance()
            }.getOrNull()
            if (nnapiDelegate != null) {
                return nnapiDelegate to DelegateType.NNAPI
            }
        }
        return null to DelegateType.NONE
    }

    companion object {
        const val DEFAULT_MODEL_ASSET_PATH = "models/owlwatch_sr.tflite"

        private const val TFLITE_INTERPRETER_CLASS = "org.tensorflow.lite.Interpreter"
        private const val TFLITE_OPTIONS_CLASS = "org.tensorflow.lite.Interpreter\$Options"
        private const val TFLITE_DELEGATE_INTERFACE = "org.tensorflow.lite.Delegate"
        private const val TFLITE_GPU_DELEGATE_CLASS = "org.tensorflow.lite.gpu.GpuDelegate"
        private const val TFLITE_NNAPI_DELEGATE_CLASS = "org.tensorflow.lite.nnapi.NnApiDelegate"
    }
}
