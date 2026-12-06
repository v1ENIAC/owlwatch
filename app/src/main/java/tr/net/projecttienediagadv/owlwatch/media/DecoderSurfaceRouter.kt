package tr.net.projecttienediagadv.owlwatch.media

import android.graphics.SurfaceTexture
import android.view.Surface

/**
 * İzleyici video çözücüsünün çıktı vereceği fiziksel işleme yolunu tanımlar.
 */
enum class RenderingPath {
    /**
     * Görüntü iyileştirme kapalı: doğrudan `SurfaceView` yüzeyine HWC sıfır kopyalı aktarım.
     */
    DIRECT_SURFACE_VIEW,

    /**
     * Görüntü iyileştirme açık: OpenGL ES / TFLite işleme hattı için [SurfaceTexture] tabanlı ara yüzey.
     */
    ENHANCED_GL_TFLITE
}

/**
 * Görüntü iyileştirme (OpenGL ES shader / TFLite) açıkken çözücüye ara [Surface]
 * sağlayan soyut sağlayıcı arayüzü.
 */
interface EnhancementSurfaceProvider {
    val isReady: Boolean

    /**
     * Verilen video boyutlarına göre [SurfaceTexture] destekli bir giriş [Surface] üretir.
     */
    fun acquireInputSurface(width: Int, height: Int): Surface?

    /**
     * Kullanımdaki ara yüzeyi ve ilişkili [SurfaceTexture] kaynaklarını serbest bırakır.
     */
    fun releaseInputSurface()
}

/**
 * [SurfaceTexture] tabanlı varsayılan hafif ara yüzey sağlayıcı.
 * Harici OpenGL ES / TFLite işleyicisi hazır olduğunda `onFrameAvailable` kancasıyla
 * gelen kareleri tüketebilir.
 */
class SurfaceTextureEnhancementProvider(
    private val textureId: Int,
    private val onFrameAvailable: ((SurfaceTexture) -> Unit)? = null
) : EnhancementSurfaceProvider {

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    override val isReady: Boolean
        get() = inputSurface?.isValid == true

    @Synchronized
    override fun acquireInputSurface(width: Int, height: Int): Surface? {
        val existing = inputSurface
        if (existing != null && existing.isValid) {
            surfaceTexture?.setDefaultBufferSize(width.coerceAtLeast(16), height.coerceAtLeast(16))
            return existing
        }

        releaseInputSurface()
        val texture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(width.coerceAtLeast(16), height.coerceAtLeast(16))
            onFrameAvailable?.let { callback ->
                setOnFrameAvailableListener { st -> callback(st) }
            }
        }
        val surface = Surface(texture)
        surfaceTexture = texture
        inputSurface = surface
        return surface
    }

    @Synchronized
    override fun releaseInputSurface() {
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
    }
}

/**
 * Görüntü iyileştirme **Kapalı** iken doğrudan `SurfaceView` yüzeyine (HWC zero-copy),
 * **Açık** iken OpenGL ES / TFLite işleme yüzeyine (`SurfaceTexture` tabanlı ara yüzey)
 * geçişi soyutlayan yönlendirici.
 */
class DecoderSurfaceRouter {

    fun interface SurfaceChangeListener {
        fun onActiveSurfaceChanged(surface: Surface?, path: RenderingPath)
    }

    private val lock = Any()

    private var directSurface: Surface? = null
    private var enhancementProvider: EnhancementSurfaceProvider? = null
    private var enhancementSurface: Surface? = null
    private var enhancementWidth: Int = StreamProfile.MAX_FHD_WIDTH
    private var enhancementHeight: Int = StreamProfile.MAX_FHD_HEIGHT
    private var enhancementEnabled: Boolean = false

    private var activePath: RenderingPath = RenderingPath.DIRECT_SURFACE_VIEW
    private var activeSurface: Surface? = null
    private var changeListener: SurfaceChangeListener? = null

    fun setSurfaceChangeListener(listener: SurfaceChangeListener?) {
        synchronized(lock) {
            changeListener = listener
        }
    }

    /**
     * Doğrudan `SurfaceView` yüzeyini (HWC zero-copy yolu) bağlar veya ayırır.
     */
    fun attachDirectSurface(surface: Surface?) {
        synchronized(lock) {
            directSurface = surface
            recomputeRoutingLocked()
        }
    }

    /**
     * OpenGL ES / TFLite ara yüzey sağlayıcısını ve hedef video boyutlarını kaydeder.
     */
    fun attachEnhancementProvider(
        provider: EnhancementSurfaceProvider?,
        width: Int = StreamProfile.MAX_FHD_WIDTH,
        height: Int = StreamProfile.MAX_FHD_HEIGHT
    ) {
        synchronized(lock) {
            if (enhancementProvider !== provider) {
                enhancementProvider?.releaseInputSurface()
                enhancementSurface = null
            }
            enhancementProvider = provider
            enhancementWidth = width.coerceAtLeast(16)
            enhancementHeight = height.coerceAtLeast(16)
            recomputeRoutingLocked()
        }
    }

    /**
     * Görüntü iyileştirmeyi açar veya kapatır ve fiilen etkinleşen [RenderingPath] değerini döner.
     * İyileştirme sağlayıcısı hazır değilse siyah ekran oluşmaması için güvenle
     * [RenderingPath.DIRECT_SURFACE_VIEW] yoluna geri düşer.
     */
    fun setEnhancementEnabled(enabled: Boolean): RenderingPath {
        synchronized(lock) {
            enhancementEnabled = enabled
            if (!enabled) {
                enhancementProvider?.releaseInputSurface()
                enhancementSurface = null
            }
            recomputeRoutingLocked()
            return activePath
        }
    }

    fun getActiveSurface(): Surface? = synchronized(lock) { activeSurface }

    fun getActivePath(): RenderingPath = synchronized(lock) { activePath }

    fun isEnhancementEnabled(): Boolean = synchronized(lock) { enhancementEnabled }

    /**
     * Yönlendiriciye bağlı ara kaynakları serbest bırakır (doğrudan SurfaceView yüzeyi
     * sahibi olan View tarafından yönetildiği için kapatılmaz).
     */
    fun release() {
        synchronized(lock) {
            enhancementProvider?.releaseInputSurface()
            enhancementSurface = null
            enhancementProvider = null
            directSurface = null
            activeSurface = null
            activePath = RenderingPath.DIRECT_SURFACE_VIEW
            changeListener = null
        }
    }

    private fun recomputeRoutingLocked() {
        val previousSurface = activeSurface
        val previousPath = activePath

        if (enhancementEnabled) {
            val provider = enhancementProvider
            val candidate = provider?.acquireInputSurface(enhancementWidth, enhancementHeight)
            if (candidate != null && candidate.isValid) {
                enhancementSurface = candidate
                activeSurface = candidate
                activePath = RenderingPath.ENHANCED_GL_TFLITE
            } else {
                // Sağlayıcı henüz hazır değilse doğrudan HWC yoluna güvenli geri dönüş.
                enhancementSurface = null
                activeSurface = directSurface?.takeIf { it.isValid }
                activePath = RenderingPath.DIRECT_SURFACE_VIEW
            }
        } else {
            activeSurface = directSurface?.takeIf { it.isValid }
            activePath = RenderingPath.DIRECT_SURFACE_VIEW
        }

        if (previousSurface !== activeSurface || previousPath != activePath) {
            changeListener?.onActiveSurfaceChanged(activeSurface, activePath)
        }
    }
}
