package tr.net.projecttienediagadv.owlwatch.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CameraVideoProfile
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CodecSupport
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.VideoSize
import tr.net.projecttienediagadv.owlwatch.power.ThermalAndPowerManager
import tr.net.projecttienediagadv.owlwatch.power.ThermalLevel

class StreamProfileAndPacingTest {

    private val hevcAndAvcSupport = CodecSupport(
        hasHardwareH265Encoder = true,
        hasHardwareH265Decoder = true,
        hasHardwareH264Encoder = true,
        hasHardwareH264Decoder = true,
        preferredVideoMime = DeviceCapabilities.MIME_H265,
        hardwareEncoders = listOf("c2.qti.hevc.encoder", "c2.qti.avc.encoder"),
        hardwareDecoders = listOf("c2.qti.hevc.decoder", "c2.qti.avc.decoder")
    )

    private val avcOnlySupport = CodecSupport(
        hasHardwareH265Encoder = false,
        hasHardwareH265Decoder = false,
        hasHardwareH264Encoder = true,
        hasHardwareH264Decoder = true,
        preferredVideoMime = DeviceCapabilities.MIME_H264,
        hardwareEncoders = listOf("c2.mtk.avc.encoder"),
        hardwareDecoders = listOf("c2.mtk.avc.decoder")
    )

    @Test
    fun `FramePacer enforces 0-3 FPS lock on 30 FPS camera stream`() {
        val pacer = FramePacer(initialMaxFps = 3)
        val stepNs = 33_333_333L // ~30 FPS
        var accepted = 0

        for (i in 0 until 30) {
            if (pacer.shouldAcceptFrame(i * stepNs)) {
                accepted++
            }
        }

        // 1 saniyelik 30 kare akışında en fazla 3 kare kabul edilmeli (t=0, ~333ms, ~666ms)
        assertEquals(3, accepted)
    }

    @Test
    fun `FramePacer enforces 0-5 FPS lock on 30 FPS camera stream`() {
        val pacer = FramePacer(initialMaxFps = 5)
        val stepNs = 33_333_333L // ~30 FPS
        var accepted = 0

        for (i in 0 until 30) {
            if (pacer.shouldAcceptFrame(i * stepNs)) {
                accepted++
            }
        }

        assertEquals(5, accepted)
    }

    @Test
    fun `FramePacer handles 0 FPS pause, backwards timestamps, updateMaxFps and reset`() {
        val pacer = FramePacer(initialMaxFps = 0)
        assertFalse(pacer.shouldAcceptFrame(0L))
        assertFalse(pacer.shouldAcceptFrame(1_000_000_000L))

        pacer.updateMaxFps(5)
        assertEquals(200_000_000L, pacer.minFrameIntervalNs())
        assertTrue(pacer.shouldAcceptFrame(1_000_000_000L))
        // Geriye giden zaman damgası reddedilmeli
        assertFalse(pacer.shouldAcceptFrame(900_000_000L))
        // 199ms sonra henüz kabul edilmemeli
        assertFalse(pacer.shouldAcceptFrame(1_199_000_000L))
        // 200ms sonra kabul edilmeli
        assertTrue(pacer.shouldAcceptFrame(1_200_000_000L))

        pacer.reset()
        assertTrue(pacer.shouldAcceptFrame(500_000_000L))
    }

    @Test
    fun `StreamProfile resolves BLUETOOTH_SD with 0-5 FPS cap and 200-550 kbps bitrate`() {
        val camera4k = CameraVideoProfile("0", VideoSize(3840, 2160), maxFps = 60, isBackFacing = true)
        val profile16x9 = StreamProfile.resolve(
            preset = QualityPreset.BLUETOOTH_SD,
            cameraProfile = camera4k,
            codecSupport = hevcAndAvcSupport,
            requestedMaxFps = 10 // tavan 5 FPS'e kırpılmalı
        )

        assertEquals(640, profile16x9.width)
        assertEquals(360, profile16x9.height)
        assertEquals(5, profile16x9.targetFps)
        assertEquals(0, profile16x9.minFps)
        assertEquals(5, profile16x9.maxFps)
        assertEquals(200_000, profile16x9.minBitrateBps)
        assertEquals(550_000, profile16x9.maxBitrateBps)
        assertTrue(profile16x9.useFramePacer)
        assertEquals(DeviceCapabilities.MIME_H265, profile16x9.mimeType)

        val profile4x3 = StreamProfile.resolve(
            preset = QualityPreset.BLUETOOTH_SD,
            cameraProfile = camera4k,
            codecSupport = avcOnlySupport,
            preferFourByThreeForBluetoothSd = true
        )
        assertEquals(640, profile4x3.width)
        assertEquals(480, profile4x3.height)
        assertEquals(DeviceCapabilities.MIME_H264, profile4x3.mimeType)
    }

    @Test
    fun `StreamProfile resolves BLUETOOTH_HD with 0-3 FPS cap, hardware FHD and 350-750 kbps`() {
        val camera4k = CameraVideoProfile("0", VideoSize(3840, 2160), maxFps = 30, isBackFacing = true)
        val profile = StreamProfile.resolve(
            preset = QualityPreset.BLUETOOTH_HD,
            cameraProfile = camera4k,
            codecSupport = hevcAndAvcSupport,
            requestedMaxFps = 6 // tavan 3 FPS'e kırpılmalı
        )

        assertEquals(1920, profile.width)
        assertEquals(1080, profile.height)
        assertEquals(3, profile.targetFps)
        assertEquals(0, profile.minFps)
        assertEquals(3, profile.maxFps)
        assertEquals(350_000, profile.minBitrateBps)
        assertEquals(750_000, profile.maxBitrateBps)
        assertTrue(profile.useFramePacer)
    }

    @Test
    fun `StreamProfile resolves CLOSED_NET_FHD and REMOTE_WAN_FHD and respects lower device cameras`() {
        val camera720p = CameraVideoProfile("0", VideoSize(1280, 720), maxFps = 30, isBackFacing = true)

        val lanProfile = StreamProfile.resolve(
            preset = QualityPreset.CLOSED_NET_FHD,
            cameraProfile = camera720p,
            codecSupport = hevcAndAvcSupport
        )
        assertEquals(1280, lanProfile.width)
        assertEquals(720, lanProfile.height)
        assertEquals(24, lanProfile.minFps)
        assertEquals(30, lanProfile.maxFps)
        assertEquals(30, lanProfile.targetFps)
        assertEquals(6_000_000, lanProfile.minBitrateBps)
        assertEquals(12_000_000, lanProfile.maxBitrateBps)
        assertFalse(lanProfile.useFramePacer)

        val wanProfile = StreamProfile.resolve(
            preset = QualityPreset.REMOTE_WAN_FHD,
            cameraProfile = camera720p,
            codecSupport = avcOnlySupport
        )
        assertEquals(1280, wanProfile.width)
        assertEquals(720, wanProfile.height)
        assertEquals(DeviceCapabilities.MIME_H264, wanProfile.mimeType)
        assertTrue(wanProfile.targetBitrateBps in wanProfile.minBitrateBps..wanProfile.maxBitrateBps)
        assertEquals(1_500_000, wanProfile.minBitrateBps)
        assertEquals(6_000_000, wanProfile.maxBitrateBps)
    }

    @Test
    fun `ThermalAndPowerManager maps API 29+ statuses and API 28 battery temperatures accurately`() {
        assertEquals(ThermalLevel.NORMAL, ThermalAndPowerManager.mapApiThermalStatus(0))
        assertEquals(ThermalLevel.NORMAL, ThermalAndPowerManager.mapApiThermalStatus(1))
        assertEquals(ThermalLevel.MODERATE, ThermalAndPowerManager.mapApiThermalStatus(2))
        assertEquals(ThermalLevel.SEVERE, ThermalAndPowerManager.mapApiThermalStatus(3))
        assertEquals(ThermalLevel.CRITICAL, ThermalAndPowerManager.mapApiThermalStatus(4))
        assertEquals(ThermalLevel.CRITICAL, ThermalAndPowerManager.mapApiThermalStatus(6))

        assertEquals(ThermalLevel.NORMAL, ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(null))
        assertEquals(ThermalLevel.NORMAL, ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(36.5f))
        assertEquals(ThermalLevel.MODERATE, ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(40.0f))
        assertEquals(ThermalLevel.SEVERE, ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(44.5f))
        assertEquals(ThermalLevel.CRITICAL, ThermalAndPowerManager.mapBatteryTemperatureToThermalLevel(48.0f))
    }

    @Test
    fun `ThermalMitigationAction scales bitrate and toggles torch and capture pause by severity`() {
        val normal = ThermalAndPowerManager.calculateMitigation(ThermalLevel.NORMAL)
        assertEquals(1.0f, normal.bitrateScale, 0.001f)
        assertNull(normal.maxFpsCap)
        assertFalse(normal.disableTorch)
        assertFalse(normal.pauseCapture)

        val moderate = ThermalAndPowerManager.calculateMitigation(ThermalLevel.MODERATE)
        assertEquals(0.75f, moderate.bitrateScale, 0.001f)
        assertEquals(24, moderate.maxFpsCap)
        assertFalse(moderate.disableTorch)
        assertFalse(moderate.pauseCapture)

        val severe = ThermalAndPowerManager.calculateMitigation(ThermalLevel.SEVERE)
        assertEquals(0.45f, severe.bitrateScale, 0.001f)
        assertEquals(15, severe.maxFpsCap)
        assertTrue(severe.disableTorch)
        assertTrue(severe.downgradePreset)
        assertFalse(severe.pauseCapture)

        val critical = ThermalAndPowerManager.calculateMitigation(ThermalLevel.CRITICAL)
        assertEquals(0.25f, critical.bitrateScale, 0.001f)
        assertEquals(5, critical.maxFpsCap)
        assertTrue(critical.disableTorch)
        assertTrue(critical.pauseCapture)

        // Bit hızı ölçekleme ve taban koruma kontrolü
        assertEquals(
            6_000_000,
            ThermalAndPowerManager.applyMitigationToBitrate(
                targetBitrateBps = 8_000_000,
                minBitrateBps = 2_000_000,
                action = moderate
            )
        )
        assertEquals(
            2_000_000,
            ThermalAndPowerManager.applyMitigationToBitrate(
                targetBitrateBps = 4_000_000,
                minBitrateBps = 2_000_000,
                action = critical
            )
        )
    }
}
