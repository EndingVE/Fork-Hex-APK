package ly.anoma.hex.sensory

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure JVM DSP synthesizer producing deterministic 44.1 kHz 16-bit mono RIFF/WAVE key sounds.
 * Returns an empty [ByteArray] for [SoundProfile.Off].
 */
object KeySoundSynth {
    const val SAMPLE_RATE = 44_100
    const val HEADER_BYTES = 44
    const val MIN_DURATION_MS = 22
    const val MAX_DURATION_MS = 38

    private data class SynthParams(
        val durationMs: Int,
        val bodyFreqHz: Double,
        val transientFreqHz: Double,
        val bodyDecay: Double,
        val transientDecay: Double,
        val noiseMix: Double,
        val noiseDecay: Double,
        val attackMs: Double,
    )

    internal fun isDeepRole(role: KeyRole): Boolean = when (role) {
        KeyRole.Modifier, KeyRole.Space, KeyRole.Enter, KeyRole.Delete, KeyRole.WordDelete -> true
        KeyRole.Letter, KeyRole.LongPress, KeyRole.Emoji, KeyRole.Action -> false
    }

    fun generateWav(profile: SoundProfile, role: KeyRole): ByteArray {
        if (profile == SoundProfile.Off || profile == SoundProfile.System) return ByteArray(0)

        val deep = isDeepRole(role)
        val pitchScale = if (deep) 0.82 else 1.0
        val params = when (profile) {
            SoundProfile.Off, SoundProfile.System -> return ByteArray(0)
            SoundProfile.Thock -> SynthParams(
                durationMs = if (deep) 37 else 34,
                bodyFreqHz = 190.0 * pitchScale,
                transientFreqHz = 420.0 * pitchScale,
                bodyDecay = 125.0,
                transientDecay = 360.0,
                noiseMix = 0.28,
                noiseDecay = 420.0,
                attackMs = 1.2,
            )
            SoundProfile.SoftClick -> SynthParams(
                durationMs = if (deep) 27 else 24,
                bodyFreqHz = 520.0 * pitchScale,
                transientFreqHz = 920.0 * pitchScale,
                bodyDecay = 210.0,
                transientDecay = 450.0,
                noiseMix = 0.22,
                noiseDecay = 520.0,
                attackMs = 0.7,
            )
            SoundProfile.Typewriter -> SynthParams(
                durationMs = if (deep) 33 else 30,
                bodyFreqHz = 340.0 * pitchScale,
                transientFreqHz = 2200.0 * pitchScale,
                bodyDecay = 165.0,
                transientDecay = 540.0,
                noiseMix = 0.45,
                noiseDecay = 480.0,
                attackMs = 0.5,
            )
        }

        val numSamples = ((SAMPLE_RATE * params.durationMs) / 1000).coerceIn(
            (SAMPLE_RATE * MIN_DURATION_MS) / 1000,
            (SAMPLE_RATE * MAX_DURATION_MS) / 1000,
        )
        val raw = DoubleArray(numSamples)
        var seed = (profile.ordinal + 1).toLong() * 0x61C8864680B583EBL xor
            (if (deep) 0x517CC1B727220A95L else 0x243F6A8885A308D3L) xor
            role.ordinal.toLong()
        if (seed == 0L) seed = 0x123456789ABCDEFL

        val attackSec = params.attackMs / 1000.0
        val tailSamples = (SAMPLE_RATE * 0.003).coerceAtLeast(16.0)
        var peak = 0.0

        for (i in 0 until numSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val attack = if (t < attackSec) t / attackSec else 1.0
            val tail = if (i > numSamples - tailSamples) (numSamples - i) / tailSamples else 1.0

            // Xorshift64 deterministic noise in [-1, 1]
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 7)
            seed = seed xor (seed shl 17)
            val noise = ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) * 2.0 - 1.0

            val body = sin(2.0 * PI * params.bodyFreqHz * t) * exp(-params.bodyDecay * t)
            val transient = sin(2.0 * PI * params.transientFreqHz * t) * exp(-params.transientDecay * t)
            val filteredNoise = noise * exp(-params.noiseDecay * t)

            val sample = (0.62 * body + 0.38 * transient + params.noiseMix * filteredNoise) * attack * tail
            raw[i] = sample
            val mag = abs(sample)
            if (mag > peak) peak = mag
        }

        val gain = if (peak > 1e-6) (0.78 * Short.MAX_VALUE) / peak else 0.0
        val dataSize = numSamples * 2
        val wav = ByteArray(HEADER_BYTES + dataSize)
        writeWavHeader(wav, dataSize)

        var offset = HEADER_BYTES
        for (i in 0 until numSamples) {
            val pcm = (raw[i] * gain).roundToInt().coerceIn(-32766, 32766)
            wav[offset++] = (pcm and 0xFF).toByte()
            wav[offset++] = ((pcm ushr 8) and 0xFF).toByte()
        }
        return wav
    }

    private fun writeWavHeader(out: ByteArray, dataSize: Int) {
        val totalMinus8 = 36 + dataSize
        val byteRate = SAMPLE_RATE * 2
        // "RIFF"
        out[0] = 'R'.code.toByte()
        out[1] = 'I'.code.toByte()
        out[2] = 'F'.code.toByte()
        out[3] = 'F'.code.toByte()
        writeIntLE(out, 4, totalMinus8)
        // "WAVE"
        out[8] = 'W'.code.toByte()
        out[9] = 'A'.code.toByte()
        out[10] = 'V'.code.toByte()
        out[11] = 'E'.code.toByte()
        // "fmt "
        out[12] = 'f'.code.toByte()
        out[13] = 'm'.code.toByte()
        out[14] = 't'.code.toByte()
        out[15] = ' '.code.toByte()
        writeIntLE(out, 16, 16) // PCM fmt chunk size
        writeShortLE(out, 20, 1) // PCM format
        writeShortLE(out, 22, 1) // Mono
        writeIntLE(out, 24, SAMPLE_RATE)
        writeIntLE(out, 28, byteRate)
        writeShortLE(out, 32, 2) // BlockAlign
        writeShortLE(out, 34, 16) // BitsPerSample
        // "data"
        out[36] = 'd'.code.toByte()
        out[37] = 'a'.code.toByte()
        out[38] = 't'.code.toByte()
        out[39] = 'a'.code.toByte()
        writeIntLE(out, 40, dataSize)
    }

    private fun writeIntLE(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}

/** Pure playback policy helpers for [KeySoundEngine]. */
internal object KeySoundPolicy {
    const val DEFAULT_VOLUME = 0.55f

    fun clampVolume(volume: Float): Float =
        if (volume.isNaN()) DEFAULT_VOLUME else volume.coerceIn(0f, 1f)

    fun shouldPlay(
        released: Boolean,
        profile: SoundProfile,
        hasAudioManager: Boolean,
        ringerMode: Int,
        volume: Float,
    ): Boolean {
        if (released || profile == SoundProfile.Off || profile == SoundProfile.System) return false
        if (hasAudioManager && ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        return clampVolume(volume) > 0f
    }
}

/**
 * Non-blocking synthesized key sound player backed by a lazily initialized [SoundPool].
 * Respects device ringer mode and plays subtle pitch jitter per keystroke.
 */
class KeySoundEngine(context: Context) {
    private data class SoundVariant(val profile: SoundProfile, val deep: Boolean)

    private val appContext = context.applicationContext
    private val audioManager: AudioManager? = runCatching {
        appContext.getSystemService(AudioManager::class.java)
    }.getOrNull()

    private val lock = Any()
    private val initStarted = AtomicBoolean(false)
    private val soundIds = ConcurrentHashMap<SoundVariant, Int>()
    private val soundFiles = ConcurrentHashMap<Int, File>()
    private val loadedIds = ConcurrentHashMap.newKeySet<Int>()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hex key sound").apply { isDaemon = true }
    }

    @Volatile
    private var ringerMode: Int = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

    @Volatile
    private var receiverRegistered = false

    private val ringerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.RINGER_MODE_CHANGED_ACTION) {
                ringerMode = intent.getIntExtra(
                    AudioManager.EXTRA_RINGER_MODE,
                    audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL,
                )
            }
        }
    }

    @Volatile
    private var soundPool: SoundPool? = null

    @Volatile
    private var released = false

    init {
        registerRingerReceiver()
    }

    private fun registerRingerReceiver() {
        if (receiverRegistered || released) return
        val filter = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(ringerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(ringerReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    fun play(role: KeyRole, profile: SoundProfile, volume: Float) {
        if (!KeySoundPolicy.shouldPlay(released, profile, audioManager != null, ringerMode, volume)) return

        ensureInitialized()

        val variant = SoundVariant(profile, KeySoundSynth.isDeepRole(role))
        val soundId = soundIds[variant] ?: return
        if (!loadedIds.contains(soundId)) return

        val clampedVolume = KeySoundPolicy.clampVolume(volume)
        if (clampedVolume <= 0f) return

        val basePitch = if (role == KeyRole.Space || role == KeyRole.Enter) 0.93f else 1.0f
        val jitter = 0.96f + 0.08f * ThreadLocalRandom.current().nextFloat()
        val rate = (basePitch * jitter).coerceIn(0.85f, 1.15f)

        val pool = soundPool ?: return
        runCatching {
            pool.play(soundId, clampedVolume, clampedVolume, 1, 0, rate)
        }
    }

    private fun ensureInitialized() {
        if (released || !initStarted.compareAndSet(false, true)) return
        runCatching {
            executor.execute { initializeSync() }
        }
    }

    private fun initializeSync() {
        if (released) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val pool = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attrs)
            .build()

        pool.setOnLoadCompleteListener { _, sampleId, status ->
            var fileToDelete: File? = null
            synchronized(lock) {
                val file = soundFiles.remove(sampleId)
                if (status == 0 && !released) {
                    loadedIds.add(sampleId)
                } else if (status != 0) {
                    fileToDelete = file
                }
            }
            if (fileToDelete != null) {
                runCatching { fileToDelete?.delete() }
            }
        }

        synchronized(lock) {
            if (released) {
                runCatching { pool.release() }
                return
            }
            soundPool = pool
        }

        val cacheDir = File(appContext.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        for (profile in SoundProfile.entries) {
            if (profile == SoundProfile.Off || profile == SoundProfile.System || released) continue
            for (deep in booleanArrayOf(false, true)) {
                if (released) break
                val role = if (deep) KeyRole.Space else KeyRole.Letter
                val file = File(cacheDir, "${profile.id}_${if (deep) "deep" else "std"}.wav")
                runCatching {
                    if (!file.isFile || file.length() <= KeySoundSynth.HEADER_BYTES) {
                        val bytes = KeySoundSynth.generateWav(profile, role)
                        val tmp = File.createTempFile("${profile.id}_${if (deep) "deep" else "std"}_", ".tmp", cacheDir)
                        try {
                            FileOutputStream(tmp).use {
                                it.write(bytes)
                                it.flush()
                            }
                            if (!tmp.renameTo(file)) {
                                tmp.copyTo(file, overwrite = true)
                                tmp.delete()
                            }
                        } catch (e: Exception) {
                            tmp.delete()
                            throw e
                        }
                    }
                    synchronized(lock) {
                        if (released || soundPool !== pool) return@synchronized
                        val id = pool.load(file.absolutePath, 1)
                        if (id != 0) {
                            soundFiles[id] = file
                            soundIds[SoundVariant(profile, deep)] = id
                        }
                    }
                }
            }
        }
    }

    fun release() {
        released = true
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { appContext.unregisterReceiver(ringerReceiver) }
        }
        val toRelease: SoundPool?
        synchronized(lock) {
            toRelease = soundPool
            soundPool = null
        }
        loadedIds.clear()
        soundIds.clear()
        soundFiles.clear()
        runCatching { toRelease?.release() }
        runCatching { executor.shutdownNow() }
    }

    private companion object {
        const val MAX_STREAMS = 6
        const val CACHE_SUBDIR = "key_sounds"
    }
}
