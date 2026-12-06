package tr.net.projecttienediagadv.owlwatch.security

import tr.net.projecttienediagadv.owlwatch.media.QualityPreset
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Owlwatch medya, ses, kontrol ve telemetri paketleri için ikili çerçeveleme kodeki.
 *
 * Sabit 16 baytlık big-endian başlık düzeni:
 * - `[0..1]`  2B : `magic` (`0x4F57` = "OW")
 * - `[2]`     1B : `(version << 4) | frameType` (`version = 1`, `frameType = 1..4`)
 * - `[3]`     1B : `flags` bitmask (`KEYFRAME`, `ENCRYPTED`, `PRIORITY`, `CODEC_CONFIG`)
 * - `[4..6]`  3B : `seq` (24-bit unsigned sıra numarası, `0..0xFFFFFF`)
 * - `[7..12]` 6B : `timestampUs` (48-bit unsigned mikrosaniye zaman damgası)
 * - `[13..15]`3B : `payloadLength` (24-bit unsigned yük uzunluğu; katı DoS/OOM doğrulamalı)
 */
object PacketFrameCodec {

    const val HEADER_BYTES = 16
    const val MAGIC: Short = 0x4F57 // 'O' 'W'
    const val PROTOCOL_VERSION: Int = 1

    const val MAX_SEQ = 0x00FFFFFF
    const val MAX_TIMESTAMP_US = 0x0000FFFFFFFFFFFFL

    // Katı DoS / OOM koruma üst sınırları (bellek ayrılmadan önce doğrulanır)
    const val MAX_VIDEO_PAYLOAD_BYTES = 2 * 1024 * 1024 // 2 MiB
    const val MAX_AUDIO_PAYLOAD_BYTES = 64 * 1024 // 64 KiB
    const val MAX_CONTROL_PAYLOAD_BYTES = 16 * 1024 // 16 KiB
    const val MAX_TELEMETRY_PAYLOAD_BYTES = 4 * 1024 // 4 KiB
    const val MAX_PAYLOAD_BYTES = MAX_VIDEO_PAYLOAD_BYTES

    // Flags bitmask
    const val FLAG_NONE: Int = 0x00
    const val FLAG_KEYFRAME: Int = 0x01
    const val FLAG_ENCRYPTED: Int = 0x02
    const val FLAG_PRIORITY: Int = 0x04
    const val FLAG_CODEC_CONFIG: Int = 0x08

    enum class FrameType(val code: Int, val defaultMaxPayloadBytes: Int) {
        VIDEO(1, MAX_VIDEO_PAYLOAD_BYTES),
        AUDIO(2, MAX_AUDIO_PAYLOAD_BYTES),
        CONTROL(3, MAX_CONTROL_PAYLOAD_BYTES),
        TELEMETRY(4, MAX_TELEMETRY_PAYLOAD_BYTES);

        companion object {
            fun fromCode(code: Int): FrameType =
                entries.firstOrNull { it.code == code }
                    ?: throw IllegalArgumentException("Bilinmeyen çerçeve tipi kodu: $code")
        }
    }

    data class FrameHeader(
        val version: Int = PROTOCOL_VERSION,
        val frameType: FrameType,
        val flags: Int = FLAG_NONE,
        val seq: Int,
        val timestampUs: Long,
        val payloadLength: Int
    ) {
        val isKeyframe: Boolean get() = (flags and FLAG_KEYFRAME) != 0
        val isEncrypted: Boolean get() = (flags and FLAG_ENCRYPTED) != 0
        val isPriority: Boolean get() = (flags and FLAG_PRIORITY) != 0
        val isCodecConfig: Boolean get() = (flags and FLAG_CODEC_CONFIG) != 0
    }

    data class PacketFrame(
        val header: FrameHeader,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PacketFrame) return false
            return header == other.header && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = header.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    /**
     * Sabit 16 baytlık başlığı ikili diziye serileştirir.
     */
    fun encodeHeader(header: FrameHeader, maxPayloadBytes: Int = header.frameType.defaultMaxPayloadBytes): ByteArray {
        validateHeader(header, maxPayloadBytes)
        val out = ByteArray(HEADER_BYTES)
        out[0] = ((MAGIC.toInt() ushr 8) and 0xFF).toByte()
        out[1] = (MAGIC.toInt() and 0xFF).toByte()
        out[2] = (((header.version and 0x0F) shl 4) or (header.frameType.code and 0x0F)).toByte()
        out[3] = (header.flags and 0xFF).toByte()

        // 24-bit seq
        out[4] = ((header.seq ushr 16) and 0xFF).toByte()
        out[5] = ((header.seq ushr 8) and 0xFF).toByte()
        out[6] = (header.seq and 0xFF).toByte()

        // 48-bit timestampUs
        val ts = header.timestampUs
        out[7] = ((ts ushr 40) and 0xFF).toByte()
        out[8] = ((ts ushr 32) and 0xFF).toByte()
        out[9] = ((ts ushr 24) and 0xFF).toByte()
        out[10] = ((ts ushr 16) and 0xFF).toByte()
        out[11] = ((ts ushr 8) and 0xFF).toByte()
        out[12] = (ts and 0xFF).toByte()

        // 24-bit payloadLength
        val len = header.payloadLength
        out[13] = ((len ushr 16) and 0xFF).toByte()
        out[14] = ((len ushr 8) and 0xFF).toByte()
        out[15] = (len and 0xFF).toByte()
        return out
    }

    /**
     * 16 baytlık başlığı ayrıştırır ve magic, sürüm, çerçeve tipi ile maks yük boyutunu sıkı doğrular.
     */
    fun decodeHeader(
        headerBytes: ByteArray,
        offset: Int = 0,
        maxPayloadBytes: Int = MAX_PAYLOAD_BYTES
    ): FrameHeader {
        if (headerBytes.size - offset < HEADER_BYTES) {
            throw IllegalArgumentException("Başlık 16 bayttan kısa: ${headerBytes.size - offset}")
        }

        val magic = (((headerBytes[offset].toInt() and 0xFF) shl 8) or
            (headerBytes[offset + 1].toInt() and 0xFF)).toShort()
        if (magic != MAGIC) {
            throw SecurityException("Geçersiz çerçeve magic değeri: 0x${magic.toInt().and(0xFFFF).toString(16)}")
        }

        val verAndType = headerBytes[offset + 2].toInt() and 0xFF
        val version = (verAndType ushr 4) and 0x0F
        if (version != PROTOCOL_VERSION) {
            throw IllegalArgumentException("Desteklenmeyen protokol sürümü: $version")
        }
        val frameType = FrameType.fromCode(verAndType and 0x0F)
        val flags = headerBytes[offset + 3].toInt() and 0xFF

        val seq = ((headerBytes[offset + 4].toInt() and 0xFF) shl 16) or
            ((headerBytes[offset + 5].toInt() and 0xFF) shl 8) or
            (headerBytes[offset + 6].toInt() and 0xFF)

        val timestampUs = ((headerBytes[offset + 7].toLong() and 0xFFL) shl 40) or
            ((headerBytes[offset + 8].toLong() and 0xFFL) shl 32) or
            ((headerBytes[offset + 9].toLong() and 0xFFL) shl 24) or
            ((headerBytes[offset + 10].toLong() and 0xFFL) shl 16) or
            ((headerBytes[offset + 11].toLong() and 0xFFL) shl 8) or
            (headerBytes[offset + 12].toLong() and 0xFFL)

        val payloadLength = ((headerBytes[offset + 13].toInt() and 0xFF) shl 16) or
            ((headerBytes[offset + 14].toInt() and 0xFF) shl 8) or
            (headerBytes[offset + 15].toInt() and 0xFF)

        val effectiveMax = minOf(maxPayloadBytes, frameType.defaultMaxPayloadBytes)
        val header = FrameHeader(
            version = version,
            frameType = frameType,
            flags = flags,
            seq = seq,
            timestampUs = timestampUs,
            payloadLength = payloadLength
        )
        validateHeader(header, effectiveMax)
        return header
    }

    /**
     * Tam çerçeveyi (`16B başlık + yük`) tek bir [ByteArray] olarak kodlar.
     */
    fun encodeFrame(frame: PacketFrame, maxPayloadBytes: Int = frame.header.frameType.defaultMaxPayloadBytes): ByteArray {
        require(frame.header.payloadLength == frame.payload.size) {
            "Başlık yük uzunluğu (${frame.header.payloadLength}) gerçek yükle (${frame.payload.size}) uyuşmuyor."
        }
        val headerBytes = encodeHeader(frame.header, maxPayloadBytes)
        val result = ByteArray(HEADER_BYTES + frame.payload.size)
        System.arraycopy(headerBytes, 0, result, 0, HEADER_BYTES)
        System.arraycopy(frame.payload, 0, result, HEADER_BYTES, frame.payload.size)
        return result
    }

    /**
     * Tam çerçeveyi tek bir [ByteArray] içinden çözer.
     */
    fun decodeFrame(bytes: ByteArray, maxPayloadBytes: Int = MAX_PAYLOAD_BYTES): PacketFrame {
        val header = decodeHeader(bytes, offset = 0, maxPayloadBytes = maxPayloadBytes)
        val expectedTotal = HEADER_BYTES + header.payloadLength
        if (bytes.size != expectedTotal) {
            throw IllegalArgumentException(
                "Çerçeve toplam boyutu uyuşmuyor: beklenen=$expectedTotal, gelen=${bytes.size}"
            )
        }
        val payload = bytes.copyOfRange(HEADER_BYTES, expectedTotal)
        return PacketFrame(header, payload)
    }

    /**
     * Akıştan (`InputStream`) bir çerçeve okur. Yük için bellek ayırmadan önce başlığı ve
     * maks yük sınırını doğrular (DoS/OOM koruması).
     */
    fun readFrame(input: InputStream, maxPayloadBytes: Int = MAX_PAYLOAD_BYTES): PacketFrame {
        val headerBytes = ByteArray(HEADER_BYTES)
        readFully(input, headerBytes)
        val header = decodeHeader(headerBytes, offset = 0, maxPayloadBytes = maxPayloadBytes)
        val payload = ByteArray(header.payloadLength)
        if (header.payloadLength > 0) {
            readFully(input, payload)
        }
        return PacketFrame(header, payload)
    }

    /**
     * Çerçeveyi akışa (`OutputStream`) yazar.
     */
    fun writeFrame(
        output: OutputStream,
        frame: PacketFrame,
        maxPayloadBytes: Int = frame.header.frameType.defaultMaxPayloadBytes
    ) {
        require(frame.header.payloadLength == frame.payload.size) {
            "Başlık yük uzunluğu gerçek yükle uyuşmuyor."
        }
        val headerBytes = encodeHeader(frame.header, maxPayloadBytes)
        output.write(headerBytes)
        if (frame.payload.isNotEmpty()) {
            output.write(frame.payload)
        }
        output.flush()
    }

    /**
     * Çerçeve yükünü [SessionCipher] ile şifreler ve 16 baytlık başlığı AAD olarak bağlar.
     */
    fun encryptFrame(frame: PacketFrame, cipher: SessionCipher): PacketFrame {
        val encryptedFlags = frame.header.flags or FLAG_ENCRYPTED
        val encryptedLen = frame.payload.size + SessionCrypto.NONCE_COUNTER_BYTES + SessionCrypto.GCM_TAG_BYTES
        val newHeader = frame.header.copy(flags = encryptedFlags, payloadLength = encryptedLen)
        val aad = encodeHeader(newHeader, MAX_PAYLOAD_BYTES)
        val ciphertext = cipher.encrypt(frame.payload, associatedData = aad)
        return PacketFrame(newHeader, ciphertext)
    }

    /**
     * Şifreli çerçeveyi [SessionCipher] ile doğrular ve düz metin yüklü çerçeveye çözer.
     */
    fun decryptFrame(frame: PacketFrame, cipher: SessionCipher): PacketFrame {
        if (!frame.header.isEncrypted) {
            throw SecurityException("Şifresiz çerçeve reddedildi.")
        }
        val aad = encodeHeader(frame.header, MAX_PAYLOAD_BYTES)
        val plaintext = cipher.decrypt(frame.payload, associatedData = aad)
        val plainHeader = frame.header.copy(
            flags = frame.header.flags and FLAG_ENCRYPTED.inv(),
            payloadLength = plaintext.size
        )
        return PacketFrame(plainHeader, plaintext)
    }

    private fun validateHeader(header: FrameHeader, maxPayloadBytes: Int) {
        if (header.version != PROTOCOL_VERSION) {
            throw IllegalArgumentException("Geçersiz sürüm: ${header.version}")
        }
        if (header.seq !in 0..MAX_SEQ) {
            throw IllegalArgumentException("Sıra numarası aralık dışında: ${header.seq}")
        }
        if (header.timestampUs !in 0L..MAX_TIMESTAMP_US) {
            throw IllegalArgumentException("Zaman damgası aralık dışında: ${header.timestampUs}")
        }
        val limit = minOf(maxPayloadBytes, MAX_PAYLOAD_BYTES)
        if (header.payloadLength < 0 || header.payloadLength > limit) {
            throw SecurityException(
                "Çerçeve yük boyutu güvenlik sınırını aşıyor: ${header.payloadLength} > $limit"
            )
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) {
                throw EOFException("Akış beklenmedik şekilde sonlandı ($offset/${buffer.size} bayt okundu).")
            }
            offset += read
        }
    }
}

/**
 * Yayıncı ve izleyici arasında şifreli kontrol/telemetri kanalından aktarılan komutlar.
 */
sealed class ControlCommand {
    data class SetTorch(val enabled: Boolean) : ControlCommand()
    data class SetAudioListen(val enabled: Boolean) : ControlCommand()
    data class SetAudioTalk(val enabled: Boolean) : ControlCommand()
    data object RequestIdr : ControlCommand()
    data class SwitchQuality(val preset: QualityPreset) : ControlCommand()
    data object Disconnect : ControlCommand()
    data class BatteryTelemetryPayload(
        val percent: Int,
        val isCharging: Boolean,
        val tempC: Float?,
        val thermalLevel: ThermalLevel
    ) : ControlCommand()

    companion object {
        private const val OP_SET_TORCH: Byte = 0x01
        private const val OP_SET_AUDIO_LISTEN: Byte = 0x02
        private const val OP_SET_AUDIO_TALK: Byte = 0x03
        private const val OP_REQUEST_IDR: Byte = 0x04
        private const val OP_SWITCH_QUALITY: Byte = 0x05
        private const val OP_DISCONNECT: Byte = 0x06
        private const val OP_BATTERY_TELEMETRY: Byte = 0x07

        /**
         * Komutu kompakt, Android bağımlılığı olmayan ikili yüke serileştirir.
         */
        fun encode(command: ControlCommand): ByteArray = when (command) {
            is SetTorch -> byteArrayOf(OP_SET_TORCH, if (command.enabled) 1 else 0)
            is SetAudioListen -> byteArrayOf(OP_SET_AUDIO_LISTEN, if (command.enabled) 1 else 0)
            is SetAudioTalk -> byteArrayOf(OP_SET_AUDIO_TALK, if (command.enabled) 1 else 0)
            RequestIdr -> byteArrayOf(OP_REQUEST_IDR)
            is SwitchQuality -> byteArrayOf(OP_SWITCH_QUALITY, command.preset.ordinal.toByte())
            Disconnect -> byteArrayOf(OP_DISCONNECT)
            is BatteryTelemetryPayload -> {
                val hasTemp = command.tempC != null && !command.tempC.isNaN()
                ByteBuffer.allocate(9)
                    .put(OP_BATTERY_TELEMETRY)
                    .put(command.percent.coerceIn(-1, 100).toByte())
                    .put(if (command.isCharging) 1.toByte() else 0.toByte())
                    .put(command.thermalLevel.ordinal.toByte())
                    .put(if (hasTemp) 1.toByte() else 0.toByte())
                    .putFloat(if (hasTemp) command.tempC!! else 0f)
                    .array()
            }
        }

        /**
         * İkili yükten [ControlCommand] çözer; geçersiz boyut veya kodda hata fırlatır.
         */
        fun decode(payload: ByteArray): ControlCommand {
            if (payload.isEmpty() || payload.size > PacketFrameCodec.MAX_CONTROL_PAYLOAD_BYTES) {
                throw IllegalArgumentException("Geçersiz kontrol komutu yük boyutu: ${payload.size}")
            }
            return when (payload[0]) {
                OP_SET_TORCH -> {
                    requireExactLength(payload, 2)
                    SetTorch(payload[1] != 0.toByte())
                }
                OP_SET_AUDIO_LISTEN -> {
                    requireExactLength(payload, 2)
                    SetAudioListen(payload[1] != 0.toByte())
                }
                OP_SET_AUDIO_TALK -> {
                    requireExactLength(payload, 2)
                    SetAudioTalk(payload[1] != 0.toByte())
                }
                OP_REQUEST_IDR -> {
                    requireExactLength(payload, 1)
                    RequestIdr
                }
                OP_SWITCH_QUALITY -> {
                    requireExactLength(payload, 2)
                    val idx = payload[1].toInt() and 0xFF
                    val preset = QualityPreset.entries.getOrNull(idx)
                        ?: throw IllegalArgumentException("Geçersiz QualityPreset kodu: $idx")
                    SwitchQuality(preset)
                }
                OP_DISCONNECT -> {
                    requireExactLength(payload, 1)
                    Disconnect
                }
                OP_BATTERY_TELEMETRY -> {
                    requireExactLength(payload, 9)
                    val buf = ByteBuffer.wrap(payload)
                    buf.get() // opcode
                    val percent = buf.get().toInt()
                    val isCharging = buf.get() != 0.toByte()
                    val thermalIdx = buf.get().toInt() and 0xFF
                    val thermalLevel = ThermalLevel.entries.getOrNull(thermalIdx)
                        ?: throw IllegalArgumentException("Geçersiz ThermalLevel kodu: $thermalIdx")
                    val hasTemp = buf.get() != 0.toByte()
                    val tempVal = buf.float
                    BatteryTelemetryPayload(
                        percent = percent,
                        isCharging = isCharging,
                        tempC = if (hasTemp) tempVal else null,
                        thermalLevel = thermalLevel
                    )
                }
                else -> throw IllegalArgumentException("Bilinmeyen kontrol komutu kodu: ${payload[0]}")
            }
        }

        private fun requireExactLength(payload: ByteArray, expected: Int) {
            if (payload.size != expected) {
                throw IllegalArgumentException("Komut yük boyutu uyuşmuyor: beklenen=$expected, gelen=${payload.size}")
            }
        }
    }
}
