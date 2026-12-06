package tr.net.projecttienediagadv.owlwatch.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HalfDuplexAudioEngineTest {

    @Test
    fun `toggling talk while listening auto-mutes listen and auto-resumes when talk closes`() {
        val sm = HalfDuplexAudioStateMachine()
        assertEquals(AudioState.IDLE, sm.currentState())

        // 1) Kulaklık aç -> LISTEN_ONLY
        val t1 = sm.toggleListen()
        assertEquals(AudioState.LISTEN_ONLY, t1.newState)
        assertTrue(t1.shouldPlaySpeaker)
        assertFalse(t1.shouldCaptureMic)
        assertFalse(t1.resumeListenAfterTalk)

        // 2) Mikrofon aç -> TALK_ACTIVE, dinleme otomatik susturulur ve resumeListenAfterTalk=true kaydedilir
        val t2 = sm.toggleTalk()
        assertEquals(AudioState.LISTEN_ONLY, t2.previousState)
        assertEquals(AudioState.TALK_ACTIVE, t2.newState)
        assertTrue(t2.shouldCaptureMic)
        assertFalse(t2.shouldPlaySpeaker)
        assertTrue(t2.resumeListenAfterTalk)
        assertTrue(sm.willResumeListenAfterTalk())

        // 3) Mikrofon kapat -> LISTEN_ONLY otomatik geri açılır
        val t3 = sm.toggleTalk()
        assertEquals(AudioState.TALK_ACTIVE, t3.previousState)
        assertEquals(AudioState.LISTEN_ONLY, t3.newState)
        assertFalse(t3.shouldCaptureMic)
        assertTrue(t3.shouldPlaySpeaker)
        assertFalse(t3.resumeListenAfterTalk)
        assertFalse(sm.willResumeListenAfterTalk())
    }

    @Test
    fun `toggling talk from IDLE returns to IDLE when talk closes`() {
        val sm = HalfDuplexAudioStateMachine()

        val t1 = sm.toggleTalk()
        assertEquals(AudioState.TALK_ACTIVE, t1.newState)
        assertFalse(t1.resumeListenAfterTalk)
        assertTrue(t1.shouldCaptureMic)
        assertFalse(t1.shouldPlaySpeaker)

        val t2 = sm.toggleTalk()
        assertEquals(AudioState.IDLE, t2.newState)
        assertFalse(t2.shouldCaptureMic)
        assertFalse(t2.shouldPlaySpeaker)
    }

    @Test
    fun `toggling listen from TALK_ACTIVE switches cleanly to LISTEN_ONLY without overlap`() {
        val sm = HalfDuplexAudioStateMachine()
        sm.toggleListen()
        sm.toggleTalk()
        assertEquals(AudioState.TALK_ACTIVE, sm.currentState())

        // Konuşma aktifken kulaklığa basılırsa çakışmasız biçimde dinlemeye geçer
        val t = sm.toggleListen()
        assertEquals(AudioState.LISTEN_ONLY, t.newState)
        assertFalse(t.shouldCaptureMic)
        assertTrue(t.shouldPlaySpeaker)
        assertFalse(t.resumeListenAfterTalk)

        // Tekrar kulaklığa basılırsa IDLE'a döner
        val tOff = sm.toggleListen()
        assertEquals(AudioState.IDLE, tOff.newState)
    }

    @Test
    fun `DtxSilenceGate suppresses silent 20ms frames and transmits speech frames`() {
        val gate = DtxSilenceGate(silenceRmsThreshold = 200.0, hangoverFrames = 1)
        val silentFrame = ByteArray(HalfDuplexAudioEngine.FRAME_BYTES) // tümü 0
        assertFalse(gate.shouldTransmit(silentFrame))

        // Konuşma seviyesi yüksek PCM-16 çerçevesi (genlik 2000)
        val loudFrame = ByteArray(HalfDuplexAudioEngine.FRAME_BYTES)
        val buf = ByteBuffer.wrap(loudFrame).order(ByteOrder.LITTLE_ENDIAN)
        repeat(HalfDuplexAudioEngine.SAMPLES_PER_FRAME) { buf.putShort(2000) }
        assertTrue(gate.shouldTransmit(loudFrame))

        // 1 kare hangover aktarılır, sonraki sessiz kare bastırılır
        assertTrue(gate.shouldTransmit(silentFrame))
        assertFalse(gate.shouldTransmit(silentFrame))
    }
}
