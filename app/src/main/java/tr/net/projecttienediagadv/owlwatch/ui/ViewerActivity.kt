package tr.net.projecttienediagadv.owlwatch.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.ImageViewCompat
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityViewerBinding
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel

/**
 * İzleyici video yüzeyi için yerel 0° → 90° → 180° → 270° → 0° döndürme durum makinesi.
 * Saf JVM birim testlerinde doğrudan doğrulanabilir.
 */
class ViewerRotationState(initialDegrees: Int = 0) {

    var currentDegrees: Int = normalize(initialDegrees)
        private set

    /**
     * Saat yönünde 90° döndürür ve yeni açıyı döndürür.
     */
    fun rotateClockwise(): Int {
        currentDegrees = (currentDegrees + STEP_DEGREES) % FULL_CIRCLE_DEGREES
        return currentDegrees
    }

    /**
     * Döndürme açısını 0° değerine sıfırlar.
     */
    fun reset(): Int {
        currentDegrees = 0
        return currentDegrees
    }

    /**
     * 90° veya 270° döndürmede en-boy eksenlerinin yer değiştirip değiştirmediğini bildirir.
     */
    fun isAxisSwapped(): Boolean = currentDegrees == 90 || currentDegrees == 270

    companion object {
        const val STEP_DEGREES = 90
        const val FULL_CIRCLE_DEGREES = 360

        fun normalize(degrees: Int): Int {
            val mod = ((degrees % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
            return ((mod / STEP_DEGREES) * STEP_DEGREES) % FULL_CIRCLE_DEGREES
        }
    }
}

/**
 * Pil yüzdesine göre görsel renk seviyesi.
 */
enum class BatterySeverity {
    UNKNOWN,
    GOOD,
    MEDIUM,
    LOW,
    CRITICAL
}

/**
 * Biçimlendirilmiş pil telemetri sonucu.
 */
data class FormattedBatteryTelemetry(
    val displayText: String,
    val severity: BatterySeverity,
    val colorArgb: Int,
    val isCharging: Boolean
)

/**
 * Yayıncı telefon pil telemetrisini (`%XX`, şarj simgesi ve renk seviyesi) saf JVM'de biçimlendirir.
 */
object BatteryTelemetryFormatter {

    const val COLOR_UNKNOWN = 0xFF9CA3AF.toInt()
    const val COLOR_GOOD = 0xFF2DD4BF.toInt()
    const val COLOR_MEDIUM = 0xFFFACC15.toInt()
    const val COLOR_LOW = 0xFFFB923C.toInt()
    const val COLOR_CRITICAL = 0xFFEF4444.toInt()

    fun format(levelPercent: Int, isCharging: Boolean): FormattedBatteryTelemetry {
        if (levelPercent !in 0..100) {
            return FormattedBatteryTelemetry(
                displayText = "%--",
                severity = BatterySeverity.UNKNOWN,
                colorArgb = COLOR_UNKNOWN,
                isCharging = isCharging
            )
        }

        val severity = when {
            levelPercent <= 15 -> BatterySeverity.CRITICAL
            levelPercent <= 30 -> BatterySeverity.LOW
            levelPercent <= 55 -> BatterySeverity.MEDIUM
            else -> BatterySeverity.GOOD
        }

        val color = when {
            isCharging && severity != BatterySeverity.CRITICAL -> COLOR_GOOD
            severity == BatterySeverity.CRITICAL -> COLOR_CRITICAL
            severity == BatterySeverity.LOW -> COLOR_LOW
            severity == BatterySeverity.MEDIUM -> COLOR_MEDIUM
            else -> COLOR_GOOD
        }

        val chargingSuffix = if (isCharging) " ⚡" else ""
        return FormattedBatteryTelemetry(
            displayText = "%$levelPercent$chargingSuffix",
            severity = severity,
            colorArgb = color,
            isCharging = isCharging
        )
    }

    fun format(telemetry: BatteryTelemetry): FormattedBatteryTelemetry =
        format(telemetry.levelPercent, telemetry.isCharging)

    fun formatTemperature(temperatureCelsius: Float?): String {
        if (temperatureCelsius == null || temperatureCelsius.isNaN()) return "--°C"
        return String.format(java.util.Locale.US, "%.1f°C", temperatureCelsius)
    }
}

/**
 * İzleyici ekranı:
 * - Tam ekran destekli [android.view.SurfaceView] video gösterimi
 * - Üst telemetri şeridi (yayıncı pil yüzdesi + şarj simgesi, aktif mod/çözünürlük/FPS, termal uyarı rozeti)
 * - 6 butonlu alt kontrol çubuğu:
 *   Kulaklık, Mikrofon (açıkken kulaklık otomatik geçici susturulur), Flaş,
 *   90° Döndürme, Tam Ekran (Immersive Mode), Bağlantıyı Kes (Kırmızı X)
 */
class ViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    interface ControlCommandListener {
        fun onHeadphonesListeningChanged(enabled: Boolean) {}
        fun onMicrophoneTalkChanged(enabled: Boolean) {}
        fun onBroadcasterFlashChanged(enabled: Boolean) {}
        fun onDisconnectRequested() {}
    }

    private lateinit var binding: ActivityViewerBinding
    private lateinit var preferences: OwlwatchPreferences

    private val rotationState = ViewerRotationState()
    private var selectedMode: MainActivity.BroadcastMode = MainActivity.BroadcastMode.CLOSED_NETWORK

    private var userWantsHeadphonesListening: Boolean = true
    private var isMicActive: Boolean = false
    private var isHeadphonesTemporarilyMutedByMic: Boolean = false
    private var isFlashEnabled: Boolean = false
    private var isFullscreenImmersive: Boolean = false
    private var chromeVisible: Boolean = true

    var commandListener: ControlCommandListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preferences = OwlwatchPreferences(this)
        selectedMode = parseModeExtra(intent.getStringExtra(EXTRA_BROADCAST_MODE))

        binding.videoSurfaceView.holder.addCallback(this)
        binding.videoSurfaceView.setOnClickListener {
            if (isFullscreenImmersive) {
                setChromeVisibility(!chromeVisible)
            }
        }

        setupControlBar()
        renderInitialTelemetry()
        renderAudioAndControlStates()
    }

    override fun onDestroy() {
        exitImmersiveMode()
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        applySurfaceRotation()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) = Unit

    /**
     * Yayıncıdan gelen anlık pil ve termal telemetri paketini üst şeride yansıtır.
     */
    fun updateBroadcasterTelemetry(
        telemetry: BatteryTelemetry,
        resolutionLabel: String? = null,
        fps: Int? = null
    ) {
        val formatted = BatteryTelemetryFormatter.format(telemetry)
        binding.tvBroadcasterBattery.text = formatted.displayText
        binding.tvBroadcasterBattery.setTextColor(formatted.colorArgb)
        ImageViewCompat.setImageTintList(
            binding.ivBroadcasterBattery,
            ColorStateList.valueOf(formatted.colorArgb)
        )

        if (resolutionLabel != null || fps != null) {
            val modeText = resolveModeDisplayName(selectedMode)
            val resText = resolutionLabel ?: defaultResolutionLabel(selectedMode)
            val fpsText = fps?.let { "$it FPS" } ?: defaultFpsLabel(selectedMode)
            binding.tvStreamMetrics.text = "$modeText • $resText • $fpsText"
        }

        when {
            telemetry.thermalLevel == ThermalLevel.CRITICAL -> {
                binding.tvThermalBadge.visibility = View.VISIBLE
                binding.tvThermalBadge.setText(R.string.viewer_thermal_critical)
                binding.tvThermalBadge.setBackgroundColor(0xD9DC2626.toInt())
            }

            telemetry.hasThermalWarning || telemetry.thermalLevel == ThermalLevel.SEVERE -> {
                binding.tvThermalBadge.visibility = View.VISIBLE
                binding.tvThermalBadge.setText(R.string.viewer_thermal_warning)
                binding.tvThermalBadge.setBackgroundColor(0xD9B45309.toInt())
            }

            else -> {
                binding.tvThermalBadge.visibility = View.GONE
            }
        }
    }

    private fun setupControlBar() {
        binding.btnControlHeadphones.setOnClickListener {
            userWantsHeadphonesListening = !userWantsHeadphonesListening
            if (!isMicActive) {
                commandListener?.onHeadphonesListeningChanged(userWantsHeadphonesListening)
            }
            renderAudioAndControlStates()
        }

        binding.btnControlMic.setOnClickListener {
            toggleMicrophoneTalk()
        }

        binding.btnControlFlash.setOnClickListener {
            isFlashEnabled = !isFlashEnabled
            commandListener?.onBroadcasterFlashChanged(isFlashEnabled)
            renderAudioAndControlStates()
            Toast.makeText(
                this,
                if (isFlashEnabled) R.string.viewer_flash_on else R.string.viewer_flash_off,
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnControlRotate.setOnClickListener {
            val degrees = rotationState.rotateClockwise()
            applySurfaceRotation()
            Toast.makeText(
                this,
                getString(R.string.viewer_rotation_toast, degrees),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnControlFullscreen.setOnClickListener {
            isFullscreenImmersive = !isFullscreenImmersive
            if (isFullscreenImmersive) {
                enterImmersiveMode()
            } else {
                exitImmersiveMode()
                setChromeVisibility(true)
            }
            renderAudioAndControlStates()
        }

        binding.btnControlDisconnect.setOnClickListener {
            disconnectAndFinish()
        }
    }

    /**
     * Mikrofon açıldığında yankı/geri beslemeyi önlemek için kulaklığı otomatik geçici susturur;
     * mikrofon kapatıldığında kulaklık önceki dinleme durumuna geri döner.
     */
    private fun toggleMicrophoneTalk() {
        isMicActive = !isMicActive
        if (isMicActive) {
            if (userWantsHeadphonesListening) {
                isHeadphonesTemporarilyMutedByMic = true
                commandListener?.onHeadphonesListeningChanged(false)
            }
            commandListener?.onMicrophoneTalkChanged(true)
        } else {
            commandListener?.onMicrophoneTalkChanged(false)
            if (isHeadphonesTemporarilyMutedByMic && userWantsHeadphonesListening) {
                isHeadphonesTemporarilyMutedByMic = false
                commandListener?.onHeadphonesListeningChanged(true)
            } else {
                isHeadphonesTemporarilyMutedByMic = false
            }
        }
        renderAudioAndControlStates()
    }

    private fun renderInitialTelemetry() {
        val modeText = resolveModeDisplayName(selectedMode)
        val resText = defaultResolutionLabel(selectedMode)
        val fpsText = defaultFpsLabel(selectedMode)
        binding.tvStreamMetrics.text = "$modeText • $resText • $fpsText"
        binding.tvBroadcasterBattery.setText(R.string.viewer_battery_unknown)
        binding.tvThermalBadge.visibility = View.GONE
    }

    private fun renderAudioAndControlStates() {
        val accent = ContextCompat.getColor(this, R.color.owl_accent)
        val primary = ContextCompat.getColor(this, R.color.owl_text_primary)
        val muted = ContextCompat.getColor(this, R.color.owl_text_secondary)
        val micActiveColor = 0xFFEF4444.toInt()
        val flashActiveColor = 0xFFFACC15.toInt()

        val effectiveHeadphonesActive = userWantsHeadphonesListening && !isMicActive
        ImageViewCompat.setImageTintList(
            binding.btnControlHeadphones,
            ColorStateList.valueOf(if (effectiveHeadphonesActive) accent else muted)
        )
        binding.btnControlHeadphones.alpha = if (isHeadphonesTemporarilyMutedByMic) 0.45f else 1.0f

        ImageViewCompat.setImageTintList(
            binding.btnControlMic,
            ColorStateList.valueOf(if (isMicActive) micActiveColor else primary)
        )

        ImageViewCompat.setImageTintList(
            binding.btnControlFlash,
            ColorStateList.valueOf(if (isFlashEnabled) flashActiveColor else primary)
        )

        ImageViewCompat.setImageTintList(
            binding.btnControlFullscreen,
            ColorStateList.valueOf(if (isFullscreenImmersive) accent else primary)
        )

        when {
            isMicActive -> {
                binding.tvAudioStatusBanner.setText(R.string.viewer_audio_mic_active_muted)
                binding.tvAudioStatusBanner.setTextColor(micActiveColor)
            }

            effectiveHeadphonesActive -> {
                binding.tvAudioStatusBanner.setText(R.string.viewer_audio_headphones_active)
                binding.tvAudioStatusBanner.setTextColor(accent)
            }

            else -> {
                binding.tvAudioStatusBanner.setText(R.string.viewer_audio_muted)
                binding.tvAudioStatusBanner.setTextColor(muted)
            }
        }
    }

    private fun applySurfaceRotation() {
        val surface = binding.videoSurfaceView
        surface.rotation = rotationState.currentDegrees.toFloat()
        val rootW = binding.viewerRootContainer.width
        val rootH = binding.viewerRootContainer.height
        if (rootW > 0 && rootH > 0 && rotationState.isAxisSwapped()) {
            val scale = minOf(rootW.toFloat() / rootH.toFloat(), rootH.toFloat() / rootW.toFloat())
            surface.scaleX = scale
            surface.scaleY = scale
        } else {
            surface.scaleX = 1f
            surface.scaleY = 1f
        }
    }

    private fun enterImmersiveMode() {
        val controller = WindowInsetsControllerCompat(window, binding.viewerRootContainer)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitImmersiveMode() {
        val controller = WindowInsetsControllerCompat(window, binding.viewerRootContainer)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun setChromeVisibility(visible: Boolean) {
        chromeVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.topTelemetryBar.visibility = vis
        binding.bottomControlBar.visibility = vis
        binding.tvAudioStatusBanner.visibility = vis
    }

    private fun disconnectAndFinish() {
        if (isMicActive) {
            isMicActive = false
            commandListener?.onMicrophoneTalkChanged(false)
        }
        if (isFlashEnabled) {
            isFlashEnabled = false
            commandListener?.onBroadcasterFlashChanged(false)
        }
        commandListener?.onHeadphonesListeningChanged(false)
        commandListener?.onDisconnectRequested()
        finish()
    }

    private fun resolveModeDisplayName(mode: MainActivity.BroadcastMode): String = when (mode) {
        MainActivity.BroadcastMode.CLOSED_NETWORK -> getString(R.string.mode_closed_network)
        MainActivity.BroadcastMode.REMOTE -> getString(R.string.mode_remote)
        MainActivity.BroadcastMode.BLUETOOTH -> getString(R.string.mode_bluetooth)
    }

    private fun defaultResolutionLabel(mode: MainActivity.BroadcastMode): String = when (mode) {
        MainActivity.BroadcastMode.CLOSED_NETWORK,
        MainActivity.BroadcastMode.REMOTE -> "1080p"

        MainActivity.BroadcastMode.BLUETOOTH ->
            if (preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) "1080p" else "360p"
    }

    private fun defaultFpsLabel(mode: MainActivity.BroadcastMode): String = when (mode) {
        MainActivity.BroadcastMode.CLOSED_NETWORK,
        MainActivity.BroadcastMode.REMOTE -> "30 FPS"

        MainActivity.BroadcastMode.BLUETOOTH ->
            if (preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) "0–3 FPS" else "0–5 FPS"
    }

    private fun parseModeExtra(raw: String?): MainActivity.BroadcastMode =
        MainActivity.BroadcastMode.entries.firstOrNull { it.name == raw }
            ?: MainActivity.BroadcastMode.CLOSED_NETWORK

    companion object {
        const val EXTRA_BROADCAST_MODE = "extra_broadcast_mode"

        fun createIntent(context: Context, mode: MainActivity.BroadcastMode): Intent =
            Intent(context, ViewerActivity::class.java).apply {
                putExtra(EXTRA_BROADCAST_MODE, mode.name)
            }
    }
}
