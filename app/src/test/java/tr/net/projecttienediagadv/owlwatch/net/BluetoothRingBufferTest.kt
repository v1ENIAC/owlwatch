package tr.net.projecttienediagadv.owlwatch.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.FrameHeader
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.FrameType
import tr.net.projecttienediagadv.owlwatch.security.PacketFrameCodec.PacketFrame

class BluetoothRingBufferTest {

    private fun videoFrame(seq: Int, isKeyframe: Boolean): PacketFrame {
        val payload = byteArrayOf(seq.toByte())
        val flags = if (isKeyframe) PacketFrameCodec.FLAG_KEYFRAME else PacketFrameCodec.FLAG_NONE
        return PacketFrame(
            header = FrameHeader(
                frameType = FrameType.VIDEO,
                flags = flags,
                seq = seq,
                timestampUs = seq * 200_000L,
                payloadLength = payload.size
            ),
            payload = payload
        )
    }

    private fun controlFrame(seq: Int): PacketFrame {
        val payload = byteArrayOf(0x01, 0x01)
        return PacketFrame(
            header = FrameHeader(
                frameType = FrameType.CONTROL,
                flags = PacketFrameCodec.FLAG_PRIORITY,
                seq = seq,
                timestampUs = seq * 10_000L,
                payloadLength = payload.size
            ),
            payload = payload
        )
    }

    private fun audioFrame(seq: Int): PacketFrame {
        val payload = byteArrayOf(0x10, 0x20)
        return PacketFrame(
            header = FrameHeader(
                frameType = FrameType.AUDIO,
                flags = PacketFrameCodec.FLAG_NONE,
                seq = seq,
                timestampUs = seq * 20_000L,
                payloadLength = payload.size
            ),
            payload = payload
        )
    }

    @Test
    fun `2-frame ring buffer evicts oldest P-frame on overflow, triggers bitrate drop and requests IDR on drain`() {
        var bitrateDropCalls = 0
        var lastRecommendedScale = 1.0f
        var idrRequestCalls = 0

        val ring = BluetoothVideoRingBuffer(
            onBitrateDropRequested = { _, scale ->
                bitrateDropCalls++
                lastRecommendedScale = scale
            },
            onSocketRecoveredRequestIdr = {
                idrRequestCalls++
            }
        )

        val key0 = videoFrame(seq = 0, isKeyframe = true)
        val p1 = videoFrame(seq = 1, isKeyframe = false)
        val p2 = videoFrame(seq = 2, isKeyframe = false)

        assertFalse(ring.enqueue(key0))
        assertFalse(ring.enqueue(p1))
        assertEquals(2, ring.size())
        assertTrue(ring.isFull())
        assertEquals(0, bitrateDropCalls)

        // 3. kare gelince kapasite 2 olduğu için key0 korunmalı, eski P-frame (p1) atılmalı
        assertTrue(ring.enqueue(p2))
        assertEquals(2, ring.size())
        assertEquals(1L, ring.totalDroppedFrames())
        assertEquals(1, bitrateDropCalls)
        assertTrue(lastRecommendedScale < 1.0f)
        assertTrue(ring.isBackpressureActive())
        assertEquals(0, idrRequestCalls)

        // Kuyruğu boşalt: ilk çıkan key0, ikinci çıkan p2 olmalı (p1 atıldı)
        assertEquals(0, ring.dequeue()?.header?.seq)
        assertEquals(0, idrRequestCalls) // tampon henüz tamamen boşalmadı
        assertEquals(2, ring.dequeue()?.header?.seq)

        // Tampon tamamen boşalınca soket rahatladı -> anlık IDR isteği 1 kez tetiklenmeli
        assertEquals(1, idrRequestCalls)
        assertFalse(ring.isBackpressureActive())
        assertNull(ring.dequeue())
    }

    @Test
    fun `BluetoothPriorityMuxer prioritizes CONTROL and AUDIO frames ahead of VIDEO`() {
        val ring = BluetoothVideoRingBuffer()
        val muxer = BluetoothPriorityMuxer(ring)

        muxer.submit(videoFrame(seq = 10, isKeyframe = true))
        muxer.submit(audioFrame(seq = 20))
        muxer.submit(controlFrame(seq = 30))

        // Öncelik sırası: CONTROL -> AUDIO -> VIDEO
        assertEquals(FrameType.CONTROL, muxer.pollNextToSend()?.header?.frameType)
        assertEquals(FrameType.AUDIO, muxer.pollNextToSend()?.header?.frameType)
        assertEquals(FrameType.VIDEO, muxer.pollNextToSend()?.header?.frameType)
        assertNull(muxer.pollNextToSend())
    }
}
