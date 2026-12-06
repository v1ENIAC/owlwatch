package tr.net.projecttienediagadv.owlwatch.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tr.net.projecttienediagadv.owlwatch.BuildConfig
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.databinding.ActivityMainBinding
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.OtaVerificationResult
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.UpdateCheckResult
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole
import tr.net.projecttienediagadv.owlwatch.security.SecureTokenStore
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    enum class BroadcastMode {
        CLOSED_NETWORK,
        REMOTE,
        BLUETOOTH
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var preferences: OwlwatchPreferences
    private lateinit var backgroundImageManager: BackgroundImageManager
    private lateinit var secureTokenStore: SecureTokenStore
    private val otaUpdateManager = OtaUpdateManager()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activeRole: DeviceRole = OwlwatchPreferences.DEFAULT_DEVICE_ROLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preferences = OwlwatchPreferences(this)
        backgroundImageManager = BackgroundImageManager(this)
        secureTokenStore = SecureTokenStore(this)

        setupActionCards()
        setupSettingsButton()
        checkForOtaUpdateSilently()
    }

    override fun onResume() {
        super.onResume()
        applySavedRole()
        applyCustomBackground()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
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

    private fun checkForOtaUpdateSilently() {
        val bearerToken = secureTokenStore.load()?.token?.takeIf { it.isNotBlank() }
            ?: preferences.memberBearerToken?.takeIf { it.isNotBlank() }
            ?: return

        if (!otaCheckedThisSession.compareAndSet(false, true)) return

        uiScope.launch {
            val checkResult = runCatching {
                withContext(Dispatchers.IO) {
                    otaUpdateManager.checkForUpdate(
                        bearerToken = bearerToken,
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        previousEtag = preferences.otaManifestEtag
                    )
                }
            }.getOrNull() ?: return@launch

            if (checkResult is UpdateCheckResult.UpToDate) {
                preferences.otaManifestEtag = checkResult.etag
                return@launch
            }
            if (checkResult !is UpdateCheckResult.UpdateAvailable) return@launch

            preferences.otaManifestEtag = checkResult.etag
            if (isFinishing || isDestroyed) return@launch

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Yeni Sürüm Var (v${checkResult.manifest.versionName})")
                .setMessage(
                    "Owlwatch v${checkResult.manifest.versionName} hazır (mevcut: v${BuildConfig.VERSION_NAME}). " +
                        "SHA-256 ve imza doğrulamasıyla güvenle indirip kurmak ister misiniz?"
                )
                .setPositiveButton("İndir ve Kur") { _, _ ->
                    downloadAndInstallOta(bearerToken, checkResult)
                }
                .setNegativeButton("Sonra", null)
                .show()
        }
    }

    private fun downloadAndInstallOta(
        bearerToken: String,
        available: UpdateCheckResult.UpdateAvailable
    ) {
        Toast.makeText(
            this,
            "v${available.manifest.versionName} indiriliyor ve doğrulanıyor...",
            Toast.LENGTH_SHORT
        ).show()

        uiScope.launch {
            val verification = runCatching {
                withContext(Dispatchers.IO) {
                    otaUpdateManager.downloadAndVerifyApk(
                        context = applicationContext,
                        bearerToken = bearerToken,
                        artifact = available.selectedApk,
                        expectedVersionCode = available.manifest.versionCode
                    )
                }
            }.getOrElse { err ->
                Toast.makeText(
                    this@MainActivity,
                    "Güncelleme indirilemedi: ${err.message ?: "Bilinmeyen hata"}",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            when (verification) {
                is OtaVerificationResult.Verified -> {
                    otaUpdateManager.launchSystemInstaller(this@MainActivity, verification)
                }

                is OtaVerificationResult.Rejected -> {
                    Toast.makeText(
                        this@MainActivity,
                        "Güncelleme reddedildi (${verification.code}): ${verification.reason}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    companion object {
        private val otaCheckedThisSession = AtomicBoolean(false)
    }
}
