package tr.net.projecttienediagadv.owlwatch.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import tr.net.projecttienediagadv.owlwatch.BuildConfig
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

    private var activeRole: DeviceRole = OwlwatchPreferences.DEFAULT_DEVICE_ROLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowInsetsHelper.applySystemBarInsets(
            view = binding.mainContentContainer,
            applyTop = true,
            applyBottom = true
        )

        preferences = OwlwatchPreferences(this)
        backgroundImageManager = BackgroundImageManager(this)

        binding.tvVersionBadge.text =
            getString(R.string.home_version_badge_dynamic, BuildConfig.VERSION_NAME)

        setupActionCards()
        setupSettingsButton()
    }

    override fun onResume() {
        super.onResume()
        applySavedRole()
        applyCustomBackground()
    }

    private fun setupActionCards() {
        binding.cardActionBroadcast.setOnClickListener {
            startActivity(BroadcasterActivity.createIntent(this, BroadcastMode.REMOTE))
        }

        binding.cardActionWatch.setOnClickListener {
            startActivity(ViewerActivity.createIntent(this, BroadcastMode.CLOSED_NETWORK))
        }
    }

    private fun applySavedRole() {
        activeRole = preferences.deviceRole
        when (activeRole) {
            DeviceRole.VIEWER_ONLY -> {
                binding.cardActionBroadcast.visibility = View.GONE
                binding.cardActionWatch.visibility = View.VISIBLE
            }

            DeviceRole.BROADCASTER_ONLY -> {
                binding.cardActionBroadcast.visibility = View.VISIBLE
                binding.cardActionWatch.visibility = View.GONE
            }

            DeviceRole.BOTH -> {
                binding.cardActionBroadcast.visibility = View.VISIBLE
                binding.cardActionWatch.visibility = View.VISIBLE
            }
        }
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
                        Color.argb(165, 10, 14, 20),
                        PorterDuff.Mode.SRC_OVER
                    )
                }
                binding.rootContainer.background = drawable
                return
            }
        }
        binding.rootContainer.setBackgroundColor(ContextCompat.getColor(this, R.color.owl_oled))
    }

    private fun setupSettingsButton() {
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }
}
