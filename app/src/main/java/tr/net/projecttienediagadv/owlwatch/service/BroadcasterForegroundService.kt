package tr.net.projecttienediagadv.owlwatch.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import tr.net.projecttienediagadv.owlwatch.power.OemBatteryHelper
import tr.net.projecttienediagadv.owlwatch.power.ThermalAndPowerManager
import tr.net.projecttienediagadv.owlwatch.ui.BroadcasterActivity
import tr.net.projecttienediagadv.owlwatch.ui.MainActivity.BroadcastMode
import tr.net.projecttienediagadv.owlwatch.ui.SettingsActivity
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/** The user-started service owns the broadcast even when its screen is gone. */
class BroadcasterForegroundService : Service() {
    data class State(
        val mode: BroadcastMode? = null,
        val port: Int = ClosedNetworkTransport.DEFAULT_STREAM_PORT,
        val useFrontCamera: Boolean = false,
        val viewers: List<String> = emptyList(),
        val localBroadcastId: String? = null,
        val telemetry: BatteryTelemetry? = null,
        val status: String? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }
    private val powerManager by lazy { ThermalAndPowerManager(applicationContext) }
    private val batteryMonitor by lazy { BatteryTelemetryMonitor(applicationContext, powerManager) }
    private var session: BroadcastSession? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var keepAliveThread: Thread? = null
    private var latestStartId = 0

    @Volatile
    private var wifiNetwork: Network? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START_BROADCAST -> if (session == null) startBroadcast(intent)
            ACTION_STOP_BROADCAST -> stopBroadcast()
            ACTION_REFRESH_LOCAL_ID -> {
                val activeSession = session
                if (activeSession != null && state.value.mode == BroadcastMode.CLOSED_NETWORK) {
                    val id = OwlwatchPreferences(applicationContext).renewLocalBroadcastId()
                    activeSession.updateLocalBroadcastId(id)
                    mutableState.value = state.value.copy(localBroadcastId = id)
                }
            }
            else -> if (session == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseBroadcast()
        super.onDestroy()
    }

    private fun startBroadcast(intent: Intent) {
        val mode = BroadcastMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) }
        if (mode == null) {
            stopSelf(latestStartId)
            return
        }
        val port = intent.getIntExtra(EXTRA_PORT, ClosedNetworkTransport.DEFAULT_STREAM_PORT)
        val useFrontCamera = intent.getBooleanExtra(EXTRA_FRONT_CAMERA, false)
        lateinit var startedSession: BroadcastSession
        try {
            ensureNotificationChannel()
            val preferences = OwlwatchPreferences(applicationContext)
            val id = if (mode == BroadcastMode.CLOSED_NETWORK) preferences.getLocalBroadcastId() else null
            val initialState = State(mode = mode, port = port, useFrontCamera = useFrontCamera, localBroadcastId = id)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(initialState), serviceType(mode))
            mutableState.value = initialState

            startedSession = BroadcastSession(
                context = applicationContext,
                mode = mode,
                pin = intent.getStringExtra(EXTRA_PIN).orEmpty(),
                localBroadcastId = id,
                port = port,
                useFrontCamera = useFrontCamera,
                preferences = preferences,
                batteryMonitor = batteryMonitor,
                onViewersChanged = { viewers ->
                    mainHandler.post {
                        if (session === startedSession && viewers != state.value.viewers) {
                            mutableState.value = state.value.copy(viewers = viewers)
                            getSystemService(NotificationManager::class.java)
                                ?.notify(NOTIFICATION_ID, buildNotification(state.value))
                        }
                    }
                },
                onStatus = { message, fatal ->
                    mainHandler.post {
                        if (session === startedSession) {
                            if (fatal) {
                                Log.w(TAG, message)
                                stopBroadcast(message)
                            } else {
                                mutableState.value = state.value.copy(status = message)
                            }
                        }
                    }
                }
            )
            session = startedSession
            if (!powerManager.acquireBroadcastLocks(keepWifi = mode != BroadcastMode.BLUETOOTH)) {
                Log.w(TAG, "CPU wake lock could not be acquired")
            }
            powerManager.startMonitoring { _, _, _ -> }
            batteryMonitor.start { telemetry ->
                mainHandler.post {
                    if (session === startedSession) {
                        mutableState.value = state.value.copy(telemetry = telemetry)
                    }
                }
            }

            startedSession.start()
            if (mode != BroadcastMode.BLUETOOTH) {
                watchWifi(startedSession)
                startKeepAlive()
            }
            Log.i(TAG, "Started ${mode.name}; battery optimization exemption: ${OemBatteryHelper.isIgnoringBatteryOptimizations(this)}")
        } catch (error: Exception) {
            Log.e(TAG, "Broadcast could not start", error)
            stopBroadcast(error.localizedMessage ?: getString(R.string.broadcaster_network_start_failed))
        }
    }

    private fun watchWifi(startedSession: BroadcastSession) {
        val manager = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var lastLink: Pair<Network, List<Inet4Address>>? = null
            private val blockedNetworks = mutableSetOf<Network>()

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (session !== startedSession) return
                val addresses = properties.linkAddresses.mapNotNull { it.address as? Inet4Address }
                if (addresses.isEmpty()) {
                    clearLink(network)
                    return
                }
                val link = network to addresses
                if (link == lastLink) return
                lastLink = link
                if (network !in blockedNetworks) {
                    wifiNetwork = network
                    startedSession.refreshDiscovery()
                }
                Log.i(TAG, "Broadcast Wi-Fi link has IPv4")
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (session !== startedSession) return
                val changed = if (blocked) blockedNetworks.add(network) else blockedNetworks.remove(network)
                if (!changed || lastLink?.first != network) return

                if (blocked) {
                    wifiNetwork = null
                    Log.w(TAG, "Android blocked network access for the broadcast")
                } else {
                    wifiNetwork = network
                    startedSession.refreshDiscovery()
                    Log.i(TAG, "Android restored broadcast network access")
                }
            }

            override fun onLost(network: Network) {
                if (session !== startedSession) return
                blockedNetworks.remove(network)
                if (clearLink(network)) Log.w(TAG, "Broadcast Wi-Fi link lost")
            }

            private fun clearLink(network: Network): Boolean {
                if (lastLink?.first != network) return false
                lastLink = null
                wifiNetwork = null
                return true
            }
        }
        try {
            // Keep an actual Wi-Fi request for the listening socket. A callback alone only observes Wi-Fi.
            manager.requestNetwork(request, callback, mainHandler)
            wifiCallback = callback
            Log.i(TAG, "Requested Wi-Fi for the lifetime of the broadcast")
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not request Wi-Fi, observing the existing link", error)
            runCatching { manager.registerNetworkCallback(request, callback, mainHandler) }
                .onSuccess { wifiCallback = callback }
                .onFailure { Log.w(TAG, "Wi-Fi callback could not be registered", it) }
        }
    }

    private fun startKeepAlive() {
        keepAliveThread = Thread({
            var tick = 0
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(WIFI_KEEPALIVE_INTERVAL_MS)
                    tick++
                    val network = wifiNetwork ?: continue
                    val gateway = connectivityManager?.getLinkProperties(network)?.routes
                        ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                        ?.gateway
                    val target = gateway ?: InetAddress.getByName("255.255.255.255")
                    DatagramSocket().use { socket ->
                        if (gateway == null) socket.broadcast = true
                        network.bindSocket(socket)
                        val packet = DatagramPacket(
                            WIFI_KEEPALIVE_PAYLOAD, WIFI_KEEPALIVE_PAYLOAD.size, target, WIFI_KEEPALIVE_PORT
                        )
                        socket.send(packet)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (error: Exception) {
                    if (tick % 20 == 1) Log.d(TAG, "Wi-Fi keep-alive could not be sent", error)
                }
            }
        }, "OwlwatchWifiKeepalive").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopBroadcast(message: String? = null) {
        releaseBroadcast()
        mutableState.value = State(status = message)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(latestStartId)
    }

    private fun releaseBroadcast() {
        keepAliveThread?.interrupt()
        keepAliveThread = null
        wifiCallback?.let { callback ->
            runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
        }
        wifiCallback = null
        wifiNetwork = null
        val activeSession = session ?: return
        session = null
        try {
            activeSession.stop()
        } finally {
            batteryMonitor.stop()
            powerManager.release()
            mutableState.value = State()
        }
    }

    private fun serviceType(mode: BroadcastMode): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (mode == BroadcastMode.BLUETOOTH &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED)
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        return types
    }

    private fun ensureNotificationChannel() {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(NOTIFICATION_CHANNEL_ID, "Owlwatch Yayın Servisi", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(currentState: State): Notification {
        val mode = requireNotNull(currentState.mode)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openBroadcast = PendingIntent.getActivity(
            this, 0,
            BroadcasterActivity.createIntent(this, mode).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingFlags
        )
        val stop = PendingIntent.getService(this, 1, createStopIntent(this), pendingFlags)
        val status = if (currentState.viewers.isEmpty()) {
            getString(R.string.broadcaster_notification_waiting)
        } else {
            getString(R.string.broadcaster_notification_viewers, currentState.viewers.size)
        }
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Owlwatch Yayıncı")
            .setContentText(status)
            .setContentIntent(openBroadcast)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.broadcaster_btn_stop), stop)
            .apply {
                if (mode != BroadcastMode.BLUETOOTH &&
                    !OemBatteryHelper.isIgnoringBatteryOptimizations(this@BroadcasterForegroundService)
                ) {
                    val openSettings = PendingIntent.getActivity(
                        this@BroadcasterForegroundService, 2,
                        Intent(this@BroadcasterForegroundService, SettingsActivity::class.java),
                        pendingFlags
                    )
                    addAction(0, getString(R.string.broadcaster_power_settings), openSettings)
                }
            }
            .build()
    }

    companion object {
        private const val TAG = "OwlwatchBroadcast"
        private const val ACTION_START_BROADCAST = "tr.net.projecttienediagadv.owlwatch.action.START_BROADCAST"
        private const val ACTION_REFRESH_LOCAL_ID = "tr.net.projecttienediagadv.owlwatch.action.REFRESH_LOCAL_ID"
        private const val ACTION_STOP_BROADCAST = "tr.net.projecttienediagadv.owlwatch.action.STOP_BROADCAST"
        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_PIN = "extra_pin"
        private const val EXTRA_PORT = "extra_port"
        private const val EXTRA_FRONT_CAMERA = "extra_front_camera"
        private const val NOTIFICATION_CHANNEL_ID = "owlwatch_broadcaster_channel"
        private const val NOTIFICATION_ID = 4101
        private const val WIFI_KEEPALIVE_INTERVAL_MS = 1_500L
        private const val WIFI_KEEPALIVE_PORT = 41892
        private val WIFI_KEEPALIVE_PAYLOAD = "OWLWATCH_KEEPALIVE".encodeToByteArray()

        private val mutableState = MutableStateFlow(State())
        val state: StateFlow<State> = mutableState.asStateFlow()

        fun createStartIntent(
            context: Context,
            mode: BroadcastMode,
            pin: String,
            port: Int,
            useFrontCamera: Boolean
        ): Intent = Intent(context, BroadcasterForegroundService::class.java).apply {
            action = ACTION_START_BROADCAST
            putExtra(EXTRA_MODE, mode.name)
            putExtra(EXTRA_PIN, pin)
            putExtra(EXTRA_PORT, port)
            putExtra(EXTRA_FRONT_CAMERA, useFrontCamera)
        }

        fun createRefreshLocalIdIntent(context: Context): Intent =
            Intent(context, BroadcasterForegroundService::class.java).setAction(ACTION_REFRESH_LOCAL_ID)

        fun createStopIntent(context: Context): Intent =
            Intent(context, BroadcasterForegroundService::class.java).setAction(ACTION_STOP_BROADCAST)
    }
}
