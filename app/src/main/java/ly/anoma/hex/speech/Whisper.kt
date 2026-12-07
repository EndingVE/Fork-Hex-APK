package ly.anoma.hex.speech

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal interface Recognizer {
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String? = null): String?
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
               generation: Long): String? = decode(pcm, count, language, translate, prompt)
    fun decode(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String, translate: Boolean,
               prompt: String? = null): String? {
        require(offset >= 0 && count >= 0 && count <= pcm.size - offset)
        val inputCount = maxOf(count, minSamples)
        val copy = ShortArray(inputCount)
        if (count > 0) pcm.copyInto(copy, 0, offset, offset + count)
        return decode(copy, inputCount, language, translate, prompt)
    }
    fun decode(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String, translate: Boolean,
               prompt: String?, generation: Long): String? =
        decode(pcm, offset, count, minSamples, language, translate, prompt)
    fun prewarm(generation: Long): Boolean = true
    fun prewarm(): Boolean = prewarm(Long.MAX_VALUE)
    fun cancel(generation: Long) {}
    fun release() {}
    fun idleUnloadMs(): Long = MicCapture.IDLE_UNLOAD_MS
}

internal object SpeechGenerationCancel {
    private val cancelledGen = AtomicLong(0)

    fun cancel(generation: Long) {
        var current = cancelledGen.get()
        while (current < generation && !cancelledGen.compareAndSet(current, generation)) {
            current = cancelledGen.get()
        }
    }

    fun isCancelled(generation: Long): Boolean = cancelledGen.get() >= generation
}

internal class LocalSpeech(private val app: Context) : Recognizer {
    private data class MemoryState(val availMem: Long, val lowMemory: Boolean)

    override fun idleUnloadMs(): Long {
        val memory = memoryState()
        return SpeechMemoryPolicy.idleUnloadMs(memory.availMem, memory.lowMemory)
    }

    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? =
        decode(pcm, 0, count, count, language, translate, prompt, Long.MAX_VALUE)

    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
                        generation: Long): String? =
        decode(pcm, 0, count, count, language, translate, prompt, generation)

    override fun decode(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String,
                        translate: Boolean, prompt: String?): String? =
        decode(pcm, offset, count, minSamples, language, translate, prompt, Long.MAX_VALUE)

    override fun decode(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String,
                        translate: Boolean, prompt: String?, generation: Long): String? {
        if (count < 1 || offset < 0 || count > pcm.size - offset || SpeechGenerationCancel.isCancelled(generation)) return null
        val threads = PerformanceCores.count()
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val cohereNano = ModelStore.cohereNanoFile(app)
        val selected = SpeechPreferences(app).effectiveSpeechModel(app)
        val target = SpeechModelRouter.resolveForDecode(
            selected = selected,
            language = language,
            translate = translate,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
            cohereNanoInstalled = cohereNano != null,
        )
        val retainOrukeet = shouldRetainOrukeet(selected, language, translate, orukeetDir != null)
        val retainCohereNano = shouldRetainCohereNano(selected, language, translate, cohereNano != null)
        return when (target) {
            SpeechModel.Orukeet -> {
                Whisper.release()
                CohereEngine.release()
                if (orukeetDir != null) {
                    val text = OrukeetEngine.decode(orukeetDir, pcm, offset, count, minSamples, threads, generation)
                    if (text != null) return text
                    if (SpeechGenerationCancel.isCancelled(generation)) return null
                }
                decodeWhisper(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.CohereNano -> {
                Whisper.release()
                OrukeetEngine.release()
                if (cohereNano != null) {
                    val text = CohereEngine.decode(cohereNano, pcm, offset, count, minSamples, threads, language, generation)
                    if (text != null) return text
                    if (SpeechGenerationCancel.isCancelled(generation)) return null
                }
                decodeWhisper(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperSmall -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                decodeWhisper(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperTiny -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                decodeWhisper(null, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
        }
    }

    override fun prewarm(generation: Long): Boolean {
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        val threads = PerformanceCores.count()
        val prefs = SpeechPreferences(app)
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val cohereNano = ModelStore.cohereNanoFile(app)
        val selected = prefs.effectiveSpeechModel(app)
        val target = SpeechModelRouter.resolveForPrewarm(
            selected = selected,
            language = prefs.spoken.code,
            translate = prefs.translation,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
            cohereNanoInstalled = cohereNano != null,
        )
        val retainOrukeet = shouldRetainOrukeet(selected, prefs.spoken.code, prefs.translation, orukeetDir != null)
        val retainCohereNano = shouldRetainCohereNano(selected, prefs.spoken.code, prefs.translation, cohereNano != null)
        return when (target) {
            SpeechModel.Orukeet -> {
                Whisper.release()
                CohereEngine.release()
                if (SpeechGenerationCancel.isCancelled(generation)) return false
                if (orukeetDir != null && OrukeetEngine.prewarm(orukeetDir, threads, generation)) true
                else prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.CohereNano -> {
                Whisper.release()
                OrukeetEngine.release()
                if (SpeechGenerationCancel.isCancelled(generation)) return false
                if (cohereNano != null && CohereEngine.prewarm(cohereNano, threads, generation)) true
                else prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.WhisperSmall -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.WhisperTiny -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                prewarmWhisper(null, generation)
            }
        }
    }

    override fun cancel(generation: Long) {
        SpeechGenerationCancel.cancel(generation)
        Whisper.cancel(generation)
        OrukeetEngine.cancel(generation)
        CohereEngine.cancel(generation)
    }

    override fun release() {
        Whisper.release()
        OrukeetEngine.release()
        CohereEngine.release()
    }

    private fun decodeWhisper(
        preferred: File?,
        pcm: ShortArray,
        offset: Int,
        count: Int,
        minSamples: Int,
        threads: Int,
        language: String,
        translate: Boolean,
        prompt: String?,
        generation: Long,
    ): String? {
        val preferredBytes = preferred?.let {
            Whisper.decode(app.assets, it.absolutePath, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
        }
        if (preferredBytes != null) return preferredBytes.decodeToString().trim()
        if (preferred != null && SpeechGenerationCancel.isCancelled(generation)) return null
        val tinyBytes = Whisper.decode(app.assets, null, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
        return tinyBytes?.decodeToString()?.trim()
    }

    private fun prewarmWhisper(preferred: File?, generation: Long): Boolean {
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        val path = preferred?.absolutePath
        if (Whisper.prewarm(app.assets, path, generation)) return true
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        return path != null && Whisper.prewarm(app.assets, null, generation)
    }

    private fun shouldRetainOrukeet(selected: SpeechModel, language: String, translate: Boolean,
                                    orukeetInstalled: Boolean): Boolean =
        selected == SpeechModel.Orukeet && orukeetInstalled && (translate || language == "no") &&
            SpeechMemoryPolicy.retainOrukeetForWhisper(memoryState().availMem)

    private fun shouldRetainCohereNano(selected: SpeechModel, language: String, translate: Boolean,
                                       cohereNanoInstalled: Boolean): Boolean =
        selected == SpeechModel.CohereNano && cohereNanoInstalled && (translate || language == "no") &&
            SpeechMemoryPolicy.retainOrukeetForWhisper(memoryState().availMem)

    private fun memoryState(): MemoryState = try {
        val manager = app.getSystemService(ActivityManager::class.java)
        if (manager == null) {
            MemoryState(0L, true)
        } else {
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            MemoryState(info.availMem, info.lowMemory)
        }
    } catch (_: Exception) {
        MemoryState(0L, true)
    }
}

internal object Whisper {
    init { System.loadLibrary("hexspeech") }
    external fun prewarm(assets: AssetManager, file: String?, generation: Long): Boolean
    external fun cancel(generation: Long)
    external fun release()
    external fun decode(assets: AssetManager, file: String?, pcm: ShortArray, offset: Int, count: Int,
                        minSamples: Int, threads: Int, language: String, translate: Boolean, prompt: String?,
                        generation: Long): ByteArray?
}
