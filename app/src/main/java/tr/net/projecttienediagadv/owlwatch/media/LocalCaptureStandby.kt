package tr.net.projecttienediagadv.owlwatch.media

/** Gives a viewer time to reconnect before releasing an open local camera. */
internal class LocalCaptureStandby(private val idleTimeoutMs: Long) {
    private var idleSinceMs: Long? = null

    fun closeDelayMs(nowMs: Long, hasDemand: Boolean): Long? {
        if (hasDemand) {
            idleSinceMs = null
            return null
        }

        val idleStart = idleSinceMs ?: nowMs.also { idleSinceMs = it }
        return (idleTimeoutMs - (nowMs - idleStart)).coerceAtLeast(0L)
    }
}
