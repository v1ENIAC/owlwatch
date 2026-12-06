package tr.net.projecttienediagadv.owlwatch.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Harici kütüphane eklemeden Android Keystore (`AndroidKeyStore`, AES-256-GCM) ile
 * şifreli olarak OwlWatch cihaz eşleştirme kimlik bilgilerini (`deviceId`, `deviceName`,
 * `deviceBearerToken`) saklayan güvenli depo.
 */
class SecureTokenStore(context: Context) {

    data class PairedDeviceCredentials(
        val deviceId: String,
        val deviceName: String,
        val token: String
    )

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun isPaired(): Boolean = load() != null

    fun save(credentials: PairedDeviceCredentials) {
        require(credentials.deviceId.isNotBlank()) { "deviceId boş olamaz." }
        require(credentials.deviceName.isNotBlank()) { "deviceName boş olamaz." }
        require(credentials.token.isNotBlank()) { "token boş olamaz." }

        val serialized = listOf(
            encodeField(credentials.deviceId),
            encodeField(credentials.deviceName),
            encodeField(credentials.token)
        ).joinToString("|")

        synchronized(lock) {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(serialized.toByteArray(StandardCharsets.UTF_8))

            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)

            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            prefs.edit().putString(KEY_ENCRYPTED_BLOB, encoded).apply()
        }
    }

    fun load(): PairedDeviceCredentials? = synchronized(lock) {
        val encoded = prefs.getString(KEY_ENCRYPTED_BLOB, null) ?: return null
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 1 + MIN_IV_BYTES + GCM_TAG_BYTES) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen < MIN_IV_BYTES || combined.size <= 1 + ivLen + GCM_TAG_BYTES) return null

            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)

            val key = getExistingSecretKey() ?: return null
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            val parts = plain.split("|")
            if (parts.size != 3) return null

            val deviceId = decodeField(parts[0])
            val deviceName = decodeField(parts[1])
            val token = decodeField(parts[2])
            if (deviceId.isBlank() || token.isBlank()) return null
            PairedDeviceCredentials(deviceId = deviceId, deviceName = deviceName, token = token)
        }.getOrNull()
    }

    fun clear() = synchronized(lock) {
        prefs.edit().remove(KEY_ENCRYPTED_BLOB).apply()
    }

    private fun getExistingSecretKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun getOrCreateSecretKey(): SecretKey {
        getExistingSecretKey()?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encodeField(value: String): String =
        Base64.encodeToString(value.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP or Base64.URL_SAFE)

    private fun decodeField(encoded: String): String =
        String(Base64.decode(encoded, Base64.NO_WRAP or Base64.URL_SAFE), StandardCharsets.UTF_8)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "owlwatch_device_credentials_aes256_v1"
        private const val PREFS_NAME = "owlwatch_secure_device_store"
        private const val KEY_ENCRYPTED_BLOB = "paired_device_blob_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val MIN_IV_BYTES = 12
    }
}
