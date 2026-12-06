package tr.net.projecttienediagadv.owlwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.CodecDescriptor
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.OemFamily
import tr.net.projecttienediagadv.owlwatch.core.DeviceCapabilities.VideoSize

class DeviceCapabilitiesTest {

    @Test
    fun `resolveOemFamily detects Xiaomi Redmi and POCO variants`() {
        assertEquals(OemFamily.XIAOMI, DeviceCapabilities.resolveOemFamily("Xiaomi", "Xiaomi"))
        assertEquals(OemFamily.XIAOMI, DeviceCapabilities.resolveOemFamily("Xiaomi", "Redmi"))
        assertEquals(OemFamily.XIAOMI, DeviceCapabilities.resolveOemFamily("POCO", "poco"))
    }

    @Test
    fun `resolveOemFamily detects Samsung and Infinix`() {
        assertEquals(OemFamily.SAMSUNG, DeviceCapabilities.resolveOemFamily("samsung", "samsung"))
        assertEquals(OemFamily.INFINIX, DeviceCapabilities.resolveOemFamily("INFINIX MOBILITY LIMITED", "Infinix"))
        assertEquals(OemFamily.INFINIX, DeviceCapabilities.resolveOemFamily("Transsion", "Infinix"))
    }

    @Test
    fun `resolveOemFamily falls back to OTHER for unknown or blank inputs`() {
        assertEquals(OemFamily.OTHER, DeviceCapabilities.resolveOemFamily("Google", "google"))
        assertEquals(OemFamily.OTHER, DeviceCapabilities.resolveOemFamily(null, null))
        assertEquals(OemFamily.OTHER, DeviceCapabilities.resolveOemFamily("", "  "))
    }

    @Test
    fun `selectBestVideoProfile picks highest resolution and highest upper FPS`() {
        val sizes = listOf(
            VideoSize(1280, 720),
            VideoSize(1920, 1080),
            VideoSize(3840, 2160)
        )
        val fpsRanges = listOf(15 to 30, 30 to 60, 24 to 24)

        val result = DeviceCapabilities.selectBestVideoProfile(sizes, fpsRanges)

        assertEquals(VideoSize(3840, 2160), result?.first)
        assertEquals(60, result?.second)
    }

    @Test
    fun `selectBestVideoProfile respects pixel cap and handles empty sizes`() {
        val sizes = listOf(
            VideoSize(1280, 720),
            VideoSize(1920, 1080),
            VideoSize(3840, 2160)
        )
        val capped = DeviceCapabilities.selectBestVideoProfile(
            sizes = sizes,
            fpsRanges = emptyList(),
            maxAllowedPixels = 1920L * 1080L
        )
        assertEquals(VideoSize(1920, 1080), capped?.first)
        assertEquals(30, capped?.second)

        assertNull(DeviceCapabilities.selectBestVideoProfile(emptyList(), listOf(30 to 30)))
    }

    @Test
    fun `evaluateCodecSupport prefers hardware H265 when both encoder and decoder are hardware`() {
        val codecs = listOf(
            CodecDescriptor("c2.qti.hevc.encoder", true, true, listOf("video/hevc")),
            CodecDescriptor("c2.qti.hevc.decoder", false, true, listOf("video/hevc")),
            CodecDescriptor("c2.qti.avc.encoder", true, true, listOf("video/avc")),
            CodecDescriptor("c2.qti.avc.decoder", false, true, listOf("video/avc"))
        )

        val support = DeviceCapabilities.evaluateCodecSupport(codecs)

        assertTrue(support.hasHardwareH265Encoder)
        assertTrue(support.hasHardwareH265Decoder)
        assertTrue(support.hasHardwareH264Encoder)
        assertTrue(support.hasHardwareH264Decoder)
        assertEquals("video/hevc", support.preferredVideoMime)
    }

    @Test
    fun `evaluateCodecSupport ignores software codecs and falls back to hardware H264`() {
        val codecs = listOf(
            CodecDescriptor("c2.android.hevc.encoder", true, true, listOf("video/hevc")),
            CodecDescriptor("OMX.google.hevc.decoder", false, false, listOf("video/hevc")),
            CodecDescriptor("c2.mtk.avc.encoder", true, true, listOf("video/avc")),
            CodecDescriptor("c2.mtk.avc.decoder", false, true, listOf("video/avc"))
        )

        val support = DeviceCapabilities.evaluateCodecSupport(codecs)

        assertFalse(support.hasHardwareH265Encoder)
        assertFalse(support.hasHardwareH265Decoder)
        assertTrue(support.hasHardwareH264Encoder)
        assertTrue(support.hasHardwareH264Decoder)
        assertEquals("video/avc", support.preferredVideoMime)
        assertEquals(listOf("c2.mtk.avc.encoder"), support.hardwareEncoders)
    }
}
