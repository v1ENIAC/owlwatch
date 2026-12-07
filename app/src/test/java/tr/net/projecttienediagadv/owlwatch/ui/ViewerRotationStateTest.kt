package tr.net.projecttienediagadv.owlwatch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.power.BatteryTelemetry
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel

class ViewerRotationStateTest {

    @Test
    fun rotateClockwise_cycles0To90To180To270To0() {
        val state = ViewerRotationState()
        assertEquals(0, state.currentDegrees)
        assertFalse(state.isAxisSwapped())

        assertEquals(90, state.rotateClockwise())
        assertEquals(90, state.currentDegrees)
        assertTrue(state.isAxisSwapped())

        assertEquals(180, state.rotateClockwise())
        assertEquals(180, state.currentDegrees)
        assertFalse(state.isAxisSwapped())

        assertEquals(270, state.rotateClockwise())
        assertEquals(270, state.currentDegrees)
        assertTrue(state.isAxisSwapped())

        assertEquals(0, state.rotateClockwise())
        assertEquals(0, state.currentDegrees)
        assertFalse(state.isAxisSwapped())
    }

    @Test
    fun reset_returnsToZeroDegrees() {
        val state = ViewerRotationState(initialDegrees = 180)
        assertEquals(180, state.currentDegrees)
        assertEquals(0, state.reset())
        assertEquals(0, state.currentDegrees)
    }

    @Test
    fun setDegrees_normalizesAndPersistsAngle() {
        val state = ViewerRotationState()
        assertEquals(90, state.setDegrees(90))
        assertEquals(90, state.currentDegrees)
        assertEquals(270, state.setDegrees(-90))
        assertEquals(180, state.setDegrees(540))
        assertEquals(0, state.setDegrees(360))
    }

    @Test
    fun normalize_handlesNegativeAndOverflowAngles() {
        assertEquals(270, ViewerRotationState.normalize(-90))
        assertEquals(90, ViewerRotationState.normalize(450))
        assertEquals(0, ViewerRotationState.normalize(360))
    }

    @Test
    fun batteryFormatter_formatsLevelsAndChargingIndicator() {
        val high = BatteryTelemetryFormatter.format(levelPercent = 82, isCharging = false)
        assertEquals("%82", high.displayText)
        assertEquals(BatterySeverity.GOOD, high.severity)
        assertEquals(BatteryTelemetryFormatter.COLOR_GOOD, high.colorArgb)
        assertFalse(high.isCharging)

        val charging = BatteryTelemetryFormatter.format(levelPercent = 45, isCharging = true)
        assertEquals("%45 ⚡", charging.displayText)
        assertEquals(BatterySeverity.MEDIUM, charging.severity)
        assertEquals(BatteryTelemetryFormatter.COLOR_GOOD, charging.colorArgb)
        assertTrue(charging.isCharging)

        val low = BatteryTelemetryFormatter.format(levelPercent = 25, isCharging = false)
        assertEquals("%25", low.displayText)
        assertEquals(BatterySeverity.LOW, low.severity)
        assertEquals(BatteryTelemetryFormatter.COLOR_LOW, low.colorArgb)

        val critical = BatteryTelemetryFormatter.format(levelPercent = 12, isCharging = false)
        assertEquals("%12", critical.displayText)
        assertEquals(BatterySeverity.CRITICAL, critical.severity)
        assertEquals(BatteryTelemetryFormatter.COLOR_CRITICAL, critical.colorArgb)

        val unknown = BatteryTelemetryFormatter.format(levelPercent = -1, isCharging = false)
        assertEquals("%--", unknown.displayText)
        assertEquals(BatterySeverity.UNKNOWN, unknown.severity)
        assertEquals(BatteryTelemetryFormatter.COLOR_UNKNOWN, unknown.colorArgb)
    }

    @Test
    fun batteryFormatter_formatsTelemetryDtoAndTemperature() {
        val telemetry = BatteryTelemetry(
            levelPercent = 64,
            isCharging = true,
            temperatureCelsius = 36.5f,
            thermalLevel = ThermalLevel.NORMAL,
            hasThermalWarning = false,
            timestampMs = 1_000L
        )
        val formatted = BatteryTelemetryFormatter.format(telemetry)
        assertEquals("%64 ⚡", formatted.displayText)
        assertEquals(BatterySeverity.GOOD, formatted.severity)
        assertEquals("36.5°C", BatteryTelemetryFormatter.formatTemperature(telemetry.temperatureCelsius))
        assertEquals("--°C", BatteryTelemetryFormatter.formatTemperature(null))
    }

    @Test
    fun closedNetwork_validatesPrivateLanManualEndpoints() {
        val ok = ClosedNetworkTransport.parseManualEndpoint("192.168.1.42:41890")
        assertTrue(ok.isSuccess)
        assertEquals("192.168.1.42", ok.getOrThrow().hostAddress)
        assertEquals(41890, ok.getOrThrow().port)

        val defaultPort = ClosedNetworkTransport.parseManualEndpoint("10.0.0.15")
        assertTrue(defaultPort.isSuccess)
        assertEquals(ClosedNetworkTransport.DEFAULT_STREAM_PORT, defaultPort.getOrThrow().port)

        val publicIp = ClosedNetworkTransport.parseManualEndpoint("8.8.8.8:41890")
        assertTrue(publicIp.isFailure)

        val invalidPort = ClosedNetworkTransport.parseManualEndpoint("192.168.1.42:80")
        assertTrue(invalidPort.isFailure)
    }
}
