package tr.net.projecttienediagadv.owlwatch.enhance

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * OpenGL ES 3.0 üzerinde alıcı taraflı (sıfır yayıncı yükü) AMD FidelityFX CAS
 * (Contrast Adaptive Sharpening) + hafif deblocking görüntü iyileştirici.
 *
 * SD, HD ve FHD tüm yayın profillerinde donanım video çözücüsünden gelen OES dış dokusunu
 * (`GL_TEXTURE_EXTERNAL_OES`) gerçek zamanlı olarak işleyip hedef [Surface] üzerine çizer.
 */
class GpuCasEnhancer(
    initialSharpness: Float = DEFAULT_SHARPNESS,
    initialDeblockStrength: Float = DEFAULT_DEBLOCK_STRENGTH
) : Closeable {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null

    private var programId: Int = 0
    private var oesTextureId: Int = 0
    private var uTexMatrixLoc: Int = -1
    private var uTexelSizeLoc: Int = -1
    private var uSharpnessLoc: Int = -1
    private var uDeblockLoc: Int = -1

    @Volatile
    private var sharpness: Float = initialSharpness.coerceIn(0f, 1f)

    @Volatile
    private var deblockStrength: Float = initialDeblockStrength.coerceIn(0f, 1f)

    @Volatile
    private var initialized: Boolean = false

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(FULLSCREEN_QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(FULLSCREEN_QUAD_COORDS)
            position(0)
        }

    fun isInitialized(): Boolean = initialized

    fun getExternalTextureId(): Int = oesTextureId

    fun setSharpness(value: Float) {
        sharpness = value.coerceIn(0f, 1f)
    }

    fun setDeblockStrength(value: Float) {
        deblockStrength = value.coerceIn(0f, 1f)
    }

    /**
     * EGL 1.4 / OpenGL ES 3.0 bağlamını ve CAS + deblocking shader programını başlatır.
     * @return Oluşturulan `GL_TEXTURE_EXTERNAL_OES` doku kimliği; hata durumunda `0`.
     */
    @Synchronized
    fun initialize(outputSurface: Surface): Int {
        release()
        if (!outputSurface.isValid) return 0

        return runCatching {
            initEgl(outputSurface)
            initGlResources()
            initialized = true
            oesTextureId
        }.getOrElse {
            release()
            0
        }
    }

    /**
     * Çıkış [Surface] değiştiğinde yalnızca EGL pencere yüzeyini yeniden bağlar.
     */
    @Synchronized
    fun updateOutputSurface(outputSurface: Surface): Boolean {
        if (!initialized || !outputSurface.isValid || eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return false
        }
        val config = eglConfig ?: return false
        return runCatching {
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            val surfaceAttrs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, outputSurface, surfaceAttrs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "EGL pencere yüzeyi oluşturulamadı." }
            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "EGL bağlamı etkinleştirilemedi."
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Harici OES dokusundaki güncel video karesini FidelityFX CAS + hafif deblocking
     * fragment shader ile işleyip çıkış yüzeyine sunar.
     */
    @Synchronized
    fun renderFrame(
        texMatrix: FloatArray,
        viewportWidth: Int,
        viewportHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int
    ): Boolean {
        if (!initialized || eglSurface == EGL14.EGL_NO_SURFACE) return false
        if (viewportWidth <= 0 || viewportHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) {
            return false
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            return false
        }

        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES30.glUseProgram(programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform2f(uTexelSizeLoc, 1.0f / sourceWidth.toFloat(), 1.0f / sourceHeight.toFloat())
        GLES30.glUniform1f(uSharpnessLoc, sharpness)
        GLES30.glUniform1f(uDeblockLoc, deblockStrength)

        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        return EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    @Synchronized
    fun release() {
        initialized = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
        }
        if (programId != 0) {
            runCatching { GLES30.glDeleteProgram(programId) }
            programId = 0
        }
        if (oesTextureId != 0) {
            runCatching { GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0) }
            oesTextureId = 0
        }
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        eglConfig = null
    }

    override fun close() {
        release()
    }

    private fun initEgl(outputSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display alınamadı." }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "EGL başlatılamadı." }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or EGLExt_OPENGL_ES3_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
        ) { "Uygun OpenGL ES 3.0 EGL yapılandırması bulunamadı." }

        eglConfig = configs[0]
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "OpenGL ES 3.0 bağlamı oluşturulamadı." }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, outputSurface, surfaceAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "EGL pencere yüzeyi oluşturulamadı." }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "EGL bağlamı geçerli yapılamadı."
        }
    }

    private fun initGlResources() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER_ES3)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_CAS_DEBLOCK_ES3)
        programId = GLES30.glCreateProgram()
        GLES30.glAttachShader(programId, vs)
        GLES30.glAttachShader(programId, fs)
        GLES30.glLinkProgram(programId)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, linkStatus, 0)
        check(linkStatus[0] == GLES30.GL_TRUE) {
            "GL program bağlama hatası: ${GLES30.glGetProgramInfoLog(programId)}"
        }

        uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
        uTexelSizeLoc = GLES30.glGetUniformLocation(programId, "uTexelSize")
        uSharpnessLoc = GLES30.glGetUniformLocation(programId, "uSharpness")
        uDeblockLoc = GLES30.glGetUniformLocation(programId, "uDeblock")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES30.GL_TRUE) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            "Shader derleme hatası: $log"
        }
        return shader
    }

    companion object {
        const val DEFAULT_SHARPNESS = 0.65f
        const val DEFAULT_DEBLOCK_STRENGTH = 0.22f
        private const val EGLExt_OPENGL_ES3_BIT = 0x0040

        // (x, y, u, v)
        private val FULLSCREEN_QUAD_COORDS = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )

        const val VERTEX_SHADER_ES3 = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        /**
         * AMD FidelityFX CAS (Contrast Adaptive Sharpening) + hafif sıkıştırma deblocking
         * OpenGL ES 3.0 fragment shader'ı.
         */
        const val FRAGMENT_SHADER_CAS_DEBLOCK_ES3 = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in vec2 vTexCoord;
uniform samplerExternalOES sTexture;
uniform vec2 uTexelSize;
uniform float uSharpness;
uniform float uDeblock;

out vec4 fragColor;

float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
    vec3 e = texture(sTexture, vTexCoord).rgb;
    vec3 b = texture(sTexture, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 d = texture(sTexture, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 f = texture(sTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb;
    vec3 h = texture(sTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb;

    // 1) Hafif kenar-duyarlı deblocking (düşük bitrate SD/Bluetooth blok artefaktlarını yumuşatır)
    vec3 crossAvg = 0.25 * (b + d + f + h);
    float edgeDiff = abs(luma(e) - luma(crossAvg));
    float deblockWeight = uDeblock * (1.0 - smoothstep(0.02, 0.14, edgeDiff));
    vec3 base = mix(e, crossAvg, deblockWeight);

    // 2) AMD FidelityFX CAS (Contrast Adaptive Sharpening) çekirdeği
    vec3 mnRGB = min(min(min(d, base), min(f, b)), h);
    vec3 mxRGB = max(max(max(d, base), max(f, b)), h);
    vec3 rcpMRGB = 1.0 / max(mxRGB, vec3(1e-4));
    vec3 ampRGB = clamp(min(mnRGB, 2.0 - mxRGB) * rcpMRGB, 0.0, 1.0);
    ampRGB = sqrt(ampRGB);

    float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
    vec3 wRGB = ampRGB * peak;
    vec3 rcpWeight = 1.0 / (1.0 + 4.0 * wRGB);

    vec3 casOut = clamp(((b + d + f + h) * wRGB + base) * rcpWeight, 0.0, 1.0);
    fragColor = vec4(casOut, 1.0);
}
"""
    }
}
