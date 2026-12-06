package tr.net.projecttienediagadv.owlwatch.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.ImageViewCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityBroadcasterBinding
import tr.net.projecttienediagadv.owlwatch.media.CloudFrameBroadcaster
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import tr.net.projecttienediagadv.owlwatch.security.SecureTokenStore
import tr.net.projecttienediagadv.owlwatch.service.BroadcasterForegroundService
import java.security.SecureRandom

/**
 * Yayıncı ekranı:
 * - Seçilen yayın modu (Kapalı Ağ FHD / Uzaktan Bağlantı FHD / Bluetooth SD 0–5 FPS / Bluetooth HD 0–3 FPS)
 * - TieneDiaga Panel Eşleştirme kartı (6 haneli Pair Kodu → AndroidKeyStore şifreli Bearer jetonu)
 * - 6 haneli yerel eşleşme PIN / Oda Kodu üretimi ve gösterimi
 * - Bağlı izleyici sayısı ve canlı pil / sıcaklık telemetrisi
 * - Yayını Başlat / Durdur ([BroadcasterForegroundService] + [CloudFrameBroadcaster] / [ClosedNetworkTransport])
 * - OLED cihazlar için isteğe bağlı tam siyah (#000000) dokunmatik korumalı tasarruf perdesi
 */
class BroadcasterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBroadcasterBinding
    private lateinit var preferences: OwlwatchPreferences
    private lateinit var batteryTelemetryMonitor: BatteryTelemetryMonitor
    private lateinit var secureTokenStore: SecureTokenStore
    private val cloudClient = CloudPairAndStreamClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var closedNetworkTransport: ClosedNetworkTransport? = null
    private var cloudFrameBroadcaster: CloudFrameBroadcaster? = null
    private var selectedMode: MainActivity.BroadcastMode = MainActivity.BroadcastMode.CLOSED_NETWORK
    private var pairingPin: String = ""
    private var isBroadcasting: Boolean = false
    private var isOledCurtainActive: Boolean = false
    private var connectedViewers: Int = 0

    private var boundService: BroadcasterForegroundService? = null
    private var isServiceBound: Boolean = false

    private val secureRandom = SecureRandom()

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            startBroadcastingInternal()
        } else {
            Toast.makeText(
                this,
                R.string.broadcaster_cloud_camera_permission_required,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? BroadcasterForegroundService.LocalBinder ?: return
            val broadcasterService = localBinder.getService()
            boundService = broadcasterService
            isServiceBound = true
            connectedViewers = broadcasterService.getActiveViewerCount()
            renderViewerCount()
            broadcasterService.getLatestBatteryTelemetry()?.let { renderTelemetry(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            isServiceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBroadcasterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preferences = OwlwatchPreferences(this)
        batteryTelemetryMonitor = BatteryTelemetryMonitor(applicationContext)
        secureTokenStore = SecureTokenStore(this)
        selectedMode = parseModeExtra(intent.getStringExtra(EXTRA_BROADCAST_MODE))

        regeneratePairingPin()
        setupUi()
        renderModeHeader()
        renderCloudPairingState()
        renderViewerCount()
        renderBroadcastButtonState()
    }

    override fun onStart() {
        super.onStart()
        batteryTelemetryMonitor.start { telemetry ->
            runOnUiThread { renderTelemetry(telemetry) }
        }
        val bindIntent = Intent(this, BroadcasterForegroundService::class.java)
        bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        batteryTelemetryMonitor.stop()
        if (isServiceBound) {
            runCatching { unbindService(serviceConnection) }
            isServiceBound = false
            boundService = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        cloudFrameBroadcaster?.stop()
        cloudFrameBroadcaster = null
        closedNetworkTransport?.release()
        closedNetworkTransport = null
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupUi() {
        binding.btnBroadcasterBack.setOnClickListener { finish() }

        binding.btnRefreshPin.setOnClickListener {
            regeneratePairingPin()
        }

        binding.btnCloudPair.setOnClickListener {
            handleCloudPairClick()
        }

        binding.btnCloudUnpair.setOnClickListener {
            if (isBroadcasting) {
                stopBroadcasting()
            }
            secureTokenStore.clear()
            renderCloudPairingState()
        }

        binding.btnToggleBroadcast.setOnClickListener {
            if (isBroadcasting) {
                stopBroadcasting()
            } else {
                startBroadcasting()
            }
        }

        binding.btnOledBlackCurtain.setOnClickListener {
            setOledCurtainVisible(true)
        }

        // Dokunmatik korumalı katman: yanlışlıkla tek dokunuşları yutar, yalnızca uzun basışla açılır.
        binding.overlayOledBlack.setOnClickListener { /* Kasıtlı olarak tek dokunuşu yutar */ }
        binding.overlayOledBlack.setOnLongClickListener {
            setOledCurtainVisible(false)
            true
        }
    }

    private fun handleCloudPairClick() {
        val rawCode = binding.etCloudPairCode.text?.toString().orEmpty()
        val validCode = runCatching { CloudPairAndStreamClient.validatePairCode(rawCode) }
            .getOrElse { err ->
                binding.tvCloudPairStatus.text = err.message
                return
            }

        val defaultDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        binding.btnCloudPair.isEnabled = false
        binding.tvCloudPairStatus.setText(R.string.broadcaster_cloud_status_pairing)

        uiScope.launch {
            try {
                val claimed = withContext(Dispatchers.IO) {
                    cloudClient.claimPairCode(validCode, defaultDeviceName)
                }
                secureTokenStore.save(
                    SecureTokenStore.PairedDeviceCredentials(
                        deviceId = claimed.deviceId,
                        deviceName = claimed.deviceName,
                        token = claimed.token
                    )
                )
                binding.etCloudPairCode.setText("")
                renderCloudPairingState()
            } catch (err: Exception) {
                binding.tvCloudPairStatus.text = err.message ?: "Eşleştirme başarısız."
            } finally {
                binding.btnCloudPair.isEnabled = true
            }
        }
    }

    private fun renderCloudPairingState() {
        val creds = secureTokenStore.load()
        if (creds == null) {
            binding.layoutCloudUnpaired.visibility = View.VISIBLE
            binding.layoutCloudPaired.visibility = View.GONE
            binding.tvCloudPairStatus.setText(R.string.broadcaster_cloud_status_unpaired)
        } else {
            binding.layoutCloudUnpaired.visibility = View.GONE
            binding.layoutCloudPaired.visibility = View.VISIBLE
            binding.tvCloudPairedDevice.text = creds.deviceName
            binding.tvCloudPairStatus.text =
                getString(R.string.broadcaster_cloud_status_paired, creds.deviceName)
        }
    }

    private fun startBroadcasting() {
        if (selectedMode == MainActivity.BroadcastMode.REMOTE) {
            val creds = secureTokenStore.load()
            if (creds == null) {
                Toast.makeText(this, R.string.broadcaster_cloud_pair_required, Toast.LENGTH_LONG).show()
                return
            }
            val hasCamera = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasCamera) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
        }
        startBroadcastingInternal()
    }

    private fun startBroadcastingInternal() {
        val idleTimeoutMs = preferences.idleSleepSeconds * 1_000L
        val startIntent = BroadcasterForegroundService.createStartIntent(
            context = this,
            idleTimeoutMs = idleTimeoutMs
        )
        ContextCompat.startForegroundService(this, startIntent)

        when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK -> {
                val transport = closedNetworkTransport ?: ClosedNetworkTransport(this).also {
                    closedNetworkTransport = it
                }
                transport.registerBroadcaster(
                    serviceName = "Owlwatch-$pairingPin",
                    port = ClosedNetworkTransport.DEFAULT_STREAM_PORT,
                    modeLabel = resolveModeLabel()
                )
            }

            MainActivity.BroadcastMode.REMOTE -> {
                val creds = secureTokenStore.load()
                if (creds != null) {
                    cloudFrameBroadcaster?.stop()
                    val broadcaster = CloudFrameBroadcaster(
                        context = applicationContext,
                        client = cloudClient,
                        batteryMonitor = batteryTelemetryMonitor,
                        listener = object : CloudFrameBroadcaster.Listener {
                            override fun onFramePushed(
                                seq: Long,
                                rttMs: Long,
                                flashOn: Boolean,
                                preset: String
                            ) {
                                runOnUiThread {
                                    if (isBroadcasting) {
                                        binding.tvBroadcastStatus.text = getString(
                                            R.string.broadcaster_cloud_live_stats,
                                            seq,
                                            rttMs,
                                            preset.uppercase()
                                        )
                                    }
                                }
                            }

                            override fun onRemoteDisconnect() {
                                runOnUiThread {
                                    stopBroadcasting()
                                    Toast.makeText(
                                        this@BroadcasterActivity,
                                        R.string.broadcaster_cloud_remote_stopped,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }

                            override fun onError(message: String, fatal: Boolean) {
                                runOnUiThread {
                                    binding.tvBroadcastStatus.text = message
                                    if (fatal && isBroadcasting) {
                                        stopBroadcasting()
                                    }
                                }
                            }
                        }
                    )
                    cloudFrameBroadcaster = broadcaster
                    broadcaster.start(deviceBearerToken = creds.token, initialPreset = "hd")
                }
            }

            MainActivity.BroadcastMode.BLUETOOTH -> {
                // Bluetooth modu ön plan servisi üzerinden yürütülür.
            }
        }

        isBroadcasting = true
        renderBroadcastButtonState()

        if (preferences.amoledBlackOverlayEnabled) {
            setOledCurtainVisible(true)
        }
    }

    private fun stopBroadcasting() {
        cloudFrameBroadcaster?.stop()
        cloudFrameBroadcaster = null
        closedNetworkTransport?.unregisterBroadcaster()
        startService(BroadcasterForegroundService.createStopIntent(this))
        isBroadcasting = false
        connectedViewers = 0
        setOledCurtainVisible(false)
        renderViewerCount()
        renderBroadcastButtonState()
    }

    private fun setOledCurtainVisible(visible: Boolean) {
        isOledCurtainActive = visible
        binding.overlayOledBlack.visibility = if (visible) View.VISIBLE else View.GONE
        val controller = WindowInsetsControllerCompat(window, binding.broadcasterRootFrame)
        if (visible) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun regeneratePairingPin() {
        val code = secureRandom.nextInt(1_000_000)
        pairingPin = String.format(java.util.Locale.US, "%06d", code)
        binding.tvPairingPin.text = "${pairingPin.substring(0, 3)} ${pairingPin.substring(3)}"
    }

    private fun renderModeHeader() {
        binding.tvBroadcastModeLabel.text = resolveModeLabel()
    }

    private fun renderBroadcastButtonState() {
        if (isBroadcasting) {
            binding.btnToggleBroadcast.setText(R.string.broadcaster_btn_stop)
            binding.btnToggleBroadcast.setBackgroundColor(0xFFDC2626.toInt())
            binding.btnToggleBroadcast.setTextColor(0xFFFFFFFF.toInt())
            binding.tvBroadcastStatus.text =
                getString(R.string.broadcaster_status_live, resolveModeLabel())
        } else {
            binding.btnToggleBroadcast.setText(R.string.broadcaster_btn_start)
            binding.btnToggleBroadcast.setBackgroundColor(
                ContextCompat.getColor(this, R.color.owl_accent)
            )
            binding.btnToggleBroadcast.setTextColor(
                ContextCompat.getColor(this, R.color.owl_black)
            )
            binding.tvBroadcastStatus.setText(R.string.broadcaster_status_idle)
        }
    }

    private fun renderViewerCount() {
        binding.tvConnectedViewers.text =
            getString(R.string.broadcaster_viewers_count, connectedViewers)
    }

    private fun renderTelemetry(telemetry: BatteryTelemetry) {
        val formatted = BatteryTelemetryFormatter.format(telemetry)
        val tempText = BatteryTelemetryFormatter.formatTemperature(telemetry.temperatureCelsius)
        val thermalText = when (telemetry.thermalLevel) {
            ThermalLevel.NORMAL -> getString(R.string.broadcaster_thermal_normal)
            ThermalLevel.MODERATE -> getString(R.string.broadcaster_thermal_moderate)
            ThermalLevel.SEVERE -> getString(R.string.broadcaster_thermal_severe)
            ThermalLevel.CRITICAL -> getString(R.string.broadcaster_thermal_critical)
        }

        binding.tvBroadcasterLiveTelemetry.text = getString(
            R.string.broadcaster_telemetry_format,
            formatted.displayText,
            tempText,
            thermalText
        )
        binding.tvBroadcasterLiveTelemetry.setTextColor(formatted.colorArgb)
        ImageViewCompat.setImageTintList(
            binding.ivBroadcasterLiveBattery,
            ColorStateList.valueOf(formatted.colorArgb)
        )
    }

    private fun resolveModeLabel(): String = when (selectedMode) {
        MainActivity.BroadcastMode.CLOSED_NETWORK ->
            getString(R.string.broadcaster_mode_closed_fhd)

        MainActivity.BroadcastMode.REMOTE ->
            getString(R.string.broadcaster_mode_remote_fhd)

        MainActivity.BroadcastMode.BLUETOOTH ->
            if (preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) {
                getString(R.string.broadcaster_mode_bt_hd)
            } else {
                getString(R.string.broadcaster_mode_bt_sd)
            }
    }

    private fun parseModeExtra(raw: String?): MainActivity.BroadcastMode =
        MainActivity.BroadcastMode.entries.firstOrNull { it.name == raw }
            ?: MainActivity.BroadcastMode.CLOSED_NETWORK

    companion object {
        const val EXTRA_BROADCAST_MODE = "extra_broadcast_mode"

        fun createIntent(context: Context, mode: MainActivity.BroadcastMode): Intent =
            Intent(context, BroadcasterActivity::class.java).apply {
                putExtra(EXTRA_BROADCAST_MODE, mode.name)
            }
    }
}
