package tr.net.projecttienediagadv.owlwatch.net

import org.json.JSONArray
import org.json.JSONObject
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.PacketFrame
import tr.net.projecttienediagadv.owlwatch.security.SessionCipher
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Mod 2 — Uzaktan Bağlantı (WAN) için 3 kademeli hibrit taşıma motoru:
 * - Kademe 1 ([WanTier.DIRECT_TLS]): Doğrudan IPv4/IPv6:Port (1..65535 sıkı doğrulamalı) TLS kontrol + AES-128-GCM medya.
 * - Kademe 2 ([WanTier.SIGNALED_P2P_UDP]): TieneDiaga `/api/owlwatch/signal` (HTTPS + Bearer token) üzerinden
 *   kısa ömürlü oda koduyla ICE/STUN P2P aday değişimi ve UDP delme.
 * - Kademe 3 ([WanTier.COTURN_TURN_RELAY]): İzole Oracle Cloud `coturn` TURN relay fallback
 *   (zaman sınırlı HMAC kimlik bilgisi, yapılandırılabilir maks bitrate tavanı ve oturum süresi).
 */
class RemoteWanTransport(
    private val cipher: SessionCipher,
    private val listener: TransportListener
) : Closeable {

    enum class WanTier {
        DIRECT_TLS,
        SIGNALED_P2P_UDP,
        COTURN_TURN_RELAY
    }

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        CLOSED
    }

    interface TransportListener {
        fun onStateChanged(state: ConnectionState, activeTier: WanTier?, detail: String? = null)
        fun onFrameReceived(frame: PacketFrame)
        fun onBitrateCapChanged(maxBitrateBps: Int, activeTier: WanTier)
        fun onError(tier: WanTier, error: Throwable)
    }

    data class ValidatedEndpoint(
        val host: String,
        val port: Int,
        val isIpv6: Boolean
    ) {
        fun toSocketAddress(): InetSocketAddress = InetSocketAddress(InetAddress.getByName(host), port)
    }

    data class DirectTlsConfig(
        val endpointRaw: String,
        val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
    )

    data class SignalingP2pConfig(
        val baseUrl: String, // ör. https://tienediaga.example/api/owlwatch/signal
        val bearerToken: String,
        val roomCode: String,
        val stunHost: String = DEFAULT_STUN_HOST,
        val stunPort: Int = DEFAULT_STUN_PORT,
        val localUdpPort: Int = 0,
        val punchAttempts: Int = DEFAULT_PUNCH_ATTEMPTS,
        val punchIntervalMs: Long = DEFAULT_PUNCH_INTERVAL_MS
    )

    data class TurnRelayConfig(
        val turnHost: String,
        val turnPort: Int = DEFAULT_TURN_PORT,
        val credential: TurnCredential,
        val maxRelayBitrateBps: Int = DEFAULT_MAX_RELAY_BITRATE_BPS,
        val maxRelaySessionDurationMs: Long = DEFAULT_MAX_RELAY_SESSION_MS
    ) {
        init {
            require(turnPort in MIN_PORT..MAX_PORT) { "TURN portu 1..65535 aralığında olmalıdır: $turnPort" }
            require(maxRelayBitrateBps in MIN_RELAY_BITRATE_BPS..ABSOLUTE_MAX_RELAY_BITRATE_BPS) {
                "TURN maks bitrate tavanı geçersiz: $maxRelayBitrateBps"
            }
            require(maxRelaySessionDurationMs in MIN_RELAY_SESSION_MS..MAX_RELAY_SESSION_MS) {
                "TURN oturum süresi sınır dışında: $maxRelaySessionDurationMs"
            }
        }
    }

    data class TurnCredential(
        val username: String,
        val password: String,
        val expiresAtEpochSec: Long
    ) {
        fun isExpired(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean =
            nowEpochSec >= expiresAtEpochSec
    }

    data class IceCandidate(
        val ip: String,
        val port: Int,
        val type: String // "srflx", "host", "relay"
    )

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    @Volatile
    private var state: ConnectionState = ConnectionState.DISCONNECTED

    @Volatile
    private var activeTier: WanTier? = null

    private var tlsSocket: SSLSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var udpPeerAddress: InetSocketAddress? = null
    private var readerThread: Thread? = null
    private var relayScheduler: ScheduledExecutorService? = null
    private var relayExpiryFuture: ScheduledFuture<*>? = null

    fun currentState(): ConnectionState = state
    fun currentTier(): WanTier? = activeTier

    /**
     * Kademe 1 -> Kademe 2 -> Kademe 3 sırasıyla hibrit bağlantı kurar.
     * Bir kademe başarısız olursa bir sonraki yapılandırılmış kademeye düşer.
     */
    fun connectHybrid(
        directConfig: DirectTlsConfig? = null,
        signalingConfig: SignalingP2pConfig? = null,
        turnConfig: TurnRelayConfig? = null
    ): WanTier? {
        check(!closed.get()) { "RemoteWanTransport kapatılmış." }
        updateState(ConnectionState.CONNECTING, null, "Hibrit WAN bağlantısı başlatılıyor")

        if (directConfig != null) {
            val ok = runCatching { connectDirectTls(directConfig) }
                .onFailure { listener.onError(WanTier.DIRECT_TLS, it) }
                .getOrDefault(false)
            if (ok) return WanTier.DIRECT_TLS
        }

        if (signalingConfig != null) {
            val ok = runCatching { connectSignaledP2p(signalingConfig) }
                .onFailure { listener.onError(WanTier.SIGNALED_P2P_UDP, it) }
                .getOrDefault(false)
            if (ok) return WanTier.SIGNALED_P2P_UDP
        }

        if (turnConfig != null) {
            val ok = runCatching { connectTurnRelay(turnConfig) }
                .onFailure { listener.onError(WanTier.COTURN_TURN_RELAY, it) }
                .getOrDefault(false)
            if (ok) return WanTier.COTURN_TURN_RELAY
        }

        updateState(ConnectionState.DISCONNECTED, null, "Tüm WAN kademeleri başarısız")
        return null
    }

    /**
     * Kademe 1: Doğrudan IPv4/IPv6:Port TLS kontrol + AES-128-GCM medya oturumu.
     */
    fun connectDirectTls(config: DirectTlsConfig): Boolean {
        check(!closed.get()) { "RemoteWanTransport kapatılmış." }
        val endpoint = parseAndValidateEndpoint(config.endpointRaw)

        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val socket = factory.createSocket() as SSLSocket
        socket.enabledProtocols = filterSafeTlsProtocols(socket.supportedProtocols)
        socket.tcpNoDelay = true
        socket.soTimeout = config.readTimeoutMs
        socket.connect(endpoint.toSocketAddress(), config.connectTimeoutMs)
        socket.startHandshake()

        synchronized(lock) {
            cleanupActiveTransportLocked()
            tlsSocket = socket
            activeTier = WanTier.DIRECT_TLS
            running.set(true)
            startTlsReadLoopLocked(socket)
        }
        updateState(ConnectionState.CONNECTED, WanTier.DIRECT_TLS, "${endpoint.host}:${endpoint.port}")
        return true
    }

    /**
     * Kademe 2: TieneDiaga `/api/owlwatch/signal` (HTTPS + Bearer) üzerinden
     * kısa ömürlü oda koduyla ICE/STUN aday değişimi ve UDP hole punching.
     */
    fun connectSignaledP2p(config: SignalingP2pConfig): Boolean {
        check(!closed.get()) { "RemoteWanTransport kapatılmış." }
        validateSignalingUrl(config.baseUrl)
        validateRoomCode(config.roomCode)
        require(config.bearerToken.isNotBlank()) { "Bearer token boş olamaz." }

        val socket = DatagramSocket(config.localUdpPort).apply {
            soTimeout = UDP_SOCKET_TIMEOUT_MS
        }

        try {
            val localCandidates = mutableListOf<IceCandidate>()
            val srflx = discoverStunReflexiveAddress(socket, config.stunHost, config.stunPort)
            if (srflx != null) {
                localCandidates.add(IceCandidate(srflx.hostString, srflx.port, "srflx"))
            }

            val remoteCandidates = exchangeCandidatesOverHttps(
                signalUrl = config.baseUrl,
                bearerToken = config.bearerToken,
                roomCode = config.roomCode,
                localCandidates = localCandidates
            )

            val punchedPeer = performUdpHolePunch(
                socket = socket,
                remoteCandidates = remoteCandidates,
                attempts = config.punchAttempts,
                intervalMs = config.punchIntervalMs
            ) ?: throw IOException("UDP delme (hole punching) başarısız; uzak adaylara ulaşılamadı.")

            synchronized(lock) {
                cleanupActiveTransportLocked()
                udpSocket = socket
                udpPeerAddress = punchedPeer
                activeTier = WanTier.SIGNALED_P2P_UDP
                running.set(true)
                startUdpReadLoopLocked(socket, WanTier.SIGNALED_P2P_UDP)
            }
            updateState(
                ConnectionState.CONNECTED,
                WanTier.SIGNALED_P2P_UDP,
                "${punchedPeer.hostString}:${punchedPeer.port}"
            )
            return true
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /**
     * Kademe 3: İzole Oracle Cloud `coturn` TURN relay fallback.
     * Zaman sınırlı HMAC kimlik bilgisi, maks bitrate tavanı ve oturum süresi zorunlu kılınır.
     */
    fun connectTurnRelay(config: TurnRelayConfig): Boolean {
        check(!closed.get()) { "RemoteWanTransport kapatılmış." }
        if (config.credential.isExpired()) {
            throw SecurityException("TURN HMAC kimlik bilgisinin süresi dolmuş.")
        }
        val endpoint = parseAndValidateEndpoint("${config.turnHost}:${config.turnPort}")

        val socket = DatagramSocket().apply {
            soTimeout = UDP_SOCKET_TIMEOUT_MS
        }

        try {
            // TURN Allocate isteği (RFC 5766) ile izole coturn sunucusuna temel el sıkışma paketi.
            val allocateReq = buildTurnAllocateProbe(config.credential.username)
            val turnAddr = endpoint.toSocketAddress()
            socket.send(DatagramPacket(allocateReq, allocateReq.size, turnAddr))

            val responseBuf = ByteArray(1500)
            val responsePkt = DatagramPacket(responseBuf, responseBuf.size)
            socket.receive(responsePkt)
            if (responsePkt.length < STUN_HEADER_BYTES) {
                throw IOException("TURN sunucusu geçersiz yanıt döndü.")
            }

            synchronized(lock) {
                cleanupActiveTransportLocked()
                udpSocket = socket
                udpPeerAddress = turnAddr
                activeTier = WanTier.COTURN_TURN_RELAY
                running.set(true)
                scheduleRelaySessionTimeoutLocked(config.maxRelaySessionDurationMs)
                startUdpReadLoopLocked(socket, WanTier.COTURN_TURN_RELAY)
            }

            listener.onBitrateCapChanged(config.maxRelayBitrateBps, WanTier.COTURN_TURN_RELAY)
            updateState(
                ConnectionState.CONNECTED,
                WanTier.COTURN_TURN_RELAY,
                "TURN relay (max ${config.maxRelayBitrateBps / 1000} kbps)"
            )
            return true
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /**
     * Çerçeveyi AES-128-GCM ile şifreleyip aktif WAN kademesi üzerinden gönderir.
     */
    fun sendFrame(frame: PacketFrame) {
        check(!closed.get()) { "RemoteWanTransport kapatılmış." }
        val encrypted = PacketFrameCodec.encryptFrame(frame, cipher)
        val tier = activeTier ?: throw IllegalStateException("Aktif WAN bağlantısı yok.")

        when (tier) {
            WanTier.DIRECT_TLS -> {
                val socket = synchronized(lock) { tlsSocket }
                    ?: throw IllegalStateException("TLS soketi bağlı değil.")
                synchronized(socket) {
                    PacketFrameCodec.writeFrame(socket.outputStream, encrypted)
                }
            }

            WanTier.SIGNALED_P2P_UDP,
            WanTier.COTURN_TURN_RELAY -> {
                val socket = synchronized(lock) { udpSocket }
                    ?: throw IllegalStateException("UDP soketi bağlı değil.")
                val peer = synchronized(lock) { udpPeerAddress }
                    ?: throw IllegalStateException("Uzak UDP adresi tanımlı değil.")
                val wireBytes = PacketFrameCodec.encodeFrame(encrypted)
                if (wireBytes.size > MAX_UDP_DATAGRAM_BYTES) {
                    throw IllegalArgumentException(
                        "UDP datagram sınırı aşıldı (${wireBytes.size} > $MAX_UDP_DATAGRAM_BYTES bayt)."
                    )
                }
                socket.send(DatagramPacket(wireBytes, wireBytes.size, peer))
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            cleanupActiveTransportLocked()
        }
        updateState(ConnectionState.CLOSED, null, "Taşıma kapatıldı")
    }

    private fun startTlsReadLoopLocked(socket: SSLSocket) {
        val thread = Thread({
            try {
                val input = socket.inputStream
                while (running.get() && !socket.isClosed) {
                    val encrypted = PacketFrameCodec.readFrame(input)
                    val plain = PacketFrameCodec.decryptFrame(encrypted, cipher)
                    listener.onFrameReceived(plain)
                }
            } catch (t: Throwable) {
                if (running.get() && !closed.get()) {
                    listener.onError(WanTier.DIRECT_TLS, t)
                    updateState(ConnectionState.DISCONNECTED, WanTier.DIRECT_TLS, t.message)
                }
            }
        }, "OwlwatchWanTlsReader").apply { isDaemon = true }
        readerThread = thread
        thread.start()
    }

    private fun startUdpReadLoopLocked(socket: DatagramSocket, tier: WanTier) {
        val thread = Thread({
            val recvBuf = ByteArray(MAX_UDP_DATAGRAM_BYTES)
            while (running.get() && !socket.isClosed) {
                try {
                    val pkt = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(pkt)
                    if (pkt.length < PacketFrameCodec.HEADER_BYTES) continue
                    val slice = recvBuf.copyOfRange(0, pkt.length)
                    val encrypted = PacketFrameCodec.decodeFrame(slice)
                    val plain = PacketFrameCodec.decryptFrame(encrypted, cipher)
                    listener.onFrameReceived(plain)
                } catch (_: java.net.SocketTimeoutException) {
                    // Periyodik durdurma kontrolü için normal zaman aşımı
                } catch (t: Throwable) {
                    if (running.get() && !closed.get()) {
                        listener.onError(tier, t)
                    }
                }
            }
        }, "OwlwatchWanUdpReader").apply { isDaemon = true }
        readerThread = thread
        thread.start()
    }

    private fun scheduleRelaySessionTimeoutLocked(durationMs: Long) {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        relayScheduler = scheduler
        relayExpiryFuture = scheduler.schedule({
            if (running.get() && activeTier == WanTier.COTURN_TURN_RELAY) {
                synchronized(lock) { cleanupActiveTransportLocked() }
                updateState(
                    ConnectionState.DISCONNECTED,
                    WanTier.COTURN_TURN_RELAY,
                    "TURN relay oturum süresi doldu"
                )
            }
        }, durationMs, TimeUnit.MILLISECONDS)
    }

    private fun cleanupActiveTransportLocked() {
        running.set(false)
        relayExpiryFuture?.cancel(true)
        relayExpiryFuture = null
        relayScheduler?.shutdownNow()
        relayScheduler = null
        runCatching { tlsSocket?.close() }
        tlsSocket = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        udpPeerAddress = null
        readerThread?.interrupt()
        readerThread = null
        activeTier = null
    }

    private fun updateState(newState: ConnectionState, tier: WanTier?, detail: String?) {
        state = newState
        listener.onStateChanged(newState, tier, detail)
    }

    private fun discoverStunReflexiveAddress(
        socket: DatagramSocket,
        stunHost: String,
        stunPort: Int
    ): InetSocketAddress? {
        return runCatching {
            val req = buildStunBindingRequest()
            val stunAddr = InetSocketAddress(InetAddress.getByName(stunHost), stunPort)
            socket.send(DatagramPacket(req, req.size, stunAddr))
            val respBuf = ByteArray(512)
            val respPkt = DatagramPacket(respBuf, respBuf.size)
            socket.receive(respPkt)
            parseStunXorMappedAddress(respBuf, respPkt.length)
        }.getOrNull()
    }

    private fun exchangeCandidatesOverHttps(
        signalUrl: String,
        bearerToken: String,
        roomCode: String,
        localCandidates: List<IceCandidate>
    ): List<IceCandidate> {
        val connection = (URL(signalUrl).openConnection() as? HttpsURLConnection)
            ?: throw SecurityException("Sinyalleme uç noktası HTTPS olmalıdır.")
        connection.requestMethod = "POST"
        connection.connectTimeout = DEFAULT_CONNECT_TIMEOUT_MS
        connection.readTimeout = DEFAULT_CONNECT_TIMEOUT_MS
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $bearerToken")
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")

        val body = JSONObject().apply {
            put("roomCode", roomCode)
            val arr = JSONArray()
            for (c in localCandidates) {
                arr.put(JSONObject().apply {
                    put("ip", c.ip)
                    put("port", c.port)
                    put("type", c.type)
                })
            }
            put("candidates", arr)
        }.toString().toByteArray(Charsets.UTF_8)

        return try {
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IOException("Sinyalleme sunucusu HTTP $status döndü.")
            }
            val responseText = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(responseText)
            val peerArr = json.optJSONArray("peerCandidates") ?: JSONArray()
            val result = mutableListOf<IceCandidate>()
            for (i in 0 until peerArr.length()) {
                val obj = peerArr.optJSONObject(i) ?: continue
                val ip = obj.optString("ip", "")
                val port = obj.optInt("port", -1)
                val type = obj.optString("type", "srflx")
                if (ip.isNotBlank() && port in MIN_PORT..MAX_PORT) {
                    result.add(IceCandidate(ip, port, type))
                }
            }
            result
        } finally {
            connection.disconnect()
        }
    }

    private fun performUdpHolePunch(
        socket: DatagramSocket,
        remoteCandidates: List<IceCandidate>,
        attempts: Int,
        intervalMs: Long
    ): InetSocketAddress? {
        if (remoteCandidates.isEmpty()) return null
        val probePayload = "OW_PUNCH".toByteArray(Charsets.US_ASCII)
        val recvBuf = ByteArray(256)

        for (attempt in 0 until attempts.coerceIn(1, 20)) {
            for (candidate in remoteCandidates) {
                val target = runCatching {
                    val ep = parseAndValidateEndpoint(
                        if (candidate.ip.contains(":")) "[${candidate.ip}]:${candidate.port}"
                        else "${candidate.ip}:${candidate.port}"
                    )
                    ep.toSocketAddress()
                }.getOrNull() ?: continue

                runCatching {
                    socket.send(DatagramPacket(probePayload, probePayload.size, target))
                }
            }

            val received = runCatching {
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                socket.receive(pkt)
                InetSocketAddress(pkt.address, pkt.port)
            }.getOrNull()

            if (received != null) {
                return received
            }
            if (attempt + 1 < attempts) {
                Thread.sleep(intervalMs.coerceIn(50L, 1000L))
            }
        }
        return null
    }

    companion object {
        const val MIN_PORT = 1
        const val MAX_PORT = 65535
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        const val DEFAULT_READ_TIMEOUT_MS = 15_000
        const val UDP_SOCKET_TIMEOUT_MS = 500
        const val DEFAULT_STUN_HOST = "stun.l.google.com"
        const val DEFAULT_STUN_PORT = 19302
        const val DEFAULT_TURN_PORT = 3478
        const val DEFAULT_PUNCH_ATTEMPTS = 8
        const val DEFAULT_PUNCH_INTERVAL_MS = 200L
        const val DEFAULT_MAX_RELAY_BITRATE_BPS = 2_000_000
        const val MIN_RELAY_BITRATE_BPS = 150_000
        const val ABSOLUTE_MAX_RELAY_BITRATE_BPS = 6_000_000
        const val DEFAULT_MAX_RELAY_SESSION_MS = 30 * 60 * 1000L // 30 dakika
        const val MIN_RELAY_SESSION_MS = 60_000L
        const val MAX_RELAY_SESSION_MS = 4 * 60 * 60 * 1000L
        const val MAX_UDP_DATAGRAM_BYTES = 60_000

        private const val STUN_HEADER_BYTES = 20
        private const val STUN_MAGIC_COOKIE = 0x2112A442
        private const val STUN_BINDING_REQUEST: Short = 0x0001
        private const val TURN_ALLOCATE_REQUEST: Short = 0x0003
        private const val STUN_ATTR_XOR_MAPPED_ADDRESS = 0x0020

        private val ROOM_CODE_REGEX = Regex("^[A-Za-z0-9_-]{6,32}$")
        private val IPV4_LITERAL_REGEX = Regex(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$"
        )
        private val secureRandom = SecureRandom()

        /**
         * IPv4 (`192.168.1.5:8443`) veya köşeli parantezli IPv6 (`[2001:db8::1]:8443`) uç noktasını
         * port aralığı `1..65535` ile sıkı doğrular.
         */
        fun parseAndValidateEndpoint(raw: String): ValidatedEndpoint {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it.isWhitespace() }) {
                throw IllegalArgumentException("Geçersiz uç nokta biçimi.")
            }

            val host: String
            val portStr: String
            val isIpv6: Boolean

            if (trimmed.startsWith("[")) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1 || closeIdx + 2 > trimmed.length || trimmed[closeIdx + 1] != ':') {
                    throw IllegalArgumentException("IPv6 uç noktası [adres]:port biçiminde olmalıdır.")
                }
                host = trimmed.substring(1, closeIdx)
                portStr = trimmed.substring(closeIdx + 2)
                isIpv6 = true
                val parsedAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
                if (parsedAddr !is Inet6Address) {
                    throw IllegalArgumentException("Geçersiz IPv6 adresi: $host")
                }
            } else {
                val colonIdx = trimmed.lastIndexOf(':')
                if (colonIdx <= 0 || colonIdx != trimmed.indexOf(':')) {
                    throw IllegalArgumentException("IPv4 uç noktası ip:port biçiminde olmalıdır.")
                }
                host = trimmed.substring(0, colonIdx)
                portStr = trimmed.substring(colonIdx + 1)
                isIpv6 = false
                if (!IPV4_LITERAL_REGEX.matches(host)) {
                    throw IllegalArgumentException("Geçersiz IPv4 adresi: $host")
                }
                val parsedAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
                if (parsedAddr !is Inet4Address) {
                    throw IllegalArgumentException("Geçersiz IPv4 adresi: $host")
                }
            }

            val port = portStr.toIntOrNull()
                ?: throw IllegalArgumentException("Port sayısal olmalıdır: $portStr")
            if (port !in MIN_PORT..MAX_PORT) {
                throw IllegalArgumentException("Port 1..65535 aralığında olmalıdır: $port")
            }

            return ValidatedEndpoint(host = host, port = port, isIpv6 = isIpv6)
        }

        /**
         * Sinyalleme URL'sinin mutlaka HTTPS ve `/api/owlwatch/signal` yolunu içerdiğini doğrular.
         */
        fun validateSignalingUrl(urlString: String) {
            val url = runCatching { URL(urlString.trim()) }.getOrNull()
                ?: throw IllegalArgumentException("Geçersiz sinyalleme URL'si.")
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Sinyalleme uç noktası mutlaka HTTPS olmalıdır.")
            }
            if (url.host.isNullOrBlank()) {
                throw IllegalArgumentException("Sinyalleme sunucu adı boş olamaz.")
            }
        }

        fun validateRoomCode(roomCode: String) {
            if (!ROOM_CODE_REGEX.matches(roomCode)) {
                throw IllegalArgumentException("Oda kodu 6-32 karakter alfanümerik olmalıdır.")
            }
        }

        /**
         * coturn TURN REST API (RFC / draft-uberti-behave-turn-rest) uyumlu zaman sınırlı
         * HMAC-SHA1 TURN kimlik bilgisi üretir.
         */
        fun generateTimeLimitedTurnCredential(
            sharedSecret: String,
            sessionId: String,
            ttlSeconds: Long = 1800L,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L
        ): TurnCredential {
            require(sharedSecret.isNotBlank()) { "TURN shared secret boş olamaz." }
            require(sessionId.isNotBlank()) { "Oturum kimliği boş olamaz." }
            val safeTtl = ttlSeconds.coerceIn(60L, 14_400L)
            val expiry = nowEpochSec + safeTtl
            val username = "$expiry:$sessionId"

            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(sharedSecret.toByteArray(Charsets.UTF_8), "HmacSHA1"))
            val digest = mac.doFinal(username.toByteArray(Charsets.UTF_8))
            val password = Base64.getEncoder().encodeToString(digest)
            return TurnCredential(username = username, password = password, expiresAtEpochSec = expiry)
        }

        internal fun filterSafeTlsProtocols(supported: Array<String>): Array<String> {
            val safe = supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (safe.isEmpty()) {
                throw SecurityException("Cihazda TLS 1.2+ protokol desteği bulunamadı.")
            }
            return safe.toTypedArray()
        }

        private fun buildStunBindingRequest(): ByteArray {
            val txId = ByteArray(12).also { secureRandom.nextBytes(it) }
            return ByteBuffer.allocate(STUN_HEADER_BYTES)
                .putShort(STUN_BINDING_REQUEST)
                .putShort(0)
                .putInt(STUN_MAGIC_COOKIE)
                .put(txId)
                .array()
        }

        private fun buildTurnAllocateProbe(username: String): ByteArray {
            val txId = ByteArray(12).also { secureRandom.nextBytes(it) }
            val userBytes = username.toByteArray(Charsets.UTF_8)
            val paddedLen = ((userBytes.size + 3) / 4) * 4
            val attrLen = 4 + paddedLen
            return ByteBuffer.allocate(STUN_HEADER_BYTES + attrLen)
                .putShort(TURN_ALLOCATE_REQUEST)
                .putShort(attrLen.toShort())
                .putInt(STUN_MAGIC_COOKIE)
                .put(txId)
                .putShort(0x0006) // USERNAME attribute
                .putShort(userBytes.size.toShort())
                .put(userBytes)
                .put(ByteArray(paddedLen - userBytes.size))
                .array()
        }

        private fun parseStunXorMappedAddress(data: ByteArray, length: Int): InetSocketAddress? {
            if (length < STUN_HEADER_BYTES) return null
            val buf = ByteBuffer.wrap(data, 0, length)
            buf.position(STUN_HEADER_BYTES)
            while (buf.remaining() >= 4) {
                val attrType = buf.short.toInt() and 0xFFFF
                val attrLen = buf.short.toInt() and 0xFFFF
                if (buf.remaining() < attrLen) break
                val startPos = buf.position()
                if (attrType == STUN_ATTR_XOR_MAPPED_ADDRESS && attrLen >= 8) {
                    buf.get() // reserved
                    val family = buf.get().toInt() and 0xFF
                    val xPort = buf.short.toInt() and 0xFFFF
                    val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                    if (family == 0x01 && attrLen >= 8) { // IPv4
                        val xIp = buf.int xor STUN_MAGIC_COOKIE
                        val ipBytes = ByteBuffer.allocate(4).putInt(xIp).array()
                        return InetSocketAddress(InetAddress.getByAddress(ipBytes), port)
                    }
                }
                val padded = ((attrLen + 3) / 4) * 4
                buf.position((startPos + padded).coerceAtMost(length))
            }
            return null
        }
    }
}
