package tr.net.projecttienediagadv.owlwatch.ui

import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tr.net.projecttienediagadv.owlwatch.BuildConfig
import tr.net.projecttienediagadv.owlwatch.OwlwatchApp
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.OemFamily
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.EnhancementMode
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivitySettingsBinding
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.OtaVerificationResult
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.UpdateCheckResult
import tr.net.projecttienediagadv.owlwatch.power.OemBatteryHelper
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole
import kotlin.math.roundToInt

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var preferences: OwlwatchPreferences
    private lateinit var backgroundImageManager: BackgroundImageManager
    private val otaUpdateManager = OtaUpdateManager()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var detectedOem: OemFamily = OemFamily.OTHER
    private var secretTapCount: Int = 0
    private var lastSecretTapMs: Long = 0L
    private var activeSecretToast: Toast? = null

    private val pickBackgroundLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleSelectedBackground(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsHelper.applySystemBarInsets(
            view = binding.settingsTopBar,
            applyTop = true,
            applyBottom = false
        )
        WindowInsetsHelper.applySystemBarInsets(
            view = binding.settingsContentContainer,
            applyTop = false,
            applyBottom = true,
            extraBottomDp = 24
        )

        preferences = OwlwatchPreferences(this)
        backgroundImageManager = BackgroundImageManager(this)
        detectedOem = (application as? OwlwatchApp)
            ?.deviceCapabilities
            ?.detectOemFamily()
            ?: OemFamily.OTHER

        setupHeader()
        setupRoleSelector()
        setupQualityAndFpsSection()
        setupBatterySection()
        setupEnhancementSection()
        setupBluetoothProfileSection()
        setupBackgroundSection()
        setupAboutSection()
        setupUpdateSection()
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryStatus()
        refreshBackgroundStatus()
        refreshAboutSection()
    }

    override fun onDestroy() {
        activeSecretToast?.cancel()
        activeSecretToast = null
        super.onDestroy()
        uiScope.cancel()
    }

    private fun setupHeader() {
        binding.btnBack.setOnClickListener { finish() }
    }

    private fun setupRoleSelector() {
        val currentRole = preferences.deviceRole
        binding.toggleSettingsRoleGroup.check(
            when (currentRole) {
                DeviceRole.VIEWER_ONLY -> R.id.btnSettingsRoleViewer
                DeviceRole.BROADCASTER_ONLY -> R.id.btnSettingsRoleBroadcaster
                DeviceRole.BOTH -> R.id.btnSettingsRoleBoth
            }
        )
        renderRoleImpact(currentRole)

        binding.toggleSettingsRoleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newRole = when (checkedId) {
                R.id.btnSettingsRoleBroadcaster -> DeviceRole.BROADCASTER_ONLY
                R.id.btnSettingsRoleBoth -> DeviceRole.BOTH
                else -> DeviceRole.VIEWER_ONLY
            }
            preferences.deviceRole = newRole
            renderRoleImpact(newRole)
        }
    }

    private fun renderRoleImpact(role: DeviceRole) {
        val descRes = when (role) {
            DeviceRole.VIEWER_ONLY -> R.string.settings_role_desc_viewer
            DeviceRole.BROADCASTER_ONLY -> R.string.settings_role_desc_broadcaster
            DeviceRole.BOTH -> R.string.settings_role_desc_both
        }
        binding.tvRoleDescription.setText(descRes)

        val viewerActive = role != DeviceRole.BROADCASTER_ONLY
        binding.radioEnhancementOff.isEnabled = viewerActive
        binding.radioEnhancementGpuCas.isEnabled = viewerActive
        binding.radioEnhancementAiSuperRes.isEnabled = viewerActive
        binding.tvEnhancementInactiveNote.visibility = if (viewerActive) View.GONE else View.VISIBLE
    }

    private fun setupQualityAndFpsSection() {
        fun applySliderEnabledState(unlocked: Boolean) {
            val enabled = !unlocked
            val alpha = if (unlocked) 0.45f else 1.0f
            binding.sliderSdMaxFps.isEnabled = enabled
            binding.sliderHdMaxFps.isEnabled = enabled
            binding.sliderFhdMaxFps.isEnabled = enabled
            binding.sliderSdMaxFps.alpha = alpha
            binding.sliderHdMaxFps.alpha = alpha
            binding.sliderFhdMaxFps.alpha = alpha
        }

        val initialUnlocked = preferences.fpsLimitUnlocked
        binding.switchFpsLimitUnlocker.isChecked = initialUnlocked
        applySliderEnabledState(initialUnlocked)
        binding.switchFpsLimitUnlocker.setOnCheckedChangeListener { _, isChecked ->
            preferences.fpsLimitUnlocked = isChecked
            applySliderEnabledState(isChecked)
        }

        val sdFps = preferences.sdMaxFps
        binding.sliderSdMaxFps.value = sdFps.toFloat()
        binding.tvSdMaxFpsValue.text = getString(R.string.settings_fps_value_format, sdFps)
        binding.sliderSdMaxFps.addOnChangeListener { _, value, _ ->
            val clamped = OwlwatchPreferences.clampMaxFps(value.roundToInt())
            preferences.sdMaxFps = clamped
            binding.tvSdMaxFpsValue.text = getString(R.string.settings_fps_value_format, clamped)
        }

        val hdFps = preferences.hdMaxFps
        binding.sliderHdMaxFps.value = hdFps.toFloat()
        binding.tvHdMaxFpsValue.text = getString(R.string.settings_fps_value_format, hdFps)
        binding.sliderHdMaxFps.addOnChangeListener { _, value, _ ->
            val clamped = OwlwatchPreferences.clampMaxFps(value.roundToInt())
            preferences.hdMaxFps = clamped
            binding.tvHdMaxFpsValue.text = getString(R.string.settings_fps_value_format, clamped)
        }

        val fhdFps = preferences.fhdMaxFps
        binding.sliderFhdMaxFps.value = fhdFps.toFloat()
        binding.tvFhdMaxFpsValue.text = getString(R.string.settings_fps_value_format, fhdFps)
        binding.sliderFhdMaxFps.addOnChangeListener { _, value, _ ->
            val clamped = OwlwatchPreferences.clampMaxFps(value.roundToInt())
            preferences.fhdMaxFps = clamped
            binding.tvFhdMaxFpsValue.text = getString(R.string.settings_fps_value_format, clamped)
        }
    }

    private fun setupBatterySection() {
        val hintRes = when (detectedOem) {
            OemFamily.XIAOMI -> R.string.settings_oem_hint_xiaomi
            OemFamily.SAMSUNG -> R.string.settings_oem_hint_samsung
            OemFamily.INFINIX -> R.string.settings_oem_hint_infinix
            OemFamily.OTHER -> R.string.settings_oem_hint_other
        }
        binding.tvOemBatteryHint.setText(hintRes)

        binding.btnRemoveBatteryRestriction.setOnClickListener {
            val intent = OemBatteryHelper.createIgnoreBatteryOptimizationsIntent(this)
            OemBatteryHelper.launchSafely(this, intent)
        }

        if (detectedOem == OemFamily.OTHER) {
            binding.btnOpenOemBatterySettings.visibility = View.GONE
        } else {
            binding.btnOpenOemBatterySettings.visibility = View.VISIBLE
            binding.btnOpenOemBatterySettings.text =
                getString(R.string.settings_btn_oem_battery, detectedOem.name)
            binding.btnOpenOemBatterySettings.setOnClickListener {
                val intent = OemBatteryHelper.createOemPowerSettingsIntent(this, detectedOem)
                OemBatteryHelper.launchSafely(this, intent)
            }
        }

        binding.switchScreenOffStreaming.isChecked = preferences.screenOffStreamingEnabled
        binding.switchScreenOffStreaming.setOnCheckedChangeListener { _, isChecked ->
            preferences.screenOffStreamingEnabled = isChecked
        }


        binding.switchAmoledOverlay.isChecked = preferences.amoledBlackOverlayEnabled
        binding.switchAmoledOverlay.setOnCheckedChangeListener { _, isChecked ->
            preferences.amoledBlackOverlayEnabled = isChecked
        }

        binding.switchThermalThrottle.isChecked = preferences.thermalThrottleEnabled
        binding.switchThermalThrottle.setOnCheckedChangeListener { _, isChecked ->
            preferences.thermalThrottleEnabled = isChecked
        }

        val initialIdle = preferences.idleSleepSeconds
        val steppedInitial = ((initialIdle / 10) * 10).coerceIn(
            OwlwatchPreferences.MIN_IDLE_SLEEP_SECONDS,
            OwlwatchPreferences.MAX_IDLE_SLEEP_SECONDS
        )
        binding.sliderIdleSleep.value = steppedInitial.toFloat()
        binding.tvIdleSleepValue.text = getString(R.string.settings_idle_sleep_value, initialIdle)

        binding.sliderIdleSleep.addOnChangeListener { _, value, _ ->
            val seconds = OwlwatchPreferences.clampIdleSleepSeconds(value.roundToInt())
            preferences.idleSleepSeconds = seconds
            binding.tvIdleSleepValue.text = getString(R.string.settings_idle_sleep_value, seconds)
        }

        refreshBatteryStatus()
    }

    private fun refreshBatteryStatus() {
        val unrestricted = OemBatteryHelper.isIgnoringBatteryOptimizations(this)
        binding.tvBatteryOptimizationStatus.setText(
            if (unrestricted) {
                R.string.settings_battery_status_unrestricted
            } else {
                R.string.settings_battery_status_restricted
            }
        )
    }

    private fun setupEnhancementSection() {
        val checkedId = when (preferences.enhancementMode) {
            EnhancementMode.OFF -> R.id.radioEnhancementOff
            EnhancementMode.GPU_CAS -> R.id.radioEnhancementGpuCas
            EnhancementMode.AI_SUPER_RES -> R.id.radioEnhancementAiSuperRes
        }
        binding.radioEnhancementGroup.check(checkedId)

        binding.radioEnhancementGroup.setOnCheckedChangeListener { _, id ->
            preferences.enhancementMode = when (id) {
                R.id.radioEnhancementGpuCas -> EnhancementMode.GPU_CAS
                R.id.radioEnhancementAiSuperRes -> EnhancementMode.AI_SUPER_RES
                else -> EnhancementMode.OFF
            }
        }
    }

    private fun setupBluetoothProfileSection() {
        binding.toggleBluetoothProfile.check(
            when (preferences.bluetoothProfile) {
                BluetoothQuality.SD_5FPS -> R.id.btnBtSd5Fps
                BluetoothQuality.HD_3FPS -> R.id.btnBtHd3Fps
            }
        )
        binding.toggleBluetoothProfile.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            preferences.bluetoothProfile = when (checkedId) {
                R.id.btnBtHd3Fps -> BluetoothQuality.HD_3FPS
                else -> BluetoothQuality.SD_5FPS
            }
        }
    }

    private fun setupBackgroundSection() {
        binding.btnSelectBackground.setOnClickListener {
            pickBackgroundLauncher.launch(arrayOf("image/*"))
        }

        binding.btnResetBackground.setOnClickListener {
            backgroundImageManager.clearBackground(preferences.customBackgroundPath)
            preferences.customBackgroundPath = null
            refreshBackgroundStatus()
            Toast.makeText(this, R.string.settings_bg_reset_done, Toast.LENGTH_SHORT).show()
        }

        refreshBackgroundStatus()
    }

    private fun handleSelectedBackground(uri: Uri) {
        val display = (application as? OwlwatchApp)?.deviceCapabilities?.readDisplaySummary()
        val targetW = display?.widthPx ?: resources.displayMetrics.widthPixels
        val targetH = display?.heightPx ?: resources.displayMetrics.heightPixels

        binding.btnSelectBackground.isEnabled = false
        uiScope.launch {
            try {
                val savedPath = withContext(Dispatchers.IO) {
                    backgroundImageManager.importFromUri(
                        uri = uri,
                        targetWidthPx = targetW,
                        targetHeightPx = targetH
                    )
                }
                if (savedPath != null) {
                    preferences.customBackgroundPath = savedPath
                    refreshBackgroundStatus()
                    Toast.makeText(this@SettingsActivity, R.string.settings_bg_saved, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@SettingsActivity, R.string.settings_bg_save_failed, Toast.LENGTH_SHORT).show()
                }
            } finally {
                binding.btnSelectBackground.isEnabled = true
            }
        }
    }

    private fun refreshBackgroundStatus() {
        val hasCustom = backgroundImageManager.hasCustomBackground(preferences.customBackgroundPath)
        binding.tvBackgroundStatus.setText(
            if (hasCustom) R.string.settings_bg_status_custom else R.string.settings_bg_status_default
        )
        binding.btnResetBackground.isEnabled = hasCustom
    }

    private fun setupAboutSection() {
        binding.tvAboutVersion.text = getString(R.string.settings_about_version, BuildConfig.VERSION_NAME)
        binding.tvAboutManufacturer.setText(R.string.settings_about_manufacturer)

        binding.cardAboutVersion.setOnClickListener {
            handleSecretVersionTap()
        }

        binding.btnHideCloudPanel.setOnClickListener {
            preferences.cloudPanelUnlocked = false
            secretTapCount = 0
            refreshAboutSection()
            showSecretToast(getString(R.string.settings_cloud_panel_hidden), Toast.LENGTH_SHORT)
        }

        refreshAboutSection()
    }

    private fun refreshAboutSection() {
        binding.btnHideCloudPanel.visibility =
            if (preferences.cloudPanelUnlocked) View.VISIBLE else View.GONE
    }

    private fun handleSecretVersionTap() {
        val now = System.currentTimeMillis()
        if (now - lastSecretTapMs > SECRET_TAP_RESET_WINDOW_MS) {
            secretTapCount = 0
        }
        lastSecretTapMs = now

        if (preferences.cloudPanelUnlocked) {
            showSecretToast(
                getString(R.string.settings_cloud_panel_already_unlocked),
                Toast.LENGTH_SHORT
            )
            return
        }

        secretTapCount += 1
        val remaining = SECRET_TAP_TARGET - secretTapCount
        when {
            remaining > SECRET_TAP_COUNTDOWN_START -> Unit
            remaining in 1..SECRET_TAP_COUNTDOWN_START -> {
                showSecretToast(
                    getString(R.string.settings_cloud_panel_countdown, remaining),
                    Toast.LENGTH_SHORT
                )
            }

            else -> {
                secretTapCount = 0
                activeSecretToast?.cancel()
                showMasterPasswordDialog()
            }
        }
    }

    private fun showMasterPasswordDialog() {
        val dp = resources.displayMetrics.density
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.settings_master_password_hint)
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_master_password_title)
            .setView(container)
            .setPositiveButton(R.string.settings_master_password_confirm) { _, _ ->
                val entered = input.text?.toString()?.trim().orEmpty()
                if (verifyMasterPassword(entered)) {
                    preferences.cloudPanelUnlocked = true
                    refreshAboutSection()
                    showSecretToast(
                        getString(R.string.settings_cloud_panel_unlocked),
                        Toast.LENGTH_LONG
                    )
                } else {
                    showSecretToast(
                        getString(R.string.settings_master_password_invalid),
                        Toast.LENGTH_SHORT
                    )
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun verifyMasterPassword(candidate: String): Boolean {
        if (candidate.isEmpty()) return false
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(candidate.toByteArray(StandardCharsets.UTF_8))
        val hex = digest.joinToString("") { b -> "%02x".format(b) }
        return MessageDigest.isEqual(
            hex.toByteArray(StandardCharsets.US_ASCII),
            MASTER_PASSWORD_SHA256_HEX.toByteArray(StandardCharsets.US_ASCII)
        )
    }

    private fun showSecretToast(message: String, duration: Int) {
        activeSecretToast?.cancel()
        val toast = Toast.makeText(this, message, duration)
        activeSecretToast = toast
        toast.show()
    }

    companion object {
        private const val SECRET_TAP_TARGET = 30
        private const val SECRET_TAP_COUNTDOWN_START = 5
        private const val SECRET_TAP_RESET_WINDOW_MS = 2_500L
        private const val MASTER_PASSWORD_SHA256_HEX =
            "63b0605b31cfec97ac7eb1526025fad8db81183549ac0d79a36cfdda88a6e3b2"
    }

    private fun setupUpdateSection() {
        val currentVersion = BuildConfig.VERSION_NAME
        binding.tvUpdateStatus.text = getString(R.string.settings_current_version, currentVersion)
        binding.btnCheckUpdate.setOnClickListener {
            runOtaUpdateCheck()
        }
    }

    private fun runOtaUpdateCheck() {
        binding.btnCheckUpdate.isEnabled = false
        binding.tvUpdateStatus.setText(R.string.settings_ota_checking)

        uiScope.launch {
            try {
                val checkResult = withContext(Dispatchers.IO) {
                    otaUpdateManager.checkForUpdate(
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        previousEtag = preferences.otaManifestEtag
                    )
                }

                when (checkResult) {
                    is UpdateCheckResult.NotModified -> {
                        binding.tvUpdateStatus.text =
                            getString(R.string.settings_ota_up_to_date, BuildConfig.VERSION_NAME)
                    }

                    is UpdateCheckResult.UpToDate -> {
                        preferences.otaManifestEtag = checkResult.etag
                        binding.tvUpdateStatus.text =
                            getString(R.string.settings_ota_up_to_date, BuildConfig.VERSION_NAME)
                    }

                    is UpdateCheckResult.UpdateAvailable -> {
                        preferences.otaManifestEtag = checkResult.etag
                        binding.tvUpdateStatus.text = getString(
                            R.string.settings_ota_downloading,
                            checkResult.manifest.versionName
                        )

                        val verification = withContext(Dispatchers.IO) {
                            otaUpdateManager.downloadAndVerifyApk(
                                context = applicationContext,
                                downloadUrl = checkResult.downloadUrl,
                                artifact = checkResult.selectedApk,
                                expectedVersionCode = checkResult.manifest.versionCode
                            )
                        }

                        when (verification) {
                            is OtaVerificationResult.Verified -> {
                                binding.tvUpdateStatus.text = getString(
                                    R.string.settings_ota_verified_installing,
                                    checkResult.manifest.versionName
                                )
                                otaUpdateManager.launchSystemInstaller(this@SettingsActivity, verification)
                            }

                            is OtaVerificationResult.Rejected -> {
                                binding.tvUpdateStatus.text = getString(
                                    R.string.settings_ota_rejected,
                                    verification.code.name,
                                    verification.reason
                                )
                            }
                        }
                    }
                }
            } catch (err: Exception) {
                val rawMessage = err.message.orEmpty()
                binding.tvUpdateStatus.text = getString(
                    R.string.settings_ota_failed,
                    rawMessage.ifBlank { getString(R.string.settings_ota_unknown_error) }
                )
            } finally {
                binding.btnCheckUpdate.isEnabled = true
            }
        }
    }
}
