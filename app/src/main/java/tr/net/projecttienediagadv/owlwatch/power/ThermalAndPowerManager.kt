package tr.net.projecttienediagadv.owlwatch.power

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Cihazın termal durumunu tüm Android 9+ (API 28–35) sürümleri için ortaklaştıran seviye.
 */
enum class ThermalLevel {
    NORMAL,
    MODERATE,
    SEVERE,
    CRITICAL
}

/**
 * Termal seviyeye göre otomatik kalite, bit hızı, FPS ve flaş düşürme önerisi.
 */
data class ThermalMitigationAction(
    val level: ThermalLevel,
    val bitrateScale: Float,
    val maxFpsCap: Int?,
    val disableTorch: Boolean,
    val downgradePreset: Boolean,
    val pauseCapture: Boolean
)

/**
 * IPS LCD ve AMOLED cihazlarda kesintisiz arka plan yayını için termal izleme ve
 * `PARTIAL_WAKE_LOCK` yönetim motoru.
 *
 * - API 29+ (Android 10+): [PowerManager.OnThermalStatusChangedListener] kullanır.
 * - API 28 (Android 9, ör. Redmi Note 8 Pro): [BatteryManager.EXTRA_TEMPERATURE] tabanlı
 *   güvenli yedek mekanizmayı kullanır.
 */
class ThermalAndPowerManager(private val context: Context) {

    fun interface ThermalListener {
        fun onThermalStateChanged(
            level: ThermalLevel,
            action: ThermalMitigationAction,
            temperatureCelsius: Float?
        )
    }

    private val lock = Any()
    private val monitoring = AtomicBoolean(false)

    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var thermalExecutor: Executor? = null
    private var api29Listener: Any? = null
    private var api28BatteryReceiver: BroadcastReceiver? = null
    private var activeListener: ThermalListener? = null

    @Volatile
    private var currentLevel: ThermalLevel = ThermalLevel.NORMAL

    @Volatile
    private var lastTemperatureCelsius: Float? = null

    fun getCurrentThermalLevel(): ThermalLevel = currentLevel

    fun getCurrentMitigation(): ThermalMitigationAction = calculateMitigation(currentLevel)

    fun getLastTemperatureCelsius(): Float? = lastTemperatureCelsius

    /**
     * Termal durum dinleyicisini başlatır ve ilk okunan durumu hemen bildirir.
     */
    fun startMonitoring(listener: ThermalListener) {
        synchronized(lock) {
            activeListener = listener
            if (monitoring.getAndSet(true)) {
                dispatchCurrentLocked()
                return
            }

            lastTemperatureCelsius = readStickyBatteryTemperatureCelsius()

            val pm = powerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                currentLevel = mapApiThermalStatus(pm.currentThermalStatus)
                val executor = Executors.newSingleThreadExecutor()
                thermalExecutor = executor
                val statusListener = PowerManager.OnThermalStatusChangedListener { status ->
                    val newLevel = mapApiThermalStatus(status)
                    val temp = readStickyBatteryTemperatureCelsius()
                    updateState(newLevel, temp)
                }
                api29Listener = statusListener
                runCatching {
                    pm.addThermalStatusListener(executor, statusListener)
                }
            } else {
                // API 28 (Android 9) fallback: pil sıcaklığı üzerinden termal seviye hesabı.
                currentLevel = mapBatteryTemperatureToThermalLevel(lastTemperatureCelsius)
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        val temp = extractTemperatureCelsius(intent)
                        val newLevel = mapBatteryTemperatureToThermalLevel(temp)
                        updateState(newLevel, temp)
                    }
                }
                api28BatteryReceiver = receiver
                runCatching {
                    ContextCompat.registerReceiver(
                        context,
                        receiver,
                        IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                        ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                }
            }

            dispatchCurrentLocked()
        }
    }

    /**
     * Termal izlemeyi durdurur ve sistem dinleyicilerini temizler.
     */
    fun stopMonitoring() {
        synchronized(lock) {
            if (!monitoring.getAndSet(false)) return
            activeListener = null

            val pm = powerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                val listener = api29Listener as? PowerManager.OnThermalStatusChangedListener
                if (listener != null) {
                    runCatching { pm.removeThermalStatusListener(listener) }
                }
                api29Listener = null
            }

            val receiver = api28BatteryReceiver
            api28BatteryReceiver = null
            if (receiver != null) {
                runCatching { context.unregisterReceiver(receiver) }
            }

            thermalExecutor = null
        }
    }

    /** Holds the locks for the user-started broadcast. The service releases them on stop. */
    @SuppressLint("WakelockTimeout")
    fun acquireBroadcastLocks(keepMulticast: Boolean): Boolean = synchronized(lock) {
        val cpuLockHeld = runCatching {
            val wl = wakeLock ?: powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG
            )?.apply {
                setReferenceCounted(false)
            }?.also { wakeLock = it }

            if (wl != null && !wl.isHeld) wl.acquire()
            wl?.isHeld == true
        }.getOrDefault(false)
        if (keepMulticast) acquireMulticastLockLocked()
        cpuLockHeld
    }

    fun setWifiPerformanceEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (enabled) {
                acquireWifiLockLocked()
            } else {
                releaseWifiLockLocked()
            }
        }
    }

    private fun acquireWifiLockLocked() {
        val wm = wifiManager ?: return
        runCatching {
            val existing = wifiLock
            val lockToUse = existing ?: run {
                @Suppress("DEPRECATION")
                val mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }.also { wifiLock = it }
            }
            if (!lockToUse.isHeld) {
                lockToUse.acquire()
            }
        }
    }

    private fun releaseWifiLockLocked() {
        wifiLock?.let { heldLock ->
            if (heldLock.isHeld) runCatching { heldLock.release() }
        }
        wifiLock = null
    }

    private fun acquireMulticastLockLocked() {
        val wm = wifiManager ?: return
        runCatching {
            val existingMulticast = multicastLock
            val mcastToUse = existingMulticast ?: wm.createMulticastLock("Owlwatch:BroadcasterMulticastLock").apply {
                setReferenceCounted(false)
            }.also { multicastLock = it }
            if (!mcastToUse.isHeld) {
                mcastToUse.acquire()
            }
        }
    }

    /**
     * Edinilmiş `PARTIAL_WAKE_LOCK` ve `WifiLock` kilitlerini güvenli biçimde serbest bırakır.
     */
    fun releasePartialWakeLock() {
        synchronized(lock) {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                runCatching { wl.release() }
            }
            wakeLock = null

            releaseWifiLockLocked()

            val mcl = multicastLock
            if (mcl != null && mcl.isHeld) {
                runCatching { mcl.release() }
            }
            multicastLock = null
        }
    }

    /**
     * Tüm termal dinleyicileri ve güç kilitlerini serbest bırakır.
     */
    fun release() {
        stopMonitoring()
        releasePartialWakeLock()
    }

    private fun updateState(newLevel: ThermalLevel, temperatureCelsius: Float?) {
        val listenerToNotify: ThermalListener?
        val action: ThermalMitigationAction
        synchronized(lock) {
            lastTemperatureCelsius = temperatureCelsius
            val changed = newLevel != currentLevel
            currentLevel = newLevel
            if (!changed) return
            listenerToNotify = activeListener
            action = calculateMitigation(newLevel)
        }
        listenerToNotify?.onThermalStateChanged(newLevel, action, temperatureCelsius)
    }

    private fun dispatchCurrentLocked() {
        val level = currentLevel
        val temp = lastTemperatureCelsius
        activeListener?.onThermalStateChanged(level, calculateMitigation(level), temp)
    }

    private fun readStickyBatteryTemperatureCelsius(): Float? {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return extractTemperatureCelsius(intent)
    }

    companion object {
        const val WAKE_LOCK_TAG = "Owlwatch:BroadcasterPartialWakeLock"
        const val WIFI_LOCK_TAG = "Owlwatch:BroadcasterWifiLock"

        // PowerManager.THERMAL_STATUS_* sabitlerinin saf JVM karşılıkları
        const val THERMAL_STATUS_NONE = 0
        const val THERMAL_STATUS_LIGHT = 1
        const val THERMAL_STATUS_MODERATE = 2
        const val THERMAL_STATUS_SEVERE = 3
        const val THERMAL_STATUS_CRITICAL = 4
        const val THERMAL_STATUS_EMERGENCY = 5
        const val THERMAL_STATUS_SHUTDOWN = 6

        // API 28 pil sıcaklığı eşikleri (°C)
        const val TEMP_MODERATE_THRESHOLD_C = 39.0f
        const val TEMP_SEVERE_THRESHOLD_C = 43.0f
        const val TEMP_CRITICAL_THRESHOLD_C = 47.0f

        fun extractTemperatureCelsius(batteryIntent: Intent?): Float? {
            if (batteryIntent == null) return null
            val rawTemp = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            return if (rawTemp != Int.MIN_VALUE) rawTemp / 10f else null
        }

        /**
         * API 29+ `PowerManager.THERMAL_STATUS_*` değerini [ThermalLevel] düzeyine eşler.
         */
        fun mapApiThermalStatus(status: Int): ThermalLevel = when (status) {
            THERMAL_STATUS_NONE,
            THERMAL_STATUS_LIGHT -> ThermalLevel.NORMAL

            THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            THERMAL_STATUS_CRITICAL,
            THERMAL_STATUS_EMERGENCY,
            THERMAL_STATUS_SHUTDOWN -> ThermalLevel.CRITICAL

            else -> if (status > THERMAL_STATUS_SHUTDOWN) ThermalLevel.CRITICAL else ThermalLevel.NORMAL
        }

        /**
         * API 28 (Android 9) için pil sıcaklığını (°C) [ThermalLevel] düzeyine eşler.
         */
        fun mapBatteryTemperatureToThermalLevel(temperatureCelsius: Float?): ThermalLevel {
            if (temperatureCelsius == null || temperatureCelsius.isNaN()) {
                return ThermalLevel.NORMAL
            }
            return when {
                temperatureCelsius >= TEMP_CRITICAL_THRESHOLD_C -> ThermalLevel.CRITICAL
                temperatureCelsius >= TEMP_SEVERE_THRESHOLD_C -> ThermalLevel.SEVERE
                temperatureCelsius >= TEMP_MODERATE_THRESHOLD_C -> ThermalLevel.MODERATE
                else -> ThermalLevel.NORMAL
            }
        }

        /**
         * Verilen [ThermalLevel] için otomatik kalite, bit hızı, FPS ve flaş azaltma aksiyonu üretir.
         */
        fun calculateMitigation(level: ThermalLevel): ThermalMitigationAction = when (level) {
            ThermalLevel.NORMAL -> ThermalMitigationAction(
                level = ThermalLevel.NORMAL,
                bitrateScale = 1.0f,
                maxFpsCap = null,
                disableTorch = false,
                downgradePreset = false,
                pauseCapture = false
            )

            ThermalLevel.MODERATE -> ThermalMitigationAction(
                level = ThermalLevel.MODERATE,
                bitrateScale = 0.75f,
                maxFpsCap = 24,
                disableTorch = false,
                downgradePreset = false,
                pauseCapture = false
            )

            ThermalLevel.SEVERE -> ThermalMitigationAction(
                level = ThermalLevel.SEVERE,
                bitrateScale = 0.45f,
                maxFpsCap = 15,
                disableTorch = true,
                downgradePreset = true,
                pauseCapture = false
            )

            ThermalLevel.CRITICAL -> ThermalMitigationAction(
                level = ThermalLevel.CRITICAL,
                bitrateScale = 0.25f,
                maxFpsCap = 5,
                disableTorch = true,
                downgradePreset = true,
                pauseCapture = true
            )
        }

        /**
         * Termal azaltma ölçeğini hedef bit hızına uygular ve minimum bit hızı tabanını korur.
         */
        fun applyMitigationToBitrate(
            targetBitrateBps: Int,
            minBitrateBps: Int,
            action: ThermalMitigationAction
        ): Int {
            val safeMin = minBitrateBps.coerceAtLeast(1)
            val safeTarget = targetBitrateBps.coerceAtLeast(safeMin)
            val scaled = (safeTarget * action.bitrateScale).roundToInt()
            return scaled.coerceIn(safeMin, safeTarget)
        }
    }
}
