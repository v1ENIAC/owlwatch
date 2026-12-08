package tr.net.projecttienediagadv.owlwatch.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import tr.net.projecttienediagadv.owlwatch.power.ThermalAndPowerManager
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import tr.net.projecttienediagadv.owlwatch.power.ThermalMitigationAction
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Ekran tamamen kapalıyken (IPS LCD ve AMOLED cihazlarda) kesintisiz kamera yayını
 * sağlayan ön plan servisi.
 *
 * - API 34+ için `FOREGROUND_SERVICE_TYPE_CAMERA | MICROPHONE | CONNECTED_DEVICE`
 *   uyumludur (izin durumuna göre güvenli maskeleme ile), API 28–33 için güvenli geri dönüş yapar.
 * - Bağlı izleyici sayısı 0'a düştüğünde yapılandırılabilir süre (varsayılan 60 sn) sonunda
 *   kamerayı otomatik uykuya (idle sleep) alarak pil tüketimini düşürür; yeni izleyici
 *   bağlandığında kamerayı anında uyandırır.
 */
class BroadcasterForegroundService : Service() {

    /**
     * Kamera / kodlayıcı yaşam döngüsünü ve telemetri olaylarını yöneten dış katman kancası.
     */
    interface BroadcastController {
        fun onWakeCameraAndEncoder()
        fun onSleepCameraAndEncoder()
        fun onThermalMitigation(level: ThermalLevel, action: ThermalMitigationAction) {}
        fun onBatteryTelemetryUpdated(telemetry: BatteryTelemetry) {}
    }

    inner class LocalBinder : Binder() {
        fun getService(): BroadcasterForegroundService = this@BroadcasterForegroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeViewerCount = AtomicInteger(0)
    private val cameraSleeping = AtomicBoolean(false)
    private val foregroundStarted = AtomicBoolean(false)

    private lateinit var thermalAndPowerManager: ThermalAndPowerManager
    private lateinit var batteryTelemetryMonitor: BatteryTelemetryMonitor

    @Volatile
    private var controller: BroadcastController? = null

    @Volatile
    private var idleSleepTimeoutMs: Long = DEFAULT_IDLE_SLEEP_TIMEOUT_MS

    @Volatile
    private var lastTelemetry: BatteryTelemetry? = null

    @Volatile
    private var keepAliveThread: Thread? = null

    private val keepAliveTick = AtomicLong(0L)

    private val idleSleepRunnable = Runnable {
        if (activeViewerCount.get() == 0 && cameraSleeping.compareAndSet(false, true)) {
            controller?.onSleepCameraAndEncoder()
            updateNotification(isSleeping = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        thermalAndPowerManager = ThermalAndPowerManager(applicationContext)
        batteryTelemetryMonitor = BatteryTelemetryMonitor(
            context = applicationContext,
            thermalAndPowerManager = thermalAndPowerManager
        )
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getLongExtra(EXTRA_IDLE_TIMEOUT_MS, -1L)?.let { requested ->
            if (requested >= MIN_IDLE_SLEEP_TIMEOUT_MS) {
                idleSleepTimeoutMs = requested
            }
        }

        when (intent?.action) {
            ACTION_STOP_BROADCAST -> {
                stopBroadcastAndSelf()
                return START_NOT_STICKY
            }

            ACTION_VIEWER_CONNECTED -> {
                ensureForegroundRunning()
                onViewerConnected()
            }

            ACTION_VIEWER_DISCONNECTED -> {
                ensureForegroundRunning()
                onViewerDisconnected()
            }

            else -> {
                ensureForegroundRunning()
                if (activeViewerCount.get() == 0) {
                    scheduleIdleSleep()
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        stopWifiKeepAliveLoop()
        mainHandler.removeCallbacks(idleSleepRunnable)
        batteryTelemetryMonitor.stop()
        thermalAndPowerManager.release()
        controller = null
        foregroundStarted.set(false)
        super.onDestroy()
    }

    fun setBroadcastController(broadcastController: BroadcastController?) {
        controller = broadcastController
    }

    fun setIdleSleepTimeoutMs(timeoutMs: Long) {
        idleSleepTimeoutMs = timeoutMs.coerceAtLeast(MIN_IDLE_SLEEP_TIMEOUT_MS)
        if (activeViewerCount.get() == 0 && !cameraSleeping.get()) {
            scheduleIdleSleep()
        }
    }

    fun getIdleSleepTimeoutMs(): Long = idleSleepTimeoutMs

    fun getActiveViewerCount(): Int = activeViewerCount.get()

    fun isCameraSleeping(): Boolean = cameraSleeping.get()

    fun getLatestBatteryTelemetry(): BatteryTelemetry? = lastTelemetry

    /**
     * Yeni bir izleyici bağlandığında bekleyen uyku zamanlayıcısını iptal eder ve
     * kamera uyku modundaysa anında uyandırır.
     */
    fun onViewerConnected() {
        mainHandler.removeCallbacks(idleSleepRunnable)
        activeViewerCount.incrementAndGet()
        if (cameraSleeping.compareAndSet(true, false)) {
            controller?.onWakeCameraAndEncoder()
        }
        updateNotification(isSleeping = false)
    }

    /**
     * Bir izleyici ayrıldığında aktif sayacı azaltır; 0'a ulaşırsa boşta uyku zamanlayıcısını başlatır.
     */
    fun onViewerDisconnected() {
        val remaining = activeViewerCount.updateAndGet { current ->
            (current - 1).coerceAtLeast(0)
        }
        if (remaining == 0) {
            scheduleIdleSleep()
        }
        updateNotification(isSleeping = cameraSleeping.get())
    }

    /**
     * Aktif izleyici sayısını doğrudan senkronize eder.
     */
    fun updateViewerCount(count: Int) {
        val normalized = count.coerceAtLeast(0)
        activeViewerCount.set(normalized)
        if (normalized > 0) {
            mainHandler.removeCallbacks(idleSleepRunnable)
            if (cameraSleeping.compareAndSet(true, false)) {
                controller?.onWakeCameraAndEncoder()
            }
            updateNotification(isSleeping = false)
        } else {
            scheduleIdleSleep()
            updateNotification(isSleeping = cameraSleeping.get())
        }
    }

    private fun ensureForegroundRunning() {
        if (foregroundStarted.getAndSet(true)) return

        val serviceType = resolveForegroundServiceTypes()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && serviceType == 0) {
            foregroundStarted.set(false)
            return
        }

        val notification = buildNotification(isSleeping = cameraSleeping.get())
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                serviceType
            )
            true
        }.getOrElse {
            foregroundStarted.set(false)
            stopSelf()
            false
        }
        if (!started) return

        thermalAndPowerManager.acquirePartialWakeLock()
        thermalAndPowerManager.startMonitoring { level, action, _ ->
            controller?.onThermalMitigation(level, action)
            if (action.pauseCapture && cameraSleeping.compareAndSet(false, true)) {
                controller?.onSleepCameraAndEncoder()
                updateNotification(isSleeping = true)
            }
        }
        batteryTelemetryMonitor.start { telemetry ->
            lastTelemetry = telemetry
            controller?.onBatteryTelemetryUpdated(telemetry)
        }
        startWifiKeepAliveLoop()
    }

    private fun scheduleIdleSleep() {
        mainHandler.removeCallbacks(idleSleepRunnable)
        mainHandler.postDelayed(idleSleepRunnable, idleSleepTimeoutMs)
    }

    private fun startWifiKeepAliveLoop() {
        stopWifiKeepAliveLoop()
        keepAliveTick.set(0L)
        val thread = Thread({
            while (foregroundStarted.get() && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(WIFI_KEEPALIVE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!foregroundStarted.get()) break
                sendWifiKeepAlivePacket()
            }
        }, "OwlwatchWifiKeepalive").apply {
            isDaemon = true
            start()
        }
        keepAliveThread = thread
    }

    private fun stopWifiKeepAliveLoop() {
        val thread = keepAliveThread
        keepAliveThread = null
        thread?.interrupt()
    }

    private fun resolveActiveGatewayIpv4(): InetAddress? {
        runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                @Suppress("DEPRECATION")
                val wifiNet = cm.allNetworks.firstOrNull { net ->
                    val caps = cm.getNetworkCapabilities(net)
                    caps != null &&
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
                val candidateNets = listOfNotNull(wifiNet, cm.activeNetwork).distinct()
                for (net in candidateNets) {
                    val linkProps = cm.getLinkProperties(net) ?: continue
                    val routeGateway = linkProps.routes
                        .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                        ?.gateway
                    if (routeGateway is Inet4Address) return routeGateway
                }
            }
        }
        return runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val gwInt = wm?.dhcpInfo?.gateway ?: 0
            if (gwInt == 0) null else InetAddress.getByAddress(
                byteArrayOf(
                    (gwInt and 0xff).toByte(),
                    ((gwInt shr 8) and 0xff).toByte(),
                    ((gwInt shr 16) and 0xff).toByte(),
                    ((gwInt shr 24) and 0xff).toByte()
                )
            )
        }.getOrNull()
    }

    private fun sendWifiKeepAlivePacket() {
        try {
            if (!foregroundStarted.get()) return
            val tick = keepAliveTick.incrementAndGet()
            val gatewayAddr = resolveActiveGatewayIpv4()
            runCatching {
                val payload = WIFI_KEEPALIVE_PAYLOAD.toByteArray(StandardCharsets.UTF_8)
                val targetAddr = gatewayAddr ?: InetAddress.getByName("255.255.255.255")
                DatagramSocket().use { socket ->
                    if (gatewayAddr == null) {
                        socket.broadcast = true
                    }
                    socket.soTimeout = 300
                    socket.send(DatagramPacket(payload, payload.size, targetAddr, WIFI_KEEPALIVE_PORT))
                }
            }
            if (gatewayAddr != null && tick % 4L == 0L) {
                runCatching { gatewayAddr.isReachable(200) }
            }
            if (tick % 20L == 0L) {
                runCatching { thermalAndPowerManager.refreshLocksIfNeeded() }
            }
        } catch (t: Throwable) {
            if (t is Error && t !is AssertionError) throw t
        }
    }

    private fun stopBroadcastAndSelf() {
        stopWifiKeepAliveLoop()
        mainHandler.removeCallbacks(idleSleepRunnable)
        if (!cameraSleeping.getAndSet(true)) {
            controller?.onSleepCameraAndEncoder()
        }
        batteryTelemetryMonitor.stop()
        thermalAndPowerManager.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foregroundStarted.set(false)
        stopSelf()
    }

    private fun resolveForegroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return 0
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var mask = 0
            if (hasPermission(Manifest.permission.CAMERA)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            return mask
        }

        // API 29–33: yalnızca çalışma zamanında onaylı izinlerin karşılığı olan FGS tiplerini ekle.
        var mask = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasPermission(Manifest.permission.CAMERA)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        return mask
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Owlwatch Yayın Servisi",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Ekran kapalıyken kesintisiz kamera yayını ve pil koruma durumu"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(isSleeping: Boolean): Notification {
        val viewers = activeViewerCount.get()
        val contentText = when {
            isSleeping -> "İzleyici bekleniyor • Kamera pil koruma uykusunda"
            viewers > 0 -> "Yayın aktif • $viewers izleyici bağlı"
            else -> "Yayın hazır • İzleyici bekleniyor"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Owlwatch Yayıncı")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(isSleeping: Boolean) {
        if (!foregroundStarted.get()) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(isSleeping))
    }

    companion object {
        const val ACTION_START_BROADCAST =
            "tr.net.projecttienediagadv.owlwatch.action.START_BROADCAST"
        const val ACTION_STOP_BROADCAST =
            "tr.net.projecttienediagadv.owlwatch.action.STOP_BROADCAST"
        const val ACTION_VIEWER_CONNECTED =
            "tr.net.projecttienediagadv.owlwatch.action.VIEWER_CONNECTED"
        const val ACTION_VIEWER_DISCONNECTED =
            "tr.net.projecttienediagadv.owlwatch.action.VIEWER_DISCONNECTED"

        const val EXTRA_IDLE_TIMEOUT_MS = "extra_idle_timeout_ms"

        const val DEFAULT_IDLE_SLEEP_TIMEOUT_MS = 60_000L
        const val MIN_IDLE_SLEEP_TIMEOUT_MS = 5_000L

        const val NOTIFICATION_CHANNEL_ID = "owlwatch_broadcaster_channel"
        const val NOTIFICATION_ID = 4101
        private const val WIFI_KEEPALIVE_INTERVAL_MS = 1_500L
        private const val WIFI_KEEPALIVE_PORT = 41892
        private const val WIFI_KEEPALIVE_PAYLOAD = "OWLWATCH_KEEPALIVE"

        fun createStartIntent(
            context: Context,
            idleTimeoutMs: Long = DEFAULT_IDLE_SLEEP_TIMEOUT_MS
        ): Intent = Intent(context, BroadcasterForegroundService::class.java).apply {
            action = ACTION_START_BROADCAST
            putExtra(EXTRA_IDLE_TIMEOUT_MS, idleTimeoutMs)
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, BroadcasterForegroundService::class.java).apply {
                action = ACTION_STOP_BROADCAST
            }
    }
}
