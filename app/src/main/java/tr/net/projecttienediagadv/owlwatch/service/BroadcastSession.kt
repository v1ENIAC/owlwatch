package tr.net.projecttienediagadv.owlwatch.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.data.BluetoothQuality
import tr.net.projecttienediagadv.owlwatch.data.OwlwatchPreferences
import tr.net.projecttienediagadv.owlwatch.media.CloudFrameBroadcaster
import tr.net.projecttienediagadv.owlwatch.media.LocalCaptureStandby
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
    private var frameBroadcaster: CloudFrameBroadcaster? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val standby = LocalCaptureStandby(preferences.idleSleepSeconds * 1_000L)
    private val frameSinkLock = Any()
    private var captureGeneration = 0L
    private var started = false
    private var cloudToken: String? = null
    private var preset = "sd"
    private var retryPending = false
    private val lastReportedFrameAt = AtomicLong(0L)
    private val closeWhenIdle = Runnable { updateCapture() }
    private val retryCapture = Runnable {
        retryPending = false
        httpServer?.expireViewers()
        updateCapture()
    }

    fun start() {
        cloudToken = if (mode == BroadcastMode.REMOTE && preferences.cloudPanelUnlocked) {
            SecureTokenStore(context).load()?.token?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        if (mode == BroadcastMode.BLUETOOTH) startBluetoothServer()
        if (mode != BroadcastMode.BLUETOOTH && pin.length >= 4) startHttpServer()
        check(bluetoothServer != null || httpServer?.isRunning() == true || cloudToken != null) {
            context.getString(R.string.broadcaster_network_start_failed)
        }

        if (mode == BroadcastMode.CLOSED_NETWORK) {
            discovery = ClosedNetworkTransport(context)
            refreshDiscovery()
        }

        if (bluetoothServer != null && preferences.bluetoothProfile == BluetoothQuality.HD_3FPS) {
            preset = "hd"
        }
        started = true
        updateCapture()
    }

    private fun hasViewers(): Boolean =
        (httpServer?.getActiveViewerCount() ?: 0) > 0 ||
            (bluetoothServer?.getActiveViewerCount() ?: 0) > 0

    private fun updateCapture() {
        if (!started) return
        mainHandler.removeCallbacks(closeWhenIdle)
        val delayMs = standby.closeDelayMs(
            nowMs = SystemClock.elapsedRealtime(),
            hasDemand = cloudToken != null || hasViewers()
        )
        if (delayMs == null) {
            if (frameBroadcaster == null && !retryPending) startCapture()
        } else if (frameBroadcaster != null) {
            if (delayMs == 0L) stopCapture()
            else mainHandler.postDelayed(closeWhenIdle, delayMs)
        }
    }

    private fun startCapture() {
        val http = httpServer
        val bluetooth = bluetoothServer
        val generation = synchronized(frameSinkLock) { ++captureGeneration }
        Log.d(TAG, "Opening camera for ${mode.name}")
        val broadcaster = CloudFrameBroadcaster(
            context = context,
            client = CloudPairAndStreamClient(),
            batteryMonitor = batteryMonitor,
            listener = object : CloudFrameBroadcaster.Listener {
                override fun onFramePushed(seq: Long, rttMs: Long, flashOn: Boolean, preset: String) {
                    val now = SystemClock.elapsedRealtime()
                    val lastReport = lastReportedFrameAt.get()
                    if (now - lastReport >= 1_000L && lastReportedFrameAt.compareAndSet(lastReport, now)) {
                        reportCaptureStatus(generation,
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
                    reportCaptureStatus(generation, context.getString(R.string.broadcaster_cloud_remote_stopped), true)
                }

                override fun onError(message: String, fatal: Boolean) {
                    mainHandler.post {
                        if (!isCurrentCapture(generation)) return@post
                        if (!fatal || cloudToken != null) {
                            onStatus(message, fatal)
                        } else {
                            Log.w(TAG, message)
                            stopCapture()
                            onStatus(message, false)
                            retryPending = true
                            mainHandler.postDelayed(retryCapture, CAMERA_RETRY_MS)
                        }
                    }
                }
            }
        )
        frameBroadcaster = broadcaster

        broadcaster.start(
            deviceBearerToken = cloudToken,
            initialPreset = preset,
            useFrontCamera = useFrontCamera,
            localFrameSink = if (http != null || bluetooth != null) {
                { bytes, battery, charging, temperature, flash, profile ->
                    synchronized(frameSinkLock) {
                        if (captureGeneration == generation) {
                            http?.publishFrame(bytes, battery, charging, temperature, flash, profile)
                            bluetooth?.publishFrame(bytes, battery, charging, temperature, flash, profile)
                        }
                    }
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

    private fun stopCapture() {
        synchronized(frameSinkLock) {
            captureGeneration++
            httpServer?.clearFrame()
        }
        frameBroadcaster?.let {
            it.stop()
            Log.d(TAG, "Released camera for ${mode.name}")
        }
        frameBroadcaster = null
    }

    private fun isCurrentCapture(generation: Long): Boolean =
        started && captureGeneration == generation

    private fun reportCaptureStatus(generation: Long, message: String, fatal: Boolean) {
        mainHandler.post {
            if (isCurrentCapture(generation)) onStatus(message, fatal)
        }
    }

    fun onWifiRestored() {
        httpServer?.reopenListener()
        refreshDiscovery()
    }

    private fun refreshDiscovery() {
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
        started = false
        mainHandler.removeCallbacksAndMessages(null)
        discovery?.release()
        discovery = null
        stopCapture()
        httpServer?.stop()
        httpServer = null
        bluetoothServer?.stop()
        bluetoothServer = null
    }

    private fun handleViewersChanged(viewers: List<String>) {
        mainHandler.post {
            if (!started) return@post
            updateCapture()
            onViewersChanged(viewers)
        }
    }

    private fun applyQuality(quality: String) {
        preset = quality
        frameBroadcaster?.applyRemoteQuality(quality)
    }

    private fun startHttpServer() {
        val server = LocalHttpStreamServer(
            listener = object : LocalHttpStreamServer.Listener {
                override fun onViewersChanged(viewerIps: List<String>) = handleViewersChanged(viewerIps)

                override fun onCommand(command: LocalHttpStreamServer.Command) {
                    mainHandler.post {
                        if (!started) return@post
                        when (command) {
                            is LocalHttpStreamServer.Command.Flash -> frameBroadcaster?.setTorchEnabled(command.enabled)
                            is LocalHttpStreamServer.Command.Quality -> applyQuality(command.preset)
                            is LocalHttpStreamServer.Command.Disconnect -> Unit
                        }
                    }
                }

                override fun onError(message: String) {
                    onStatus(message, false)
                }
            }
        )
        httpServer = server
        server.start(port = port, pin = pin, broadcastId = localBroadcastId)
    }

    private fun startBluetoothServer() {
        val server = BluetoothRfcommServer(
            context = context,
            listener = object : BluetoothRfcommServer.Listener {
                override fun onViewersChanged(names: List<String>) = handleViewersChanged(names)

                override fun onCommand(command: BluetoothRfcommServer.Command) {
                    mainHandler.post {
                        if (!started) return@post
                        when (command) {
                            is BluetoothRfcommServer.Command.Flash -> frameBroadcaster?.setTorchEnabled(command.enabled)
                            is BluetoothRfcommServer.Command.Quality -> applyQuality(command.preset)
                            is BluetoothRfcommServer.Command.Disconnect -> {
                                onStatus(context.getString(R.string.broadcaster_cloud_remote_stopped), true)
                            }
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
    }

    private companion object {
        const val TAG = "OwlwatchCapture"
        const val CAMERA_RETRY_MS = 2_500L
    }
}
