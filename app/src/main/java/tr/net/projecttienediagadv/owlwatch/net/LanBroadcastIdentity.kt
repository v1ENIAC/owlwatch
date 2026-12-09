package tr.net.projecttienediagadv.owlwatch.net

import java.security.SecureRandom
import java.util.Base64

internal object LanBroadcastIdentity {
    const val ID_LENGTH = 5
    const val MIN_PASSWORD_LENGTH = 4
    const val MAX_PASSWORD_LENGTH = 64
    const val ID_HEADER = "X-Owl-Broadcast-Id"
    const val PASSWORD_HEADER = "X-Owl-Lan-Password"
    const val ID_MISMATCH = 409

    private const val SERVICE_PREFIX = "Owlwatch-ID-"
    private val serviceNamePattern = Regex("""^Owlwatch-ID-([0-9]{5})(?: \([0-9]+\))?$""")
    private val random = SecureRandom()

    fun isValidId(value: String) = value.length == ID_LENGTH && value.all { it in '0'..'9' }

    fun newId(previous: String? = null): String {
        var id: String
        do {
            id = (10000 + random.nextInt(90000)).toString()
        } while (id == previous)
        return id
    }

    fun isValidPassword(value: String) =
        value.length in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH && value.none { it.isISOControl() }

    fun serviceName(id: String): String {
        require(isValidId(id))
        return SERVICE_PREFIX + id
    }

    fun idFromServiceName(name: String): String? =
        serviceNamePattern.matchEntire(name)?.groupValues?.get(1)

    fun encodePassword(password: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(password.toByteArray(Charsets.UTF_8))

    fun decodePassword(encoded: String): String? {
        if (encoded.length > MAX_PASSWORD_LENGTH * 4) return null
        return runCatching {
            Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8).takeIf(::isValidPassword)
        }.getOrNull()
    }
}
