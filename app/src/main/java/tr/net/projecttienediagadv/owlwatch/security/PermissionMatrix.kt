package tr.net.projecttienediagadv.owlwatch.security

/**
 * Operational role of the device in an OwlWatch session.
 */
enum class DeviceRole {
    /** Receives and displays streams only; never requests camera or microphone permissions. */
    VIEWER_ONLY,

    /** Captures and transmits camera/audio streams. */
    BROADCASTER_ONLY,

    /** Operates simultaneously as broadcaster and viewer. */
    BOTH,
}

/**
 * Transport layer used for streaming and signaling.
 */
enum class TransportMode {
    /** Local Wi-Fi / LAN closed network without external internet or Bluetooth. */
    CLOSED_NETWORK,

    /** Remote WAN over TLS/HTTPS without local Wi-Fi peer discovery or Bluetooth. */
    REMOTE_WAN,

    /** Short-range Bluetooth transport. */
    BLUETOOTH,
}

/**
 * Pure Kotlin least-privilege runtime permission resolver.
 *
 * Maps a ([DeviceRole], [TransportMode], Android API level) tuple to the minimal set of
 * dangerous runtime permissions required by the app. Normal install-time permissions
 * (e.g., INTERNET, WAKE_LOCK, legacy BLUETOOTH on API <= 30) and location permissions
 * are intentionally excluded.
 */
object PermissionMatrix {

    const val ANDROID_12_API = 31
    const val ANDROID_13_API = 33

    const val PERMISSION_CAMERA = "android.permission.CAMERA"
    const val PERMISSION_RECORD_AUDIO = "android.permission.RECORD_AUDIO"
    const val PERMISSION_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    const val PERMISSION_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val PERMISSION_BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    const val PERMISSION_NEARBY_WIFI_DEVICES = "android.permission.NEARBY_WIFI_DEVICES"

    /**
     * Returns the minimal deduplicated list of runtime permissions required for the given
     * [role], [transportMode], and Android [sdkInt].
     *
     * @throws IllegalArgumentException if [sdkInt] is below Android 9 (API 28) or non-positive.
     */
    fun requiredRuntimePermissions(
        role: DeviceRole,
        transportMode: TransportMode,
        sdkInt: Int,
    ): List<String> {
        require(sdkInt >= 28) { "Unsupported sdkInt=$sdkInt; OwlWatch requires minSdk 28." }

        val permissions = linkedSetOf<String>()

        // 1. Role-scoped capture permissions: VIEWER_ONLY never touches camera or microphone.
        when (role) {
            DeviceRole.VIEWER_ONLY -> Unit
            DeviceRole.BROADCASTER_ONLY,
            DeviceRole.BOTH,
            -> {
                permissions += PERMISSION_CAMERA
                permissions += PERMISSION_RECORD_AUDIO
            }
        }

        // 2. Transport-scoped runtime permissions.
        when (transportMode) {
            TransportMode.CLOSED_NETWORK -> {
                if (sdkInt >= ANDROID_13_API) {
                    permissions += PERMISSION_NEARBY_WIFI_DEVICES
                }
            }
            TransportMode.REMOTE_WAN -> Unit
            TransportMode.BLUETOOTH -> {
                if (sdkInt >= ANDROID_12_API) {
                    permissions += PERMISSION_BLUETOOTH_CONNECT
                    permissions += PERMISSION_BLUETOOTH_SCAN
                }
            }
        }

        // 3. Notification runtime permission on Android 13+ (foreground service & alert channel).
        if (sdkInt >= ANDROID_13_API) {
            permissions += PERMISSION_POST_NOTIFICATIONS
        }

        return permissions.toList()
    }

    /**
     * Returns the subset of required runtime permissions not yet present in [grantedPermissions].
     */
    fun missingRuntimePermissions(
        role: DeviceRole,
        transportMode: TransportMode,
        sdkInt: Int,
        grantedPermissions: Set<String>,
    ): List<String> = requiredRuntimePermissions(role, transportMode, sdkInt)
        .filterNot { it in grantedPermissions }

    /**
     * Returns true iff [permission] is permitted to be requested under the given tuple.
     */
    fun isPermissionRequired(
        role: DeviceRole,
        transportMode: TransportMode,
        sdkInt: Int,
        permission: String,
    ): Boolean = permission in requiredRuntimePermissions(role, transportMode, sdkInt)
}
