package tr.net.projecttienediagadv.owlwatch.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.ImageViewCompat
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.ConnectionHistoryEntry
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityViewerBinding
import tr.net.projecttienediagadv.owlwatch.net.BluetoothStreamViewerClient
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.net.DiscoveredDevice
import tr.net.projecttienediagadv.owlwatch.net.HttpStreamViewerClient
import tr.net.projecttienediagadv.owlwatch.power.ThermalAndPowerManager
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel

/**
 * İzleyici video yüzeyi için yerel 0° → 90° → 180° → 270° → 0° döndürme durum makinesi.
 * Saf JVM birim testlerinde doğrudan doğrulanabilir.
 */
class ViewerRotationState(initialDegrees: Int = 0) {

    @Volatile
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
     * Döndürme açısını normalize ederek doğrudan atar.
     */
    fun setDegrees(degrees: Int): Int {
        currentDegrees = normalize(degrees)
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
 * İzleyici ekranı (2 aşamalı: Kurulum -> Canlı İzleme):
 * - Kurulum: Bluetooth / Kapalı Devre / Uzaktan bağlantı seçimi, yerel ağ keşfi, panodan IP yapıştırma
 * - Canlı İzleme: Tam ekran `SurfaceView`, üst `CANLI` + mod ikonu + yalnızca Bluetooth'ta görünür `SD`/`HD` butonu + yayıncı pil göstergesi,
 *   mikrofon açıkken `Konuşuluyor…` hapı (yarı-çift yönlü çakışmasız ses), tam ekrandan çıkış yüzen butonu ve 6 butonlu cam kontrol çubuğu.
 */
class ViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    interface ControlCommandListener {
        fun onHeadphonesListeningChanged(enabled: Boolean) {}
        fun onMicrophoneTalkChanged(enabled: Boolean) {}
        fun onBroadcasterFlashChanged(enabled: Boolean) {}
        fun onBluetoothQualityChanged(quality: BluetoothQuality) {}
        fun onDisconnectRequested() {}
    }

    private lateinit var binding: ActivityViewerBinding
    private lateinit var preferences: OwlwatchPreferences

    private var closedNetworkTransport: ClosedNetworkTransport? = null
    private val rotationState = ViewerRotationState()
    private var selectedMode: MainActivity.BroadcastMode = MainActivity.BroadcastMode.CLOSED_NETWORK
    private var selectedBtDeviceName: String? = null
    private var discoveredLocalDevice: DiscoveredDevice? = null

    private var httpViewerClient: HttpStreamViewerClient? = null
    private var btViewerClient: BluetoothStreamViewerClient? = null

    @Volatile
    private var surfaceReady: Boolean = false

    @Volatile
    private var lastJpegBytes: ByteArray? = null

    private var activeRotationTargetKey: String = ""
    private val surfaceDrawLock = Any()
    private val drawDstRect = RectF()
    private var reusableBitmap: Bitmap? = null
    private val redrawExecutor = Executors.newSingleThreadExecutor()
    private val surfacePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pendingRenderFrame = AtomicReference<ByteArray?>(null)
    private val renderScheduled = AtomicBoolean(false)

    @Volatile
    private var activeHttpHost: String = ""

    @Volatile
    private var activeHttpPort: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT

    @Volatile
    private var lastRecoveryDiscoveryMs: Long = 0L

    @Volatile
    private var isRecoveryDiscovering: Boolean = false

    @Volatile
    private var isConnectedToStream: Boolean = false

    @Volatile
    private var hasReceivedFirstFrame: Boolean = false

    private var userEditedLocalIp: Boolean = false
    private var isAutoFillingLocalIp: Boolean = false
    private var userWantsHeadphonesListening: Boolean = false
    private var isMicActive: Boolean = false
    private var isHeadphonesTemporarilyMutedByMic: Boolean = false
    private var isFlashEnabled: Boolean = false
    private var activeHttpQualityPreset: String = "sd"
    private var isFullscreenImmersive: Boolean = false
    private var pendingBtAction: (() -> Unit)? = null

    private val btPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingBtAction
        pendingBtAction = null
        action?.invoke()
    }

    var commandListener: ControlCommandListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsHelper.applySystemBarInsets(
            view = binding.viewerSetupHeader,
            applyTop = true,
            applyBottom = false
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.viewerConnectFooter,
            applyTop = false,
            applyBottom = true,
            includeIme = true
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.topTelemetryBar,
            applyTop = true,
            applyBottom = false
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.viewerBottomDockContainer,
            applyTop = false,
            applyBottom = true
        )

        preferences = OwlwatchPreferences(this)
        selectedMode = parseModeExtra(intent.getStringExtra(EXTRA_BROADCAST_MODE))

        binding.videoSurfaceView.holder.addCallback(this)

        setupSetupStage()
        setupActiveControlBar()
        renderViewerModeSelector()
        renderSelectedBtBadge()
        renderAllConnectionHistories()
        renderStage()
    }

    override fun onResume() {
        super.onResume()
        if (!isConnectedToStream && selectedMode == MainActivity.BroadcastMode.BLUETOOTH) {
            renderSelectedBtBadge()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!isConnectedToStream && selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK) {
            startLocalDiscovery()
        }
    }

    override fun onStop() {
        closedNetworkTransport?.stopDiscovery()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            val focused = currentFocus
            if (focused is EditText) {
                val outRect = Rect()
                focused.getGlobalVisibleRect(outRect)
                if (!outRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    hideSoftKeyboard()
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun hideSoftKeyboard() {
        val focused = currentFocus
        val token = focused?.windowToken ?: binding.viewerRootContainer.windowToken
        focused?.clearFocus()
        WindowInsetsControllerCompat(window, binding.viewerRootContainer)
            .hide(WindowInsetsCompat.Type.ime())
        if (token != null) {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(token, 0)
        }
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopRecoveryDiscovery()
        stopActiveViewerClients()
        pendingRenderFrame.set(null)
        lastJpegBytes = null
        releaseReusableBitmap()
        redrawExecutor.shutdownNow()
        exitImmersiveMode()
        closedNetworkTransport?.release()
        closedNetworkTransport = null
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        triggerImmediateRedraw()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        applySurfaceRotation()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    /**
     * Yayıncıdan gelen anlık pil ve termal telemetri paketini üst şeride yansıtır.
     */
    fun updateBroadcasterTelemetry(telemetry: BatteryTelemetry) {
        val formatted = BatteryTelemetryFormatter.format(telemetry)
        binding.tvBroadcasterBattery.text = formatted.displayText
        binding.tvBroadcasterBattery.setTextColor(formatted.colorArgb)
        ImageViewCompat.setImageTintList(
            binding.ivBroadcasterBattery,
            ColorStateList.valueOf(formatted.colorArgb)
        )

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

    private fun setupSetupStage() {
        binding.btnViewerBack.setOnClickListener { finish() }
        binding.btnViewerSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.cardViewerModeBt.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.BLUETOOTH
            closedNetworkTransport?.stopDiscovery()
            renderViewerModeSelector()
            renderSelectedBtBadge()
        }
        binding.cardViewerModeLocal.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.CLOSED_NETWORK
            renderViewerModeSelector()
            startLocalDiscovery()
        }
        binding.cardViewerModeRemote.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.REMOTE
            closedNetworkTransport?.stopDiscovery()
            renderViewerModeSelector()
        }

        val hideOnDoneListener = TextView.OnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_NULL
            ) {
                hideSoftKeyboard()
                true
            } else {
                false
            }
        }
        binding.etViewerLocalIp.setOnEditorActionListener(hideOnDoneListener)
        binding.etViewerLocalPin.setOnEditorActionListener(hideOnDoneListener)
        binding.etViewerRemotePin.setOnEditorActionListener(hideOnDoneListener)
        binding.etViewerRemoteIp.setOnEditorActionListener(hideOnDoneListener)

        binding.btnViewerBtPaired.setOnClickListener {
            runWithBluetoothPermissions(needScan = false) {
                BluetoothDevicePickerDialog.showPairedDevicesDialog(
                    context = this,
                    allowAllOption = false
                ) { name, _ ->
                    if (!name.isNullOrBlank()) {
                        selectedBtDeviceName = name
                        renderSelectedBtBadge()
                        connectToStream()
                    }
                }
            }
        }

        binding.btnViewerBtPairNew.setOnClickListener {
            runWithBluetoothPermissions(needScan = true) {
                BluetoothDevicePickerDialog.showDiscoverAndPairDialog(this) { name, _ ->
                    selectedBtDeviceName = name
                    renderSelectedBtBadge()
                }
            }
        }

        binding.etViewerLocalIp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isAutoFillingLocalIp) {
                    userEditedLocalIp = !s.isNullOrBlank()
                }
            }
        })

        binding.btnPasteIp.setOnClickListener {
            pasteIpFromClipboard()
        }

        binding.btnConnectStream.setOnClickListener {
            connectToStream()
        }
    }

    private fun renderViewerModeSelector() {
        val emerald = ContextCompat.getColor(this, R.color.owl_emerald)
        val muted = ContextCompat.getColor(this, R.color.owl_text_secondary)

        fun styleCard(active: Boolean, card: View, icon: android.widget.ImageView, label: TextView) {
            card.setBackgroundResource(if (active) R.drawable.bg_card_emerald_active else R.drawable.bg_card_dark)
            val tint = if (active) emerald else muted
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(tint))
            label.setTextColor(tint)
        }

        styleCard(
            selectedMode == MainActivity.BroadcastMode.BLUETOOTH,
            binding.cardViewerModeBt,
            binding.ivViewerModeBt,
            binding.tvViewerModeBt
        )
        styleCard(
            selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK,
            binding.cardViewerModeLocal,
            binding.ivViewerModeLocal,
            binding.tvViewerModeLocal
        )
        styleCard(
            selectedMode == MainActivity.BroadcastMode.REMOTE,
            binding.cardViewerModeRemote,
            binding.ivViewerModeRemote,
            binding.tvViewerModeRemote
        )

        binding.layoutViewerConfigBt.visibility =
            if (selectedMode == MainActivity.BroadcastMode.BLUETOOTH) View.VISIBLE else View.GONE
        binding.layoutViewerConfigLocal.visibility =
            if (selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK) View.VISIBLE else View.GONE
        binding.layoutViewerConfigRemote.visibility =
            if (selectedMode == MainActivity.BroadcastMode.REMOTE) View.VISIBLE else View.GONE
    }

    private fun renderSelectedBtBadge() {
        val name = selectedBtDeviceName
        binding.tvViewerSelectedBtDevice.text = if (name.isNullOrBlank()) {
            getString(R.string.bt_selected_device_none)
        } else {
            getString(R.string.bt_selected_device_format, name)
        }
    }

    private fun runWithBluetoothPermissions(needScan: Boolean, action: () -> Unit) {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!BluetoothDevicePickerDialog.hasConnectPermission(this)) {
                missing.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (needScan && !BluetoothDevicePickerDialog.hasScanPermission(this)) {
                missing.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        } else if (needScan && !BluetoothDevicePickerDialog.hasScanPermission(this)) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (missing.isEmpty()) {
            action()
        } else {
            pendingBtAction = action
            btPermissionsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startLocalDiscovery() {
        binding.tvLocalDiscoveryStatus.setText(R.string.viewer_local_scanning)
        val transport = closedNetworkTransport ?: ClosedNetworkTransport(this).also {
            closedNetworkTransport = it
        }
        transport.discoverBroadcasters(
            enableUdpBroadcastFallback = true,
            callback = object : ClosedNetworkTransport.DiscoveryCallback {
                override fun onDeviceFound(device: DiscoveredDevice) {
                    discoveredLocalDevice = device
                    runOnUiThread {
                        binding.tvLocalDiscoveryStatus.text =
                            getString(R.string.viewer_local_found, "${device.name} (${device.hostAddress})")
                        val currentText = binding.etViewerLocalIp.text?.toString()?.trim().orEmpty()
                        val looksLikeIpv6 = currentText.count { it == ':' } > 1
                        val shouldAutoFill = currentText.isEmpty() || looksLikeIpv6 || !userEditedLocalIp
                        if (shouldAutoFill && ClosedNetworkTransport.isPrivateLanIpv4(device.hostAddress)) {
                            isAutoFillingLocalIp = true
                            binding.etViewerLocalIp.setText("${device.hostAddress}:${device.port}")
                            isAutoFillingLocalIp = false
                        }
                    }
                }
            }
        )
    }

    private fun pasteIpFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, R.string.viewer_clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        binding.etViewerRemoteIp.setText(text)
        Toast.makeText(this, R.string.viewer_clipboard_pasted, Toast.LENGTH_SHORT).show()
    }

    private fun connectToStream() {
        hideSoftKeyboard()
        var resolvedHttpHost: String? = null
        var resolvedHttpPort: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT
        var resolvedHttpPin = ""

        when (selectedMode) {
            MainActivity.BroadcastMode.BLUETOOTH -> {
                if (selectedBtDeviceName.isNullOrBlank()) {
                    Toast.makeText(this, R.string.viewer_bt_required, Toast.LENGTH_SHORT).show()
                    return
                }
            }

            MainActivity.BroadcastMode.CLOSED_NETWORK -> {
                val pin = binding.etViewerLocalPin.text?.toString()?.trim().orEmpty()
                if (pin.length < 4) {
                    Toast.makeText(this, R.string.viewer_pin_required, Toast.LENGTH_SHORT).show()
                    return
                }
                val rawIp = binding.etViewerLocalIp.text?.toString()?.trim().orEmpty()
                    .ifEmpty { discoveredLocalDevice?.let { "${it.hostAddress}:${it.port}" }.orEmpty() }
                val parsed = HttpStreamViewerClient.parseHostPort(rawIp)
                if (parsed == null) {
                    Toast.makeText(this, R.string.viewer_local_ip_required, Toast.LENGTH_LONG).show()
                    return
                }
                resolvedHttpHost = parsed.first
                resolvedHttpPort = parsed.second
                resolvedHttpPin = pin
            }

            MainActivity.BroadcastMode.REMOTE -> {
                val pin = binding.etViewerRemotePin.text?.toString()?.trim().orEmpty()
                val ip = binding.etViewerRemoteIp.text?.toString()?.trim().orEmpty()
                if (pin.length < 4) {
                    Toast.makeText(this, R.string.viewer_pin_required, Toast.LENGTH_SHORT).show()
                    return
                }
                val parsed = HttpStreamViewerClient.parseHostPort(ip)
                if (parsed == null) {
                    Toast.makeText(this, R.string.viewer_ip_required, Toast.LENGTH_SHORT).show()
                    return
                }
                resolvedHttpHost = parsed.first
                resolvedHttpPort = parsed.second
                resolvedHttpPin = pin
            }
        }

        stopActiveViewerClients()
        closedNetworkTransport?.stopDiscovery()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isConnectedToStream = true
        hasReceivedFirstFrame = false
        isMicActive = false
        userWantsHeadphonesListening = false
        isHeadphonesTemporarilyMutedByMic = false
        isFlashEnabled = false
        activeHttpQualityPreset = "sd"
        isFullscreenImmersive = false
        activeRotationTargetKey = when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK -> "lan:${resolvedHttpHost.orEmpty()}:$resolvedHttpPort"
            MainActivity.BroadcastMode.REMOTE -> "remote:${resolvedHttpHost.orEmpty()}:$resolvedHttpPort"
            MainActivity.BroadcastMode.BLUETOOTH -> "bt:${selectedBtDeviceName.orEmpty()}"
        }
        rotationState.setDegrees(preferences.getViewerRotation(activeRotationTargetKey))

        configureActiveViewerHeader()
        renderAudioAndControlStates()
        renderStage()

        val endpointLabel = when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK,
            MainActivity.BroadcastMode.REMOTE -> "${resolvedHttpHost.orEmpty()}:$resolvedHttpPort"

            MainActivity.BroadcastMode.BLUETOOTH -> selectedBtDeviceName.orEmpty()
        }
        binding.tvViewerLiveBadge.setText(R.string.viewer_connecting_badge)
        binding.tvViewerConnectionStatus.text = getString(R.string.viewer_connecting_overlay, endpointLabel)
        binding.tvViewerConnectionStatus.visibility = View.VISIBLE

        when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK,
            MainActivity.BroadcastMode.REMOTE -> {
                val host = resolvedHttpHost ?: return
                startHttpViewerClient(host, resolvedHttpPort, resolvedHttpPin)
            }

            MainActivity.BroadcastMode.BLUETOOTH -> {
                val target = selectedBtDeviceName ?: return
                startBluetoothViewerClient(target)
            }
        }
    }

    private fun onFrameActiveUi() {
        if (isRecoveryDiscovering) {
            stopRecoveryDiscovery()
        }
        if (binding.tvViewerConnectionStatus.visibility != View.GONE) {
            binding.tvViewerConnectionStatus.visibility = View.GONE
        }
        binding.tvViewerLiveBadge.setText(R.string.viewer_live_badge)
        if (!hasReceivedFirstFrame) {
            hasReceivedFirstFrame = true
            recordSuccessfulConnectionHistory()
        }
    }

    private fun startHttpViewerClient(host: String, port: Int, pin: String) {
        activeHttpHost = host
        activeHttpPort = port
        lastRecoveryDiscoveryMs = 0L
        stopRecoveryDiscovery()
        val client = HttpStreamViewerClient(
            host = host,
            port = port,
            pin = pin,
            context = applicationContext,
            listener = object : HttpStreamViewerClient.Listener {
                override fun onConnected() {
                    runOnUiThread {
                        if (isConnectedToStream) {
                            onFrameActiveUi()
                        }
                    }
                }

                override fun onFrame(
                    jpegBytes: ByteArray,
                    seq: Long,
                    battery: Int,
                    isCharging: Boolean,
                    tempC: Float?,
                    flashOn: Boolean,
                    fps: Double
                ) {
                    enqueueFrameRender(jpegBytes)
                    val telemetry = buildTelemetrySnapshot(battery, isCharging, tempC)
                    runOnUiThread {
                        if (!isConnectedToStream) return@runOnUiThread
                        onFrameActiveUi()
                        isFlashEnabled = flashOn
                        updateBroadcasterTelemetry(telemetry)
                        renderAudioAndControlStates()
                        if (binding.btnBtQuality.visibility == View.VISIBLE) {
                            renderQualityBadge()
                        }
                    }
                }

                override fun onUnauthorized() {
                    runOnUiThread {
                        Toast.makeText(
                            this@ViewerActivity,
                            R.string.viewer_error_unauthorized,
                            Toast.LENGTH_LONG
                        ).show()
                        disconnectToSetup()
                    }
                }

                override fun onMaxViewersReached() {
                    runOnUiThread {
                        Toast.makeText(
                            this@ViewerActivity,
                            R.string.viewer_error_max_viewers,
                            Toast.LENGTH_LONG
                        ).show()
                        disconnectToSetup()
                    }
                }

                override fun onError(message: String) {
                    if (isConnectedToStream && selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK) {
                        maybeTriggerLanRecoveryDiscovery()
                    }
                    runOnUiThread {
                        if (!isConnectedToStream) return@runOnUiThread
                        binding.tvViewerConnectionStatus.text =
                            getString(R.string.viewer_waiting_connection_overlay, message)
                        binding.tvViewerConnectionStatus.visibility = View.VISIBLE
                    }
                }
            }
        )
        httpViewerClient = client
        client.start()
    }

    private fun startBluetoothViewerClient(targetDevice: String) {
        val client = BluetoothStreamViewerClient(
            context = applicationContext,
            targetDeviceNameOrAddress = targetDevice,
            listener = object : BluetoothStreamViewerClient.Listener {
                override fun onFrame(jpegBytes: ByteArray) {
                    enqueueFrameRender(jpegBytes)
                    if (!hasReceivedFirstFrame) {
                        runOnUiThread {
                            if (isConnectedToStream) {
                                onFrameActiveUi()
                            }
                        }
                    }
                }

                override fun onTelemetry(
                    battery: Int,
                    isCharging: Boolean,
                    tempC: Float?,
                    flashOn: Boolean
                ) {
                    val telemetry = buildTelemetrySnapshot(battery, isCharging, tempC)
                    runOnUiThread {
                        if (!isConnectedToStream) return@runOnUiThread
                        isFlashEnabled = flashOn
                        updateBroadcasterTelemetry(telemetry)
                        renderAudioAndControlStates()
                    }
                }

                override fun onError(message: String) {
                    runOnUiThread {
                        if (isConnectedToStream) {
                            Toast.makeText(this@ViewerActivity, message, Toast.LENGTH_LONG).show()
                            disconnectToSetup()
                        }
                    }
                }
            }
        )
        btViewerClient = client
        client.start()
    }

    private fun stopActiveViewerClients() {
        httpViewerClient?.stop()
        httpViewerClient = null
        btViewerClient?.stop()
        btViewerClient = null
    }

    private fun buildTelemetrySnapshot(
        battery: Int,
        isCharging: Boolean,
        tempC: Float?
    ): BatteryTelemetry {
        val thermalLevel = ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(tempC)
        val hasWarning = thermalLevel == ThermalLevel.SEVERE || thermalLevel == ThermalLevel.CRITICAL
        return BatteryTelemetry(
            levelPercent = battery,
            isCharging = isCharging,
            temperatureCelsius = tempC,
            thermalLevel = thermalLevel,
            hasThermalWarning = hasWarning,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun releaseReusableBitmap() {
        synchronized(surfaceDrawLock) {
            val bmp = reusableBitmap
            reusableBitmap = null
            if (bmp != null && !bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
        }
    }

    private fun decodeWithReusableBitmapLocked(jpegBytes: ByteArray): Bitmap? {
        val current = reusableBitmap?.takeIf { !it.isRecycled }
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.RGB_565
            if (current != null) {
                inBitmap = current
            }
        }
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        }.getOrElse {
            val fallbackOpts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            runCatching {
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, fallbackOpts)
            }.getOrNull()
        }
        if (decoded != null && decoded !== current) {
            if (current != null && !current.isRecycled) {
                runCatching { current.recycle() }
            }
            reusableBitmap = decoded
        }
        return decoded
    }

    private fun renderJpegToSurface(jpegBytes: ByteArray) {
        lastJpegBytes = jpegBytes
        if (!surfaceReady || !isConnectedToStream) return
        synchronized(surfaceDrawLock) {
            if (!surfaceReady || !isConnectedToStream) return
            val bitmap = decodeWithReusableBitmapLocked(jpegBytes) ?: return
            val holder = binding.videoSurfaceView.holder
            val canvas = runCatching { holder.lockCanvas() }.getOrNull() ?: return
            try {
                val vw = canvas.width.toFloat()
                val vh = canvas.height.toFloat()
                val bw = bitmap.width.toFloat()
                val bh = bitmap.height.toFloat()
                canvas.drawColor(Color.BLACK)
                if (vw > 0f && vh > 0f && bw > 0f && bh > 0f) {
                    val degrees = rotationState.currentDegrees
                    val swapped = degrees == 90 || degrees == 270
                    val effectiveW = if (swapped) bh else bw
                    val effectiveH = if (swapped) bw else bh
                    val scale = minOf(vw / effectiveW, vh / effectiveH)
                    val drawW = bw * scale
                    val drawH = bh * scale
                    drawDstRect.set(-drawW * 0.5f, -drawH * 0.5f, drawW * 0.5f, drawH * 0.5f)
                    canvas.save()
                    canvas.translate(vw * 0.5f, vh * 0.5f)
                    canvas.rotate(degrees.toFloat())
                    canvas.drawBitmap(bitmap, null, drawDstRect, surfacePaint)
                    canvas.restore()
                }
            } finally {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
        }
    }

    private fun enqueueFrameRender(jpegBytes: ByteArray) {
        lastJpegBytes = jpegBytes
        pendingRenderFrame.set(jpegBytes)
        scheduleRenderDrain()
    }

    private fun scheduleRenderDrain() {
        if (!isConnectedToStream || redrawExecutor.isShutdown) return
        if (!renderScheduled.compareAndSet(false, true)) return
        val submitted = runCatching {
            redrawExecutor.execute {
                try {
                    while (isConnectedToStream) {
                        val next = pendingRenderFrame.getAndSet(null) ?: break
                        renderJpegToSurface(next)
                    }
                } finally {
                    renderScheduled.set(false)
                    if (isConnectedToStream && pendingRenderFrame.get() != null) {
                        scheduleRenderDrain()
                    }
                }
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            renderScheduled.set(false)
        }
    }

    private fun maybeTriggerLanRecoveryDiscovery() {
        val now = System.currentTimeMillis()
        if (isRecoveryDiscovering || now - lastRecoveryDiscoveryMs < LAN_RECOVERY_THROTTLE_MS) return
        lastRecoveryDiscoveryMs = now
        isRecoveryDiscovering = true
        runOnUiThread {
            if (!isConnectedToStream || selectedMode != MainActivity.BroadcastMode.CLOSED_NETWORK) {
                isRecoveryDiscovering = false
                return@runOnUiThread
            }
            val transport = closedNetworkTransport ?: ClosedNetworkTransport(this).also {
                closedNetworkTransport = it
            }
            transport.discoverBroadcasters(
                enableUdpBroadcastFallback = true,
                callback = object : ClosedNetworkTransport.DiscoveryCallback {
                    override fun onDeviceFound(device: DiscoveredDevice) {
                        if (!isConnectedToStream || selectedMode != MainActivity.BroadcastMode.CLOSED_NETWORK) return
                        if (!ClosedNetworkTransport.isPrivateLanIpv4(device.hostAddress)) return
                        discoveredLocalDevice = device
                        if (device.hostAddress != activeHttpHost || device.port != activeHttpPort) {
                            activeHttpHost = device.hostAddress
                            activeHttpPort = device.port
                            httpViewerClient?.updateEndpoint(device.hostAddress, device.port)
                            stopRecoveryDiscovery()
                            runOnUiThread {
                                if (!isConnectedToStream) return@runOnUiThread
                                binding.tvViewerConnectionStatus.text = getString(
                                    R.string.viewer_connecting_overlay,
                                    "${device.hostAddress}:${device.port}"
                                )
                                binding.tvViewerConnectionStatus.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            )
        }
    }

    private fun stopRecoveryDiscovery() {
        if (isRecoveryDiscovering) {
            isRecoveryDiscovering = false
            closedNetworkTransport?.stopDiscovery()
        }
    }

    private fun triggerImmediateRedraw() {
        val bytes = lastJpegBytes ?: return
        if (!surfaceReady || !isConnectedToStream || redrawExecutor.isShutdown) return
        pendingRenderFrame.set(bytes)
        scheduleRenderDrain()
    }

    private fun recordSuccessfulConnectionHistory() {
        when (selectedMode) {
            MainActivity.BroadcastMode.BLUETOOTH -> {
                val devName = selectedBtDeviceName?.trim().orEmpty()
                if (devName.isNotEmpty()) {
                    preferences.addConnectionHistory(
                        OwlwatchPreferences.HISTORY_MODE_BLUETOOTH,
                        ConnectionHistoryEntry(label = devName, target = devName)
                    )
                }
            }

            MainActivity.BroadcastMode.CLOSED_NETWORK -> {
                val pin = binding.etViewerLocalPin.text?.toString()?.trim().orEmpty()
                val typedIp = binding.etViewerLocalIp.text?.toString()?.trim().orEmpty()
                val target = typedIp.ifEmpty {
                    discoveredLocalDevice?.let { "${it.hostAddress}:${it.port}" } ?: "Kapalı Devre"
                }
                val label = discoveredLocalDevice?.name ?: target
                preferences.addConnectionHistory(
                    OwlwatchPreferences.HISTORY_MODE_LAN,
                    ConnectionHistoryEntry(label = label, target = target, pin = pin)
                )
            }

            MainActivity.BroadcastMode.REMOTE -> {
                val ip = binding.etViewerRemoteIp.text?.toString()?.trim().orEmpty()
                val pin = binding.etViewerRemotePin.text?.toString()?.trim().orEmpty()
                if (ip.isNotEmpty()) {
                    preferences.addConnectionHistory(
                        OwlwatchPreferences.HISTORY_MODE_REMOTE,
                        ConnectionHistoryEntry(label = ip, target = ip, pin = pin)
                    )
                }
            }
        }
        renderAllConnectionHistories()
    }

    private fun renderAllConnectionHistories() {
        renderHistoryForMode(
            modeKey = OwlwatchPreferences.HISTORY_MODE_BLUETOOTH,
            sectionView = binding.layoutHistoryBt,
            container = binding.containerHistoryBt
        )
        renderHistoryForMode(
            modeKey = OwlwatchPreferences.HISTORY_MODE_LAN,
            sectionView = binding.layoutHistoryLocal,
            container = binding.containerHistoryLocal
        )
        renderHistoryForMode(
            modeKey = OwlwatchPreferences.HISTORY_MODE_REMOTE,
            sectionView = binding.layoutHistoryRemote,
            container = binding.containerHistoryRemote
        )
    }

    private fun renderHistoryForMode(
        modeKey: String,
        sectionView: View,
        container: LinearLayout
    ) {
        val items = preferences.getConnectionHistory(modeKey)
        container.removeAllViews()
        if (modeKey == OwlwatchPreferences.HISTORY_MODE_BLUETOOTH) {
            sectionView.visibility = View.VISIBLE
            binding.tvViewerBtHistoryEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            if (items.isEmpty()) return
        } else {
            if (items.isEmpty()) {
                sectionView.visibility = View.GONE
                return
            }
            sectionView.visibility = View.VISIBLE
        }
        val dp = resources.displayMetrics.density
        items.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_input_dark)
                setPadding((12 * dp).toInt(), (9 * dp).toInt(), (6 * dp).toInt(), (9 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * dp).toInt()
                }
            }

            val labelView = TextView(this).apply {
                text = if (entry.label == entry.target) entry.label else "${entry.label} • ${entry.target}"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@ViewerActivity, R.color.owl_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    applyHistoryEntry(modeKey, entry)
                }
            }

            val removeView = TextView(this).apply {
                text = "×"
                textSize = 16f
                gravity = Gravity.CENTER
                contentDescription = getString(R.string.viewer_history_remove_desc)
                setTextColor(ContextCompat.getColor(this@ViewerActivity, R.color.owl_text_secondary))
                setPadding((10 * dp).toInt(), (2 * dp).toInt(), (10 * dp).toInt(), (2 * dp).toInt())
                setOnClickListener {
                    preferences.removeConnectionHistory(modeKey, entry)
                    renderHistoryForMode(modeKey, sectionView, container)
                }
            }

            row.addView(labelView)
            row.addView(removeView)
            container.addView(row)
        }
    }

    private fun applyHistoryEntry(modeKey: String, entry: ConnectionHistoryEntry) {
        when (modeKey) {
            OwlwatchPreferences.HISTORY_MODE_BLUETOOTH -> {
                val alreadySelected = selectedBtDeviceName == entry.target
                selectedBtDeviceName = entry.target
                renderSelectedBtBadge()
                if (alreadySelected) {
                    connectToStream()
                }
            }

            OwlwatchPreferences.HISTORY_MODE_LAN -> {
                val currentIp = binding.etViewerLocalIp.text?.toString()?.trim().orEmpty()
                val currentPin = binding.etViewerLocalPin.text?.toString()?.trim().orEmpty()
                if (entry.target != "Kapalı Devre") {
                    binding.etViewerLocalIp.setText(entry.target)
                }
                binding.etViewerLocalPin.setText(entry.pin)
                if (entry.pin.length >= 4 && currentPin == entry.pin && currentIp == entry.target) {
                    connectToStream()
                }
            }

            OwlwatchPreferences.HISTORY_MODE_REMOTE -> {
                val currentIp = binding.etViewerRemoteIp.text?.toString()?.trim().orEmpty()
                val currentPin = binding.etViewerRemotePin.text?.toString()?.trim().orEmpty()
                binding.etViewerRemoteIp.setText(entry.target)
                binding.etViewerRemotePin.setText(entry.pin)
                if (currentIp == entry.target && currentPin == entry.pin && entry.pin.length >= 4) {
                    connectToStream()
                }
            }
        }
    }

    private fun configureActiveViewerHeader() {
        val modeIconRes = when (selectedMode) {
            MainActivity.BroadcastMode.BLUETOOTH -> R.drawable.ic_bluetooth
            MainActivity.BroadcastMode.CLOSED_NETWORK -> R.drawable.ic_local_shield
            MainActivity.BroadcastMode.REMOTE -> R.drawable.ic_remote_globe
        }
        binding.ivViewerModeIcon.setImageResource(modeIconRes)

        // Tüm izleme modlarında (Bluetooth, Kapalı Devre, Uzaktan) SD / HD kalite butonu görünür
        binding.btnBtQuality.visibility = View.VISIBLE
        renderQualityBadge()

        binding.tvBroadcasterBattery.setText(R.string.viewer_battery_unknown)
        binding.tvThermalBadge.visibility = View.GONE
    }

    private fun renderQualityBadge() {
        val isHd = if (selectedMode == MainActivity.BroadcastMode.BLUETOOTH) {
            preferences.bluetoothProfile == BluetoothQuality.HD_3FPS
        } else {
            activeHttpQualityPreset == "hd"
        }
        binding.btnBtQuality.setText(if (isHd) R.string.viewer_bt_quality_hd else R.string.viewer_bt_quality_sd)
        binding.btnBtQuality.setTextColor(
            ContextCompat.getColor(
                this,
                if (isHd) R.color.owl_amber else R.color.owl_text_primary
            )
        )
        binding.btnBtQuality.setBackgroundResource(
            if (isHd) R.drawable.bg_card_amber_active else R.drawable.bg_pill_dark
        )
    }

    private fun setupActiveControlBar() {
        binding.btnBtQuality.setOnClickListener {
            if (selectedMode == MainActivity.BroadcastMode.BLUETOOTH) {
                val next = if (preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) {
                    BluetoothQuality.SD_5FPS
                } else {
                    BluetoothQuality.HD_3FPS
                }
                preferences.bluetoothProfile = next
                renderQualityBadge()
                val preset = if (next == BluetoothQuality.HD_3FPS) "hd" else "sd"
                btViewerClient?.sendCommand("""{"type":"quality","preset":"$preset"}""")
                commandListener?.onBluetoothQualityChanged(next)
                val label = getString(
                    if (next == BluetoothQuality.HD_3FPS) R.string.viewer_bt_quality_hd else R.string.viewer_bt_quality_sd
                )
                Toast.makeText(this, getString(R.string.viewer_bt_quality_toast, label), Toast.LENGTH_SHORT).show()
            } else {
                activeHttpQualityPreset = if (activeHttpQualityPreset == "hd") "sd" else "hd"
                renderQualityBadge()
                httpViewerClient?.sendCommand("""{"type":"quality","preset":"$activeHttpQualityPreset"}""")
                Toast.makeText(
                    this,
                    if (activeHttpQualityPreset == "hd") {
                        R.string.viewer_http_quality_toast_hd
                    } else {
                        R.string.viewer_http_quality_toast_sd
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.btnControlMic.setOnClickListener {
            toggleMicrophoneTalk()
        }

        binding.btnControlHeadphones.setOnClickListener {
            userWantsHeadphonesListening = !userWantsHeadphonesListening
            if (!isMicActive) {
                commandListener?.onHeadphonesListeningChanged(userWantsHeadphonesListening)
            }
            renderAudioAndControlStates()
        }

        binding.btnControlFlash.setOnClickListener {
            isFlashEnabled = !isFlashEnabled
            val flashCmd = """{"type":"flash","enabled":$isFlashEnabled}"""
            httpViewerClient?.sendCommand(flashCmd)
            btViewerClient?.sendCommand(flashCmd)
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
            if (activeRotationTargetKey.isNotBlank()) {
                preferences.setViewerRotation(activeRotationTargetKey, degrees)
            }
            applySurfaceRotation()
            Toast.makeText(
                this,
                getString(R.string.viewer_rotation_toast, degrees),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnControlFullscreen.setOnClickListener {
            setFullscreenState(true)
        }

        binding.btnExitFullscreen.setOnClickListener {
            setFullscreenState(false)
        }

        binding.btnControlDisconnect.setOnClickListener {
            disconnectToSetup()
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

    private fun renderAudioAndControlStates() {
        val amber = ContextCompat.getColor(this, R.color.owl_amber)
        val emerald = ContextCompat.getColor(this, R.color.owl_emerald)
        val primary = ContextCompat.getColor(this, R.color.owl_text_primary)
        val muted = ContextCompat.getColor(this, R.color.owl_text_secondary)

        val effectiveHeadphonesActive = userWantsHeadphonesListening && !isMicActive
        ImageViewCompat.setImageTintList(
            binding.btnControlHeadphones,
            ColorStateList.valueOf(if (effectiveHeadphonesActive) emerald else muted)
        )
        binding.btnControlHeadphones.alpha = if (isHeadphonesTemporarilyMutedByMic) 0.45f else 1.0f

        ImageViewCompat.setImageTintList(
            binding.btnControlMic,
            ColorStateList.valueOf(if (isMicActive) amber else primary)
        )
        binding.tvTalkingIndicator.visibility = if (isMicActive) View.VISIBLE else View.GONE

        ImageViewCompat.setImageTintList(
            binding.btnControlFlash,
            ColorStateList.valueOf(if (isFlashEnabled) amber else primary)
        )

        ImageViewCompat.setImageTintList(
            binding.btnControlFullscreen,
            ColorStateList.valueOf(if (isFullscreenImmersive) emerald else primary)
        )
    }

    private fun setFullscreenState(fullscreen: Boolean) {
        isFullscreenImmersive = fullscreen
        if (fullscreen) {
            enterImmersiveMode()
            binding.topTelemetryBar.visibility = View.GONE
            binding.viewerBottomDockContainer.visibility = View.GONE
            binding.btnExitFullscreen.visibility = View.VISIBLE
        } else {
            exitImmersiveMode()
            binding.topTelemetryBar.visibility = View.VISIBLE
            binding.viewerBottomDockContainer.visibility = View.VISIBLE
            binding.btnExitFullscreen.visibility = View.GONE
        }
        renderAudioAndControlStates()
    }

    private fun applySurfaceRotation() {
        val surface = binding.videoSurfaceView
        surface.rotation = 0f
        surface.scaleX = 1f
        surface.scaleY = 1f
        triggerImmediateRedraw()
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

    private fun disconnectToSetup() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopRecoveryDiscovery()
        stopActiveViewerClients()
        pendingRenderFrame.set(null)
        lastJpegBytes = null
        releaseReusableBitmap()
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

        setFullscreenState(false)
        isConnectedToStream = false
        hasReceivedFirstFrame = false
        binding.tvViewerConnectionStatus.visibility = View.GONE
        renderStage()
        if (selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK) {
            startLocalDiscovery()
        }
    }

    private fun renderStage() {
        binding.layoutViewerSetup.visibility = if (isConnectedToStream) View.GONE else View.VISIBLE
        binding.layoutViewerActive.visibility = if (isConnectedToStream) View.VISIBLE else View.GONE
    }

    private fun parseModeExtra(raw: String?): MainActivity.BroadcastMode =
        MainActivity.BroadcastMode.entries.firstOrNull { it.name == raw }
            ?: MainActivity.BroadcastMode.CLOSED_NETWORK

    companion object {
        const val EXTRA_BROADCAST_MODE = "extra_broadcast_mode"
        private const val LAN_RECOVERY_THROTTLE_MS = 6_000L

        fun createIntent(context: Context, mode: MainActivity.BroadcastMode): Intent =
            Intent(context, ViewerActivity::class.java).apply {
                putExtra(EXTRA_BROADCAST_MODE, mode.name)
            }
    }
}
