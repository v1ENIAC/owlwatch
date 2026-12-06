package tr.net.projecttienediagadv.owlwatch.power

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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

    /**
     * Standart Android `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` intent'ini üretir.
     * Cihazda çözümlenemezse pil optimizasyonu listesine, o da yoksa uygulama detaylarına düşer.
     */
    @SuppressLint("BatteryLife")
    fun createIgnoreBatteryOptimizationsIntent(context: Context): Intent {
        val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (isResolvable(context, requestIntent)) {
            return requestIntent
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (isResolvable(context, listIntent)) {
            return listIntent
        }

        return createAppDetailsIntent(context)
    }

    /**
     * Üretici ailesine (Xiaomi MIUI/HyperOS, Samsung One UI, Infinix XOS) özel arka plan /
     * otomatik başlatma / pil kısıtlama ayar intent'ini döndürür.
     * Hiçbir OEM ekranı çözümlenemezse standart Uygulama Ayrıntıları ekranına düşer.
     */
    fun createOemPowerSettingsIntent(context: Context, oemFamily: OemFamily): Intent {
        val candidates = buildOemCandidateIntents(context, oemFamily)
        return candidates.firstOrNull { isResolvable(context, it) }
            ?: createAppDetailsIntent(context)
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
    fun buildOemCandidateIntents(context: Context, oemFamily: OemFamily): List<Intent> =
        when (oemFamily) {
            OemFamily.XIAOMI -> listOf(
                componentIntent(
                    pkg = "com.miui.securitycenter",
                    cls = "com.miui.permcenter.autostart.AutoStartManagementActivity"
                ),
                componentIntent(
                    pkg = "com.miui.powerkeeper",
                    cls = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                ).apply {
                    putExtra("package_name", context.packageName)
                    putExtra("package_label", context.applicationInfo.loadLabel(context.packageManager).toString())
                },
                componentIntent(
                    pkg = "com.miui.securitycenter",
                    cls = "com.miui.powercenter.PowerSettings"
                ),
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
     * Verilen intent'in cihazda güvenli biçimde çözümlenip çözümlenemeyeceğini kontrol eder.
     */
    fun isResolvable(context: Context, intent: Intent): Boolean {
        val pm = context.packageManager
        return runCatching {
            intent.resolveActivity(pm) != null ||
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
        }.getOrDefault(false)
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
