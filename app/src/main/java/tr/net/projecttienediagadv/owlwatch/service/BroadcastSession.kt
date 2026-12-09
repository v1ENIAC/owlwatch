package tr.net.projecttienediagadv.owlwatch.service

import android.content.Context
import android.os.SystemClock
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.media.CloudFrameBroadcaster
import tr.net.projecttienediagadv.owlwatch.net.BluetoothRfcommServer
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.net.CloudPairAndStreamClient
import tr.net.projecttienediagadv.owlwatch.net.LocalHttpStreamServer
import tr.net.projecttienediagadv.owlwatch.net.LanBroadcastIdentity
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetryMonitor
import tr.net.projecttienediagadv.owlwatch.security.SecureTokenStore
import tr.net.projecttienediagadv.owlwatch.ui.MainActivity.BroadcastMode
import java.util.concurrent.atomic.AtomicLong

/** Owns the active capture and transports for one foreground-service broadcast. */
internal class BroadcastSession(
    private val context: Context,
    private val mode: BroadcastMode,
    private val pin: String,
    private var localBroadcastId: String?,
    private val port: Int,
    private val useFrontCamera: Boolean,
    private val preferences: OwlwatchPreferences,
    private val batteryMonitor: BatteryTelemetryMonitor,
    private val onViewersChanged: (List<String>) -> Unit,
    private val onStatus: (String, Boolean) -> Unit
) {
    private var httpServer: LocalHttpStreamServer? = null
    private var bluetoothServer: BluetoothRfcommServer? = null
    private var discovery: ClosedNetworkTransport? = null
    @Volatile
    private var frameBroadcaster: CloudFrameBroadcaster? = null
    private val lastReportedFrameAt = AtomicLong(0L)

    fun start() {
        val cloudToken = if (mode == BroadcastMode.REMOTE && preferences.cloudPanelUnlocked) {
            SecureTokenStore(context).load()?.token
        } else {
            null
        }
        val bluetooth = if (mode == BroadcastMode.BLUETOOTH) startBluetoothServer() else null
        val http = if (mode != BroadcastMode.BLUETOOTH && pin.length >= 4) startHttpServer() else null
        check(bluetooth != null || http != null || !cloudToken.isNullOrBlank()) {
            context.getString(R.string.broadcaster_network_start_failed)
        }

        if (mode == BroadcastMode.CLOSED_NETWORK) {
            discovery = ClosedNetworkTransport(context)
            refreshDiscovery()
        }

        val broadcaster = CloudFrameBroadcaster(
            context = context,
            client = CloudPairAndStreamClient(),
            batteryMonitor = batteryMonitor,
            listener = object : CloudFrameBroadcaster.Listener {
                override fun onFramePushed(seq: Long, rttMs: Long, flashOn: Boolean, preset: String) {
                    val now = SystemClock.elapsedRealtime()
                    val lastReport = lastReportedFrameAt.get()
                    if (now - lastReport >= 1_000L && lastReportedFrameAt.compareAndSet(lastReport, now)) {
                        onStatus(
                            context.getString(
                                R.string.broadcaster_cloud_live_stats,
                                seq,
                                rttMs,
                                preset.uppercase()
                            ),
                            false
                        )
                    }
                }

                override fun onRemoteDisconnect() {
                    onStatus(context.getString(R.string.broadcaster_cloud_remote_stopped), true)
                }

                override fun onError(message: String, fatal: Boolean) {
                    onStatus(message, fatal)
                }
            }
        )
        frameBroadcaster = broadcaster

        val initialPreset = if (bluetooth != null && preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) {
            "hd"
        } else {
            "sd"
        }
        broadcaster.start(
            deviceBearerToken = cloudToken,
            initialPreset = initialPreset,
            useFrontCamera = useFrontCamera,
            localFrameSink = if (http != null || bluetooth != null) {
                { bytes, battery, charging, temperature, flash, profile ->
                    http?.publishFrame(bytes, battery, charging, temperature, flash, profile)
                    bluetooth?.publishFrame(bytes, battery, charging, temperature, flash, profile)
                }
            } else {
                null
            },
            hasActiveConsumers = {
                (http?.getActiveViewerCount() ?: 0) > 0 ||
                    (bluetooth?.getActiveViewerCount() ?: 0) > 0
            }
        )
    }

    fun refreshDiscovery() {
        val id = localBroadcastId ?: return
        discovery?.registerBroadcaster(
            serviceName = LanBroadcastIdentity.serviceName(id),
            port = port,
            modeLabel = context.getString(R.string.broadcaster_mode_closed_fhd)
        )
    }

    fun updateLocalBroadcastId(id: String) {
        localBroadcastId = id
        httpServer?.setLocalBroadcastId(id)
        refreshDiscovery()
    }

    fun stop() {
        discovery?.release()
        discovery = null
        frameBroadcaster?.stop()
        frameBroadcaster = null
        httpServer?.stop()
        httpServer = null
        bluetoothServer?.stop()
        bluetoothServer = null
    }

    private fun startHttpServer(): LocalHttpStreamServer? {
        val server = LocalHttpStreamServer(
            listener = object : LocalHttpStreamServer.Listener {
                override fun onViewersChanged(viewerIps: List<String>) = this@BroadcastSession.onViewersChanged(viewerIps)

                override fun onCommand(command: LocalHttpStreamServer.Command) {
                    when (command) {
                        is LocalHttpStreamServer.Command.Flash -> frameBroadcaster?.setTorchEnabled(command.enabled)
                        is LocalHttpStreamServer.Command.Quality -> frameBroadcaster?.applyRemoteQuality(command.preset)
                        is LocalHttpStreamServer.Command.Disconnect -> Unit
                    }
                }

                override fun onError(message: String) {
                    onStatus(message, false)
                }
            }
        )
        httpServer = server
        server.start(port = port, pin = pin, broadcastId = localBroadcastId)
        return server.takeIf { it.isRunning() }
    }

    private fun startBluetoothServer(): BluetoothRfcommServer {
        val server = BluetoothRfcommServer(
            context = context,
            listener = object : BluetoothRfcommServer.Listener {
                override fun onViewersChanged(names: List<String>) = this@BroadcastSession.onViewersChanged(names)

                override fun onCommand(command: BluetoothRfcommServer.Command) {
                    when (command) {
                        is BluetoothRfcommServer.Command.Flash -> frameBroadcaster?.setTorchEnabled(command.enabled)
                        is BluetoothRfcommServer.Command.Quality -> frameBroadcaster?.applyRemoteQuality(command.preset)
                        is BluetoothRfcommServer.Command.Disconnect -> {
                            onStatus(context.getString(R.string.broadcaster_cloud_remote_stopped), true)
                        }
                    }
                }

                override fun onError(message: String) {
                    onStatus(message, false)
                }
            }
        )
        bluetoothServer = server
        check(server.start()) { context.getString(R.string.bt_adapter_disabled) }
        return server
    }
}
