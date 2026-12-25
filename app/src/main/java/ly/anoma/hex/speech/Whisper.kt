package ly.anoma.hex.speech

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal data class DecodeResult(val text: String, val model: SpeechModel)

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
    fun decodeDetailed(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String, translate: Boolean,
                       prompt: String?, generation: Long): DecodeResult? =
        decode(pcm, offset, count, minSamples, language, translate, prompt, generation)
            ?.let { DecodeResult(it, SpeechModel.WhisperTiny) }
    fun decodeDetailed(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String, translate: Boolean,
                       prompt: String?, generation: Long, speechModel: SpeechModel?): DecodeResult? =
        decodeDetailed(pcm, offset, count, minSamples, language, translate, prompt, generation)
    fun resolveSelectedModel(): SpeechModel? = null
    fun prewarm(generation: Long): Boolean = true
    fun prewarmWithModel(generation: Long, speechModel: SpeechModel?): Boolean = prewarm(generation)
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
                        translate: Boolean, prompt: String?, generation: Long): String? =
        decodeDetailed(pcm, offset, count, minSamples, language, translate, prompt, generation)?.text

    override fun resolveSelectedModel(): SpeechModel = SpeechPreferences(app).effectiveSpeechModel(app)

    override fun decodeDetailed(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String,
                                translate: Boolean, prompt: String?, generation: Long): DecodeResult? =
        decodeDetailed(pcm, offset, count, minSamples, language, translate, prompt, generation, speechModel = null)

    override fun decodeDetailed(pcm: ShortArray, offset: Int, count: Int, minSamples: Int, language: String,
                                translate: Boolean, prompt: String?, generation: Long,
                                speechModel: SpeechModel?): DecodeResult? {
        if (count < 1 || offset < 0 || count > pcm.size - offset || SpeechGenerationCancel.isCancelled(generation)) return null
        val threads = PerformanceCores.count()
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val cohereNano = ModelStore.cohereNanoFile(app)
        val selected = speechModel ?: SpeechPreferences(app).effectiveSpeechModel(app)
        val target = SpeechModelRouter.resolveForDecode(
            selected = selected,
            language = language,
            translate = translate,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
            cohereNanoInstalled = cohereNano != null,
        )
        val memory = memoryState()
        val retainOrukeet = shouldRetainSecondary(selected, SpeechModel.Orukeet, language, translate, orukeetDir != null, memory.availMem)
        val retainCohereNano = shouldRetainSecondary(selected, SpeechModel.CohereNano, language, translate, cohereNano != null, memory.availMem)
        val deferWhisperRelease = SpeechMemoryPolicy.retainOrukeetForWhisper(memory.availMem)
        return when (target) {
            SpeechModel.Orukeet -> {
                if (!deferWhisperRelease) Whisper.release()
                CohereEngine.release()
                if (orukeetDir != null) {
                    val text = OrukeetEngine.decode(orukeetDir, pcm, offset, count, minSamples, threads, generation)
                    if (text != null) {
                        if (deferWhisperRelease) Whisper.release()
                        return DecodeResult(text, SpeechModel.Orukeet)
                    }
                    if (SpeechGenerationCancel.isCancelled(generation)) return null
                }
                decodeWhisperDetailed(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.CohereNano -> {
                if (!deferWhisperRelease) Whisper.release()
                OrukeetEngine.release()
                if (cohereNano != null) {
                    val text = CohereEngine.decode(cohereNano, pcm, offset, count, minSamples, threads, language, generation)
                    if (text != null) {
                        if (deferWhisperRelease) Whisper.release()
                        return DecodeResult(text, SpeechModel.CohereNano)
                    }
                    if (SpeechGenerationCancel.isCancelled(generation)) return null
                }
                decodeWhisperDetailed(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperSmall -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                decodeWhisperDetailed(whisperSmall, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperTiny -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                decodeWhisperDetailed(null, pcm, offset, count, minSamples, threads, language, translate, prompt, generation)
            }
        }
    }

    override fun prewarm(generation: Long): Boolean = prewarm(generation, null)

    override fun prewarmWithModel(generation: Long, speechModel: SpeechModel?): Boolean =
        prewarmInternal(generation, options = null, speechModel = speechModel)

    fun prewarm(generation: Long, options: SpeechOptions? = null): Boolean =
        prewarmInternal(generation, options = options, speechModel = null)

    private fun prewarmInternal(
        generation: Long,
        options: SpeechOptions?,
        speechModel: SpeechModel?,
    ): Boolean {
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        val threads = PerformanceCores.count()
        val prefs = SpeechPreferences(app)
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val cohereNano = ModelStore.cohereNanoFile(app)
        val selected = speechModel ?: prefs.effectiveSpeechModel(app)
        val language = options?.spoken?.code ?: prefs.spoken.code
        val translate = options?.translate ?: prefs.translation
        val target = SpeechModelRouter.resolveForPrewarm(
            selected = selected,
            language = language,
            translate = translate,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
            cohereNanoInstalled = cohereNano != null,
        )
        val memory = memoryState()
        val retainWhisper = SpeechMemoryPolicy.retainOrukeetForWhisper(memory.availMem)
        val retainOrukeet = shouldRetainSecondary(selected, SpeechModel.Orukeet, language, translate, orukeetDir != null, memory.availMem)
        val retainCohereNano = shouldRetainSecondary(selected, SpeechModel.CohereNano, language, translate, cohereNano != null, memory.availMem)
        return when (target) {
            SpeechModel.Orukeet -> {
                if (!retainWhisper) Whisper.release()
                CohereEngine.release()
                if (SpeechGenerationCancel.isCancelled(generation)) return false
                if (!SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, memory.availMem, memory.lowMemory)) return false
                if (orukeetDir != null && OrukeetEngine.prewarm(orukeetDir, threads, generation)) true
                else prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.CohereNano -> {
                if (!retainWhisper) Whisper.release()
                OrukeetEngine.release()
                if (SpeechGenerationCancel.isCancelled(generation)) return false
                if (!SpeechMemoryPolicy.canPrewarm(SpeechModel.CohereNano, memory.availMem, memory.lowMemory)) return false
                if (cohereNano != null && CohereEngine.prewarm(cohereNano, threads, generation)) true
                else prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.WhisperSmall -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                if (!SpeechMemoryPolicy.canPrewarm(SpeechModel.WhisperSmall, memory.availMem, memory.lowMemory)) return false
                prewarmWhisper(whisperSmall, generation)
            }
            SpeechModel.WhisperTiny -> {
                if (!retainOrukeet) OrukeetEngine.release()
                if (!retainCohereNano) CohereEngine.release()
                if (!SpeechMemoryPolicy.canPrewarm(SpeechModel.WhisperTiny, memory.availMem, memory.lowMemory)) return false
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

    private fun decodeWhisperDetailed(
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
    ): DecodeResult? {
        val nativeLanguage = if (language.equals("auto", ignoreCase = true)) "" else language
        val preferredBytes = preferred?.let {
            Whisper.decode(app.assets, it.absolutePath, pcm, offset, count, minSamples, threads, nativeLanguage, translate, prompt, generation)
        }
        if (preferredBytes != null) return DecodeResult(preferredBytes.decodeToString().trim(), SpeechModel.WhisperSmall)
        if (preferred != null && SpeechGenerationCancel.isCancelled(generation)) return null
        val tinyBytes = Whisper.decode(app.assets, null, pcm, offset, count, minSamples, threads, nativeLanguage, translate, prompt, generation)
        return tinyBytes?.let { DecodeResult(it.decodeToString().trim(), SpeechModel.WhisperTiny) }
    }

    private fun prewarmWhisper(preferred: File?, generation: Long): Boolean {
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        val path = preferred?.absolutePath
        if (Whisper.prewarm(app.assets, path, generation)) return true
        if (SpeechGenerationCancel.isCancelled(generation)) return false
        return path != null && Whisper.prewarm(app.assets, null, generation)
    }

    private fun shouldRetainSecondary(
        selected: SpeechModel,
        secondary: SpeechModel,
        language: String,
        translate: Boolean,
        installed: Boolean,
        availMem: Long,
    ): Boolean =
        selected == secondary && installed && (translate || language == "no") &&
            SpeechMemoryPolicy.retainOrukeetForWhisper(availMem)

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
