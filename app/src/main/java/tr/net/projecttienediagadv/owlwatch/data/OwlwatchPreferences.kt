package tr.net.projecttienediagadv.owlwatch.data

import android.content.Context
import android.content.SharedPreferences
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole

/**
 * İzleyici tarafında uygulanacak görüntü iyileştirme modu.
 */
enum class EnhancementMode {
    /** Ham donanım dekoder çıktısı, ek işlem yok. */
    OFF,

    /** Düşük maliyetli GPU Contrast Adaptive Sharpening. */
    GPU_CAS,

    /** Cihaz içi yerel AI Super-Resolution. */
    AI_SUPER_RES,
}

/**
 * Bluetooth yakın mesafe aktarım kalite profili.
 */
enum class BluetoothQuality {
    /** Düşük çözünürlük, saniyede 5 kare. */
    SD_5FPS,

    /** Yüksek çözünürlük, saniyede 3 kare. */
    HD_3FPS,
}

/**
 * SharedPreferences tabanlı tip güvenli Owlwatch tercih yöneticisi.
 */
class OwlwatchPreferences(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    var deviceRole: DeviceRole
        get() = parseDeviceRole(prefs.getString(KEY_DEVICE_ROLE, null))
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ROLE, value.name).apply()
        }

    var enhancementMode: EnhancementMode
        get() = parseEnhancementMode(prefs.getString(KEY_ENHANCEMENT_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_ENHANCEMENT_MODE, value.name).apply()
        }

    var screenOffStreamingEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_OFF_STREAMING, DEFAULT_SCREEN_OFF_STREAMING)
        set(value) {
            prefs.edit().putBoolean(KEY_SCREEN_OFF_STREAMING, value).apply()
        }

    var amoledBlackOverlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_AMOLED_BLACK_OVERLAY, DEFAULT_AMOLED_BLACK_OVERLAY)
        set(value) {
            prefs.edit().putBoolean(KEY_AMOLED_BLACK_OVERLAY, value).apply()
        }

    var idleSleepSeconds: Int
        get() = clampIdleSleepSeconds(
            prefs.getInt(KEY_IDLE_SLEEP_SECONDS, DEFAULT_IDLE_SLEEP_SECONDS)
        )
        set(value) {
            prefs.edit().putInt(KEY_IDLE_SLEEP_SECONDS, clampIdleSleepSeconds(value)).apply()
        }

    var thermalThrottleEnabled: Boolean
        get() = prefs.getBoolean(KEY_THERMAL_THROTTLE, DEFAULT_THERMAL_THROTTLE)
        set(value) {
            prefs.edit().putBoolean(KEY_THERMAL_THROTTLE, value).apply()
        }

    var bluetoothProfile: BluetoothQuality
        get() = parseBluetoothQuality(prefs.getString(KEY_BLUETOOTH_PROFILE, null))
        set(value) {
            prefs.edit().putString(KEY_BLUETOOTH_PROFILE, value.name).apply()
        }

    var customBackgroundPath: String?
        get() = prefs.getString(KEY_CUSTOM_BACKGROUND_PATH, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) {
                    remove(KEY_CUSTOM_BACKGROUND_PATH)
                } else {
                    putString(KEY_CUSTOM_BACKGROUND_PATH, normalized)
                }
            }.apply()
        }

    var memberBearerToken: String?
        get() = prefs.getString(KEY_MEMBER_BEARER_TOKEN, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) {
                    remove(KEY_MEMBER_BEARER_TOKEN)
                } else {
                    putString(KEY_MEMBER_BEARER_TOKEN, normalized)
                }
            }.apply()
        }

    var cloudPanelUnlocked: Boolean
        get() = prefs.getBoolean(KEY_CLOUD_PANEL_UNLOCKED, DEFAULT_CLOUD_PANEL_UNLOCKED)
        set(value) {
            prefs.edit().putBoolean(KEY_CLOUD_PANEL_UNLOCKED, value).apply()
        }

    var otaManifestEtag: String?
        get() = prefs.getString(KEY_OTA_MANIFEST_ETAG, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) {
                    remove(KEY_OTA_MANIFEST_ETAG)
                } else {
                    putString(KEY_OTA_MANIFEST_ETAG, normalized)
                }
            }.apply()
        }

    companion object {
        const val PREFS_NAME = "owlwatch_preferences"

        const val KEY_DEVICE_ROLE = "device_role"
        const val KEY_ENHANCEMENT_MODE = "enhancement_mode"
        const val KEY_SCREEN_OFF_STREAMING = "screen_off_streaming_enabled"
        const val KEY_AMOLED_BLACK_OVERLAY = "amoled_black_overlay_enabled"
        const val KEY_IDLE_SLEEP_SECONDS = "idle_sleep_seconds"
        const val KEY_THERMAL_THROTTLE = "thermal_throttle_enabled"
        const val KEY_BLUETOOTH_PROFILE = "bluetooth_profile"
        const val KEY_CUSTOM_BACKGROUND_PATH = "custom_background_path"
        const val KEY_MEMBER_BEARER_TOKEN = "member_bearer_token"
        const val KEY_OTA_MANIFEST_ETAG = "ota_manifest_etag"
        const val KEY_CLOUD_PANEL_UNLOCKED = "cloud_panel_unlocked"

        val DEFAULT_DEVICE_ROLE: DeviceRole = DeviceRole.VIEWER_ONLY
        val DEFAULT_ENHANCEMENT_MODE: EnhancementMode = EnhancementMode.OFF
        const val DEFAULT_SCREEN_OFF_STREAMING: Boolean = true
        const val DEFAULT_AMOLED_BLACK_OVERLAY: Boolean = false
        const val DEFAULT_CLOUD_PANEL_UNLOCKED: Boolean = false
        const val DEFAULT_IDLE_SLEEP_SECONDS: Int = 60
        const val MIN_IDLE_SLEEP_SECONDS: Int = 30
        const val MAX_IDLE_SLEEP_SECONDS: Int = 300
        const val DEFAULT_THERMAL_THROTTLE: Boolean = true
        val DEFAULT_BLUETOOTH_PROFILE: BluetoothQuality = BluetoothQuality.SD_5FPS

        fun clampIdleSleepSeconds(seconds: Int): Int =
            seconds.coerceIn(MIN_IDLE_SLEEP_SECONDS, MAX_IDLE_SLEEP_SECONDS)

        fun parseDeviceRole(raw: String?): DeviceRole =
            parseEnum(raw, DeviceRole.entries, DEFAULT_DEVICE_ROLE)

        fun parseEnhancementMode(raw: String?): EnhancementMode =
            parseEnum(raw, EnhancementMode.entries, DEFAULT_ENHANCEMENT_MODE)

        fun parseBluetoothQuality(raw: String?): BluetoothQuality =
            parseEnum(raw, BluetoothQuality.entries, DEFAULT_BLUETOOTH_PROFILE)

        private fun <T : Enum<T>> parseEnum(raw: String?, entries: List<T>, defaultValue: T): T {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultValue
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
                ?: defaultValue
        }
    }
}
