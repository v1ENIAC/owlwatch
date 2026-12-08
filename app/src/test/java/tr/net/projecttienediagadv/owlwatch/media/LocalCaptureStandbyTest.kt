package tr.net.projecttienediagadv.owlwatch.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCaptureStandbyTest {
    @Test
    fun firstViewerAfterStandbyImmediatelyRestoresNormalCapturePacing() {
        val standby = LocalCaptureStandby(idleTimeoutMs = 60_000)

        assertEquals(250L, standby.captureIntervalMs(nowMs = 1_000, hasViewers = false))
        assertEquals(1_000L, standby.captureIntervalMs(nowMs = 61_000, hasViewers = false))
        assertNull(standby.captureIntervalMs(nowMs = 61_001, hasViewers = true))
        assertEquals(250L, standby.captureIntervalMs(nowMs = 62_000, hasViewers = false))
    }
}
