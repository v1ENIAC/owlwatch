package tr.net.projecttienediagadv.owlwatch.net

import java.io.IOException
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.net.ssl.HttpsURLConnection

/**
 * CGNAT uyumlu TieneDiaga OwlWatch bulut eşleştirme ve canlı kare/komut istemcisi.
 *
 * - Yalnızca HTTPS ve izinli TieneDiaga alan adlarına (`projecttienediagadv.net.tr`,
 *   `oracle-staging.projecttienediagadv.net.tr`) bağlanır.
 * - HTTP/1.1 Keep-Alive bağlantı havuzu kullanarak kare başına TCP+TLS el sıkışmasını ortadan kaldırır.
 * - `POST /api/owlwatch/pair/claim` ile 6 haneli tek kullanımlık kodu tüketip cihaz Bearer jetonu alır.
 * - `POST /api/owlwatch/stream/frame` ile JPEG kare + telemetri + `X-Owl-Client-Seq` başlıklarını
 *   gönderir ve piggyback dönen uzaktan komutları ([RemoteCommand]) ayrıştırır.
 */
class CloudPairAndStreamClient(
    private val baseOrigin: String = DEFAULT_BASE_ORIGIN,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {

    init {
        requireAllowedHttpsUrl(baseOrigin)
    }

    data class PairClaimResult(
        val deviceId: String,
        val deviceName: String,
        val token: String
    )

    sealed class RemoteCommand {
        data class FlashCommand(val enabled: Boolean) : RemoteCommand()
        data object DisconnectCommand : RemoteCommand()
        data class QualityCommand(val preset: String) : RemoteCommand()
    }

    data class FramePushResult(
        val seq: Long,
        val commands: List<RemoteCommand>,
        val rttMs: Long
    )

    /**
     * 6 haneli tek kullanımlık Pair Kodunu tüketerek cihaz kimliği ve Bearer jetonu alır.
     */
    fun claimPairCode(code: String, deviceName: String): PairClaimResult {
        val cleanCode = validatePairCode(code)
        val safeName = sanitizeDeviceName(deviceName)
        val endpoint = "${baseOrigin.trimEnd('/')}/api/owlwatch/pair/claim"
        requireAllowedHttpsUrl(endpoint)

        val payload = "{\"code\":\"$cleanCode\",\"deviceName\":\"${escapeJsonString(safeName)}\"}"
            .toByteArray(StandardCharsets.UTF_8)

        val conn = openSecurePost(endpoint, "application/json; charset=utf-8")
        return try {
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bodyText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw IOException("Eşleştirme başarısız (HTTP $status): ${extractErrorCode(bodyText)}")
            }
            parsePairClaimResponse(bodyText)
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    /**
     * Yakalanan JPEG kareyi Keep-Alive bağlantısı üzerinden telemetri ve `X-Owl-Client-Seq`
     * başlıklarıyla sunucuya gönderir; piggyback komutları döner.
     */
    fun pushFrame(
        token: String,
        jpegBytes: ByteArray,
        battery: Int,
        isCharging: Boolean,
        tempC: Float?,
        flashOn: Boolean,
        mode: String = "remote",
        clientSeq: Long = 0L
    ): FramePushResult {
        require(token.isNotBlank()) { "Cihaz Bearer jetonu boş olamaz." }
        require(jpegBytes.size in 4..MAX_FRAME_BYTES) {
            "JPEG kare boyutu geçersiz (${jpegBytes.size} bayt)."
        }
        val endpoint = "${baseOrigin.trimEnd('/')}/api/owlwatch/stream/frame"
        requireAllowedHttpsUrl(endpoint)

        val startedNs = System.nanoTime()
        val conn = openSecurePost(endpoint, "image/jpeg")
        for ((headerName, headerValue) in buildAuthHeaders(token)) {
            conn.setRequestProperty(headerName, headerValue)
        }
        if (clientSeq > 0L) {
            conn.setRequestProperty(HEADER_CLIENT_SEQ, clientSeq.toString())
        }
        conn.setRequestProperty("X-Owl-Battery", battery.coerceIn(-1, 100).toString())
        conn.setRequestProperty("X-Owl-Charging", if (isCharging) "1" else "0")
        if (tempC != null && tempC.isFinite()) {
            conn.setRequestProperty("X-Owl-Temp", String.format(java.util.Locale.US, "%.1f", tempC))
        }
        conn.setRequestProperty("X-Owl-Flash", if (flashOn) "1" else "0")
        conn.setRequestProperty("X-Owl-Mode", mode.lowercase().take(16))

        return try {
            conn.setFixedLengthStreamingMode(jpegBytes.size)
            conn.outputStream.use { it.write(jpegBytes) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bodyText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status == 401 || status == 403) {
                throw SecurityException("Cihaz jetonu geçersiz veya iptal edildi (HTTP $status: ${extractErrorCode(bodyText)}).")
            }
            if (status !in 200..299) {
                throw IOException("Kare gönderimi başarısız (HTTP $status)")
            }
            val rttMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            parseFramePushResponse(bodyText, rttMs)
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    private fun openSecurePost(urlString: String, contentType: String): HttpsURLConnection {
        requireAllowedHttpsUrl(urlString)
        val conn = (URL(urlString).openConnection() as? HttpsURLConnection)
            ?: throw SecurityException("Yalnızca HTTPS bağlantıları desteklenir.")
        conn.requestMethod = "POST"
        conn.instanceFollowRedirects = false
        conn.doOutput = true
        conn.useCaches = false
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Connection", "keep-alive")
        conn.setRequestProperty("Content-Type", contentType)
        conn.setRequestProperty("Accept", "application/json")
        return conn
    }

    companion object {
        const val DEFAULT_BASE_ORIGIN = "https://projecttienediagadv.net.tr"
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        const val DEFAULT_READ_TIMEOUT_MS = 10_000
        const val MAX_FRAME_BYTES = 512 * 1024
        const val HEADER_OWL_TOKEN = "X-Owl-Token"
        const val HEADER_AUTHORIZATION = "Authorization"
        const val HEADER_CLIENT_SEQ = "X-Owl-Client-Seq"

        val ALLOWED_HOSTS: Set<String> = setOf(
            "projecttienediagadv.net.tr",
            "oracle-staging.projecttienediagadv.net.tr"
        )

        private val PAIR_CODE_REGEX = Regex("^\\d{6}$")
        private val VALID_PRESETS = setOf("sd", "hd", "fhd")

        fun requireAllowedHttpsUrl(rawUrl: String): URI {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) throw SecurityException("Sunucu URL boş olamaz.")
            val uri = try {
                URI(trimmed)
            } catch (err: Exception) {
                throw SecurityException("Geçersiz URL biçimi.", err)
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                throw SecurityException("Yalnızca HTTPS protokolü izinli: ${uri.scheme}")
            }
            val host = uri.host?.lowercase()
            if (host.isNullOrBlank() || host !in ALLOWED_HOSTS) {
                throw SecurityException("İzinli olmayan OwlWatch sunucusu reddedildi: $host")
            }
            return uri
        }

        fun buildAuthHeaders(token: String): Map<String, String> {
            val clean = token.trim()
            require(clean.isNotEmpty()) { "Cihaz Bearer jetonu boş olamaz." }
            return linkedMapOf(
                HEADER_OWL_TOKEN to clean,
                HEADER_AUTHORIZATION to "Bearer $clean"
            )
        }

        fun validatePairCode(rawCode: String): String {
            val compact = rawCode.replace(Regex("\\s+"), "")
            if (!PAIR_CODE_REGEX.matches(compact)) {
                throw IllegalArgumentException("Eşleştirme kodu 6 haneli rakam olmalıdır.")
            }
            return compact
        }

        fun sanitizeDeviceName(raw: String): String {
            val cleaned = raw.filter { it >= ' ' && it != '\u007F' }.trim().take(64)
            return cleaned.ifEmpty { "Android Cihaz" }
        }

        fun parsePairClaimResponse(jsonText: String): PairClaimResult {
            val root = MinimalJsonParser(jsonText).parseObject()
            val deviceId = (root["deviceId"] as? String)?.trim().orEmpty()
            val deviceName = (root["deviceName"] as? String)?.trim().orEmpty()
            val token = (root["token"] as? String)?.trim().orEmpty()
            if (deviceId.isEmpty() || token.isEmpty()) {
                throw IllegalArgumentException("Eşleştirme yanıtı eksik alan içeriyor.")
            }
            return PairClaimResult(
                deviceId = deviceId,
                deviceName = deviceName.ifEmpty { "Android Cihaz" },
                token = token
            )
        }

        fun parseFramePushResponse(jsonText: String, rttMs: Long = 0L): FramePushResult {
            val root = MinimalJsonParser(jsonText).parseObject()
            val seq = (root["seq"] as? Number)?.toLong() ?: 0L
            val rawCommands = root["commands"] as? List<*> ?: emptyList<Any?>()
            val commands = mutableListOf<RemoteCommand>()
            for (item in rawCommands) {
                @Suppress("UNCHECKED_CAST")
                val obj = item as? Map<String, Any?> ?: continue
                when ((obj["type"] as? String)?.lowercase()) {
                    "flash" -> {
                        val enabled = obj["enabled"] as? Boolean
                        if (enabled != null) commands.add(RemoteCommand.FlashCommand(enabled))
                    }
                    "disconnect" -> commands.add(RemoteCommand.DisconnectCommand)
                    "quality" -> {
                        val preset = (obj["preset"] as? String)?.lowercase()?.trim()
                        if (preset != null && preset in VALID_PRESETS) {
                            commands.add(RemoteCommand.QualityCommand(preset))
                        }
                    }
                }
            }
            return FramePushResult(seq = seq, commands = commands, rttMs = rttMs)
        }

        private fun extractErrorCode(bodyText: String): String = runCatching {
            val obj = MinimalJsonParser(bodyText).parseObject()
            (obj["error"] as? String)?.take(64) ?: "unknown_error"
        }.getOrDefault("unknown_error")

        private fun escapeJsonString(s: String): String = buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }

    /**
     * Saf JVM birim testlerinde `org.json` bağımlılığı olmadan çalışan, maxDepth=16 JSON ayrıştırıcı.
     */
    private class MinimalJsonParser(private val src: String, private val maxDepth: Int = 16) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWs()
            val obj = readObject(1)
            skipWs()
            if (pos != src.length) throw IllegalArgumentException("JSON sonunda beklenmeyen karakter.")
            return obj
        }

        private fun readValue(depth: Int): Any? {
            skipWs()
            if (pos >= src.length) throw IllegalArgumentException("Beklenmeyen JSON sonu.")
            return when (src[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't', 'f' -> readBool()
                'n' -> readNull()
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Geçersiz JSON karakteri: ${src[pos]}")
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            if (depth > maxDepth) throw IllegalArgumentException("JSON derinlik sınırı aşıldı.")
            expect('{')
            skipWs()
            val map = linkedMapOf<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val k = readString()
                skipWs()
                expect(':')
                map[k] = readValue(depth)
                skipWs()
                when {
                    peek(',') -> pos++
                    peek('}') -> { pos++; return map }
                    else -> throw IllegalArgumentException("JSON nesnesinde ',' veya '}' bekleniyordu.")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            if (depth > maxDepth) throw IllegalArgumentException("JSON derinlik sınırı aşıldı.")
            expect('[')
            skipWs()
            val list = mutableListOf<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth))
                skipWs()
                when {
                    peek(',') -> pos++
                    peek(']') -> { pos++; return list }
                    else -> throw IllegalArgumentException("JSON dizisinde ',' veya ']' bekleniyordu.")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Eksik kaçış dizisi.")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Geçersiz unicode.")
                                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bilinmeyen kaçış: \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Kapatılmamış JSON metni.")
        }

        private fun readNumber(): Number {
            val start = pos
            if (peek('-')) pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun readBool(): Boolean = when {
            src.startsWith("true", pos) -> { pos += 4; true }
            src.startsWith("false", pos) -> { pos += 5; false }
            else -> throw IllegalArgumentException("Geçersiz boolean.")
        }

        private fun readNull(): Any? {
            if (!src.startsWith("null", pos)) throw IllegalArgumentException("Geçersiz null.")
            pos += 4
            return null
        }

        private fun skipWs() { while (pos < src.length && src[pos].isWhitespace()) pos++ }
        private fun peek(c: Char): Boolean = pos < src.length && src[pos] == c
        private fun expect(c: Char) {
            if (pos >= src.length || src[pos] != c) throw IllegalArgumentException("'$c' bekleniyordu.")
            pos++
        }
    }
}
