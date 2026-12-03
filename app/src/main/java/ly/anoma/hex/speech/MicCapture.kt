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
) {
    private class Ticket(val options: SpeechOptions, val generation: Long) {
        @Volatile var finish = false
        @Volatile var cancelled = false
        val rewriteCancel = RewriteCancel()
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Hex dictation") }
    private val modelWorker = Executors.newSingleThreadExecutor { Thread(it, "Hex model") }
    @Volatile private var closed = false
    @Volatile var phase = SpeechPhase.Idle
        private set
    private val modelLifecycle = CaptureModelLifecycle(recognizer, ::submitModelWork) { phase == SpeechPhase.Idle }
    private val idleUnload = Runnable { modelLifecycle.trimMemory() }
    private var active: Ticket? = null

    fun start(options: SpeechOptions) {
        if (closed || active != null) return
        cancelIdleUnload()
        val ticket = Ticket(options, modelLifecycle.start())
        active = ticket
        publish(SpeechPhase.Opening)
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
            }
        }
    }

    fun finish() {
        val ticket = active ?: return
        ticket.finish = true
        publish(SpeechPhase.Transcribing)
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
        if (!closed) modelLifecycle.trimMemory()
    }

    fun close() {
        if (closed) return
        closed = true
        cancel()
        cancelIdleUnload()
        worker.shutdownNow()
        submitModelWork { modelLifecycle.release() }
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

    private fun complete(ticket: Ticket, note: String? = null, text: String? = null) = main.post {
        if (active === ticket) {
            active = null
            publish(SpeechPhase.Idle, note)
            if (text != null) insert(text)
            if (!closed) scheduleIdleUnload()
        }
    }

    // No audio-focus request, playback stream, device selection or communication mode.
    // Capture dies before inference starts. No audio or transcript is written to storage.
    @SuppressLint("MissingPermission")
    private fun recordAndDecode(ticket: Ticket) {
        if (ticket.cancelled) return
        val rate = 16_000
        val block = rate / 25
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0)
        val pcm = ShortArray(rate * 60)
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuffer, block * 2 * 4)).build()
        var count = 0
        var voiced = 0
        var lastUpdate = 0L
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED)
            if (!ticket.cancelled && !ticket.finish) {
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                main.post { if (active === ticket && !ticket.finish) publish(SpeechPhase.Listening) }
            }
            while (!ticket.finish && !ticket.cancelled && count < pcm.size) {
                val n = record.read(pcm, count, minOf(block, pcm.size - count), AudioRecord.READ_BLOCKING)
                check(n > 0)
                var energy = 0.0
                for (i in count until count + n) energy += pcm[i].toDouble() * pcm[i]
                val rms = sqrt(energy / n) / 32768.0
                if (rms > .004) voiced += n
                count += n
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
        if (voiced < rate / 10 || count < rate / 4) {
            complete(ticket, "No speech heard")
            return
        }
        main.post { if (active === ticket && phase != SpeechPhase.Transcribing) publish(SpeechPhase.Transcribing) }
        val trimmed = AudioTrim.trim(pcm, count, rate)
        if (trimmed.isEmpty()) {
            complete(ticket, "No speech heard")
            return
        }
        val rawCount = trimmed.last - trimmed.first + 1
        val decodeCount = maxOf(rawCount, rate)
        val samples = if (trimmed.first == 0 && rawCount == decodeCount) pcm else ShortArray(decodeCount).also {
            pcm.copyInto(it, 0, trimmed.first, trimmed.last + 1)
        }
        val options = ticket.options
        val raw = recognizer.decode(samples, decodeCount, options.spoken.code, options.translate,
            options.vocabulary.takeIf { it.isNotEmpty() }?.joinToString(", "), ticket.generation)
        if (ticket.cancelled) return
        if (raw == null) {
            complete(ticket, "Couldn’t transcribe. Try again.")
            return
        }
        val text = DictationPostProcessor.process(raw, options, rewriter, ticket.rewriteCancel) {
            main.post { if (active === ticket && !ticket.cancelled) publish(SpeechPhase.Structuring) }
        }
        if (ticket.cancelled) return
        if (text.isEmpty()) complete(ticket, "No speech heard") else complete(ticket, text = text)
    }

    companion object {
        internal const val IDLE_UNLOAD_MS = 180_000L
        internal const val ORUKEET_IDLE_UNLOAD_MS = 45_000L
    }
}
