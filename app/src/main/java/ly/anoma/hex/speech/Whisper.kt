package ly.anoma.hex.speech

import android.content.Context
import android.content.res.AssetManager
import java.io.File

internal interface Recognizer {
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String? = null): String?
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
               generation: Long): String? = decode(pcm, count, language, translate, prompt)
    fun prewarm(): Boolean = true
    fun cancel(generation: Long) {}
    fun release() {}
    fun idleUnloadMs(): Long = MicCapture.IDLE_UNLOAD_MS
}

internal class LocalSpeech(private val app: Context) : Recognizer {
    override fun idleUnloadMs(): Long =
        if (SpeechPreferences(app).effectiveSpeechModel(app) == SpeechModel.Orukeet) MicCapture.ORUKEET_IDLE_UNLOAD_MS
        else MicCapture.IDLE_UNLOAD_MS

    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? =
        decode(pcm, count, language, translate, prompt, Long.MAX_VALUE)

    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
                        generation: Long): String? {
        val threads = PerformanceCores.count()
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val selected = SpeechPreferences(app).effectiveSpeechModel(app)
        val target = SpeechModelRouter.resolveForDecode(
            selected = selected,
            language = language,
            translate = translate,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
        )
        return when (target) {
            SpeechModel.Orukeet -> {
                Whisper.release()
                if (orukeetDir != null) {
                    val text = OrukeetEngine.decode(orukeetDir, pcm, count, threads, generation)
                    if (text != null) return text
                    if (OrukeetEngine.isCancelled(generation)) return null
                }
                decodeWhisper(whisperSmall, pcm, count, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperSmall -> {
                OrukeetEngine.release()
                decodeWhisper(whisperSmall, pcm, count, threads, language, translate, prompt, generation)
            }
            SpeechModel.WhisperTiny -> {
                OrukeetEngine.release()
                decodeWhisper(null, pcm, count, threads, language, translate, prompt, generation)
            }
        }
    }

    override fun prewarm(): Boolean {
        val threads = PerformanceCores.count()
        val prefs = SpeechPreferences(app)
        val whisperSmall = ModelStore.whisperSmallFile(app)
        val orukeetDir = ModelStore.orukeetDir(app)
        val target = SpeechModelRouter.resolveForPrewarm(
            selected = prefs.effectiveSpeechModel(app),
            language = prefs.spoken.code,
            translate = prefs.translation,
            whisperSmallInstalled = whisperSmall != null,
            orukeetInstalled = orukeetDir != null,
        )
        return when (target) {
            SpeechModel.Orukeet -> {
                Whisper.release()
                if (orukeetDir != null && OrukeetEngine.prewarm(orukeetDir, threads)) true
                else prewarmWhisper(whisperSmall)
            }
            SpeechModel.WhisperSmall -> {
                OrukeetEngine.release()
                prewarmWhisper(whisperSmall)
            }
            SpeechModel.WhisperTiny -> {
                OrukeetEngine.release()
                prewarmWhisper(null)
            }
        }
    }

    override fun cancel(generation: Long) {
        Whisper.cancel(generation)
        OrukeetEngine.cancel(generation)
    }

    override fun release() {
        Whisper.release()
        OrukeetEngine.release()
    }

    private fun decodeWhisper(
        preferred: File?,
        pcm: ShortArray,
        count: Int,
        threads: Int,
        language: String,
        translate: Boolean,
        prompt: String?,
        generation: Long,
    ): String? {
        val preferredBytes = preferred?.let {
            Whisper.decode(app.assets, it.absolutePath, pcm, count, threads, language, translate, prompt, generation)
        }
        if (preferredBytes != null) return preferredBytes.decodeToString().trim()
        if (preferred != null && OrukeetEngine.isCancelled(generation)) return null
        val tinyBytes = Whisper.decode(app.assets, null, pcm, count, threads, language, translate, prompt, generation)
        return tinyBytes?.decodeToString()?.trim()
    }

    private fun prewarmWhisper(preferred: File?): Boolean {
        val path = preferred?.absolutePath
        if (Whisper.prewarm(app.assets, path)) return true
        return path != null && Whisper.prewarm(app.assets, null)
    }
}

internal object Whisper {
    init { System.loadLibrary("hexspeech") }
    external fun prewarm(assets: AssetManager, file: String?): Boolean
    external fun cancel(generation: Long)
    external fun release()
    external fun decode(assets: AssetManager, file: String?, pcm: ShortArray, count: Int, threads: Int,
                        language: String, translate: Boolean, prompt: String?, generation: Long): ByteArray?
}
