package tr.net.projecttienediagadv.owlwatch.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import tr.net.projecttienediagadv.owlwatch.OwlwatchApp
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityMainBinding
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole

class MainActivity : AppCompatActivity() {

    enum class BroadcastMode {
        CLOSED_NETWORK,
        REMOTE,
        BLUETOOTH
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var preferences: OwlwatchPreferences
    private lateinit var backgroundImageManager: BackgroundImageManager

    private var selectedMode: BroadcastMode = BroadcastMode.CLOSED_NETWORK
    private var activeRole: DeviceRole = OwlwatchPreferences.DEFAULT_DEVICE_ROLE
    private var isSyncingRoleUi: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preferences = OwlwatchPreferences(this)
        backgroundImageManager = BackgroundImageManager(this)

        setupRoleSelector()
        setupModeCards()
        setupSettingsButton()
        renderHardwareSummary()
    }

    override fun onResume() {
        super.onResume()
        applySavedRole()
        applyCustomBackground()
    }

    private fun setupRoleSelector() {
        binding.toggleRoleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncingRoleUi) return@addOnButtonCheckedListener
            val chosenRole = when (checkedId) {
                R.id.btnRoleBroadcaster -> DeviceRole.BROADCASTER_ONLY
                R.id.btnRoleBoth -> DeviceRole.BOTH
                else -> DeviceRole.VIEWER_ONLY
            }
            preferences.deviceRole = chosenRole
            renderActiveRole(chosenRole)
        }
    }

    private fun applySavedRole() {
        val savedRole = preferences.deviceRole
        isSyncingRoleUi = true
        binding.toggleRoleGroup.check(
            when (savedRole) {
                DeviceRole.VIEWER_ONLY -> R.id.btnRoleViewer
                DeviceRole.BROADCASTER_ONLY -> R.id.btnRoleBroadcaster
                DeviceRole.BOTH -> R.id.btnRoleBoth
            }
        )
        isSyncingRoleUi = false
        renderActiveRole(savedRole)
    }

    private fun renderActiveRole(role: DeviceRole) {
        activeRole = role
        val statusRes = when (role) {
            DeviceRole.VIEWER_ONLY -> R.string.role_status_viewer_only
            DeviceRole.BROADCASTER_ONLY -> R.string.role_status_broadcaster_only
            DeviceRole.BOTH -> R.string.role_status_both
        }
        binding.tvActiveRoleValue.setText(statusRes)
    }

    private fun applyCustomBackground() {
        val customPath = preferences.customBackgroundPath
        if (customPath != null && backgroundImageManager.hasCustomBackground(customPath)) {
            val metrics = resources.displayMetrics
            val bitmap = backgroundImageManager.loadBackgroundBitmap(
                path = customPath,
                targetWidthPx = metrics.widthPixels,
                targetHeightPx = metrics.heightPixels
            )
            if (bitmap != null) {
                val drawable = BitmapDrawable(resources, bitmap).apply {
                    colorFilter = PorterDuffColorFilter(
                        Color.argb(145, 0, 0, 0),
                        PorterDuff.Mode.SRC_OVER
                    )
                }
                binding.rootContainer.background = drawable
                return
            }
        }
        binding.rootContainer.setBackgroundColor(ContextCompat.getColor(this, R.color.owl_black))
    }

    private fun setupModeCards() {
        binding.cardModeClosedNetwork.setOnClickListener { onModeCardClicked(BroadcastMode.CLOSED_NETWORK) }
        binding.cardModeRemote.setOnClickListener { onModeCardClicked(BroadcastMode.REMOTE) }
        binding.cardModeBluetooth.setOnClickListener { onModeCardClicked(BroadcastMode.BLUETOOTH) }
        selectMode(selectedMode)
    }

    private fun onModeCardClicked(mode: BroadcastMode) {
        selectMode(mode)
        when (activeRole) {
            DeviceRole.VIEWER_ONLY -> openViewer(mode)
            DeviceRole.BROADCASTER_ONLY -> openBroadcaster(mode)
            DeviceRole.BOTH -> showRoleChooserDialog(mode)
        }
    }

    private fun showRoleChooserDialog(mode: BroadcastMode) {
        val modeTitle = when (mode) {
            BroadcastMode.CLOSED_NETWORK -> getString(R.string.mode_closed_network)
            BroadcastMode.REMOTE -> getString(R.string.mode_remote)
            BroadcastMode.BLUETOOTH -> getString(R.string.mode_bluetooth)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.role_both_dialog_title, modeTitle))
            .setMessage(R.string.role_both_dialog_message)
            .setPositiveButton(R.string.action_start_broadcast) { _, _ ->
                openBroadcaster(mode)
            }
            .setNegativeButton(R.string.action_start_viewer) { _, _ ->
                openViewer(mode)
            }
            .setNeutralButton(R.string.action_cancel, null)
            .show()
    }

    private fun openViewer(mode: BroadcastMode) {
        startActivity(ViewerActivity.createIntent(this, mode))
    }

    private fun openBroadcaster(mode: BroadcastMode) {
        startActivity(BroadcasterActivity.createIntent(this, mode))
    }

    private fun selectMode(mode: BroadcastMode) {
        selectedMode = mode
        val accent = ContextCompat.getColor(this, R.color.owl_accent)
        val stroke = ContextCompat.getColor(this, R.color.owl_stroke)

        binding.cardModeClosedNetwork.strokeColor =
            if (mode == BroadcastMode.CLOSED_NETWORK) accent else stroke
        binding.cardModeRemote.strokeColor =
            if (mode == BroadcastMode.REMOTE) accent else stroke
        binding.cardModeBluetooth.strokeColor =
            if (mode == BroadcastMode.BLUETOOTH) accent else stroke
    }

    private fun setupSettingsButton() {
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun renderHardwareSummary() {
        val capabilities = (application as? OwlwatchApp)?.deviceCapabilities ?: return
        val oem = capabilities.detectOemFamily()
        val codecs = capabilities.detectCodecSupport()
        binding.tvHardwareSummary.text = getString(
            R.string.status_hardware_summary,
            oem.name,
            codecs.preferredVideoMime
        )
    }
}
