package tr.net.projecttienediagadv.owlwatch.data

import android.content.Context
import android.content.SharedPreferences
import tr.net.projecttienediagadv.owlwatch.net.LanBroadcastIdentity
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole
import java.net.URLDecoder
import java.net.URLEncoder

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
/**
 * İzleyici bağlantı geçmişi kaydı.
 */
data class ConnectionHistoryEntry(
    val label: String,
    val target: String,
    val pin: String = "",
    val timestampMs: Long = System.currentTimeMillis()
)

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

    var fpsLimitUnlocked: Boolean
        get() = prefs.getBoolean(KEY_FPS_LIMIT_UNLOCKED, DEFAULT_FPS_LIMIT_UNLOCKED)
        set(value) {
            prefs.edit().putBoolean(KEY_FPS_LIMIT_UNLOCKED, value).apply()
        }

    var sdMaxFps: Int
        get() = clampMaxFps(prefs.getInt(KEY_SD_MAX_FPS, DEFAULT_SD_MAX_FPS))
        set(value) {
            prefs.edit().putInt(KEY_SD_MAX_FPS, clampMaxFps(value)).apply()
        }

    var hdMaxFps: Int
        get() = clampMaxFps(prefs.getInt(KEY_HD_MAX_FPS, DEFAULT_HD_MAX_FPS))
        set(value) {
            prefs.edit().putInt(KEY_HD_MAX_FPS, clampMaxFps(value)).apply()
        }

    var fhdMaxFps: Int
        get() = clampMaxFps(prefs.getInt(KEY_FHD_MAX_FPS, DEFAULT_FHD_MAX_FPS))
        set(value) {
            prefs.edit().putInt(KEY_FHD_MAX_FPS, clampMaxFps(value)).apply()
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

    fun getLocalBroadcastId(): String =
        prefs.getString(KEY_LOCAL_BROADCAST_ID, null)
            ?.takeIf(LanBroadcastIdentity::isValidId) ?: renewLocalBroadcastId()

    fun renewLocalBroadcastId(): String {
        val next = LanBroadcastIdentity.newId(prefs.getString(KEY_LOCAL_BROADCAST_ID, null))
        prefs.edit().putString(KEY_LOCAL_BROADCAST_ID, next).apply()
        return next
    }

    var pinLocalLocked: Boolean
        get() = prefs.getBoolean(KEY_PIN_LOCAL_LOCKED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PIN_LOCAL_LOCKED, value).apply()
        }

    var pinnedLocalPin: String?
        get() = prefs.getString(KEY_PINNED_LOCAL_PIN, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) remove(KEY_PINNED_LOCAL_PIN) else putString(KEY_PINNED_LOCAL_PIN, normalized)
            }.apply()
        }

    var pinRemoteLocked: Boolean
        get() = prefs.getBoolean(KEY_PIN_REMOTE_LOCKED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PIN_REMOTE_LOCKED, value).apply()
        }

    var pinnedRemotePin: String?
        get() = prefs.getString(KEY_PINNED_REMOTE_PIN, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) remove(KEY_PINNED_REMOTE_PIN) else putString(KEY_PINNED_REMOTE_PIN, normalized)
            }.apply()
        }

    var pinnedRemoteEndpoint: String?
        get() = prefs.getString(KEY_PINNED_REMOTE_ENDPOINT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit().apply {
                if (normalized == null) remove(KEY_PINNED_REMOTE_ENDPOINT) else putString(KEY_PINNED_REMOTE_ENDPOINT, normalized)
            }.apply()
        }

    fun getConnectionHistory(modeKey: String): List<ConnectionHistoryEntry> {
        val raw = prefs.getString(historyKeyFor(modeKey), null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { decodeHistoryLine(it) }
            .take(MAX_HISTORY_PER_MODE)
            .toList()
    }

    fun addConnectionHistory(modeKey: String, entry: ConnectionHistoryEntry) {
        val cleanedTarget = entry.target.trim()
        if (cleanedTarget.isEmpty()) return
        val cleanedEntry = entry.copy(
            label = entry.label.trim().ifEmpty { cleanedTarget },
            target = cleanedTarget,
            pin = entry.pin.trim()
        )
        val updated = buildList {
            add(cleanedEntry)
            for (existing in getConnectionHistory(modeKey)) {
                if (!existing.target.equals(cleanedEntry.target, ignoreCase = true) ||
                    existing.pin != cleanedEntry.pin
                ) {
                    add(existing)
                }
                if (size >= MAX_HISTORY_PER_MODE) break
            }
        }
        saveConnectionHistory(modeKey, updated)
    }

    fun removeConnectionHistory(modeKey: String, entry: ConnectionHistoryEntry) {
        val remaining = getConnectionHistory(modeKey).filterNot {
            it.target == entry.target && it.pin == entry.pin && it.label == entry.label
        }
        saveConnectionHistory(modeKey, remaining)
    }

    fun getViewerRotation(targetKey: String): Int {
        val normalizedKey = targetKey.lowercase().trim()
        if (normalizedKey.isEmpty()) return 0
        val stored = prefs.getInt(KEY_VIEWER_ROTATION_PREFIX + normalizedKey, 0)
        return normalizeRotationDegrees(stored)
    }

    fun setViewerRotation(targetKey: String, degrees: Int) {
        val normalizedKey = targetKey.lowercase().trim()
        if (normalizedKey.isEmpty()) return
        prefs.edit()
            .putInt(KEY_VIEWER_ROTATION_PREFIX + normalizedKey, normalizeRotationDegrees(degrees))
            .apply()
    }

    private fun saveConnectionHistory(modeKey: String, list: List<ConnectionHistoryEntry>) {
        val serialized = list.take(MAX_HISTORY_PER_MODE).joinToString("\n") { encodeHistoryLine(it) }
        prefs.edit().putString(historyKeyFor(modeKey), serialized).apply()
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
        const val KEY_FPS_LIMIT_UNLOCKED = "fps_limit_unlocked"
        const val KEY_SD_MAX_FPS = "sd_max_fps"
        const val KEY_HD_MAX_FPS = "hd_max_fps"
        const val KEY_FHD_MAX_FPS = "fhd_max_fps"
        const val KEY_BLUETOOTH_PROFILE = "bluetooth_profile"
        const val KEY_CUSTOM_BACKGROUND_PATH = "custom_background_path"
        const val KEY_MEMBER_BEARER_TOKEN = "member_bearer_token"
        const val KEY_OTA_MANIFEST_ETAG = "ota_manifest_etag"
        const val KEY_CLOUD_PANEL_UNLOCKED = "cloud_panel_unlocked"
        private const val KEY_LOCAL_BROADCAST_ID = "local_broadcast_id"
        const val KEY_PIN_LOCAL_LOCKED = "pin_local_locked"
        const val KEY_PINNED_LOCAL_PIN = "pinned_local_pin"
        const val KEY_PIN_REMOTE_LOCKED = "pin_remote_locked"
        const val KEY_PINNED_REMOTE_PIN = "pinned_remote_pin"
        const val KEY_PINNED_REMOTE_ENDPOINT = "pinned_remote_endpoint"
        const val KEY_HISTORY_PREFIX = "connection_history_"
        const val KEY_VIEWER_ROTATION_PREFIX = "viewer_rot_"

        fun normalizeRotationDegrees(degrees: Int): Int {
            val mod = ((degrees % 360) + 360) % 360
            return ((mod / 90) * 90) % 360
        }

        const val HISTORY_MODE_LAN = "lan"
        const val HISTORY_MODE_REMOTE = "remote"
        const val HISTORY_MODE_BLUETOOTH = "bluetooth"
        const val MAX_HISTORY_PER_MODE = 10

        private fun historyKeyFor(modeKey: String): String =
            KEY_HISTORY_PREFIX + modeKey.trim().lowercase()

        private fun encodeHistoryLine(entry: ConnectionHistoryEntry): String {
            val l = URLEncoder.encode(entry.label, "UTF-8")
            val t = URLEncoder.encode(entry.target, "UTF-8")
            val p = URLEncoder.encode(entry.pin, "UTF-8")
            return "$l|$t|$p|${entry.timestampMs}"
        }

        private fun decodeHistoryLine(line: String): ConnectionHistoryEntry? {
            val parts = line.split("|")
            if (parts.size < 3) return null
            val label = runCatching { URLDecoder.decode(parts[0], "UTF-8") }.getOrNull() ?: return null
            val target = runCatching { URLDecoder.decode(parts[1], "UTF-8") }.getOrNull() ?: return null
            val pin = runCatching { URLDecoder.decode(parts[2], "UTF-8") }.getOrDefault("")
            val ts = parts.getOrNull(3)?.toLongOrNull() ?: 0L
            return ConnectionHistoryEntry(label = label, target = target, pin = pin, timestampMs = ts)
        }

        val DEFAULT_DEVICE_ROLE: DeviceRole = DeviceRole.VIEWER_ONLY
        val DEFAULT_ENHANCEMENT_MODE: EnhancementMode = EnhancementMode.OFF
        const val DEFAULT_SCREEN_OFF_STREAMING: Boolean = true
        const val DEFAULT_AMOLED_BLACK_OVERLAY: Boolean = false
        const val DEFAULT_CLOUD_PANEL_UNLOCKED: Boolean = false
        const val DEFAULT_IDLE_SLEEP_SECONDS: Int = 60
        const val MIN_IDLE_SLEEP_SECONDS: Int = 30
        const val MAX_IDLE_SLEEP_SECONDS: Int = 300
        const val DEFAULT_THERMAL_THROTTLE: Boolean = true
        const val DEFAULT_FPS_LIMIT_UNLOCKED: Boolean = false
        const val DEFAULT_SD_MAX_FPS: Int = 15
        const val DEFAULT_HD_MAX_FPS: Int = 20
        const val DEFAULT_FHD_MAX_FPS: Int = 20
        const val MIN_MAX_FPS: Int = 1
        const val MAX_MAX_FPS: Int = 30

        fun clampMaxFps(fps: Int): Int = fps.coerceIn(MIN_MAX_FPS, MAX_MAX_FPS)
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
