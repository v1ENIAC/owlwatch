package tr.net.projecttienediagadv.owlwatch.data

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.security.DeviceRole

class OwlwatchPreferencesTest {

    @Test
    fun `default preference values match specification`() {
        val prefs = OwlwatchPreferences(InMemorySharedPreferences())

        assertEquals(DeviceRole.VIEWER_ONLY, prefs.deviceRole)
        assertEquals(EnhancementMode.OFF, prefs.enhancementMode)
        assertTrue(prefs.screenOffStreamingEnabled)
        assertFalse(prefs.amoledBlackOverlayEnabled)
        assertEquals(60, prefs.idleSleepSeconds)
        assertTrue(prefs.thermalThrottleEnabled)
        assertEquals(BluetoothQuality.SD_5FPS, prefs.bluetoothProfile)
        assertNull(prefs.customBackgroundPath)
    }

    @Test
    fun `enum parsers convert valid names case-insensitively and fall back on invalid input`() {
        assertEquals(DeviceRole.VIEWER_ONLY, OwlwatchPreferences.parseDeviceRole("VIEWER_ONLY"))
        assertEquals(DeviceRole.BROADCASTER_ONLY, OwlwatchPreferences.parseDeviceRole("broadcaster_only"))
        assertEquals(DeviceRole.BOTH, OwlwatchPreferences.parseDeviceRole("  BOTH  "))
        assertEquals(DeviceRole.VIEWER_ONLY, OwlwatchPreferences.parseDeviceRole("UNKNOWN"))
        assertEquals(DeviceRole.VIEWER_ONLY, OwlwatchPreferences.parseDeviceRole(null))
        assertEquals(DeviceRole.VIEWER_ONLY, OwlwatchPreferences.parseDeviceRole("   "))

        assertEquals(EnhancementMode.OFF, OwlwatchPreferences.parseEnhancementMode("OFF"))
        assertEquals(EnhancementMode.GPU_CAS, OwlwatchPreferences.parseEnhancementMode("gpu_cas"))
        assertEquals(EnhancementMode.AI_SUPER_RES, OwlwatchPreferences.parseEnhancementMode("AI_SUPER_RES"))
        assertEquals(EnhancementMode.OFF, OwlwatchPreferences.parseEnhancementMode("INVALID"))
        assertEquals(EnhancementMode.OFF, OwlwatchPreferences.parseEnhancementMode(null))

        assertEquals(BluetoothQuality.SD_5FPS, OwlwatchPreferences.parseBluetoothQuality("SD_5FPS"))
        assertEquals(BluetoothQuality.HD_3FPS, OwlwatchPreferences.parseBluetoothQuality("hd_3fps"))
        assertEquals(BluetoothQuality.SD_5FPS, OwlwatchPreferences.parseBluetoothQuality("UHD_60FPS"))
        assertEquals(BluetoothQuality.SD_5FPS, OwlwatchPreferences.parseBluetoothQuality(null))
    }

    @Test
    fun `clampIdleSleepSeconds enforces 30 to 300 inclusive bounds`() {
        assertEquals(30, OwlwatchPreferences.clampIdleSleepSeconds(Int.MIN_VALUE))
        assertEquals(30, OwlwatchPreferences.clampIdleSleepSeconds(-10))
        assertEquals(30, OwlwatchPreferences.clampIdleSleepSeconds(0))
        assertEquals(30, OwlwatchPreferences.clampIdleSleepSeconds(29))
        assertEquals(30, OwlwatchPreferences.clampIdleSleepSeconds(30))
        assertEquals(60, OwlwatchPreferences.clampIdleSleepSeconds(60))
        assertEquals(180, OwlwatchPreferences.clampIdleSleepSeconds(180))
        assertEquals(300, OwlwatchPreferences.clampIdleSleepSeconds(300))
        assertEquals(300, OwlwatchPreferences.clampIdleSleepSeconds(301))
        assertEquals(300, OwlwatchPreferences.clampIdleSleepSeconds(9999))
    }

    @Test
    fun `preference setters persist typed values and clamp idleSleepSeconds`() {
        val backing = InMemorySharedPreferences()
        val prefs = OwlwatchPreferences(backing)

        prefs.deviceRole = DeviceRole.BROADCASTER_ONLY
        prefs.enhancementMode = EnhancementMode.AI_SUPER_RES
        prefs.screenOffStreamingEnabled = false
        prefs.amoledBlackOverlayEnabled = true
        prefs.idleSleepSeconds = 10
        prefs.thermalThrottleEnabled = false
        prefs.bluetoothProfile = BluetoothQuality.HD_3FPS
        prefs.customBackgroundPath = "/data/user/0/app/files/bg_custom.jpg"

        assertEquals(DeviceRole.BROADCASTER_ONLY, prefs.deviceRole)
        assertEquals(EnhancementMode.AI_SUPER_RES, prefs.enhancementMode)
        assertFalse(prefs.screenOffStreamingEnabled)
        assertTrue(prefs.amoledBlackOverlayEnabled)
        assertEquals(30, prefs.idleSleepSeconds)
        assertFalse(prefs.thermalThrottleEnabled)
        assertEquals(BluetoothQuality.HD_3FPS, prefs.bluetoothProfile)
        assertEquals("/data/user/0/app/files/bg_custom.jpg", prefs.customBackgroundPath)

        prefs.idleSleepSeconds = 999
        assertEquals(300, prefs.idleSleepSeconds)

        prefs.customBackgroundPath = "   "
        assertNull(prefs.customBackgroundPath)
    }

    @Test
    fun `corrupted backing store values safely fall back to defaults and bounds`() {
        val backing = InMemorySharedPreferences()
        backing.edit()
            .putString(OwlwatchPreferences.KEY_DEVICE_ROLE, "LEGACY_ROLE")
            .putString(OwlwatchPreferences.KEY_ENHANCEMENT_MODE, "LEGACY_MODE")
            .putString(OwlwatchPreferences.KEY_BLUETOOTH_PROFILE, "LEGACY_BT")
            .putInt(OwlwatchPreferences.KEY_IDLE_SLEEP_SECONDS, 5000)
            .apply()

        val prefs = OwlwatchPreferences(backing)

        assertEquals(DeviceRole.VIEWER_ONLY, prefs.deviceRole)
        assertEquals(EnhancementMode.OFF, prefs.enhancementMode)
        assertEquals(BluetoothQuality.SD_5FPS, prefs.bluetoothProfile)
        assertEquals(300, prefs.idleSleepSeconds)
    }

    /**
     * Saf JVM birim testleri için bellek içi SharedPreferences gerçeklemesi.
     */
    private class InMemorySharedPreferences : SharedPreferences {
        private val store = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(store)

        override fun getString(key: String?, defValue: String?): String? =
            (store[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (store[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (store[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (store[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (store[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (store[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = store.containsKey(key)

        override fun edit(): SharedPreferences.Editor = InMemoryEditor(store)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class InMemoryEditor(
        private val store: MutableMap<String, Any?>,
    ) : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private var clearRequested = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = REMOVED
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearRequested = true
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clearRequested) {
                store.clear()
                clearRequested = false
            }
            for ((k, v) in pending) {
                if (v === REMOVED) {
                    store.remove(k)
                } else {
                    store[k] = v
                }
            }
            pending.clear()
        }

        companion object {
            private val REMOVED = Any()
        }
    }
}
