package ly.anoma.hex.speech

internal enum class SpeechModel(
    val id: String,
    val label: String,
    val sizeLabel: String,
    val downloadable: Boolean,
) {
    WhisperTiny("whisper_tiny", "Whisper tiny", "32 MB", downloadable = false),
    WhisperSmall("whisper_small", "Whisper small", "190 MB", downloadable = true),
    Orukeet("orukeet_v0_1_0_int8", "Orukeet v0.1.0", "671 MB", downloadable = true),
    CohereNano("cohere_transcribe_2_nano_q5_k_m", "Cohere Transcribe 2 Nano", "386 MB", downloadable = true);

    companion object {
        fun fromId(id: String?): SpeechModel? = entries.firstOrNull { it.id == id }
    }
}

internal object SpeechMemoryPolicy {
    const val COMFORTABLE_MEMORY_BYTES = 2_200L * 1024 * 1024
    const val RETAIN_ORUKEET_MEMORY_BYTES = 2_500L * 1024 * 1024
    const val ORUKEET_PREWARM_MIN_AVAIL_BYTES = COMFORTABLE_MEMORY_BYTES
    const val COHERE_NANO_PREWARM_MIN_AVAIL_BYTES = COMFORTABLE_MEMORY_BYTES
    const val WHISPER_PREWARM_MIN_AVAIL_BYTES = 512L * 1024 * 1024

    fun idleUnloadMs(availMem: Long, lowMemory: Boolean): Long =
        if (!lowMemory && availMem > COMFORTABLE_MEMORY_BYTES) MicCapture.IDLE_UNLOAD_MS else MicCapture.ORUKEET_IDLE_UNLOAD_MS

    fun retainOrukeetForWhisper(availMem: Long): Boolean = availMem > RETAIN_ORUKEET_MEMORY_BYTES

    fun prewarmMinAvailBytes(model: SpeechModel): Long = when (model) {
        SpeechModel.Orukeet -> ORUKEET_PREWARM_MIN_AVAIL_BYTES
        SpeechModel.CohereNano -> COHERE_NANO_PREWARM_MIN_AVAIL_BYTES
        SpeechModel.WhisperSmall, SpeechModel.WhisperTiny -> WHISPER_PREWARM_MIN_AVAIL_BYTES
    }

    fun canPrewarm(model: SpeechModel, availMem: Long, lowMemory: Boolean): Boolean =
        !lowMemory && availMem > prewarmMinAvailBytes(model)
}

internal object SpeechModelRouter {
    fun resolveForDecode(
        selected: SpeechModel,
        language: String,
        translate: Boolean,
        whisperSmallInstalled: Boolean,
        orukeetInstalled: Boolean,
        cohereNanoInstalled: Boolean = false,
    ): SpeechModel {
        if (selected == SpeechModel.Orukeet && orukeetInstalled && !translate && language != "no") {
            return SpeechModel.Orukeet
        }
        if (selected == SpeechModel.CohereNano && cohereNanoInstalled && !translate && language != "no") {
            return SpeechModel.CohereNano
        }
        if (selected == SpeechModel.WhisperTiny) return SpeechModel.WhisperTiny
        return if (whisperSmallInstalled) SpeechModel.WhisperSmall else SpeechModel.WhisperTiny
    }

    fun resolveForPrewarm(
        selected: SpeechModel,
        language: String,
        translate: Boolean,
        whisperSmallInstalled: Boolean,
        orukeetInstalled: Boolean,
        cohereNanoInstalled: Boolean = false,
    ): SpeechModel = resolveForDecode(
        selected = selected,
        language = language,
        translate = translate,
        whisperSmallInstalled = whisperSmallInstalled,
        orukeetInstalled = orukeetInstalled,
        cohereNanoInstalled = cohereNanoInstalled,
    )

    fun fallbackAfterDelete(
        deleted: SpeechModel,
        active: SpeechModel,
        whisperSmallInstalled: Boolean,
        orukeetInstalled: Boolean,
        cohereNanoInstalled: Boolean = false,
    ): SpeechModel {
        if (active != deleted) return active
        if (deleted != SpeechModel.WhisperSmall && whisperSmallInstalled) return SpeechModel.WhisperSmall
        if (deleted != SpeechModel.Orukeet && orukeetInstalled) return SpeechModel.Orukeet
        if (deleted != SpeechModel.CohereNano && cohereNanoInstalled) return SpeechModel.CohereNano
        return SpeechModel.WhisperTiny
    }

    fun defaultSelected(
        stored: SpeechModel?,
        whisperSmallInstalled: Boolean,
        orukeetInstalled: Boolean,
        cohereNanoInstalled: Boolean = false,
    ): SpeechModel {
        val storedInstalled = when (stored) {
            null -> false
            SpeechModel.WhisperTiny -> true
            SpeechModel.WhisperSmall -> whisperSmallInstalled
            SpeechModel.Orukeet -> orukeetInstalled
            SpeechModel.CohereNano -> cohereNanoInstalled
        }
        return when {
            stored != null && storedInstalled -> stored
            whisperSmallInstalled -> SpeechModel.WhisperSmall
            else -> SpeechModel.WhisperTiny
        }
    }
}
