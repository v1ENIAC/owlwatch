package tr.net.projecttienediagadv.owlwatch.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.ImageViewCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.OemFamily
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityBroadcasterBinding
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.net.LanBroadcastIdentity
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.OemBatteryHelper
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import tr.net.projecttienediagadv.owlwatch.security.SecureTokenStore
import tr.net.projecttienediagadv.owlwatch.service.BroadcasterForegroundService
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/**
 * Yayıncı ekranı (2 aşamalı: Kurulum -> Tam Siyah Önizlemesiz Aktif Yayın):
 * - Bağlantı Modu: Bluetooth / Kapalı Devre / Uzaktan
 * - Yayın Kamerası: Arka Kamera / Ön Kamera (`useFrontCamera: Boolean`)
 * - Dinamik mod kartları: Gerçek eşleşmiş Bluetooth listesi, Kapalı Devre PIN,
 *   Uzaktan PIN + IP:Port paylaşımı + TieneDiaga Panel Eşleştirme (`SecureTokenStore`)
 * - Aktif yayın aşaması: Kamera önizlemesi olmadan servis durumunu ve bağlı cihazları gösterir.
 */
class BroadcasterActivity : AppCompatActivity() {

    private data class ConnectedViewerRow(val id: Long, val name: String, val detail: String)

    private lateinit var binding: ActivityBroadcasterBinding
    private lateinit var preferences: OwlwatchPreferences
    private lateinit var secureTokenStore: SecureTokenStore
    private val cloudClient = CloudPairAndStreamClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var pendingBtAction: (() -> Unit)? = null
    private var selectedMode: MainActivity.BroadcastMode = MainActivity.BroadcastMode.REMOTE
    private var useFrontCamera: Boolean = false
    private var selectedBtDeviceName: String? = null
    private var activeRemotePort: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT
    private var remoteEndpoint: String = ""
    private var isBroadcasting: Boolean = false
    private var broadcastStateJob: Job? = null
    private var lastBroadcastState = BroadcasterForegroundService.State()
    private var startingBroadcast = false
    private var powerSettingsPromptShown = false
    private val connectedViewerRows = mutableListOf<ConnectedViewerRow>()

    private val secureRandom = SecureRandom()

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            startBroadcasting()
        } else {
            Toast.makeText(
                this,
                R.string.broadcaster_cloud_camera_permission_required,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val btPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingBtAction
        pendingBtAction = null
        action?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityBroadcasterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsHelper.applySystemBarInsets(
            view = binding.broadcasterSetupHeader,
            applyTop = true,
            applyBottom = false
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.broadcasterStartFooter,
            applyTop = false,
            applyBottom = true,
            includeIme = true
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.broadcasterActiveHeader,
            applyTop = true,
            applyBottom = false
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.broadcasterStopFooter,
            applyTop = false,
            applyBottom = true
        )

        preferences = OwlwatchPreferences(this)
        secureTokenStore = SecureTokenStore(this)
        selectedMode = parseModeExtra(intent.getStringExtra(EXTRA_BROADCAST_MODE))

        val pinnedEndpoint = if (preferences.pinRemoteLocked) preferences.pinnedRemoteEndpoint else null
        if (!pinnedEndpoint.isNullOrBlank()) {
            val parsedPort = pinnedEndpoint.substringAfterLast(':', "").toIntOrNull()
            if (parsedPort != null && parsedPort in ClosedNetworkTransport.MIN_PORT..ClosedNetworkTransport.MAX_PORT) {
                activeRemotePort = parsedPort
            }
            remoteEndpoint = pinnedEndpoint
        } else {
            activeRemotePort = ClosedNetworkTransport.DEFAULT_STREAM_PORT
            remoteEndpoint = resolveLocalIpEndpoint(activeRemotePort)
        }
        binding.tvRemoteIp.text = remoteEndpoint
        renderLocalBroadcastId(preferences.getLocalBroadcastId())

        binding.switchPinLocal.isChecked = preferences.pinLocalLocked
        if (preferences.pinLocalLocked) {
            binding.etLocalPin.setText(preferences.pinnedLocalPin.orEmpty())
        } else {
            binding.etLocalPin.setText("")
        }

        binding.switchPinRemote.isChecked = preferences.pinRemoteLocked
        if (preferences.pinRemoteLocked) {
            binding.etRemotePin.setText(preferences.pinnedRemotePin.orEmpty())
        } else {
            binding.etRemotePin.setText("")
        }

        setupUi()
        renderModeSelector()
        renderCameraSelector()
        renderCloudPairingState()
        renderSelectedBtTarget()
        renderConnectedDevicesList()
        renderStage()
    }

    override fun onResume() {
        super.onResume()
        renderCloudPairingState()
        if (selectedMode == MainActivity.BroadcastMode.BLUETOOTH) {
            renderSelectedBtTarget()
        }
    }

    override fun onStart() {
        super.onStart()
        broadcastStateJob = uiScope.launch {
            BroadcasterForegroundService.state.collect(::renderBroadcastState)
        }
    }

    override fun onStop() {
        broadcastStateJob?.cancel()
        broadcastStateJob = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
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
        val token = focused?.windowToken ?: binding.broadcasterRootFrame.windowToken
        focused?.clearFocus()
        WindowInsetsControllerCompat(window, binding.broadcasterRootFrame)
            .hide(WindowInsetsCompat.Type.ime())
        if (token != null) {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun setupUi() {
        binding.btnBroadcasterBack.setOnClickListener { finish() }
        binding.btnBroadcasterSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.cardModeBt.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.BLUETOOTH
            renderModeSelector()
            renderSelectedBtTarget()
        }
        binding.cardModeLocal.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.CLOSED_NETWORK
            renderModeSelector()
        }
        binding.cardModeRemote.setOnClickListener {
            hideSoftKeyboard()
            selectedMode = MainActivity.BroadcastMode.REMOTE
            renderModeSelector()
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
        binding.etLocalPin.setOnEditorActionListener(hideOnDoneListener)
        binding.etRemotePin.setOnEditorActionListener(hideOnDoneListener)
        binding.etCloudPairCode.setOnEditorActionListener(hideOnDoneListener)

        binding.btnCameraRear.setOnClickListener {
            useFrontCamera = false
            renderCameraSelector()
        }
        binding.btnCameraFront.setOnClickListener {
            useFrontCamera = true
            renderCameraSelector()
        }

        binding.btnBroadcasterBtPaired.setOnClickListener {
            runWithBluetoothPermissions(needScan = false) {
                BluetoothDevicePickerDialog.showPairedDevicesDialog(
                    context = this,
                    allowAllOption = true
                ) { name, _ ->
                    selectedBtDeviceName = name
                    renderSelectedBtTarget()
                }
            }
        }

        binding.btnBroadcasterBtPairNew.setOnClickListener {
            runWithBluetoothPermissions(needScan = true) {
                BluetoothDevicePickerDialog.showDiscoverAndPairDialog(this) { name, _ ->
                    selectedBtDeviceName = name
                    renderSelectedBtTarget()
                }
            }
        }

        binding.switchPinLocal.setOnCheckedChangeListener { _, isChecked ->
            preferences.pinLocalLocked = isChecked
            preferences.pinnedLocalPin = if (isChecked) {
                binding.etLocalPin.text?.toString()?.trim()
            } else {
                null
            }
        }

        binding.switchPinRemote.setOnCheckedChangeListener { _, isChecked ->
            preferences.pinRemoteLocked = isChecked
            if (isChecked) {
                preferences.pinnedRemotePin = binding.etRemotePin.text?.toString()?.trim()
                preferences.pinnedRemoteEndpoint = remoteEndpoint
            } else {
                preferences.pinnedRemotePin = null
                preferences.pinnedRemoteEndpoint = null
            }
        }

        binding.btnRefreshLocalBroadcastId.setOnClickListener {
            renderLocalBroadcastId(preferences.renewLocalBroadcastId())
        }
        binding.btnRefreshActiveLocalBroadcastId.setOnClickListener {
            startService(BroadcasterForegroundService.createRefreshLocalIdIntent(this))
        }

        binding.btnRefreshRemoteIp.setOnClickListener {
            activeRemotePort = generateRandomRemotePort()
            remoteEndpoint = resolveLocalIpEndpoint(activeRemotePort)
            binding.tvRemoteIp.text = remoteEndpoint
            if (binding.switchPinRemote.isChecked || preferences.pinRemoteLocked) {
                preferences.pinnedRemoteEndpoint = remoteEndpoint
            }
            Toast.makeText(
                this,
                "Yeni uzak adres oluşturuldu: $remoteEndpoint",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnShareRemoteIp.setOnClickListener {
            shareRemoteEndpoint()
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

        binding.btnStartBroadcast.setOnClickListener {
            startBroadcasting()
        }

        binding.btnStopBroadcast.setOnClickListener {
            stopBroadcasting()
        }
    }

    private fun renderModeSelector() {
        val amber = ContextCompat.getColor(this, R.color.owl_amber)
        val muted = ContextCompat.getColor(this, R.color.owl_text_secondary)

        fun styleCard(active: Boolean, card: View, icon: android.widget.ImageView, label: TextView) {
            card.setBackgroundResource(if (active) R.drawable.bg_card_amber_active else R.drawable.bg_card_dark)
            val tint = if (active) amber else muted
            ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(tint))
            label.setTextColor(tint)
        }

        styleCard(
            selectedMode == MainActivity.BroadcastMode.BLUETOOTH,
            binding.cardModeBt,
            binding.ivModeBt,
            binding.tvModeBt
        )
        styleCard(
            selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK,
            binding.cardModeLocal,
            binding.ivModeLocal,
            binding.tvModeLocal
        )
        styleCard(
            selectedMode == MainActivity.BroadcastMode.REMOTE,
            binding.cardModeRemote,
            binding.ivModeRemote,
            binding.tvModeRemote
        )

        binding.layoutConfigBluetooth.visibility =
            if (selectedMode == MainActivity.BroadcastMode.BLUETOOTH) View.VISIBLE else View.GONE
        binding.layoutConfigLocal.visibility =
            if (selectedMode == MainActivity.BroadcastMode.CLOSED_NETWORK) View.VISIBLE else View.GONE
        binding.layoutConfigRemote.visibility =
            if (selectedMode == MainActivity.BroadcastMode.REMOTE) View.VISIBLE else View.GONE
    }

    private fun renderCameraSelector() {
        val onAccent = ContextCompat.getColor(this, R.color.owl_text_on_accent)
        val secondary = ContextCompat.getColor(this, R.color.owl_text_secondary)

        if (!useFrontCamera) {
            binding.btnCameraRear.setBackgroundResource(R.drawable.bg_btn_amber)
            binding.btnCameraRear.setTextColor(onAccent)
            binding.btnCameraFront.background = null
            binding.btnCameraFront.setTextColor(secondary)
        } else {
            binding.btnCameraFront.setBackgroundResource(R.drawable.bg_btn_amber)
            binding.btnCameraFront.setTextColor(onAccent)
            binding.btnCameraRear.background = null
            binding.btnCameraRear.setTextColor(secondary)
        }
    }

    private fun renderSelectedBtTarget() {
        val target = selectedBtDeviceName
        binding.tvBroadcasterSelectedBtDevice.text = if (target.isNullOrBlank()) {
            getString(R.string.bt_target_all_paired)
        } else {
            getString(R.string.bt_broadcaster_target_format, target)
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

    private fun shareRemoteEndpoint() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Owlwatch IP", remoteEndpoint))
        Toast.makeText(this, R.string.broadcaster_ip_copied_toast, Toast.LENGTH_SHORT).show()

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Owlwatch: $remoteEndpoint")
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share_ip)))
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
        val unlocked = preferences.cloudPanelUnlocked
        binding.layoutCloudPanelSection.visibility = if (unlocked) View.VISIBLE else View.GONE
        if (!unlocked) return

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
        if (startingBroadcast || BroadcasterForegroundService.state.value.mode != null) return
        hideSoftKeyboard()
        when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK -> {
                val pin = binding.etLocalPin.text?.toString()?.trim().orEmpty()
                if (!LanBroadcastIdentity.isValidPassword(pin)) {
                    binding.etLocalPin.error = getString(R.string.lan_password_required)
                    return
                }
                if (!ensureCameraPermission()) return
            }

            MainActivity.BroadcastMode.REMOTE -> {
                val panelUnlocked = preferences.cloudPanelUnlocked
                val creds = if (panelUnlocked) secureTokenStore.load() else null
                if (!panelUnlocked) {
                    val pin = binding.etRemotePin.text?.toString()?.trim().orEmpty()
                    if (pin.length < 4) {
                        Toast.makeText(this, R.string.broadcaster_pin_required, Toast.LENGTH_SHORT).show()
                        return
                    }
                } else if (creds == null) {
                    val pin = binding.etRemotePin.text?.toString()?.trim().orEmpty()
                    if (pin.isEmpty()) {
                        Toast.makeText(this, R.string.broadcaster_cloud_pair_required, Toast.LENGTH_LONG).show()
                        return
                    }
                    if (pin.length < 4) {
                        Toast.makeText(this, R.string.broadcaster_pin_required, Toast.LENGTH_SHORT).show()
                        return
                    }
                }
                if (!ensureCameraPermission()) return
            }

            MainActivity.BroadcastMode.BLUETOOTH -> {
                if (!ensureCameraPermission()) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !BluetoothDevicePickerDialog.hasConnectPermission(this)
                ) {
                    runWithBluetoothPermissions(needScan = false) {
                        if (BluetoothDevicePickerDialog.hasConnectPermission(this)) {
                            startBroadcastingInternal()
                        } else {
                            Toast.makeText(this, R.string.bt_permission_needed, Toast.LENGTH_LONG).show()
                        }
                    }
                    return
                }
            }
        }

        startBroadcastingInternal()
    }

    private fun ensureCameraPermission(): Boolean {
        val hasCamera = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return false
        }
        return true
    }

    private fun startBroadcastingInternal() {
        val pin = when (selectedMode) {
            MainActivity.BroadcastMode.CLOSED_NETWORK -> binding.etLocalPin.text?.toString()?.trim().orEmpty()
            MainActivity.BroadcastMode.REMOTE -> binding.etRemotePin.text?.toString()?.trim().orEmpty()
            MainActivity.BroadcastMode.BLUETOOTH -> ""
        }
        val port = when (selectedMode) {
            MainActivity.BroadcastMode.REMOTE -> activeRemotePort
            else -> ClosedNetworkTransport.DEFAULT_STREAM_PORT
        }
        val intent = BroadcasterForegroundService.createStartIntent(this, selectedMode, pin, port, useFrontCamera)
        startingBroadcast = true
        binding.btnStartBroadcast.isEnabled = false
        runCatching { ContextCompat.startForegroundService(this, intent) }
            .onSuccess {
                when (selectedMode) {
                    MainActivity.BroadcastMode.CLOSED_NETWORK -> {
                        if (preferences.pinLocalLocked) preferences.pinnedLocalPin = pin
                    }
                    MainActivity.BroadcastMode.REMOTE -> {
                        if (preferences.pinRemoteLocked) {
                            preferences.pinnedRemotePin = pin
                            preferences.pinnedRemoteEndpoint = remoteEndpoint
                        }
                    }
                    MainActivity.BroadcastMode.BLUETOOTH -> Unit
                }
            }
            .onFailure { error ->
                startingBroadcast = false
                binding.btnStartBroadcast.isEnabled = true
                Toast.makeText(
                    this,
                    error.localizedMessage ?: getString(R.string.broadcaster_network_start_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun stopBroadcasting() {
        startService(BroadcasterForegroundService.createStopIntent(this))
    }

    private fun renderLocalBroadcastId(id: String) {
        val label = getString(R.string.lan_id_value, id)
        binding.tvLocalBroadcastId.text = label
        binding.tvActiveLocalBroadcastId.text = label
    }

    private fun renderBroadcastState(state: BroadcasterForegroundService.State) {
        val previous = lastBroadcastState
        lastBroadcastState = state
        if (state.localBroadcastId != previous.localBroadcastId) {
            binding.layoutActiveLocalBroadcastId.visibility =
                if (state.localBroadcastId == null) View.GONE else View.VISIBLE
            state.localBroadcastId?.let(::renderLocalBroadcastId)
        }
        val mode = state.mode
        if (mode == null) {
            if (state.status != null && state.status != previous.status) {
                Toast.makeText(this, state.status, Toast.LENGTH_LONG).show()
            }
            if (startingBroadcast && state.status == null) return
            startingBroadcast = false
            binding.btnStartBroadcast.isEnabled = true
            if (isBroadcasting) {
                isBroadcasting = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                connectedViewerRows.clear()
                renderConnectedDevicesList()
                renderStage()
            }
            return
        }

        if (!isBroadcasting || mode != previous.mode) {
            isBroadcasting = true
            selectedMode = mode
            useFrontCamera = state.useFrontCamera
            if (mode == MainActivity.BroadcastMode.REMOTE) {
                activeRemotePort = state.port
                if (!preferences.pinRemoteLocked) {
                    remoteEndpoint = resolveLocalIpEndpoint(state.port)
                    binding.tvRemoteIp.text = remoteEndpoint
                }
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            renderModeSelector()
            renderCameraSelector()
            binding.tvActiveModeBadge.text = resolveModeShortName()
            binding.tvActiveCamBadge.setText(if (useFrontCamera) R.string.camera_front else R.string.camera_rear)
            renderStage()
        }
        if (state.status != previous.status || mode != previous.mode) {
            binding.tvActiveStreamStats.text =
                state.status ?: getString(R.string.broadcaster_status_live, resolveModeLabel())
        }
        if (state.viewers != previous.viewers || mode != previous.mode) {
            connectedViewerRows.clear()
            state.viewers.forEachIndexed { index, name ->
                connectedViewerRows.add(ConnectedViewerRow(index.toLong(), name, resolveModeShortName()))
            }
            renderConnectedDevicesList()
        }
        if (state.telemetry != previous.telemetry) state.telemetry?.let(::renderTelemetry)

        if (startingBroadcast) {
            startingBroadcast = false
            if (mode != MainActivity.BroadcastMode.BLUETOOTH) offerScreenOffPowerSettings()
        }
    }

    private fun offerScreenOffPowerSettings() {
        if (powerSettingsPromptShown || !preferences.screenOffStreamingEnabled) return

        val androidExempt = OemBatteryHelper.isIgnoringBatteryOptimizations(this)
        val oem = DeviceCapabilities.resolveOemFamily(Build.MANUFACTURER, Build.BRAND)
        val xiaomi = oem == OemFamily.XIAOMI
        if (androidExempt && !xiaomi) return

        powerSettingsPromptShown = true
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.broadcaster_power_settings)
            .setMessage(
                when {
                    androidExempt -> R.string.settings_oem_hint_xiaomi
                    xiaomi -> R.string.broadcaster_xiaomi_power_settings_message
                    else -> R.string.broadcaster_power_settings_message
                }
            )
            .setNegativeButton(android.R.string.cancel, null)
        if (androidExempt) {
            dialog.setPositiveButton(R.string.broadcaster_xiaomi_power_settings) { _, _ ->
                OemBatteryHelper.launchOemPowerSettings(this, oem)
            }
        } else {
            dialog.setPositiveButton(R.string.broadcaster_power_settings) { _, _ ->
                OemBatteryHelper.launchBatteryOptimizationSettings(this)
            }
            if (xiaomi) {
                dialog.setNeutralButton(R.string.broadcaster_xiaomi_power_settings) { _, _ ->
                    OemBatteryHelper.launchOemPowerSettings(this, oem)
                }
            }
        }
        dialog.show()
    }

    private fun renderStage() {
        binding.layoutSetup.visibility = if (isBroadcasting) View.GONE else View.VISIBLE
        binding.layoutActiveBroadcast.visibility = if (isBroadcasting) View.VISIBLE else View.GONE
    }

    private fun renderConnectedDevicesList() {
        binding.tvConnectedCountBadge.text = connectedViewerRows.size.toString()
        binding.containerConnectedDevices.removeAllViews()
        binding.tvEmptyConnectedDevices.visibility =
            if (connectedViewerRows.isEmpty()) View.VISIBLE else View.GONE

        val dp = resources.displayMetrics.density
        connectedViewerRows.forEach { viewer ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_dark)
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * dp).toInt()
                }
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(this).apply {
                text = viewer.name
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@BroadcasterActivity, R.color.owl_text_primary))
            }
            val tvDetail = TextView(this).apply {
                text = "● ${viewer.detail}"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@BroadcasterActivity, R.color.owl_emerald))
            }
            infoCol.addView(tvName)
            infoCol.addView(tvDetail)

            val btnKick = ImageButton(this).apply {
                setImageResource(R.drawable.ic_disconnect_x)
                background = null
                contentDescription = getString(R.string.viewer_control_disconnect)
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener {
                    connectedViewerRows.removeAll { it.id == viewer.id }
                    renderConnectedDevicesList()
                }
            }

            row.addView(infoCol)
            row.addView(btnKick)
            binding.containerConnectedDevices.addView(row)
        }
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

        binding.tvActiveTelemetry.text = getString(
            R.string.broadcaster_telemetry_format,
            formatted.displayText,
            tempText,
            thermalText
        )
        binding.tvActiveTelemetry.setTextColor(formatted.colorArgb)
        ImageViewCompat.setImageTintList(
            binding.ivActiveBattery,
            ColorStateList.valueOf(formatted.colorArgb)
        )
    }

    private fun generateRandomRemotePort(): Int {
        var candidate = 41900 + secureRandom.nextInt(18000)
        if (candidate == activeRemotePort) {
            candidate = 41900 + ((candidate - 41900 + 1) % 18000)
        }
        return candidate
    }

    private fun resolveLocalIpEndpoint(port: Int = activeRemotePort): String {
        val ipv4 = runCatching {
            val skippedPrefixes = listOf("tun", "rmnet", "ccmni", "dummy", "p2p")
            var preferredLanIp: String? = null
            var fallbackLanIp: String? = null
            var fallbackAnyIp: String? = null

            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val ifName = nif.name?.lowercase().orEmpty()
                if (skippedPrefixes.any { ifName.startsWith(it) }) continue
                val isPrimaryLanIf = ifName.startsWith("wlan") || ifName.startsWith("eth")

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress?.removePrefix("/") ?: continue
                        val isPrivate = ClosedNetworkTransport.isPrivateLanIpv4(host)
                        if (isPrimaryLanIf && isPrivate) {
                            preferredLanIp = host
                            break
                        } else if (isPrivate && fallbackLanIp == null) {
                            fallbackLanIp = host
                        } else if (fallbackAnyIp == null) {
                            fallbackAnyIp = host
                        }
                    }
                }
                if (preferredLanIp != null) break
            }
            preferredLanIp ?: fallbackLanIp ?: fallbackAnyIp
        }.getOrNull() ?: "192.168.1.100"
        return "$ipv4:$port"
    }

    private fun resolveModeShortName(): String = when (selectedMode) {
        MainActivity.BroadcastMode.CLOSED_NETWORK -> getString(R.string.mode_closed_network)
        MainActivity.BroadcastMode.REMOTE -> getString(R.string.mode_remote)
        MainActivity.BroadcastMode.BLUETOOTH -> getString(R.string.mode_bluetooth)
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
            ?: MainActivity.BroadcastMode.REMOTE

    companion object {
        const val EXTRA_BROADCAST_MODE = "extra_broadcast_mode"

        fun createIntent(context: Context, mode: MainActivity.BroadcastMode): Intent =
            Intent(context, BroadcasterActivity::class.java).apply {
                putExtra(EXTRA_BROADCAST_MODE, mode.name)
            }
    }
}
