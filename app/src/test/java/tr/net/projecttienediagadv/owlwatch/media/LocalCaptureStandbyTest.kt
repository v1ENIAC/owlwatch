package tr.net.projecttienediagadv.owlwatch.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCaptureStandbyTest {
    @Test
    fun firstViewerAfterStandbyCancelsCloseAndGetsAFreshIdleWindow() {
        val standby = LocalCaptureStandby(idleTimeoutMs = 60_000)

        assertNull(standby.closeDelayMs(nowMs = 0, hasDemand = true))
        assertEquals(60_000L, standby.closeDelayMs(nowMs = 1_000, hasDemand = false))
        assertEquals(1L, standby.closeDelayMs(nowMs = 60_999, hasDemand = false))
        assertEquals(0L, standby.closeDelayMs(nowMs = 61_000, hasDemand = false))
        assertEquals(0L, standby.closeDelayMs(nowMs = 18_001_000, hasDemand = false))
        assertNull(standby.closeDelayMs(nowMs = 18_001_001, hasDemand = true))
        assertEquals(60_000L, standby.closeDelayMs(nowMs = 18_002_000, hasDemand = false))
    }
}
