package ly.anoma.hex.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

internal enum class SpeechPhase { Idle, Opening, Listening, Transcribing, Structuring }

// The IME calls start/finish/cancel on the main thread. All audio and inference live on
// one worker. Every posted result belongs to its original ticket, including failures.
internal class MicCapture(
    private val recognizer: Recognizer,
    private val update: (SpeechPhase, String?) -> Unit,
    private val meter: (Float) -> Unit,
    private val insert: (String) -> Unit,
    private val rewriter: TranscriptRewriter? = null,
    private val onResult: (RewriteResult) -> Unit = { result -> result.text?.let(insert) },
    private val isCommonWord: (String?, String) -> Boolean = { _, _ -> false },
    private val onWarmupCloud: (() -> Unit)? = null,
    private val vadAutoStopMs: () -> Long = { 0L },
    private val onNearLimit: (() -> Unit)? = null,
) {
    private class Ticket(val options: SpeechOptions, val generation: Long, val speechModel: SpeechModel?) {
        @Volatile var finish = false
        @Volatile var cancelled = false
        @Volatile var cloudWarmed = false
        val rewriteCancel = RewriteCancel()
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Hex dictation") }
    private val modelWorker = Executors.newSingleThreadExecutor { Thread(it, "Hex model") }
    @Volatile private var closed = false
    @Volatile var phase = SpeechPhase.Idle
        private set
    private val modelLifecycle = CaptureModelLifecycle(recognizer, ::submitModelWork) { phase == SpeechPhase.Idle }
    private val idleUnload = Runnable { modelLifecycle.trimMemory(respectSharedClients = true) }
    private val workerBusy = AtomicBoolean(false)
    private var active: Ticket? = null
    private var capturePcm: ShortArray? = null
    private val clientRegistration = CaptureClients.register { phase == SpeechPhase.Idle }

    fun start(options: SpeechOptions) {
        if (closed || active != null) return
        if (!workerBusy.compareAndSet(false, true)) {
            publish(SpeechPhase.Idle, "Still stopping previous capture. Try again.")
            return
        }
        cancelIdleUnload()
        val frozenModel = recognizer.resolveSelectedModel()
        val ticket = Ticket(options, modelLifecycle.start(frozenModel), frozenModel)
        active = ticket
        publish(SpeechPhase.Opening)
        try {
            worker.execute {
                try {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    } catch (_: SecurityException) {
                    } catch (_: IllegalArgumentException) {
                    }
                    recordAndDecode(ticket)
                } catch (_: SecurityException) {
                    complete(ticket, "Allow the microphone in Hex")
                } catch (_: Exception) {
                    complete(ticket, "Microphone unavailable. Try again.")
                } catch (_: UnsatisfiedLinkError) {
                    complete(ticket, "Speech model unavailable")
                } finally {
                    workerBusy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            workerBusy.set(false)
            complete(ticket, "Microphone unavailable. Try again.")
        }
    }

    fun finish() {
        val ticket = active ?: return
        ticket.finish = true
        enterTranscribing(ticket)
    }

    fun prewarm() {
        if (closed || active != null) return
        cancelIdleUnload()
        modelLifecycle.start()
        scheduleIdleUnload()
    }

    fun cancel() {
        val ticket = active
        if (ticket != null) {
            ticket.cancelled = true
            ticket.rewriteCancel.cancel()
            modelLifecycle.cancel(ticket.generation)
        }
        active = null
        publish(SpeechPhase.Idle)
        if (ticket != null && !closed) scheduleIdleUnload()
    }

    fun trimMemory() {
        if (!closed) modelLifecycle.trimMemory(respectSharedClients = true)
    }

    fun close() {
        if (closed) return
        closed = true
        cancel()
        cancelIdleUnload()
        worker.shutdownNow()
        CaptureClients.unregister(clientRegistration)
        submitModelWork { if (CaptureClients.noneRegistered()) modelLifecycle.release() }
        modelWorker.shutdown()
    }

    private fun submitModelWork(work: () -> Unit) {
        try {
            modelWorker.execute { work() }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun scheduleIdleUnload() {
        main.removeCallbacks(idleUnload)
        main.postDelayed(idleUnload, recognizer.idleUnloadMs())
    }

    private fun cancelIdleUnload() {
        main.removeCallbacks(idleUnload)
    }

    private fun publish(value: SpeechPhase, note: String? = null) {
        phase = value
        update(value, note)
    }

    private fun enterTranscribing(ticket: Ticket) {
        if (active !== ticket || ticket.cancelled) return
        if (phase != SpeechPhase.Transcribing) publish(SpeechPhase.Transcribing)
        if (!ticket.cloudWarmed && ticket.options.aiRewrite && ticket.options.allowCloudRewrite) {
            ticket.cloudWarmed = true
            onWarmupCloud?.invoke()
        }
    }

    private fun complete(ticket: Ticket, note: String? = null, result: RewriteResult? = null) = main.post {
        if (active === ticket) {
            active = null
            publish(SpeechPhase.Idle, note)
            if (result != null && !result.text.isNullOrEmpty()) onResult(result)
            if (!closed) scheduleIdleUnload()
        }
    }

    private fun captureBuffer(count: Int): ShortArray {
        val existing = capturePcm
        if (existing == null) {
            return ShortArray(INITIAL_CAPTURE_SAMPLES).also { capturePcm = it }
        }
        if (count < existing.size || existing.size >= MAX_CAPTURE_SAMPLES) return existing
        val grown = existing.copyOf(minOf(existing.size * 2, MAX_CAPTURE_SAMPLES))
        capturePcm = grown
        return grown
    }

    private fun clearCaptureBuffer(count: Int) {
        capturePcm?.fill(0, 0, minOf(count, capturePcm?.size ?: 0))
    }

    // No audio-focus request, playback stream, device selection or communication mode.
    // Capture dies before inference starts. No audio or transcript is written to storage.
    @SuppressLint("MissingPermission")
    private fun recordAndDecode(ticket: Ticket) {
        if (ticket.cancelled) return
        val rate = SAMPLE_RATE
        val block = rate / 25
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0)
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuffer, block * 2 * 4)).build()
        var count = 0
        var lastUpdate = 0L
        val voice = VoiceActivityTracker(rate)
        try {
            try {
                check(record.state == AudioRecord.STATE_INITIALIZED)
                if (!ticket.cancelled && !ticket.finish) {
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    main.post { if (active === ticket && !ticket.finish) publish(SpeechPhase.Listening) }
                }
                var consecutiveZeroReads = 0
                val autoStopMs = vadAutoStopMs().coerceAtLeast(0L)
                var nearLimitFired = false
                while (!ticket.finish && !ticket.cancelled && count < MAX_CAPTURE_SAMPLES) {
                    val pcm = captureBuffer(count)
                    if (count >= pcm.size) break
                    val n = record.read(pcm, count, minOf(block, pcm.size - count), AudioRecord.READ_BLOCKING)
                    if (n == 0) {
                        consecutiveZeroReads++
                        check(consecutiveZeroReads <= MAX_CONSECUTIVE_ZERO_READS)
                        Thread.yield()
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    check(n > 0)
                    consecutiveZeroReads = 0
                    val energy = voice.accept(pcm, count, n)
                    val rms = sqrt(energy.toDouble() / n) / 32768.0
                    count += n
                    val elapsedMs = count * 1000L / rate
                    if (!nearLimitFired && onNearLimit != null && VoiceActivityTracker.isNearLimit(elapsedMs)) {
                        nearLimitFired = true
                        main.post { if (active === ticket && !ticket.cancelled && !ticket.finish) onNearLimit.invoke() }
                    }
                    if (VoiceActivityTracker.shouldAutoStop(elapsedMs, voice.silenceAfterVoiceMs, autoStopMs, voice.heardVoice)) {
                        ticket.finish = true
                        main.post { enterTranscribing(ticket) }
                        break
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUpdate >= 40) {
                        lastUpdate = now
                        main.post { if (active === ticket && phase == SpeechPhase.Listening) meter(rms.toFloat()) }
                    }
                }
            } finally {
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                } finally { record.release() }
            }
            if (ticket.cancelled) return
            val trimmed = voice.finish(count)
            if (voice.voicedSamples < rate / 10 || count < rate / 4 || trimmed.isEmpty()) {
                complete(ticket, "No speech heard")
                return
            }
            main.post { enterTranscribing(ticket) }
            val rawCount = trimmed.last - trimmed.first + 1
            val pcm = capturePcm ?: return
            val options = ticket.options
            val prompt = WhisperPromptBuilder.build(options)
            val decoded = recognizer.decodeDetailed(
                pcm, trimmed.first, rawCount, rate, options.spoken.code, options.translate,
                prompt, ticket.generation, ticket.speechModel,
            )
            if (ticket.cancelled) return
            if (decoded == null) {
                complete(ticket, "Couldn’t transcribe. Try again.")
                return
            }
            val language = if (options.translate) "en" else options.spoken.code
            val result = DictationPostProcessor.processDetailed(
                raw = decoded.text,
                options = options,
                rewriter = rewriter,
                cancel = ticket.rewriteCancel,
                onStructuring = { main.post { if (active === ticket && !ticket.cancelled) publish(SpeechPhase.Structuring) } },
                isCommonWord = { word -> isCommonWord(language, word) },
                asrModel = decoded.model,
            )
            if (ticket.cancelled) return
            if (result.text.isNullOrEmpty()) complete(ticket, "No speech heard") else complete(ticket, result = result)
        } finally {
            clearCaptureBuffer(count)
        }
    }

    companion object {
        internal const val SAMPLE_RATE = 16_000
        internal const val INITIAL_CAPTURE_SECONDS = 16
        internal const val MAX_CAPTURE_SECONDS = 60
        internal const val INITIAL_CAPTURE_SAMPLES = SAMPLE_RATE * INITIAL_CAPTURE_SECONDS
        internal const val MAX_CAPTURE_SAMPLES = SAMPLE_RATE * MAX_CAPTURE_SECONDS
        internal const val IDLE_UNLOAD_MS = 180_000L
        internal const val ORUKEET_IDLE_UNLOAD_MS = 45_000L
        internal const val MAX_CONSECUTIVE_ZERO_READS = 10
    }
}
