package eu.wohlben.qits.landing.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.os.Build
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * Native Android audio engine for Voice Live (qits-6084):
 * - Capture: `AudioRecord(VOICE_COMMUNICATION, 16 kHz mono PCM16)` emitting 320-sample (640-byte)
 *   chunks with hardware `AcousticEchoCanceler` and `AutomaticGainControl` when available.
 * - Playback: `AudioTrack(USAGE_VOICE_COMMUNICATION, CONTENT_TYPE_SPEECH, MODE_STREAM, LOW_LATENCY)`
 *   at the negotiated `JETSKI-AUDIO/1` rate on a dedicated playback thread, with instant barge-in
 *   clear (`pause(); flush(); play()`).
 * - Routing: `MODE_IN_COMMUNICATION`, `AudioFocusRequest`, built-in speaker default when no
 *   Bluetooth/wired headset is connected, restoring prior mode/device/focus on [stop].
 */
class AndroidVoiceAudioEngine(
    context: Context,
    private val log: (String) -> Unit = {},
) : VoiceAudioEngine {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val stopped = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null
    private var usedCommunicationDevice = false
    private var usedLegacySpeakerphone = false
    private var previousSpeakerphoneOn = false

    private var audioRecord: AudioRecord? = null
    private var captureEffects: VoiceCaptureEffects? = null
    private var captureThread: Thread? = null

    private val trackRwLock = ReentrantReadWriteLock()
    private val trackControlLock = Any()
    private var audioTrack: AudioTrack? = null
    private var speakerSampleRate: Int = 0

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val playbackQueue = ArrayDeque<ByteArray>()
    private val playbackGeneration = AtomicLong(0L)
    private var playbackThread: Thread? = null

    @SuppressLint("MissingPermission")
    override fun start(onMicFrame: (ByteArray) -> Unit) {
        if (!started.compareAndSet(false, true)) return
        stopped.set(false)
        try {
            configureAudioRouting()

            val minBuf = AudioRecord.getMinBufferSize(
                AudioBridgeProtocol.MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = computeMicBufferSizeBytes(minBuf)
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AudioBridgeProtocol.MIC_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IllegalStateException("Microphone failed to initialize.")
            }
            audioRecord = record

            captureEffects = VoiceCaptureEffects.attach(
                sessionId = record.audioSessionId,
                factory = AndroidVoiceCaptureEffectFactory,
                log = log,
            )

            record.startRecording()

            captureThread = thread(name = "qits-voice-mic", isDaemon = true) {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                captureLoop(record, onMicFrame)
            }
            playbackThread = thread(name = "qits-voice-speaker", isDaemon = true) {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                playbackLoop()
            }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    override fun configureSpeaker(sampleRate: Int) {
        if (stopped.get()) return
        // Unblock any active write before taking the write lock.
        val existing = audioTrack
        if (existing != null && speakerSampleRate == sampleRate && existing.state == AudioTrack.STATE_INITIALIZED) {
            return
        }
        playbackGeneration.incrementAndGet()
        queueLock.withLock { playbackQueue.clear() }
        existing?.let {
            synchronized(trackControlLock) {
                runCatching {
                    it.pause()
                    it.flush()
                }
            }
        }

        trackRwLock.write {
            if (stopped.get()) return
            if (audioTrack != null && speakerSampleRate == sampleRate) return
            releaseTrackLocked()

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                throw IllegalStateException("AudioTrack does not support $sampleRate Hz mono PCM16.")
            }
            val bufferSize = maxOf(minBuf * 2, (sampleRate / 10) * 2)
            val track = AudioTrack.Builder()
                .setAudioAttributes(voiceAudioAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                throw IllegalStateException("Speaker failed to initialize at $sampleRate Hz.")
            }
            track.play()
            audioTrack = track
            speakerSampleRate = sampleRate
        }
    }

    override fun writeSpeaker(pcm16le: ByteArray) {
        if (stopped.get() || pcm16le.isEmpty()) return
        queueLock.withLock {
            if (stopped.get()) return
            while (playbackQueue.size >= MAX_QUEUED_CHUNKS) {
                playbackQueue.removeFirst()
            }
            playbackQueue.addLast(pcm16le)
            queueNotEmpty.signalAll()
        }
    }

    override fun clearSpeaker() {
        playbackGeneration.incrementAndGet()
        queueLock.withLock {
            playbackQueue.clear()
        }
        trackRwLock.read {
            val track = audioTrack ?: return
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                synchronized(trackControlLock) {
                    runCatching {
                        track.pause()
                        track.flush()
                        track.play()
                    }
                }
            }
        }
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        playbackGeneration.incrementAndGet()

        queueLock.withLock {
            playbackQueue.clear()
            queueNotEmpty.signalAll()
        }

        // Unblock any active capture or playback reads/writes immediately.
        audioRecord?.let { runCatching { it.stop() } }
        audioTrack?.let {
            synchronized(trackControlLock) {
                runCatching {
                    it.pause()
                    it.flush()
                    it.stop()
                }
            }
        }

        captureThread?.let { runCatching { it.join(500) } }
        captureThread = null
        playbackThread?.let { runCatching { it.join(500) } }
        playbackThread = null

        trackRwLock.write {
            releaseTrackLocked()
        }

        captureEffects?.release()
        captureEffects = null
        audioRecord?.let { runCatching { it.release() } }
        audioRecord = null

        restoreAudioRouting()
    }

    private fun captureLoop(record: AudioRecord, onMicFrame: (ByteArray) -> Unit) {
        pumpMicCapture(
            isStopped = { stopped.get() },
            readInto = { buffer, offset, length ->
                record.read(buffer, offset, length, AudioRecord.READ_BLOCKING)
            },
            onMicFrame = onMicFrame,
            log = log,
        )
    }

    private fun playbackLoop() {
        while (!stopped.get()) {
            val item: Pair<ByteArray, Long>? = queueLock.withLock {
                while (!stopped.get() && playbackQueue.isEmpty()) {
                    try {
                        queueNotEmpty.await()
                    } catch (_: InterruptedException) {
                        return@withLock null
                    }
                }
                if (stopped.get() || playbackQueue.isEmpty()) {
                    null
                } else {
                    playbackQueue.removeFirst() to playbackGeneration.get()
                }
            }
            val (chunk, generation) = item ?: break
            trackRwLock.read {
                val track = audioTrack ?: return@read
                if (stopped.get() || generation != playbackGeneration.get()) return@read
                var offset = 0
                while (offset < chunk.size && !stopped.get() && generation == playbackGeneration.get()) {
                    val toWrite = minOf(WRITE_SLICE_BYTES, chunk.size - offset)
                    val written = try {
                        track.write(chunk, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                    } catch (e: Exception) {
                        log("voice: AudioTrack.write failed: ${e.message}")
                        break
                    }
                    if (written <= 0) break
                    offset += written
                }
            }
        }
    }

    private fun releaseTrackLocked() {
        audioTrack?.let {
            runCatching {
                it.pause()
                it.flush()
                it.release()
            }
        }
        audioTrack = null
        speakerSampleRate = 0
    }

    private fun configureAudioRouting() {
        val manager = audioManager ?: return
        previousAudioMode = manager.mode
        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(voiceAudioAttributes())
            .setOnAudioFocusChangeListener {}
            .build()
        audioFocusRequest = focusReq
        runCatching { manager.requestAudioFocus(focusReq) }
        runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }

        if (!hasHeadsetConnected(manager)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    usedCommunicationDevice = runCatching { manager.setCommunicationDevice(speaker) }.getOrDefault(false)
                }
            } else {
                @Suppress("DEPRECATION")
                previousSpeakerphoneOn = manager.isSpeakerphoneOn
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = true
                usedLegacySpeakerphone = true
            }
        }
    }

    private fun restoreAudioRouting() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (usedCommunicationDevice) {
                usedCommunicationDevice = false
                runCatching { manager.clearCommunicationDevice() }
            }
        } else {
            if (usedLegacySpeakerphone) {
                usedLegacySpeakerphone = false
                @Suppress("DEPRECATION")
                runCatching { manager.isSpeakerphoneOn = previousSpeakerphoneOn }
            }
        }
        runCatching { manager.mode = previousAudioMode }
        audioFocusRequest?.let { req ->
            audioFocusRequest = null
            runCatching { manager.abandonAudioFocusRequest(req) }
        }
    }

    private fun hasHeadsetConnected(manager: AudioManager): Boolean {
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                -> true

                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    private fun voiceAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private companion object {
        const val MAX_QUEUED_CHUNKS = 200
        const val WRITE_SLICE_BYTES = 1920 // 40 ms at 24 kHz mono PCM16
    }
}

internal interface VoiceCaptureEffect {
    fun setEnabled(enabled: Boolean): Int
    fun release()
}

internal interface VoiceCaptureEffectFactory {
    fun isAecAvailable(): Boolean
    fun createAec(audioSessionId: Int): VoiceCaptureEffect?
    fun isAgcAvailable(): Boolean
    fun createAgc(audioSessionId: Int): VoiceCaptureEffect?
}

internal object AndroidVoiceCaptureEffectFactory : VoiceCaptureEffectFactory {
    override fun isAecAvailable(): Boolean = AcousticEchoCanceler.isAvailable()

    override fun createAec(audioSessionId: Int): VoiceCaptureEffect? =
        AcousticEchoCanceler.create(audioSessionId)?.asVoiceCaptureEffect()

    override fun isAgcAvailable(): Boolean = AutomaticGainControl.isAvailable()

    override fun createAgc(audioSessionId: Int): VoiceCaptureEffect? =
        AutomaticGainControl.create(audioSessionId)?.asVoiceCaptureEffect()

    private fun AudioEffect.asVoiceCaptureEffect(): VoiceCaptureEffect =
        object : VoiceCaptureEffect {
            override fun setEnabled(enabled: Boolean): Int = this@asVoiceCaptureEffect.setEnabled(enabled)
            override fun release() = this@asVoiceCaptureEffect.release()
        }
}

internal class VoiceCaptureEffects private constructor(
    echoCanceler: VoiceCaptureEffect?,
    automaticGainControl: VoiceCaptureEffect?,
    private val log: (String) -> Unit,
) {
    private val echoCancelerRef = AtomicReference(echoCanceler)
    private val automaticGainControlRef = AtomicReference(automaticGainControl)

    val hasEchoCanceler: Boolean get() = echoCancelerRef.get() != null
    val hasAutomaticGainControl: Boolean get() = automaticGainControlRef.get() != null

    fun release() {
        echoCancelerRef.getAndSet(null)?.let { effect ->
            runCatching { effect.release() }.onFailure { e ->
                log("voice: AcousticEchoCanceler.release failed: ${e.message}")
            }
        }
        automaticGainControlRef.getAndSet(null)?.let { effect ->
            runCatching { effect.release() }.onFailure { e ->
                log("voice: AutomaticGainControl.release failed: ${e.message}")
            }
        }
    }

    companion object {
        // Matches android.media.audiofx.AudioEffect.SUCCESS without touching Android stubs in JVM tests.
        private const val EFFECT_SUCCESS = 0

        fun attach(
            sessionId: Int,
            factory: VoiceCaptureEffectFactory = AndroidVoiceCaptureEffectFactory,
            log: (String) -> Unit = {},
        ): VoiceCaptureEffects {
            val aec = attachOne(
                name = "AcousticEchoCanceler",
                isAvailable = factory::isAecAvailable,
                create = { factory.createAec(sessionId) },
                log = log,
            )
            val agc = attachOne(
                name = "AutomaticGainControl",
                isAvailable = factory::isAgcAvailable,
                create = { factory.createAgc(sessionId) },
                log = log,
            )
            return VoiceCaptureEffects(
                echoCanceler = aec,
                automaticGainControl = agc,
                log = log,
            )
        }

        private fun attachOne(
            name: String,
            isAvailable: () -> Boolean,
            create: () -> VoiceCaptureEffect?,
            log: (String) -> Unit,
        ): VoiceCaptureEffect? {
            val available = try {
                isAvailable()
            } catch (e: Exception) {
                log("voice: $name.isAvailable failed: ${e.message}")
                return null
            }
            if (!available) return null

            val effect = try {
                create()
            } catch (e: Exception) {
                log("voice: $name.create failed: ${e.message}")
                return null
            }
            if (effect == null) {
                log("voice: $name.create returned null")
                return null
            }

            val status = try {
                effect.setEnabled(true)
            } catch (e: Exception) {
                runCatching { effect.release() }
                log("voice: $name.setEnabled failed: ${e.message}")
                return null
            }
            if (status != EFFECT_SUCCESS) {
                runCatching { effect.release() }
                log("voice: $name.setEnabled returned $status")
                return null
            }
            return effect
        }
    }
}

internal fun computeMicBufferSizeBytes(
    minBufferSize: Int,
    chunkBytes: Int = AudioBridgeProtocol.MIC_CHUNK_BYTES,
): Int {
    if (minBufferSize <= 0) {
        throw IllegalStateException("AudioRecord does not support 16 kHz mono PCM16.")
    }
    require(chunkBytes > 0) { "chunkBytes must be positive, got $chunkBytes" }
    val raw = maxOf(minBufferSize * 2, chunkBytes * 8)
    return if ((raw and 1) == 0) raw else raw + 1
}

internal fun pumpMicCapture(
    isStopped: () -> Boolean,
    readInto: (buffer: ByteArray, offset: Int, length: Int) -> Int,
    onMicFrame: (ByteArray) -> Unit,
    log: (String) -> Unit = {},
    chunkBytes: Int = AudioBridgeProtocol.MIC_CHUNK_BYTES,
) {
    require(chunkBytes > 0) { "chunkBytes must be positive, got $chunkBytes" }
    val chunk = ByteArray(chunkBytes)
    var filled = 0
    while (!isStopped()) {
        val read = try {
            readInto(chunk, filled, chunk.size - filled)
        } catch (e: Exception) {
            if (!isStopped()) log("voice: AudioRecord.read failed: ${e.message}")
            break
        }
        if (read < 0) {
            if (!isStopped()) log("voice: AudioRecord.read error $read")
            break
        }
        if (read == 0) continue
        filled += read
        if (filled == chunk.size) {
            filled = 0
            if (!isStopped()) {
                onMicFrame(chunk.copyOf())
            }
        }
    }
}
