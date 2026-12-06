package tr.net.projecttienediagadv.owlwatch.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Yarı-çift yönlü (çakışmasız) ses akışı durumları.
 */
enum class AudioState {
    /** Hem mikrofon hem hoparlör kapalı. */
    IDLE,

    /** Yalnızca dinleme (Kulaklık) etkin; mikrofon kapalı. */
    LISTEN_ONLY,

    /** Yalnızca konuşma (Mikrofon — Aç/Kapa toggle) etkin; dinleme susturulmuş. */
    TALK_ACTIVE
}

/**
 * [HalfDuplexAudioStateMachine] üzerindeki her geçişin deterministik özeti.
 */
data class AudioTransition(
    val previousState: AudioState,
    val newState: AudioState,
    val resumeListenAfterTalk: Boolean,
    val shouldCaptureMic: Boolean,
    val shouldPlaySpeaker: Boolean
)

/**
 * Saf Kotlin yarı-çift yönlü (half-duplex) ses durum makinesi.
 *
 * Kurallar:
 * - Mikrofon ([toggleTalk]) açıldığında [AudioState.LISTEN_ONLY] aktifse
 *   `resumeListenAfterTalk = true` kaydedilip dinleme otomatik susturulur.
 * - Mikrofon ([toggleTalk]) kapatıldığında `resumeListenAfterTalk == true` ise
 *   [AudioState.LISTEN_ONLY] durumuna otomatik geri dönülür; aksi halde [AudioState.IDLE].
 * - Kulaklık ([toggleListen]) `IDLE <-> LISTEN_ONLY` geçişi yapar; `TALK_ACTIVE` iken
 *   basılırsa çakışmayı önlemek için konuşmayı kapatıp `LISTEN_ONLY` durumuna geçer.
 */
class HalfDuplexAudioStateMachine(
    private val onTransition: ((AudioTransition) -> Unit)? = null
) {
    private val lock = Any()

    private var state: AudioState = AudioState.IDLE
    private var resumeListenFlag: Boolean = false

    fun currentState(): AudioState = synchronized(lock) { state }

    fun willResumeListenAfterTalk(): Boolean = synchronized(lock) { resumeListenFlag }

    fun toggleListen(): AudioTransition {
        val transition = synchronized(lock) {
            val prev = state
            val next = when (prev) {
                AudioState.IDLE -> {
                    resumeListenFlag = false
                    AudioState.LISTEN_ONLY
                }

                AudioState.LISTEN_ONLY -> {
                    resumeListenFlag = false
                    AudioState.IDLE
                }

                AudioState.TALK_ACTIVE -> {
                    // Çakışmasız yarı-çift yönlü kuralı: konuşma kapanır, dinleme açılır.
                    resumeListenFlag = false
                    AudioState.LISTEN_ONLY
                }
            }
            state = next
            buildTransitionLocked(prev, next)
        }
        onTransition?.invoke(transition)
        return transition
    }

    fun toggleTalk(): AudioTransition {
        val transition = synchronized(lock) {
            val prev = state
            val next = when (prev) {
                AudioState.IDLE -> {
                    resumeListenFlag = false
                    AudioState.TALK_ACTIVE
                }

                AudioState.LISTEN_ONLY -> {
                    // Dinleme aktifken konuşma açıldı -> sustur ve dönüş için işaretle.
                    resumeListenFlag = true
                    AudioState.TALK_ACTIVE
                }

                AudioState.TALK_ACTIVE -> {
                    val resume = resumeListenFlag
                    resumeListenFlag = false
                    if (resume) AudioState.LISTEN_ONLY else AudioState.IDLE
                }
            }
            state = next
            buildTransitionLocked(prev, next)
        }
        onTransition?.invoke(transition)
        return transition
    }

    fun reset(): AudioTransition {
        val transition = synchronized(lock) {
            val prev = state
            state = AudioState.IDLE
            resumeListenFlag = false
            buildTransitionLocked(prev, AudioState.IDLE)
        }
        onTransition?.invoke(transition)
        return transition
    }

    private fun buildTransitionLocked(prev: AudioState, next: AudioState): AudioTransition =
        AudioTransition(
            previousState = prev,
            newState = next,
            resumeListenAfterTalk = resumeListenFlag,
            shouldCaptureMic = next == AudioState.TALK_ACTIVE,
            shouldPlaySpeaker = next == AudioState.LISTEN_ONLY
        )
}

/**
 * 16 kHz mono 20 ms PCM-16 çerçeveleri için DTX (Discontinuous Transmission) sessizlik kapısı.
 * RMS genliği eşik altındaysa (hangover süresi geçtikten sonra) paket gönderimini bastırır.
 */
class DtxSilenceGate(
    private val silenceRmsThreshold: Double = DEFAULT_SILENCE_RMS_THRESHOLD,
    private val hangoverFrames: Int = DEFAULT_HANGOVER_FRAMES
) {
    private var remainingHangover: Int = 0

    fun shouldTransmit(pcm16LeFrame: ByteArray, length: Int = pcm16LeFrame.size): Boolean {
        val rms = computePcm16Rms(pcm16LeFrame, length)
        return if (rms >= silenceRmsThreshold) {
            remainingHangover = hangoverFrames
            true
        } else if (remainingHangover > 0) {
            remainingHangover--
            true
        } else {
            false
        }
    }

    fun reset() {
        remainingHangover = 0
    }

    companion object {
        const val DEFAULT_SILENCE_RMS_THRESHOLD = 220.0
        const val DEFAULT_HANGOVER_FRAMES = 5 // 5 x 20ms = 100ms konuşma kuyruğu

        fun computePcm16Rms(pcm16Le: ByteArray, length: Int = pcm16Le.size): Double {
            val sampleCount = minOf(pcm16Le.size, length) / 2
            if (sampleCount <= 0) return 0.0
            val buf = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until sampleCount) {
                val s = buf.short.toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / sampleCount)
        }
    }
}

/**
 * Android `AudioRecord` (`VOICE_COMMUNICATION` + `AcousticEchoCanceler` + `NoiseSuppressor`)
 * ve `AudioTrack` (16 kHz mono, 20 ms çerçeve, DTX sessizlik eşiği) sarmalayıcısı.
 */
class HalfDuplexAudioEngine(
    private val listener: AudioEngineListener,
    silenceRmsThreshold: Double = DtxSilenceGate.DEFAULT_SILENCE_RMS_THRESHOLD
) : Closeable {

    interface AudioEngineListener {
        fun onAudioStateChanged(transition: AudioTransition)
        fun onCapturedAudioFrame(pcm16Frame: ByteArray, timestampUs: Long)
        fun onAudioError(error: Throwable)
    }

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val captureRunning = AtomicBoolean(false)

    private val dtxGate = DtxSilenceGate(silenceRmsThreshold = silenceRmsThreshold)
    val stateMachine = HalfDuplexAudioStateMachine { transition ->
        applyHardwareState(transition)
        listener.onAudioStateChanged(transition)
    }

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null
    private var captureThread: Thread? = null

    fun currentState(): AudioState = stateMachine.currentState()

    fun toggleListen(): AudioTransition {
        check(!closed.get()) { "HalfDuplexAudioEngine kapatılmış." }
        return stateMachine.toggleListen()
    }

    fun toggleTalk(): AudioTransition {
        check(!closed.get()) { "HalfDuplexAudioEngine kapatılmış." }
        return stateMachine.toggleTalk()
    }

    /**
     * Ağdan gelen 16 kHz mono PCM-16 ses çerçevesini oynatır.
     * Yalnızca [AudioState.LISTEN_ONLY] durumunda ses çıkışı verir (çakışmasız).
     */
    fun feedIncomingAudioPcm(pcm16Frame: ByteArray) {
        if (closed.get() || stateMachine.currentState() != AudioState.LISTEN_ONLY) return
        val track = synchronized(lock) { audioTrack } ?: return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.write(pcm16Frame, 0, pcm16Frame.size, AudioTrack.WRITE_NON_BLOCKING)
            }
        }.onFailure { listener.onAudioError(it) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stateMachine.reset()
        synchronized(lock) {
            stopCaptureLocked()
            stopPlaybackLocked()
        }
    }

    private fun applyHardwareState(transition: AudioTransition) {
        synchronized(lock) {
            if (!transition.shouldPlaySpeaker) {
                stopPlaybackLocked()
            }
            if (!transition.shouldCaptureMic) {
                stopCaptureLocked()
            }
            if (transition.shouldPlaySpeaker) {
                startPlaybackLocked()
            }
            if (transition.shouldCaptureMic) {
                startCaptureLocked()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureLocked() {
        if (captureRunning.get()) return
        runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IllegalStateException("AudioRecord başlatılamadı.")
            }

            val sessionId = record.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }

            dtxGate.reset()
            audioRecord = record
            captureRunning.set(true)
            record.startRecording()

            captureThread = Thread({
                val frameBuf = ByteArray(FRAME_BYTES)
                while (captureRunning.get() && !closed.get()) {
                    val read = record.read(frameBuf, 0, FRAME_BYTES)
                    if (read == FRAME_BYTES && dtxGate.shouldTransmit(frameBuf, read)) {
                        val copy = frameBuf.copyOf()
                        listener.onCapturedAudioFrame(copy, System.nanoTime() / 1000L)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "OwlwatchAudioCapture").apply {
                isDaemon = true
                start()
            }
        }.onFailure {
            stopCaptureLocked()
            listener.onAudioError(it)
        }
    }

    private fun stopCaptureLocked() {
        captureRunning.set(false)
        captureThread?.interrupt()
        captureThread = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        }
        audioRecord = null
    }

    private fun startPlaybackLocked() {
        if (audioTrack != null) return
        runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            track.play()
            audioTrack = track
        }.onFailure {
            stopPlaybackLocked()
            listener.onAudioError(it)
        }
    }

    private fun stopPlaybackLocked() {
        runCatching {
            audioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.release()
            }
        }
        audioTrack = null
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_DURATION_MS = 20
        const val SAMPLES_PER_FRAME = (SAMPLE_RATE_HZ * FRAME_DURATION_MS) / 1000 // 320
        const val BYTES_PER_SAMPLE = 2 // PCM 16-bit
        const val FRAME_BYTES = SAMPLES_PER_FRAME * BYTES_PER_SAMPLE // 640 bayt
    }
}
