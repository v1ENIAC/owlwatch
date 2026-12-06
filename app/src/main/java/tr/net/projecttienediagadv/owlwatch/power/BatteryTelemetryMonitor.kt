package tr.net.projecttienediagadv.owlwatch.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Yayıncı cihazın pil ve termal durumunu izleyiciye aktarmak için kullanılan telemetri DTO'su.
 */
data class BatteryTelemetry(
    val levelPercent: Int,
    val isCharging: Boolean,
    val temperatureCelsius: Float?,
    val thermalLevel: ThermalLevel,
    val hasThermalWarning: Boolean,
    val timestampMs: Long
)

/**
 * `ACTION_BATTERY_CHANGED` olaylarını dinleyerek yayıncı pil yüzdesi, şarj durumu,
 * sıcaklık (°C) ve termal uyarı bilgisini hem olay tabanlı (anlık değişimde) hem de
 * 20 saniye periyotla [BatteryTelemetry] olarak yayınlar.
 */
class BatteryTelemetryMonitor(
    private val context: Context,
    private val thermalAndPowerManager: ThermalAndPowerManager? = null,
    private val periodicIntervalMs: Long = DEFAULT_PERIODIC_INTERVAL_MS
) {

    fun interface TelemetryListener {
        fun onBatteryTelemetry(telemetry: BatteryTelemetry)
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var receiver: BroadcastReceiver? = null
    private var monitorThread: HandlerThread? = null
    private var monitorHandler: Handler? = null
    private var activeListener: TelemetryListener? = null
    private var lastEmitted: BatteryTelemetry? = null

    private val periodicRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            emitCurrentTelemetry(force = true)
            monitorHandler?.postDelayed(this, periodicIntervalMs.coerceAtLeast(MIN_INTERVAL_MS))
        }
    }

    /**
     * Pil ve termal telemetri izlemesini başlatır; ilk okuma hemen yayınlanır.
     */
    fun start(listener: TelemetryListener) {
        synchronized(lock) {
            activeListener = listener
            if (running.getAndSet(true)) {
                emitCurrentTelemetry(force = true)
                return
            }

            val thread = HandlerThread("OwlwatchBatteryTelemetry").apply { start() }
            val handler = Handler(thread.looper)
            monitorThread = thread
            monitorHandler = handler

            val batteryReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (!running.get()) return
                    val snapshot = buildTelemetryFromIntent(intent)
                    emitIfChangedOrForced(snapshot, force = false)
                }
            }
            receiver = batteryReceiver

            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    batteryReceiver,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }

            handler.post {
                emitCurrentTelemetry(force = true)
                handler.postDelayed(periodicRunnable, periodicIntervalMs.coerceAtLeast(MIN_INTERVAL_MS))
            }
        }
    }

    /**
     * İzlemeyi durdurur ve tüm alıcı/zamanlayıcı kaynaklarını temizler.
     */
    fun stop() {
        synchronized(lock) {
            if (!running.getAndSet(false)) return
            activeListener = null
            lastEmitted = null

            monitorHandler?.removeCallbacks(periodicRunnable)

            val registered = receiver
            receiver = null
            if (registered != null) {
                runCatching { context.unregisterReceiver(registered) }
            }

            val thread = monitorThread
            monitorThread = null
            monitorHandler = null
            if (thread != null) {
                runCatching { thread.quitSafely() }
            }
        }
    }

    /**
     * Anlık pil ve termal telemetri özetini doğrudan okur.
     */
    fun readCurrentTelemetry(): BatteryTelemetry {
        val stickyIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return buildTelemetryFromIntent(stickyIntent)
    }

    private fun emitCurrentTelemetry(force: Boolean) {
        val telemetry = readCurrentTelemetry()
        emitIfChangedOrForced(telemetry, force = force)
    }

    private fun emitIfChangedOrForced(telemetry: BatteryTelemetry, force: Boolean) {
        val listenerToNotify: TelemetryListener?
        synchronized(lock) {
            if (!running.get()) return
            val prev = lastEmitted
            val meaningfulChange = prev == null ||
                prev.levelPercent != telemetry.levelPercent ||
                prev.isCharging != telemetry.isCharging ||
                prev.thermalLevel != telemetry.thermalLevel ||
                prev.hasThermalWarning != telemetry.hasThermalWarning

            if (!force && !meaningfulChange) return

            lastEmitted = telemetry
            listenerToNotify = activeListener
        }
        listenerToNotify?.onBatteryTelemetry(telemetry)
    }

    private fun buildTelemetryFromIntent(batteryIntent: Intent?): BatteryTelemetry {
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else -1

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val temperatureCelsius = ThermalAndPowerManager.extractTemperatureCelsius(batteryIntent)
        val tempBasedLevel = ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(temperatureCelsius)
        val thermalLevel = thermalAndPowerManager?.getCurrentThermalLevel()
            ?.let { managerLevel ->
                if (managerLevel.ordinal >= tempBasedLevel.ordinal) managerLevel else tempBasedLevel
            }
            ?: tempBasedLevel

        val hasThermalWarning = thermalLevel == ThermalLevel.SEVERE ||
            thermalLevel == ThermalLevel.CRITICAL

        return BatteryTelemetry(
            levelPercent = percent,
            isCharging = isCharging,
            temperatureCelsius = temperatureCelsius,
            thermalLevel = thermalLevel,
            hasThermalWarning = hasThermalWarning,
            timestampMs = System.currentTimeMillis()
        )
    }

    companion object {
        const val DEFAULT_PERIODIC_INTERVAL_MS = 20_000L
        private const val MIN_INTERVAL_MS = 5_000L
    }
}
