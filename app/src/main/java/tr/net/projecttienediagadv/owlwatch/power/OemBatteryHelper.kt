package tr.net.projecttienediagadv.owlwatch.power

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.OemFamily

/**
 * Standart Android pil optimizasyonu muafiyeti ve çoklu üretici (Xiaomi, Samsung, Infinix)
 * arka plan/otomatik başlatma ayar intent'lerini güvenli fallback ile üreten yardımcı.
 */
object OemBatteryHelper {

    /**
     * Uygulamanın Android Doze / pil optimizasyonundan muaf tutulup tutulmadığını döndürür.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return runCatching {
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    /** Opens the Android consent dialog, falling back to the battery settings list. */
    @SuppressLint("BatteryLife")
    fun launchBatteryOptimizationSettings(context: Context): Boolean {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (runCatching { context.startActivity(request) }.isSuccess) return true
        return launchSafely(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /** Opens the manufacturer's battery settings, including on devices with package visibility filtering. */
    fun launchOemPowerSettings(context: Context, oemFamily: OemFamily): Boolean {
        for (intent in buildOemCandidateIntents(context, oemFamily)) {
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        return runCatching { context.startActivity(createAppDetailsIntent(context)) }.isSuccess
    }

    /**
     * Standart Android Uygulama Ayrıntıları ekranı fallback intent'i.
     */
    fun createAppDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    /**
     * Üreticiye özel aday intent listesini öncelik sırasıyla üretir.
     */
    private fun buildOemCandidateIntents(context: Context, oemFamily: OemFamily): List<Intent> =
        when (oemFamily) {
            OemFamily.XIAOMI -> listOf(
                componentIntent(
                    pkg = "com.miui.powerkeeper",
                    cls = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                ).apply {
                    putExtra("package_name", context.packageName)
                    putExtra("package_label", context.applicationInfo.loadLabel(context.packageManager).toString())
                }
            )

            OemFamily.SAMSUNG -> listOf(
                componentIntent(
                    pkg = "com.samsung.android.lool",
                    cls = "com.samsung.android.sm.battery.ui.BatteryActivity"
                ),
                componentIntent(
                    pkg = "com.samsung.android.lool",
                    cls = "com.samsung.android.sm.ui.battery.BatteryActivity"
                ),
                componentIntent(
                    pkg = "com.samsung.android.sm",
                    cls = "com.samsung.android.sm.ui.battery.BatteryActivity"
                ),
                componentIntent(
                    pkg = "com.samsung.android.sm_cn",
                    cls = "com.samsung.android.sm.ui.battery.BatteryActivity"
                ),
            )

            OemFamily.INFINIX -> listOf(
                componentIntent(
                    pkg = "com.transsion.phonemaster",
                    cls = "com.transsion.phonemaster.autostart.AutoStartActivity"
                ),
                componentIntent(
                    pkg = "com.transsion.phonemaster",
                    cls = "com.cyin.himgr.autostart.AutoStartActivity"
                ),
                componentIntent(
                    pkg = "com.transsion.powercenter",
                    cls = "com.transsion.powercenter.PowerMainActivity"
                ),
                componentIntent(
                    pkg = "com.mediatek.duraspeed",
                    cls = "com.mediatek.duraspeed.view.RunningBoosterMainActivity"
                ),
            )

            OemFamily.OTHER -> emptyList()
        }

    /**
     * Verilen intent'i güvenli biçimde başlatır; hata durumunda App Details fallback'ini dener.
     */
    fun launchSafely(context: Context, intent: Intent): Boolean {
        val primary = runCatching {
            context.startActivity(intent)
        }
        if (primary.isSuccess) return true

        val fallback = createAppDetailsIntent(context)
        return runCatching {
            context.startActivity(fallback)
        }.isSuccess
    }

    private fun componentIntent(pkg: String, cls: String): Intent =
        Intent().setComponent(ComponentName(pkg, cls))
}
