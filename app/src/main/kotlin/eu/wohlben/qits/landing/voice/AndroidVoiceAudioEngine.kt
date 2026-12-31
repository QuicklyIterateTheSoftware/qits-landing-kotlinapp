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
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * Native Android audio engine for Voice Live (qits-6084):
 * - Capture: `AudioRecord(VOICE_COMMUNICATION, 16 kHz mono PCM16)` emitting 320-sample (640-byte)
 *   chunks with hardware `AcousticEchoCanceler` and `NoiseSuppressor` when available.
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
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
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
            if (minBuf <= 0) {
                throw IllegalStateException("AudioRecord does not support 16 kHz mono PCM16.")
            }
            val bufferSize = maxOf(minBuf * 2, AudioBridgeProtocol.MIC_CHUNK_BYTES * 8)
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

            val sessionId = record.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = runCatching {
                    AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = runCatching {
                    NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }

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

        echoCanceler?.let { runCatching { it.release() } }
        echoCanceler = null
        noiseSuppressor?.let { runCatching { it.release() } }
        noiseSuppressor = null
        audioRecord?.let { runCatching { it.release() } }
        audioRecord = null

        restoreAudioRouting()
    }

    private fun captureLoop(record: AudioRecord, onMicFrame: (ByteArray) -> Unit) {
        val chunk = ByteArray(AudioBridgeProtocol.MIC_CHUNK_BYTES)
        var filled = 0
        while (!stopped.get()) {
            val read = try {
                record.read(chunk, filled, chunk.size - filled)
            } catch (e: Exception) {
                log("voice: AudioRecord.read failed: ${e.message}")
                break
            }
            if (read < 0) {
                if (!stopped.get()) log("voice: AudioRecord.read error $read")
                break
            }
            if (read == 0) continue
            filled += read
            if (filled == chunk.size) {
                filled = 0
                if (!stopped.get()) {
                    onMicFrame(chunk.copyOf())
                }
            }
        }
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
