package tr.net.projecttienediagadv.owlwatch.security

import java.io.Closeable
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.X509EncodedKeySpec
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Owlwatch uçtan uca oturum kriptografi motoru.
 *
 * - 6 haneli kriptografik rastgele (`SecureRandom`) eşleşme PIN'i üretimi ve sabit zamanlı doğrulama
 * - Ephemeral ECDH (NIST P-256 / secp256r1) anahtar anlaşması
 * - RFC 5869 uyumlu HKDF-SHA256 ile yön ayrışımlı AES-128-GCM anahtar ve nonce salt türetimi
 * - Monotonik 96-bit nonce sayacı ve 64-bit kayan replay penceresi koruması
 */
object SessionCrypto {

    const val PIN_LENGTH = 6
    const val AES_KEY_BYTES = 16 // AES-128
    const val NONCE_BYTES = 12 // 96-bit GCM nonce
    const val NONCE_SALT_BYTES = 4 // 32-bit HKDF salt + 64-bit monotonic counter = 96-bit
    const val NONCE_COUNTER_BYTES = 8
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

    private const val EC_CURVE = "secp256r1"
    private const val HMAC_SHA256 = "HmacSHA256"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val HKDF_INFO_PREFIX = "owlwatch-v1-session-keys|"
    private const val MAX_PIN_EXCLUSIVE = 1_000_000

    private val secureRandom = SecureRandom()
    private val expectedP256Spec: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec(EC_CURVE))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    enum class EndpointRole {
        BROADCASTER,
        VIEWER
    }

    /**
     * 6 haneli kriptografik rastgele (000000..999999) eşleşme PIN'i üretir.
     */
    fun generatePairingPin(random: SecureRandom = secureRandom): String {
        val value = random.nextInt(MAX_PIN_EXCLUSIVE)
        return value.toString().padStart(PIN_LENGTH, '0')
    }

    /**
     * Verilen PIN dizgisinin biçimini ve beklenen PIN ile eşitliğini sabit zamanlı doğrular.
     */
    fun verifyPairingPin(expectedPin: String, providedPin: String): Boolean {
        if (!isValidPinFormat(expectedPin) || !isValidPinFormat(providedPin)) {
            return false
        }
        return MessageDigest.isEqual(
            expectedPin.toByteArray(Charsets.UTF_8),
            providedPin.toByteArray(Charsets.UTF_8)
        )
    }

    fun isValidPinFormat(pin: String): Boolean =
        pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }

    /**
     * Ephemeral ECDH P-256 (secp256r1) anahtar çifti üretir.
     */
    fun generateEphemeralKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        return generator.generateKeyPair()
    }

    /**
     * Karşı tarafın X.509 kodlu EC açık anahtar baytlarını [ECPublicKey] olarak çözer ve
     * yalnızca NIST P-256 (`secp256r1`) eğrisi üzerindeki geçerli noktaları kabul eder.
     */
    fun decodePeerPublicKey(encodedX509: ByteArray): PublicKey {
        require(encodedX509.isNotEmpty() && encodedX509.size <= 512) {
            "Geçersiz açık anahtar boyutu: ${encodedX509.size}"
        }
        val keyFactory = KeyFactory.getInstance("EC")
        val key = keyFactory.generatePublic(X509EncodedKeySpec(encodedX509))
        val ecKey = key as? ECPublicKey
            ?: throw IllegalArgumentException("Açık anahtar EC türünde olmalıdır.")
        val params = ecKey.params
        val expected = expectedP256Spec
        val curveMatches = params.curve == expected.curve &&
            params.generator == expected.generator &&
            params.order == expected.order &&
            params.cofactor == expected.cofactor
        if (!curveMatches) {
            throw SecurityException("Yalnızca NIST P-256 (secp256r1) EC açık anahtarları kabul edilir.")
        }
        if (ecKey.w == ECPoint.POINT_INFINITY || ecKey.w.affineX == null || ecKey.w.affineY == null) {
            throw SecurityException("Geçersiz EC açık anahtar noktası (POINT_INFINITY).")
        }
        return ecKey
    }

    /**
     * Ephemeral ECDH ortak sırrını hesaplar.
     */
    fun computeSharedSecret(localKeyPair: KeyPair, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(localKeyPair.private)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    /**
     * ECDH ortak sırrı ve 6 haneli eşleşme PIN'ini HKDF-SHA256 üzerinden geçirerek
     * yayıncı <-> izleyici yön ayrışımlı AES-128-GCM [SessionCipher] örneği türetir.
     */
    fun deriveSessionCipher(
        localKeyPair: KeyPair,
        peerPublicKey: PublicKey,
        pairingPin: String,
        role: EndpointRole,
        sessionContext: ByteArray = ByteArray(0)
    ): SessionCipher {
        require(isValidPinFormat(pairingPin)) { "Eşleşme PIN'i 6 rakam olmalıdır." }

        val sharedSecret = computeSharedSecret(localKeyPair, peerPublicKey)
        return try {
            deriveSessionCipherFromSecret(
                sharedSecret = sharedSecret,
                pairingPin = pairingPin,
                role = role,
                sessionContext = sessionContext
            )
        } finally {
            Arrays.fill(sharedSecret, 0.toByte())
        }
    }

    /**
     * Önceden hesaplanmış ortak sır üzerinden deterministik HKDF-SHA256 anahtar türetimi yapar.
     */
    fun deriveSessionCipherFromSecret(
        sharedSecret: ByteArray,
        pairingPin: String,
        role: EndpointRole,
        sessionContext: ByteArray = ByteArray(0)
    ): SessionCipher {
        require(sharedSecret.isNotEmpty()) { "Ortak sır boş olamaz." }
        require(isValidPinFormat(pairingPin)) { "Eşleşme PIN'i 6 rakam olmalıdır." }

        val salt = MessageDigest.getInstance("SHA-256").digest(
            "owlwatch-pin-salt:$pairingPin".toByteArray(Charsets.UTF_8)
        )
        val infoPrefix = HKDF_INFO_PREFIX.toByteArray(Charsets.UTF_8)
        val info = ByteArray(infoPrefix.size + sessionContext.size)
        System.arraycopy(infoPrefix, 0, info, 0, infoPrefix.size)
        System.arraycopy(sessionContext, 0, info, infoPrefix.size, sessionContext.size)

        // 2 yön x (16B AES-128 anahtarı + 4B nonce salt) = 40 bayt
        val totalKeyMaterialBytes = (AES_KEY_BYTES + NONCE_SALT_BYTES) * 2
        val prk = hkdfExtract(salt, sharedSecret)
        val okm = try {
            hkdfExpand(prk, info, totalKeyMaterialBytes)
        } finally {
            Arrays.fill(prk, 0.toByte())
        }

        return try {
            val broadcasterKey = okm.copyOfRange(0, 16)
            val broadcasterSalt = okm.copyOfRange(16, 20)
            val viewerKey = okm.copyOfRange(20, 36)
            val viewerSalt = okm.copyOfRange(36, 40)

            when (role) {
                EndpointRole.BROADCASTER -> SessionCipher(
                    txKeyBytes = broadcasterKey,
                    txNonceSalt = broadcasterSalt,
                    rxKeyBytes = viewerKey,
                    rxNonceSalt = viewerSalt
                )

                EndpointRole.VIEWER -> SessionCipher(
                    txKeyBytes = viewerKey,
                    txNonceSalt = viewerSalt,
                    rxKeyBytes = broadcasterKey,
                    rxNonceSalt = broadcasterSalt
                )
            }
        } finally {
            Arrays.fill(okm, 0.toByte())
            Arrays.fill(salt, 0.toByte())
        }
    }

    /**
     * RFC 5869 HKDF-Extract (HMAC-SHA256).
     */
    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(actualSalt, HMAC_SHA256))
        return mac.doFinal(ikm)
    }

    /**
     * RFC 5869 HKDF-Expand (HMAC-SHA256).
     */
    fun hkdfExpand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
        require(outputLength in 1..(255 * 32)) { "Geçersiz HKDF çıktı uzunluğu: $outputLength" }
        val mac = Mac.getInstance(HMAC_SHA256)
        val keySpec = SecretKeySpec(prk, HMAC_SHA256)
        val result = ByteArray(outputLength)
        var previousBlock = ByteArray(0)
        var offset = 0
        var counter = 1

        while (offset < outputLength) {
            mac.init(keySpec)
            mac.update(previousBlock)
            mac.update(info)
            mac.update(counter.toByte())
            previousBlock = mac.doFinal()
            val toCopy = minOf(previousBlock.size, outputLength - offset)
            System.arraycopy(previousBlock, 0, result, offset, toCopy)
            offset += toCopy
            counter++
        }
        Arrays.fill(previousBlock, 0.toByte())
        return result
    }

    internal fun buildNonce(salt4Bytes: ByteArray, counter: Long): ByteArray {
        require(salt4Bytes.size == NONCE_SALT_BYTES) { "Nonce salt 4 bayt olmalıdır." }
        require(counter >= 0L) { "Nonce sayacı negatif olamaz." }
        return ByteBuffer.allocate(NONCE_BYTES)
            .put(salt4Bytes)
            .putLong(counter)
            .array()
    }
}

/**
 * 64 paketlik kayan pencere ile tekrar (replay) saldırısı tespitçisi.
 * Pencere yalnızca AEAD doğrulaması geçtikten sonra [commit] ile ilerletilmelidir.
 */
class ReplayWindow {
    private var initialized: Boolean = false
    private var highestCounter: Long = -1L
    private var bitmap: Long = 0L

    @Synchronized
    fun isAcceptable(counter: Long): Boolean {
        if (counter < 0L) return false
        if (!initialized) return true
        if (counter > highestCounter) return true
        val diff = highestCounter - counter
        if (diff >= WINDOW_SIZE) return false
        val bit = 1L shl diff.toInt()
        return (bitmap and bit) == 0L
    }

    @Synchronized
    fun commit(counter: Long) {
        if (counter < 0L) return
        if (!initialized) {
            initialized = true
            highestCounter = counter
            bitmap = 1L
            return
        }
        if (counter > highestCounter) {
            val shift = counter - highestCounter
            bitmap = if (shift >= WINDOW_SIZE) {
                1L
            } else {
                (bitmap shl shift.toInt()) or 1L
            }
            highestCounter = counter
        } else {
            val diff = highestCounter - counter
            if (diff < WINDOW_SIZE) {
                bitmap = bitmap or (1L shl diff.toInt())
            }
        }
    }

    companion object {
        const val WINDOW_SIZE = 64L
    }
}

/**
 * Yön ayrışımlı AES-128-GCM oturum şifreleyici/çözücü.
 *
 * Şifreli yük biçimi:
 * `[8 bayt big-endian monotonik sayaç] + [ciphertext + 16 bayt GCM kimlik doğrulama etiketi]`
 */
class SessionCipher(
    private val txKeyBytes: ByteArray,
    private val txNonceSalt: ByteArray,
    private val rxKeyBytes: ByteArray,
    private val rxNonceSalt: ByteArray
) : Closeable {

    init {
        require(txKeyBytes.size == SessionCrypto.AES_KEY_BYTES) { "TX anahtarı 16 bayt olmalıdır." }
        require(rxKeyBytes.size == SessionCrypto.AES_KEY_BYTES) { "RX anahtarı 16 bayt olmalıdır." }
        require(txNonceSalt.size == SessionCrypto.NONCE_SALT_BYTES) { "TX salt 4 bayt olmalıdır." }
        require(rxNonceSalt.size == SessionCrypto.NONCE_SALT_BYTES) { "RX salt 4 bayt olmalıdır." }
    }

    private val lock = Any()
    private val txKeySpec = SecretKeySpec(txKeyBytes, "AES")
    private val rxKeySpec = SecretKeySpec(rxKeyBytes, "AES")
    private val txCounter = AtomicLong(0L)
    private val replayWindow = ReplayWindow()
    private val closed = AtomicBoolean(false)

    /**
     * Düz metni AES-128-GCM ile şifreler; 8 baytlık monotonik sayacı öne ekler.
     */
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray? = null): ByteArray = synchronized(lock) {
        check(!closed.get()) { "SessionCipher kapatılmış." }
        val counter = txCounter.getAndIncrement()
        check(counter >= 0L && counter < MAX_SAFE_COUNTER) {
            "Nonce sayacı üst sınırına ulaştı; oturum anahtarı yenilenmelidir."
        }

        val nonce = SessionCrypto.buildNonce(txNonceSalt, counter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, txKeySpec, GCMParameterSpec(SessionCrypto.GCM_TAG_BITS, nonce))
        if (associatedData != null && associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        val ciphertextWithTag = cipher.doFinal(plaintext)

        val output = ByteArray(SessionCrypto.NONCE_COUNTER_BYTES + ciphertextWithTag.size)
        ByteBuffer.wrap(output, 0, SessionCrypto.NONCE_COUNTER_BYTES).putLong(counter)
        System.arraycopy(
            ciphertextWithTag,
            0,
            output,
            SessionCrypto.NONCE_COUNTER_BYTES,
            ciphertextWithTag.size
        )
        output
    }

    /**
     * Şifreli paketi replay penceresi ve AES-128-GCM etiketiyle atomik olarak doğrular ve çözer.
     * Tekrarlanan, pencere dışı veya bozulmuş etiketli paketlerde [SecurityException] fırlatır.
     */
    fun decrypt(encryptedPacket: ByteArray, associatedData: ByteArray? = null): ByteArray = synchronized(lock) {
        check(!closed.get()) { "SessionCipher kapatılmış." }
        val minSize = SessionCrypto.NONCE_COUNTER_BYTES + SessionCrypto.GCM_TAG_BYTES
        if (encryptedPacket.size < minSize) {
            throw SecurityException("Şifreli paket geçersiz uzunlukta: ${encryptedPacket.size}")
        }

        val counter = ByteBuffer.wrap(encryptedPacket, 0, SessionCrypto.NONCE_COUNTER_BYTES).long
        if (!replayWindow.isAcceptable(counter)) {
            throw SecurityException("Tekrarlanan veya pencere dışı paket reddedildi (seq=$counter).")
        }

        val nonce = SessionCrypto.buildNonce(rxNonceSalt, counter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, rxKeySpec, GCMParameterSpec(SessionCrypto.GCM_TAG_BITS, nonce))
        if (associatedData != null && associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }

        val plaintext = try {
            cipher.doFinal(
                encryptedPacket,
                SessionCrypto.NONCE_COUNTER_BYTES,
                encryptedPacket.size - SessionCrypto.NONCE_COUNTER_BYTES
            )
        } catch (e: AEADBadTagException) {
            throw SecurityException("AES-GCM kimlik doğrulama etiketi geçersiz.", e)
        } catch (e: Exception) {
            throw SecurityException("Şifre çözme başarısız.", e)
        }

        // Pencere yalnızca AEAD doğrulaması geçtikten sonra aynı kilit altında atomik güncellenir.
        replayWindow.commit(counter)
        plaintext
    }

    override fun close() = synchronized(lock) {
        if (closed.compareAndSet(false, true)) {
            Arrays.fill(txKeyBytes, 0.toByte())
            Arrays.fill(txNonceSalt, 0.toByte())
            Arrays.fill(rxKeyBytes, 0.toByte())
            Arrays.fill(rxNonceSalt, 0.toByte())
        }
    }

    companion object {
        private const val MAX_SAFE_COUNTER = Long.MAX_VALUE - 1024L
    }
}
