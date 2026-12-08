package tr.net.projecttienediagadv.owlwatch.media

/** Keeps a local camera ready with fewer JPEG frames while no viewer is connected. */
internal class LocalCaptureStandby(private val idleTimeoutMs: Long) {
    private var idleSinceMs: Long? = null

    fun captureIntervalMs(nowMs: Long, hasViewers: Boolean): Long? {
        if (hasViewers) {
            idleSinceMs = null
            return null
        }

        val idleStart = idleSinceMs ?: nowMs.also { idleSinceMs = it }
        return if (nowMs - idleStart >= idleTimeoutMs) 1_000L else 250L
    }
}
