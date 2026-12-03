package ly.anoma.hex.speech

import android.content.Context
import android.content.res.AssetManager

internal interface Recognizer {
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String? = null): String?
    fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
               generation: Long): String? = decode(pcm, count, language, translate, prompt)
    fun prewarm(): Boolean = true
    fun cancel(generation: Long) {}
    fun release() {}
}

internal class LocalSpeech(private val app: Context) : Recognizer {
    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?): String? =
        decode(pcm, count, language, translate, prompt, Long.MAX_VALUE)

    override fun decode(pcm: ShortArray, count: Int, language: String, translate: Boolean, prompt: String?,
                        generation: Long): String? {
        val threads = PerformanceCores.count()
        val preferred = ModelStore.installed(app)
        val bytes = preferred?.let {
            Whisper.decode(app.assets, it.absolutePath, pcm, count, threads, language, translate, prompt, generation)
        } ?: Whisper.decode(app.assets, null, pcm, count, threads, language, translate, prompt, generation)
        return bytes?.decodeToString()?.trim()
    }

    override fun prewarm(): Boolean {
        val preferred = ModelStore.installed(app)?.absolutePath
        if (Whisper.prewarm(app.assets, preferred)) return true
        return preferred != null && Whisper.prewarm(app.assets, null)
    }

    override fun cancel(generation: Long) = Whisper.cancel(generation)

    override fun release() = Whisper.release()
}

internal object Whisper {
    init { System.loadLibrary("hexspeech") }
    external fun prewarm(assets: AssetManager, file: String?): Boolean
    external fun cancel(generation: Long)
    external fun release()
    external fun decode(assets: AssetManager, file: String?, pcm: ShortArray, count: Int, threads: Int,
                        language: String, translate: Boolean, prompt: String?, generation: Long): ByteArray?
}
