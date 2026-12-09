package tr.net.projecttienediagadv.owlwatch.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kapalı Ağ (LAN / aynı modem) üzerinde keşfedilen veya manuel eklenen Owlwatch cihazı.
 */
data class DiscoveredDevice(
    val name: String,
    val hostAddress: String,
    val port: Int,
    val modeLabel: String = ClosedNetworkTransport.DEFAULT_MODE_LABEL,
    val network: Network? = null
) {
    val broadcastId: String? get() = LanBroadcastIdentity.idFromServiceName(name)
}

/**
 * Mod 1 (Kapalı Ağ) yerel ağ keşif ve bağlantı yöneticisi.
 *
 * - Birincil katman: Android [NsdManager] (`_owlwatch._tcp.`) ile aynı modemdeki cihazları
 *   sıfır yapılandırmayla yayınlama ([registerBroadcaster]) ve keşfetme ([discoverBroadcasters]).
 * - İkincil yedek katman: Modem multicast/mDNS engeli (AP Isolation dışı senaryolar) için
 *   isteğe bağlı UDP broadcast keşfi.
 * - Üçüncül yedek katman: Manuel yerel IP:Port doğrulama ve TCP erişilebilirlik kontrolü.
 */
class ClosedNetworkTransport(context: Context) {

    interface RegistrationCallback {
        fun onRegistered(serviceName: String, port: Int)
        fun onRegistrationFailed(errorCode: Int)
        fun onUnregistered() {}
    }

    interface DiscoveryCallback {
        fun onDeviceFound(device: DiscoveredDevice)
        fun onDeviceLost(serviceName: String) {}
        fun onDiscoveryError(message: String) {}
    }

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val discoveredMap = ConcurrentHashMap<String, DiscoveredDevice>()
    private val activeInfoCallbacks = ConcurrentHashMap<Pair<String, Network?>, Any>()

    private val isRegistered = AtomicBoolean(false)
    private val isDiscovering = AtomicBoolean(false)
    private val udpResponder = UdpDiscoveryResponder(ioExecutor, DEFAULT_UDP_DISCOVERY_PORT)
    private val udpDiscoveryLock = Any()

    @Volatile
    private var registrationListener: NsdManager.RegistrationListener? = null

    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile
    private var discoveryGeneration = 0L
    private var udpDiscoverySocket: DatagramSocket? = null

    @Volatile
    private var registeredServiceName: String? = null

    /**
     * Yayıncı cihazı aynı yerel ağda `_owlwatch._tcp.` servisi olarak yayınlar.
     * İsteğe bağlı olarak mDNS engelleyen modemler için UDP keşif yanıtlayıcısını da açar.
     */
    fun registerBroadcaster(
        serviceName: String,
        port: Int = DEFAULT_STREAM_PORT,
        modeLabel: String = DEFAULT_MODE_LABEL,
        enableUdpFallbackResponder: Boolean = true,
        callback: RegistrationCallback? = null
    ) {
        require(port in MIN_PORT..MAX_PORT) { "Geçersiz port: $port" }
        val sanitizedName = serviceName.trim().ifEmpty { DEFAULT_SERVICE_NAME }

        unregisterBroadcaster()

        val manager = nsdManager
        if (manager == null) {
            callback?.onRegistrationFailed(NsdManager.FAILURE_INTERNAL_ERROR)
            return
        }

        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = sanitizedName
            this.serviceType = SERVICE_TYPE
            this.port = port
            setAttribute(ATTR_MODE, modeLabel)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                registeredServiceName = nsdServiceInfo.serviceName
                isRegistered.set(true)
                callback?.onRegistered(nsdServiceInfo.serviceName, port)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isRegistered.set(false)
                callback?.onRegistrationFailed(errorCode)
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                isRegistered.set(false)
                registeredServiceName = null
                callback?.onUnregistered()
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isRegistered.set(false)
            }
        }

        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            registrationListener = null
            callback?.onRegistrationFailed(NsdManager.FAILURE_INTERNAL_ERROR)
        }

        if (enableUdpFallbackResponder) {
            val reply = formatUdpAnnounce(sanitizedName, port, modeLabel).toByteArray(StandardCharsets.UTF_8)
            udpResponder.start(UDP_PROBE_PAYLOAD, reply)
        }
    }

    /**
     * Aktif mDNS yayıncı kaydını ve UDP keşif yanıtlayıcısını durdurur.
     */
    fun unregisterBroadcaster() {
        udpResponder.stop()
        val manager = nsdManager
        val listener = registrationListener
        registrationListener = null
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
        isRegistered.set(false)
        registeredServiceName = null
    }

    /**
     * Aynı modemdeki Owlwatch yayıncılarını `NsdManager` (`_owlwatch._tcp.`) ile tarar.
     * `enableUdpBroadcastFallback` etkinse modem mDNS engeline karşı UDP broadcast sorgusu da gönderir.
     */
    fun discoverBroadcasters(
        enableUdpBroadcastFallback: Boolean = true,
        broadcastId: String? = null,
        callback: DiscoveryCallback
    ) {
        require(broadcastId == null || LanBroadcastIdentity.isValidId(broadcastId))
        stopDiscovery()
        discoveredMap.clear()
        val generation = discoveryGeneration
        val currentCallback = object : DiscoveryCallback {
            override fun onDeviceFound(device: DiscoveredDevice) {
                if (discoveryGeneration != generation || (broadcastId != null && device.broadcastId != broadcastId)) return
                emitDiscoveredDevice(device, callback)
            }

            override fun onDeviceLost(serviceName: String) {
                if (discoveryGeneration == generation) callback.onDeviceLost(serviceName)
            }

            override fun onDiscoveryError(message: String) {
                if (discoveryGeneration == generation) callback.onDiscoveryError(message)
            }
        }

        val manager = nsdManager
        if (manager == null) {
            currentCallback.onDiscoveryError("NsdManager bu cihazda kullanılamıyor.")
        } else {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    if (discoveryGeneration == generation) isDiscovering.set(true)
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (discoveryGeneration != generation || !service.serviceType.contains(SERVICE_TYPE_BASE)) return
                    if (service.serviceName == registeredServiceName) return
                    if (broadcastId != null && LanBroadcastIdentity.idFromServiceName(service.serviceName) != broadcastId) return
                    resolveDiscoveredService(manager, service, generation, currentCallback)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    if (discoveryGeneration != generation) return
                    discoveredMap.entries.removeIf { it.value.name == service.serviceName }
                    currentCallback.onDeviceLost(service.serviceName)
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    if (discoveryGeneration == generation) isDiscovering.set(false)
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (discoveryGeneration == generation) isDiscovering.set(false)
                    currentCallback.onDiscoveryError("mDNS keşfi başlatılamadı (kod: $errorCode)")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (discoveryGeneration == generation) isDiscovering.set(false)
                }
            }

            discoveryListener = listener
            runCatching {
                manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure { err ->
                discoveryListener = null
                currentCallback.onDiscoveryError(err.message ?: "mDNS keşfi başlatılamadı.")
            }
        }

        if (enableUdpBroadcastFallback) startUdpBroadcastDiscovery(generation, currentCallback)
    }

    /**
     * Aktif mDNS ve UDP broadcast keşfini durdurur.
     */
    fun stopDiscovery() {
        val stoppedCallbacks = synchronized(udpDiscoveryLock) {
            discoveryGeneration++
            udpDiscoverySocket?.close()
            udpDiscoverySocket = null
            activeInfoCallbacks.values.toList().also { activeInfoCallbacks.clear() }
        }
        val manager = nsdManager
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (callback in stoppedCallbacks) {
                val infoCallback = callback as? NsdManager.ServiceInfoCallback ?: continue
                runCatching { manager.unregisterServiceInfoCallback(infoCallback) }
            }
        }

        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        isDiscovering.set(false)
    }

    /**
     * Anlık keşfedilmiş cihazların anlık görüntüsünü döndürür.
     */
    fun getDiscoveredDevices(): List<DiscoveredDevice> = discoveredMap.values.toList()

    /**
     * Kullanıcının manuel girdiği yerel `IP:Port` adresini doğrular ve TCP bağlantısı ile
     * yayıncının erişilebilirliğini arka planda kontrol eder.
     */
    fun verifyManualEndpoint(
        rawHostPort: String,
        timeoutMs: Int = DEFAULT_TCP_PROBE_TIMEOUT_MS,
        onResult: (Result<DiscoveredDevice>) -> Unit
    ) {
        val parsed = parseManualEndpoint(rawHostPort)
        val candidate = parsed.getOrElse { err ->
            onResult(Result.failure(err))
            return
        }

        ioExecutor.execute {
            val result = runCatching {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(candidate.hostAddress, candidate.port),
                        timeoutMs.coerceIn(500, 10_000)
                    )
                }
                candidate
            }
            onResult(result)
        }
    }

    /**
     * Tüm ağ keşif ve yayın kaynaklarını serbest bırakır.
     */
    fun release() {
        unregisterBroadcaster()
        stopDiscovery()
        ioExecutor.shutdownNow()
    }

    private fun resolveDiscoveredService(
        manager: NsdManager,
        service: NsdServiceInfo,
        generation: Long,
        callback: DiscoveryCallback
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val key = service.serviceName to service.network
            val infoCallback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeInfoCallbacks.remove(key, this)
                }

                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.hostAddresses
                        .firstOrNull { it is Inet4Address }
                        ?.hostAddress
                        ?.removePrefix("/")
                        ?: return
                    val port = serviceInfo.port
                    if (port !in MIN_PORT..MAX_PORT) return
                    val mode = serviceInfo.attributes[ATTR_MODE]
                        ?.toString(StandardCharsets.UTF_8)
                        ?.takeIf { it.isNotBlank() }
                        ?: DEFAULT_MODE_LABEL
                    callback.onDeviceFound(
                        DiscoveredDevice(
                            name = serviceInfo.serviceName,
                            hostAddress = host,
                            port = port,
                            modeLabel = mode,
                            network = serviceInfo.network ?: wifiDiscoveryNetwork()
                        )
                    )
                }

                override fun onServiceLost() {
                    callback.onDeviceLost(service.serviceName)
                }

                override fun onServiceInfoCallbackUnregistered() {
                    activeInfoCallbacks.remove(key, this)
                }
            }
            synchronized(udpDiscoveryLock) {
                if (discoveryGeneration != generation || activeInfoCallbacks.putIfAbsent(key, infoCallback) != null) return
                runCatching {
                    manager.registerServiceInfoCallback(service, ioExecutor, infoCallback)
                }.onFailure {
                    activeInfoCallbacks.remove(key, infoCallback)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            manager.resolveService(
                service,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val ipv4 = serviceInfo.host as? Inet4Address ?: return
                        val host = ipv4.hostAddress?.removePrefix("/") ?: return
                        val port = serviceInfo.port
                        if (port !in MIN_PORT..MAX_PORT) return
                        val mode = serviceInfo.attributes[ATTR_MODE]
                            ?.toString(StandardCharsets.UTF_8)
                            ?.takeIf { it.isNotBlank() }
                            ?: DEFAULT_MODE_LABEL
                        callback.onDeviceFound(
                            DiscoveredDevice(
                                name = serviceInfo.serviceName,
                                hostAddress = host,
                                port = port,
                                modeLabel = mode,
                                network = wifiDiscoveryNetwork()
                            )
                        )
                    }
                }
            )
        }
    }

    private fun startUdpBroadcastDiscovery(generation: Long, callback: DiscoveryCallback) {
        ioExecutor.execute {
            val probe = UDP_PROBE_PAYLOAD.toByteArray(StandardCharsets.UTF_8)
            val packetBuffer = ByteArray(512)
            while (discoveryGeneration == generation && !Thread.currentThread().isInterrupted) {
                val deadline = SystemClock.elapsedRealtime() + UDP_DISCOVERY_WINDOW_MS
                val wifi = wifiDiscoveryNetwork()
                val socket = synchronized(udpDiscoveryLock) {
                    if (discoveryGeneration != generation) return@execute
                    runCatching { DatagramSocket() }.getOrNull()?.also { udpDiscoverySocket = it }
                }
                if (socket != null) {
                    try {
                        socket.use {
                            socket.broadcast = true
                            socket.soTimeout = UDP_SOCKET_TIMEOUT_MS
                            wifi?.bindSocket(socket)
                            for (target in collectBroadcastAddresses(wifi)) {
                                runCatching {
                                    socket.send(DatagramPacket(probe, probe.size, target, DEFAULT_UDP_DISCOVERY_PORT))
                                }
                            }

                            while (discoveryGeneration == generation && SystemClock.elapsedRealtime() < deadline) {
                                val reply = DatagramPacket(packetBuffer, packetBuffer.size)
                                try {
                                    socket.receive(reply)
                                    val host = reply.address?.hostAddress ?: continue
                                    val payload = String(reply.data, reply.offset, reply.length, StandardCharsets.UTF_8)
                                    val found = parseUdpAnnounce(payload, host) ?: continue
                                    callback.onDeviceFound(found.copy(network = wifi))
                                } catch (_: SocketTimeoutException) {
                                    // Keep listening for other publishers during this probe window.
                                }
                            }
                        }
                    } catch (_: IOException) {
                        // The Wi-Fi network might have changed since this socket was opened.
                    } finally {
                        synchronized(udpDiscoveryLock) {
                            if (udpDiscoverySocket === socket) udpDiscoverySocket = null
                        }
                    }
                }

                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining > 0 && discoveryGeneration == generation) {
                    try {
                        Thread.sleep(remaining)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
            }
        }
    }

    private fun wifiDiscoveryNetwork(): Network? {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return null
        fun isWifi(network: Network) =
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        return manager.activeNetwork?.takeIf(::isWifi)
            ?: @Suppress("DEPRECATION") manager.allNetworks.firstOrNull(::isWifi)
    }

    private fun emitDiscoveredDevice(device: DiscoveredDevice, callback: DiscoveryCallback) {
        val key = "${device.hostAddress}:${device.port}"
        val previous = discoveredMap.put(key, device)
        if (previous != device) {
            callback.onDeviceFound(device)
        }
    }

    private fun collectBroadcastAddresses(network: Network?): List<InetAddress> {
        val addresses = linkedSetOf<InetAddress>()
        runCatching {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        }
        runCatching {
            val wifiInterface = network?.let {
                appContext.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(it)?.interfaceName
            }
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || (wifiInterface != null && nif.name != wifiInterface)) continue
                for (ifAddr in nif.interfaceAddresses) {
                    val broadcast = ifAddr.broadcast
                    if (broadcast is Inet4Address) {
                        addresses.add(broadcast)
                    }
                }
            }
        }
        return addresses.toList()
    }

    companion object {
        const val SERVICE_TYPE = "_owlwatch._tcp."
        private const val SERVICE_TYPE_BASE = "_owlwatch._tcp"
        const val DEFAULT_SERVICE_NAME = "Owlwatch-Kamera"
        const val DEFAULT_MODE_LABEL = "Kapalı Ağ FHD"
        const val DEFAULT_STREAM_PORT = 41890
        const val DEFAULT_UDP_DISCOVERY_PORT = 41891
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535

        private const val ATTR_MODE = "mode"
        private const val UDP_PROBE_PAYLOAD = "OWLWATCH_DISCOVER_V1"
        private const val UDP_ANNOUNCE_PREFIX = "OWLWATCH_HERE_V1|"
        private const val UDP_SOCKET_TIMEOUT_MS = 600
        private const val UDP_DISCOVERY_WINDOW_MS = 4_000L
        private const val DEFAULT_TCP_PROBE_TIMEOUT_MS = 2_000

        /**
         * Manuel `IP:Port` veya yalnızca `IP` girdisini ayrıştırıp yerel ağ kurallarına göre doğrular.
         */
        fun parseManualEndpoint(
            rawInput: String,
            defaultPort: Int = DEFAULT_STREAM_PORT,
            deviceName: String = "Manuel Cihaz"
        ): Result<DiscoveredDevice> {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("IP adresi boş olamaz."))
            }

            val parts = trimmed.split(":")
            if (parts.size > 2) {
                return Result.failure(IllegalArgumentException("Geçersiz IP:Port biçimi."))
            }

            val host = parts[0].trim()
            if (!isPrivateLanIpv4(host)) {
                return Result.failure(
                    IllegalArgumentException("Yalnızca yerel ağ (LAN) IPv4 adresleri desteklenir: $host")
                )
            }

            val port = if (parts.size == 2) {
                parts[1].trim().toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Port sayısal olmalıdır."))
            } else {
                defaultPort
            }

            if (port !in MIN_PORT..MAX_PORT) {
                return Result.failure(
                    IllegalArgumentException("Port $MIN_PORT–$MAX_PORT aralığında olmalıdır.")
                )
            }

            return Result.success(
                DiscoveredDevice(
                    name = deviceName,
                    hostAddress = host,
                    port = port,
                    modeLabel = DEFAULT_MODE_LABEL
                )
            )
        }

        /**
         * Verilen adresin RFC1918 özel ağ veya link-local IPv4 aralığında olup olmadığını denetler.
         */
        fun isPrivateLanIpv4(host: String): Boolean {
            val cleaned = host.trim().removePrefix("/")
            val segments = cleaned.split(".")
            if (segments.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val value = segments[i].toIntOrNull() ?: return false
                if (value !in 0..255) return false
                octets[i] = value
            }
            val a = octets[0]
            val b = octets[1]
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                a == 127
        }

        internal fun formatUdpAnnounce(name: String, port: Int, modeLabel: String): String {
            val safeName = name.replace("|", "_")
            val safeMode = modeLabel.replace("|", "_")
            return "$UDP_ANNOUNCE_PREFIX$safeName|$port|$safeMode"
        }

        internal fun parseUdpAnnounce(payload: String, hostAddress: String): DiscoveredDevice? {
            val trimmed = payload.trim()
            if (!trimmed.startsWith(UDP_ANNOUNCE_PREFIX)) return null
            val body = trimmed.removePrefix(UDP_ANNOUNCE_PREFIX)
            val fields = body.split("|")
            if (fields.size < 2) return null
            val name = fields[0].trim().ifEmpty { DEFAULT_SERVICE_NAME }
            val port = fields[1].trim().toIntOrNull() ?: return null
            if (port !in MIN_PORT..MAX_PORT) return null
            val mode = fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MODE_LABEL
            return DiscoveredDevice(
                name = name,
                hostAddress = hostAddress,
                port = port,
                modeLabel = mode
            )
        }
    }
}
